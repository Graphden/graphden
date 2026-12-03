(ns graphden.input.stored-implementations-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compile]
    [graphden.input.context :as context]
    [graphden.input.stored-implementations :as implementations]
    [graphden.packages.records.ids :as ids]))


(defn- fixture
  []
  (let [[base child base-type child-type field] (repeatedly 5 random-uuid)
        text (ids/primitive-fn-id :text)
        ctx (context/build-context
              {:fns {base {:id base :name "encode" :return-type-fn-id text :input-type-fn-id base-type}
                     child {:id child :name "encode-body" :parent-ids [base] :input-type-fn-id child-type}}
               :members {base-type [{:slot-id field :position 0}] child-type []}
               :fields {field {:id field :name "body" :type-fn-id text :required true}}})
        signature {:name :encode :fn-id base :args {:body :text} :return :text :effects #{}}
        impl (fn [_ _] (throw (ex-info "Resolution must not invoke native code" {})))]
    {:context ctx :base base :child child :field field
     :trusted {base {:signature signature :impl impl}}}))


(defn- rejection
  [f]
  (try (f) (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))


(deftest stored-descendant-inherits-the-exact-trusted-argument-ids
  (let [{:keys [context base child field trusted]} (fixture)
        resolved (implementations/resolve-closure context child trusted)]
    (is (= #{base child} (set (keys resolved))))
    (is (= (get resolved base) (get resolved child)))
    (is (= {:base-fn-id base :argument-paths {:body [field]}
            :root-entry (get-in trusted [base :signature])}
           (dissoc (get resolved child) :impl)))
    (is (identical? (get-in trusted [base :impl]) (get-in resolved [child :impl])))))


(deftest stored-abi-must-match-the-provided-identity-and-contract
  (let [{:keys [context base child trusted]} (fixture)
        resolve-with (partial implementations/resolve-closure context child)]
    (is (= :implementation-signature-required (rejection #(resolve-with {}))))
    (is (= :implementation-signature-required
           (rejection #(resolve-with (assoc-in trusted [base :signature :fn-id] child)))))
    (is (= :implementation-signature-mismatch
           (rejection #(resolve-with (assoc-in trusted [base :signature :args :body] :any)))))
    (is (= :implementation-signature-mismatch
           (rejection #(resolve-with (assoc-in trusted [base :signature :return] :bool)))))
    (is (= :rule-signature-view-required
           (rejection #(resolve-with (assoc-in trusted [base :signature :return-type-rule] identity)))))))


(deftest stored-value-resolver-can-target-a-record-constructor
  (let [{:keys [context base child field trusted]} (fixture)
        ctor (random-uuid)
        member (ids/slot-id ctor :item)
        edge (ids/binding-id base field)
        ctx (-> context
                (assoc-in [:fns ctor] {:id ctor :name "one-item"})
                (assoc-in [:members ctor] [{:slot-id member :position 0}])
                (assoc-in [:fields member] {:id member :name "item" :type-fn-id (ids/primitive-fn-id :text) :required true})
                (assoc-in [:fields field :type-fn-id] (ids/primitive-fn-id :any))
                (assoc-in [:bindings edge] {:id edge :fn-id base :target-path [field] :scope-path []
                                            :expression-kind "value" :value-present true :value "stored" :resolver-fn-id ctor}))
        trusted (-> trusted
                    (assoc-in [base :signature :args :body] :any)
                    (assoc-in [base :impl] (fn [args _] (:item (runtime/resolve-arg args :body)))))
        {:keys [analysis implementations]} (compile/analyze-stored ctx child trusted)]
    (is (true? (get-in implementations [ctor :record-constructor?])))
    (is (= "stored" ((:invoke (compile/compile-stored ctx child trusted)) {} {})))
    (is (= :checked (:status analysis)))
    (is (= [:resolved-value] (mapv :mode (:dependencies analysis))))
    (is (= ["stored"] (mapv :value (vals (:resolver-arguments analysis)))))
    (is (not (contains? (implementations/resolve-closure (update-in ctx [:bindings edge] dissoc :resolver-fn-id)
                                                         child trusted)
                        ctor)))))
