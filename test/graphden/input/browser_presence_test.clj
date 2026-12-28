(ns ^:serial graphden.input.browser-presence-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-plan :as wire]
    [graphden.input.browser :as browser]
    [graphden.input.compile :as compiled]
    [graphden.input.ir :as ir]
    [graphden.input.optional-get-test :as optional-get]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.browser-plan :refer [run-browser]]
    [graphden.test-infra.input-rows :as stored-rows]))


(defn- browser-program
  [context root trusted]
  (let [{:keys [analysis implementations]} (compiled/analyze-stored context root trusted)
        options {:context context :snapshot-id (:snapshot-id context) :implementations implementations
                 :allow-fn? #(contains? (:fns context) %)}]
    {:analysis analysis :options options
     :invoke (compiled/compile-named analysis options)}))


(defn- lookup-cells
  [domain]
  (let [{helper :root original :rows :keys [trusted]} (#'optional-get/fixture :any false)
        n "browser-presence"
        root (ids/fn-id n :root)
        native (ids/fn-id "core.collections" :get)
        port #(ids/slot-id root %)
        computed (port :computed)
        producer (ids/binding-id root computed)
        projection (fn [target source]
                     (rows/normalize {:kind :input-binding :id (ids/binding-id root target) :fn-id root
                                      :scope-path [] :target-path [target] :expression-kind "projection"
                                      :value-present false :projection-scope-path [] :projection-path [source]}))
        source {:input-format 2 :namespace n
                :fns [{:name :root :parent :get :input (:input (#'optional-get/base-source))
                       :bind {:coll [:value {}] :key [:value nil]}}]}
        records (-> (into original (stored-rows/parse-module original {:get native} source))
                    (stored-rows/add-field root :seed domain false)
                    (stored-rows/add-field root :computed :any true)
                    (stored-rows/add-field root :checked domain false)
                    (conj (projection (ids/slot-id native :default) (port :checked))
                          (projection (port :checked) computed)
                          (rows/normalize {:kind :input-binding :id producer :fn-id root :scope-path []
                                           :target-path [computed] :expression-kind "ref" :ref-fn-id helper :value-present false})
                          (rows/normalize {:kind :input-binding :id (ids/uuid-v5 root "raw-projection") :fn-id root
                                           :scope-path [producer] :target-path [(ids/slot-id helper :raw)]
                                           :expression-kind "projection" :value-present false
                                           :projection-scope-path [] :projection-path [(port :seed)]})))
        context (stored-rows/collect records root (constantly nil))]
    (browser-program context root trusted)))


(defn- agrees-with-node
  [{:keys [analysis options invoke]} valid invalid]
  (let [plan (browser/export-named analysis options)
        results (run-browser plan (mapv first valid))
        rejected (run-browser plan invalid)]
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
    (let [{:keys [root context trusted program]} (#'optional-get/fixture [:list :text] forwarded?)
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
