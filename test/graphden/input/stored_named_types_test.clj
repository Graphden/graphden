(ns ^:serial graphden.input.stored-named-types-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.input-rows :as stored-rows]
    [graphden.types.core :as types]))


(use-fixtures :each (fn [run]
                      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                                types/*type-aliases-override* (atom {})] (run))))


(defn- append-derived
  [records {:keys [names] module-name :namespace} {:keys [parent] :as child}]
  (let [id (names parent)
        ctx (stored-rows/collect records id (constantly nil))
        fields (:fields (if (get-in ctx [:fns id :input-type-fn-id])
                          (descriptor/resolve-contract ctx id)
                          (inheritance/declaration ctx id)))
        inherited (into {} (for [field fields]
                             [(:name field) (select-keys field [:type :description :required :default])]))
        declaration (-> (merge {:bind {}} child) (update :input #(merge inherited %)))]
    (into records (stored-rows/parse-module records names {:input-format 2 :namespace module-name :fns [declaration]}))))


(defn prepare
  "Build both snapshots before compilation, including for negative compilation tests."
  [module-name forms name natives]
  (let [names (into {} (map (fn [{:keys [name]}] [name (ids/fn-id module-name name)])) forms)
        owner (names name)
        base-forms (filterv (complement :parent) forms)
        _ (sync/register-type-aliases! (mapv #(assoc % :namespace module-name) base-forms))
        definitions (into {} (for [{:keys [name input] :as base} base-forms
                                   :let [native (natives name)] :when native]
                               [name (if (map? native)
                                       native
                                       (merge (assoc base :namespace module-name :args input :impl native)
                                              (select-keys (meta native) [:lazy-seq-args :lazy-list-mode])))]))
        _ (doseq [[name definition] definitions] (registry/record-rich-types! (names name) name definition))
        signatures (:by-id @registry/*rich-types-override*)
        trusted (into {} (for [[label {:keys [impl]}] definitions :let [id (names label)]]
                           [id {:signature (get signatures id) :impl impl}]))
        originals (stored-rows/parse-module {:input-format 2 :namespace module-name :fns base-forms})
        records (reduce #(append-derived %1 {:namespace module-name :names names} %2)
                        originals (filter :parent forms))
        cold (stored-rows/collect records owner (constantly nil))
        tables (group-by :kind records)
        index #(into {} (map (juxt :id identity)) (tables %))
        frozen (context/build-context {:fns (index :fn) :fields (index :slot)
                                       :members (view/input-members (:fn tables) (group-by :fn-id (:fn-slot tables))) :bindings (index :input-binding)})]
    {:owner owner :records records :cold cold :frozen frozen :trusted trusted :names names}))


(defn fixture
  "Compile authored V2 declarations both directly and through an authorized cold read."
  ([forms name] (fixture forms name {}))
  ([forms name natives] (fixture "empty-record-fixture" forms name natives))
  ([module-name forms name natives]
   (let [{:keys [owner cold frozen trusted] :as prepared} (prepare module-name forms name natives)]
     (assoc prepared
            :source (input/compile-stored frozen owner trusted)
            :stored (input/compile-stored cold owner trusted)))))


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


(deftest named-leaves-survive-normal-v2-rows-and-cold-read
  (let [{:keys [cold source stored frozen]} (fixture forms :envelope)
        dictionary (ids/fn-id "empty-record-fixture" :keyword-map)
        nullable (ids/fn-id "empty-record-fixture" :nullable-keyword-map)]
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


(deftest zero-item-list-binding-loads-its-otherwise-unreferenced-nominal-element
  (let [{:keys [source stored cold records]}
        (fixture [{:name :element :union [:keyword :int]}
                  {:name :collect :input {:xs {:type [:list :element]}} :return-type [:list :element]}
                  {:name :closed :parent :collect :input {:xs {:type [:list :element] :required true :description nil}} :bind {:xs [:list-builder {:tail :closed :items []}]}}]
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
                  {:name :ignore :input {:value {:type callable}} :return-type :int}
                  {:name :callback :input {:item {:type :keyword-map}} :return-type :int}
                  {:name :run :parent :ignore :bind {:value [:ref :callback]}}]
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
