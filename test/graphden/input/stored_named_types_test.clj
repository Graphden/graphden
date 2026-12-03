(ns ^:serial graphden.input.stored-named-types-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.module :as module]
    [graphden.input.package-execution :as execution]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.source :as source]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-list :as source-list]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as records]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.input-rows :as stored-rows]
    [graphden.types.core :as types]))


(use-fixtures :each (fn [run]
                      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                                types/*type-aliases-override* (atom {})] (run))))


(defn fixture
  "Shared offline source → normal V2 rows → real read-view → cold fixture."
  ([forms name] (fixture forms name {}))
  ([forms name natives]
   (let [module-name "empty-record-fixture"
         originals (mapv #(assoc % :namespace module-name) forms)
         owner (ids/fn-id module-name name)
         _ (sync/register-type-aliases! originals)
         _ (doseq [base originals :when (contains? natives (:name base))]
             (registry/record-rich-types! (:fn-id base (ids/fn-id module-name (:name base))) (:name base) (assoc base :impl (get natives (:name base)))))
         signatures (:by-id @registry/*rich-types-override*)
         impls (into {} (map (fn [[name impl]] [(ids/fn-id module-name name) impl])) natives)
         trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) impls)
         prepared (parse/prepare-module originals {} {})
         environment (source-context/environment prepared)
         checked (source/verify-module (source/plan-module originals prepared) prepared)
         _ (when (seq (:blockers checked))
             (throw (ex-info "Source fixture did not verify" {:blockers (mapv #(select-keys % [:definition :code :cause-type]) (:blockers checked))})))
         entries (into {} (map (juxt :identity identity)) (:definitions checked))
         v2 {:input-format 2 :namespace module-name :fns (mapv #(dissoc (:proposed %) :namespace) (:definitions checked))}
         parsed (module/parse-module-v2 v2 {:context-for (fn [definition]
                                                           (let [[normalized rows] (source-context/lower-declarations environment definition)
                                                                 entry (get entries (ids/fn-id (:namespace definition) (:name definition)))
                                                                 arguments (get-in entry [:legacy :arguments])
                                                                 origins (filterv #(= :binding (:kind %)) (get-in entry [:legacy :records]))]
                                                             (source-list/replay-context
                                                               (source-context/declaration-context environment normalized rows origins)
                                                               (source-list/verified-traces arguments) arguments (:name->id prepared))))})
         records (:records parsed)
         cold (stored-rows/collect records owner (constantly nil))
         legacy (group-by :kind (parse/parse-prepared-module prepared))
         graph (lookups/build-lookups {:fns (:fn legacy) :slots (:slot legacy) :fn-slots (:fn-slot legacy)
                                       :bindings (:binding legacy) :list-items (:binding-list-item legacy)})
         package (assoc (snapshot/package-index prepared originals) :legacy-graph graph)]
     {:owner owner :records records :cold cold :module v2 :prepared prepared :trusted trusted
      :frozen (:context (snapshot/freeze-invocation package owner signatures))
      :source (execution/compile-package package owner signatures impls)
      :stored (input/compile-stored cold owner trusted)})))


(defn observe
  "Compare observable successes and type failures without literal error data."
  [compiled args]
  (try {:value ((:invoke compiled) args {})}
       (catch clojure.lang.ExceptionInfo error {:type (:type (ex-data error)) :code (:code (ex-data error))})))


(def forms
  [{:name :keyword-map :map {:key :keyword :value :any}}
   {:name :nullable-keyword-map :union [:null :keyword-map]}
   {:name :envelope :type {:payload :nullable-keyword-map}}])


(defn- tagged
  [id]
  [:graphden.input/nominal (str id)])


(deftest prepared-named-leaves-survive-normal-v2-rows-freeze-and-cold-read
  (let [{:keys [cold source stored frozen prepared]} (fixture forms :envelope)
        dictionary (ids/fn-id "empty-record-fixture" :keyword-map)
        nullable (ids/fn-id "empty-record-fixture" :nullable-keyword-map)
        legacy (some #(when (= nullable (:id %)) %) (parse/parse-prepared-module prepared))]
    (is (= [:union :null :keyword-map] (:constraint legacy)))
    (is (= [:union :null (tagged dictionary)] (get-in cold [:fns nullable :constraint])))
    (is (= (get-in cold [:fns nullable :constraint]) (get-in frozen [:fns nullable :constraint])))
    (is (= {} (:aliases cold)))
    (is (contains? (:fns cold) dictionary))
    (is (= [:union :null [:map :keyword :any]] (:type (descriptor/resolve-descriptor cold nullable))))
    (doseq [args [{} {:payload nil} {:payload {:x false}} {:payload {}} {:payload false} {:payload {"bad" 42}}]]
      (is (= (observe source args) (observe stored args))))
    (is (= {:value {:payload {:x false}}} (observe stored {:payload {:x false}})))
    (is (= :execution-error/type-mismatch (:type (observe stored {:payload false}))))))


(defn- failure-code
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))


(deftest nominal-reference-reads-are-authorized-and-complete
  (let [{:keys [owner records]} (fixture forms :envelope)
        dictionary (ids/fn-id "empty-record-fixture" :keyword-map)
        seen (atom #{})
        missing #(stored-rows/collect (remove (fn [row] (= dictionary (:id row))) records) owner (constantly nil))
        denied #(stored-rows/collect records owner (fn [row] (swap! seen conj (:id row)) (when (= dictionary (:id row)) :interface)))]
    (is (= :missing-stored-input-dependency (failure-code missing)))
    (is (= :input-source-interface-only (failure-code denied)))
    (is (contains? @seen dictionary))))


(deftest nominal-cycle-and-budgets-use-the-existing-descriptor-and-read-boundaries
  (let [{:keys [owner records]} (fixture forms :envelope)
        dictionary (ids/fn-id "empty-record-fixture" :keyword-map)
        nullable (ids/fn-id "empty-record-fixture" :nullable-keyword-map)
        changed (fn [body] (mapv #(if (= dictionary (:id %)) (assoc % :constraint body) %) records))
        reference-cycle (stored-rows/collect (changed [:union (tagged nullable)]) owner (constantly nil))
        too-many #(stored-rows/collect (changed (into [:union] (repeat 9000 :null))) owner (constantly nil))
        expanded #(descriptor/resolve-descriptor (assoc-in reference-cycle [:fns dictionary :constraint] (into [:union] (repeat 11000 :null))) dictionary)]
    (is (= :recursive-type (failure-code #(descriptor/resolve-descriptor reference-cycle nullable))))
    (is (= :stored-type-reference-budget (failure-code too-many)))
    (is (= :type-expansion-budget (failure-code expanded)))))


(deftest nominal-encoding-uses-exact-prepared-origins-and-keeps-literal-data
  (let [id (random-uuid)
        raw {:id (random-uuid) :anonymous-hash "original-hash" :constraint [:refine :alias [:= :alias]]}
        encoded (first (persisted/encode-rows [raw] {:alias id :test/alias id} "test"))]
    (is (= (assoc raw :constraint [:refine (tagged id) [:= :alias]]) encoded))
    (is (= #{id} (persisted/references encoded)))
    (is (= :missing-nominal-type-origin (failure-code #(persisted/encode-rows [raw] {} "test"))))))


(deftest zero-item-list-receipt-loads-its-otherwise-unreferenced-nominal-element
  (let [{:keys [source stored cold records]}
        (fixture [{:name :element :union [:keyword :int]}
                  {:name :collect :args {:xs {:type [:list :element]}} :return-type [:list :element]}
                  {:name :closed :parent :collect :args {:xs {:append [] :closed true}}}]
                 :closed {:collect (fn [args _] (runtime/resolve-arg args :xs))})
        element (ids/fn-id "empty-record-fixture" :element)
        sequence-id (ids/primitive-fn-id :sequence)]
    (is (not-any? #(or (= element (:type-fn-id %)) (= element (:element-fn-id %))
                       (= element (:return-type-fn-id %))) records))
    (is (= {} (:aliases cold)))
    (is (contains? (:fns cold) element))
    (is (= sequence-id (some #(when (= "collect" (:name %)) (:return-type-fn-id %)) records)))
    (is (= {:value []} (observe source {}) (observe stored {})))))


(deftest a-named-callable-reference-keeps-its-authored-fn-identity
  (let [callable [:fn {:item :keyword-map} :int #{}]
        {:keys [source stored records]}
        (fixture [{:name :keyword-map :map {:key :keyword :value :any}}
                  {:name :ignore :args {:value {:type callable}} :return-type :int}
                  {:name :callback :args {:item :keyword-map} :return-type :int}
                  {:name :run :parent :ignore :args {:value :callback}}]
                 :run {:ignore (fn [_ _] 42) :callback (fn [args _] (count (runtime/resolve-arg args :item)))})
        expected (records/resolve-type-ref callable {})]
    (is (some #(= expected (:id %)) records))
    (is (= {:value 42} (observe source {}) (observe stored {})))))


(deftest set-elements-resolve-through-authorized-nominal-rows
  (let [{:keys [source stored cold]}
        (fixture [{:name :element :union [:keyword :int]}
                  {:name :envelope :type {:members [:set :element]}}] :envelope)
        element (ids/fn-id "empty-record-fixture" :element)]
    (is (= {} (:aliases cold)))
    (is (contains? (:fns cold) element))
    (doseq [program [source stored]]
      (is (= {:value {:members #{:key 7}}} (observe program {:members #{:key 7}})))
      (is (= :execution-error/type-mismatch (:type (observe program {:members #{false}}))))
      (is (= :execution-error/type-mismatch (:type (observe program {:members [:key]})))))))
