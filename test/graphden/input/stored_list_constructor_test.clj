(ns ^:serial graphden.input.stored-list-constructor-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.list-constructor :as constructor]
    [graphden.input.list-records :as list-records]
    [graphden.input.migration :as migration]
    [graphden.input.stored-named-types-test :as fixtures]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as record-types]
    [graphden.types.core :as types]))


(deftest list-fields-require-the-physical-id-of-their-declared-union
  (let [field-id (random-uuid)
        sequence-id (ids/primitive-fn-id :sequence)
        domain '[:union :null [:list a] [:set a]]
        field {:id field-id :type domain :type-id (record-types/resolve-type-ref domain {})}]
    (is (= {:id field-id :type '[:list a] :type-id sequence-id}
           (list-records/constructor-field field {})))
    (doseq [wrong [sequence-id (ids/primitive-fn-id :text)]]
      (is (= :list-element-declarations-required
             (try (list-records/constructor-field (assoc field :type-id wrong) {}) nil
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(use-fixtures :each (fn [run]
                      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                                types/*type-aliases-override* (atom {})] (run))))


(defn- fixture
  ([] (fixture [:list :any] [1 nil false]))
  ([list-type values] (fixture list-type values []))
  ([list-type values declarations]
   (let [forms (into declarations
                     [{:name :collect :input {:xs {:type list-type}} :return-type list-type}
                      {:name :closed :parent :collect
                       :input {:xs {:type list-type :required true :description nil}}
                       :bind {:xs [:list-builder {:tail :closed :items (mapv #(vector :value %) values)}]}}])
         {:keys [source cold owner trusted]}
         (fixtures/fixture "stored-list-fixture" forms :closed {:collect (fn [args _] (runtime/resolve-arg args :xs))})]
     {:rows (select-keys cold [:fns :fields :members :bindings]) :root owner :trusted trusted
      :source (constantly source)
      :stored #(input/compile-stored (context/build-context %) owner trusted)})))


(deftest explicit-list-constructor-receipts-run-in-normal-source-and-cold-entrypoints
  (let [{:keys [rows source stored]} (fixture)]
    (is (= [1 nil false] (vec ((:invoke (source)) {} {}))))
    (is (= [1 nil false] (vec ((:invoke (stored rows)) {} {}))))))


(defn- rejection
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(deftest list-constructor-receipts-reject-tampered-physical-declarations
  (let [{:keys [rows stored]} (fixture)
        builder (some (fn [[id row]] (when (:constraint row) id)) (:fns rows))
        input-id (get-in rows [:fns builder :input-type-fn-id])
        field (ids/slot-id builder :item-0)]
    (is (= :implementation-signature-required
           (rejection #(stored (assoc-in rows [:fns builder :constraint] nil)))))
    (doseq [[position changed] (map-indexed vector [(assoc-in rows [:fns builder :constraint 1] (str (random-uuid)))
                                                    (assoc-in rows [:fns builder :constraint 6] "[:list :text]")
                                                    (assoc-in rows [:fns builder :constraint 6] "[:list :any] :trailing")
                                                    (assoc-in rows [:fns builder :constraint 6] (str (str/join (repeat 10000 "["))
                                                                                                     (str/join (repeat 10000 "]"))))
                                                    (assoc-in rows [:fields field :id] (random-uuid))
                                                    (assoc-in rows [:fields field :type-fn-id] (ids/primitive-fn-id :text))
                                                    (assoc-in rows [:fields (ids/slot-id builder :tail) :required] true)
                                                    (update-in rows [:members input-id] #(mapv (fn [m] (update m :position inc)) %))])]
      (is (= :invalid-list-constructor (rejection #(stored changed))) (str "Mutation " position)))))


(deftest cold-list-builders-retain-native-lazy-element-delivery
  (let [calls (atom 0)
        forms [{:name :cond :input {:clauses {:type [:list :any]}} :return-type :any}
               {:name :fixture-bomb :input {} :return-type :any}
               {:name :fixture-choose :parent :cond
                :bind {:clauses [:list-builder {:tail :closed
                                                :items [[:value true] [:value 42] [:value false] [:ref :fixture-bomb]]}]}}]
        choose (fn [args _]
                 (let [clauses (runtime/resolve-arg args :clauses)]
                   (if @(first clauses) @(second clauses) @(nth clauses 3))))
        natives {:cond (with-meta choose {:lazy-seq-args #{:clauses} :lazy-list-mode :pairs})
                 :fixture-bomb (fn [_ _] (swap! calls inc) (throw (ex-info "Unselected branch forced" {})))}
        {:keys [source stored]} (fixtures/fixture "core.logic" forms :fixture-choose natives)]
    (doseq [compiled [source stored]]
      (is (= 42 ((:invoke compiled) {} {}))))
    (is (zero? @calls))))


(deftest cold-list-builder-receipt-restores-polymorphic-return-inference
  (let [{:keys [rows source stored]} (fixture [:list 'a] [1 "text"])
        ordinary (source)
        cold (stored rows)]
    (is (= [1 "text"] (vec ((:invoke ordinary) {} {})) (vec ((:invoke cold) {} {}))))
    (is (= (get-in ordinary [:analysis :scopes [] :signature :return])
           (get-in cold [:analysis :scopes [] :signature :return])))))


(deftest nominal-list-element-is-an-explicit-fk-without-a-source-alias-environment
  (let [{:keys [rows source stored]}
        (fixture [:list :fixture-path] [:word 1]
                 [{:name :fixture-path :union [:keyword :int]}])]
    (is (= #{:fns :fields :members :bindings} (set (keys rows))))
    (is (= [:word 1] (vec ((:invoke (source)) {} {})) (vec ((:invoke (stored rows)) {} {}))))))


(deftest cold-list-contracts-ignore-ambient-printer-limits
  (let [{:keys [rows stored]} (fixture)]
    (binding [*print-level* 1 *print-length* 1 *print-namespace-maps* true]
      (is (= [1 nil false] (vec ((:invoke (stored rows)) {} {})))))))


(deftest homogeneous-list-operands-and-the-open-tail-are-checked-on-demand
  (let [calls (atom 0)
        scope "stored-list-fixture"
        element [:list :any]
        forms [{:name :take-row :input {:rows {:type [:list element]}} :return-type :any}
               {:name :good :input {} :return-type element}
               {:name :next-row :input {} :return-type element}
               {:name :page :parent :take-row
                :bind {:rows [:list-builder {:tail :open :items [[:ref :good] [:ref :next-row]]}]}}]
        index (atom 0)
        later (atom false)
        natives {:take-row (fn [args _] (nth (runtime/resolve-arg args :rows) @index))
                 :good (fn [_ _] [:first])
                 :next-row (fn [_ _] (swap! calls inc) @later)}
        {:keys [source stored]} (fixtures/fixture scope forms :page natives)]
    (doseq [{:keys [invoke analysis]} [source stored]]
      (reset! calls 0)
      (reset! index 0)
      (reset! later false)
      (let [tail (some (fn [[path field]] (when (= :tail (:name field)) path)) (get-in analysis [:public-input :routes]))
            args (assoc-in {} tail [false])
            code (fn [] (try (invoke args {}) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
        (is (seq tail))
        (is (= [:first] (invoke args {})))
        (is (zero? @calls))
        (reset! index 1)
        (is (= :execution-error/type-mismatch (code)))
        (is (= 1 @calls))
        (reset! index 2)
        (reset! later [:second])
        (is (= :execution-error/type-mismatch (code)))
        (is (= [:third] (invoke (assoc-in {} tail [[:third]]) {})))))))


(deftest cold-generated-operands-retain-the-checked-literal-at-their-source-address
  (doseq [[type value] [[[:union :null [:map :keyword :any]] nil] [:any false] [[:union :null [:map :keyword :any]] {:answer 42}]]]
    (let [forms [{:name :collect :input {:xs {:type [:list :any]}} :return-type [:list :any]}
                 {:name :closed :parent :collect
                  :input {:payload {:type type :required false :description nil}}
                  :bind {:xs [:list-builder {:tail :closed :items [[:project [:payload]]]}]}}
                 {:name :sealed :parent :closed :bind {:payload [:value value]}}]
          {:keys [source stored cold trusted owner]} (fixtures/fixture forms :sealed {:collect (fn [args _] (runtime/resolve-arg args :xs))})
          rows (select-keys cold [:fns :fields :members :bindings])]
      (doseq [compiled [source stored]]
        (is (= [value] (vec ((:invoke compiled) {} {})))))
      (when (not= :any type)
        (let [field (some (fn [[id row]] (when (= "payload" (:name row)) id)) (:fields rows))
              binding (some (fn [[id row]]
                              (when (and (= "value" (:expression-kind row)) (= [field] (:target-path row))) id))
                            (:bindings rows))]
          (is (uuid? binding))
          (is (thrown? clojure.lang.ExceptionInfo (input/compile-stored (context/build-context (assoc-in rows [:bindings binding :value] false)) owner trusted))))))))


(deftest sequence-carrier-reads-retain-the-consumers-domain-and-demand
  (let [{:keys [rows root trusted]} (fixture [:list :text] ["unused"])
        input-type (get-in rows [:fns root :input-type-fn-id])
        source (ids/slot-id root :items)
        base (ids/fn-id "stored-list-fixture" :collect)
        target (ids/slot-id base :xs)
        binding (ids/binding-id root target)
        member-id (migration/derived-id :membership root (ids/fn-slot-id root source))
        updated (-> rows
                    (assoc-in [:fields source] {:id source :name "items" :type-fn-id (ids/primitive-fn-id :sequence) :required true})
                    (update-in [:members input-type] conj {:id member-id :fn-id input-type :slot-id source :position 1})
                    (assoc-in [:bindings binding] {:id binding :fn-id root :scope-path [] :target-path [target]
                                                   :expression-kind "projection" :projection-scope-path [] :projection-path [source]
                                                   :value-present false}))
        invoke (:invoke (input/compile-stored (context/build-context updated) root trusted))]
    (is (= (:fields rows) (dissoc (:fields updated) source)))
    (is (= [] (vec (invoke {:items []} {}))))
    (is (= ["ok"] (vec (invoke {:items ["ok"]} {}))))
    (is (thrown? clojure.lang.ExceptionInfo (invoke {:items ["ok" false]} {})))
    (let [unused (:invoke (input/compile-stored (context/build-context updated) root
                                                (assoc-in trusted [base :impl] (fn [_ _] []))))]
      (is (= [] (unused {:items false} {}))))
    (doseq [value [nil false]]
      (is (thrown? clojure.lang.ExceptionInfo (invoke {:items value} {}))))))


(deftest native-list-inference-respects-receiver-and-tail
  (let [base (ids/fn-id "example" :assemble)
        field (ids/slot-id base :parts)
        owner {:parent-ids [base]}
        signature {:fn-id base :effects #{} :constructor-kind :lists :forwards-arg :parts
                   :args {:parts [:list :any]} :return [:list :any]}
        infer? (partial #'constructor/infer-items? {base {:signature signature}})]
    (doseq [changed [(dissoc signature :constructor-kind) (dissoc signature :forwards-arg)
                     (assoc signature :effects #{:db}) (assoc signature :return :any)]]
      (is (false? (#'constructor/infer-items? {base {:signature changed}} owner field true :any))))
    (is (infer? owner field true :any))
    (is (not (infer? owner field false :any)))
    (is (not (infer? owner (random-uuid) true :any)))
    (is (not (infer? owner field true :numeric)))
    (is (not (infer? {:parent-ids [(random-uuid)]} field true :any)))
    (is (= [:list :text]
           (#'constructor/result-type {:item-0 {:type :text} :item-1 {:type :text}
                                       :tail {:value-present true :value []}} [:list :any])))))
