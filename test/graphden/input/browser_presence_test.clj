(ns ^:serial graphden.input.browser-presence-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-plan :as wire]
    [graphden.executor.registry.core :as registry]
    [graphden.input.browser :as browser]
    [graphden.input.browser-test :as browser-test]
    [graphden.input.compile :as compiled]
    [graphden.input.ir :as ir]
    [graphden.input.module :as module]
    [graphden.input.optional-get-test :as optional-get]
    [graphden.input.rows :as rows]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.input-rows :as stored-rows]
    [graphden.types.core :as types]))


(defn- browser-program
  [context root trusted]
  (let [{:keys [analysis implementations]} (compiled/analyze-stored context root trusted)
        options {:context context :snapshot-id (:snapshot-id context) :implementations implementations
                 :allow-fn? #(contains? (:fns context) %)}]
    {:analysis analysis :options options
     :invoke (compiled/compile-named analysis options)}))


(defn- lookup-cells
  [domain]
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})]
    (let [n "browser-presence"
          base (first (fixtures/declarations "packages/core/collections/fns.edn" #{:get}))
          forms [base {:namespace n :name :helper :parent :get :args {:raw {:type :any :required false}}}
                 {:namespace n :name :root :parent :get
                  :args {:seed {:type domain :required false} :computed {:type :any} :checked {:type domain :required false}}}]
          implementation (:get @fixtures/web-base-definitions)
          _ (registry/record-rich-types! (ids/fn-id "core.collections" :get) :get implementation)
          prepared (parse/prepare-module forms {} {})
          original (parse/parse-prepared-module prepared)
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) original)
          environment (source-context/environment prepared)
          context-for (fn [definition]
                        (let [[normalized records] (source-context/lower-declarations environment (dissoc definition :bind :configure))
                              owner (ids/fn-id (:namespace definition) (:name definition))]
                          (assoc (source-context/declaration-context environment normalized records [])
                                 :name->id (:name->id prepared)
                                 :binding-id (fn [_ path] (ids/binding-id owner (first path))))))
          native-module {:input-format 2 :namespace "core.collections" :fns [(-> base (dissoc :namespace :source-file :args) (assoc :input (:args base)))]}
          source {:input-format 2 :namespace n
                  :fns [{:name :helper :parent :get :input {:raw {:type :any :required false}} :bind {:coll [:value {}] :key [:value nil] :default [:project [:raw]]}}
                        {:name :root :parent :get
                         :input {:seed {:type domain :required false} :computed {:type :any} :checked {:type domain :required false}}
                         :bind {:coll [:value {}] :key [:value nil] :default [:project [:checked]] :computed [:ref :helper] :checked [:project [:computed]]}}]}
          parsed (module/parse-module-v2 source {:context-for context-for})
          native-rows (:records (module/parse-module-v2 native-module {:context-for context-for}))
          root (ids/fn-id n :root)
          helper (ids/fn-id n :helper)
          producer (ids/binding-id root (ids/slot-id root :computed))
          forwarded (rows/normalize {:kind :input-binding :id (ids/uuid-v5 root "raw-projection") :fn-id root
                                     :scope-path [producer] :target-path [(ids/slot-id helper :raw)]
                                     :expression-kind "projection" :value-present false
                                     :projection-scope-path [] :projection-path [(ids/slot-id root :seed)]})
          records (concat (:records parsed) native-rows [forwarded])
          context (stored-rows/collect records root (constantly nil))
          trusted (update-vals signatures #(hash-map :signature % :impl (:impl implementation)))]
      (browser-program context root trusted))))


(defn- agrees-with-node
  [{:keys [analysis options invoke]} valid invalid]
  (let [plan (browser/export-named analysis options)
        results (#'browser-test/run-browser plan (mapv first valid))
        rejected (#'browser-test/run-browser plan invalid)]
    (doseq [[[input expected] actual] (map vector valid results)]
      (is (= expected (invoke input {})))
      (is (= {:value (wire/encode-value expected) :sequence false} actual)))
    (doseq [[input actual] (map vector invalid rejected)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match the required type" (invoke input {})))
      (is (= "Value does not match the required graph input type" (:error actual))))
    plan))


(deftest optional-lookup-presence-reaches-the-browser-wire
  (doseq [[domain valid invalid]
          [[:keyword [[{} nil] [{:seed :ready} :ready]] [{:seed nil} {:seed false}]]
           [[:union :bool :keyword] [[{} nil] [{:seed :ready} :ready] [{:seed false} false]] [{:seed nil} {:seed "wrong"}]]
           [[:list :text] [[{} nil] [{:seed []} []] [{:seed ["x"]} ["x"]]] [{:seed nil} {:seed false} {:seed ["x" 1]}]]]]
    (let [{:keys [analysis options] :as program} (lookup-cells domain)
          plan (agrees-with-node program valid invalid)
          {:keys [expressions]} (ir/lower-checked analysis options)
          ids (#'browser/plan-ids "field-" (keys expressions))
          presence (get-in plan [:inputs (get-in plan [:entries "root"]) :structured :presence])
          reads (filter (fn [[_ expression]] (:presence-source expression)) expressions)]
      ;; A computed value exists on omission; only its raw supplied source may
      ;; control the typed projection's presence.
      (is (= 1 (count reads)))
      (doseq [[address {:keys [source presence-source]}] reads]
        (let [field (get ids address)
              row (first (filter #(= field (:id %)) presence))]
          (is (not= source presence-source))
          (is (= [(get ids presence-source)] (:sources row))))))))


(deftest literal-empty-lookup-retains-validation
  (doseq [forwarded? [false true]]
    (let [{:keys [root context signatures program]} (#'optional-get/fixture [:list :text] forwarded?)
          trusted (update-vals signatures #(hash-map :signature % :impl (get-in @fixtures/web-base-definitions [:get :impl])))
          checked-program (assoc (browser-program context root trusted) :invoke (:invoke program))
          key (if forwarded? :seed :raw)
          plan (agrees-with-node checked-program
                                 [[{} nil] [{key []} []] [{key ["x"]} ["x"]]]
                                 [{key nil} {key false} {key ["x" 1]}])]
      (is (some #(and (= "validate" (:kind %)) (= "empty-map" (:type %))) (tree-seq coll? seq (:functions plan)))))))


(deftest only-the-exact-empty-map-refinement-is-supported
  (is (= "empty-map" (#'browser/supplied-type! [:refine [:map :any :any] [:= {}]])))
  (doseq [type [[:refine [:map :any :any] [:= {:extra 1}]]
                [:refine [:map :any :any] [:not= {}]]
                [:refine [:map :text :any] [:= {}]]]]
    (is (= :unsupported-browser-input-type
           (try (#'browser/supplied-type! type) nil
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))
