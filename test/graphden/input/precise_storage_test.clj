(ns ^:serial graphden.input.precise-storage-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as list-receipt]
    [graphden.input.stored-named-types-test :as fixture]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(use-fixtures :each (fn [run]
                      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                                types/*type-aliases-override* (atom {})] (run))))


(defn- alias-input
  [parent type]
  {:name :typed :parent parent
   :input {:items (cond-> {:type (types/resolve-alias type) :required false :description nil}
                    (some #{:null} (types/union-members type)) (assoc :default nil))}
   :bind {:value [:project [:items]]}
   :configure {[:value] {:type type}}})


(defn- forms
  [type]
  [{:name :pass :input {:value {:type :any}} :return-type :any}
   (alias-input :pass type)])


(defn- typed-fixture
  [type]
  (fixture/fixture (forms type) :typed {:pass (fn [args _] (runtime/resolve-arg args :value))}))


(deftest precise-domains-never-change-an-original-slot-or-membership
  (let [{:keys [source stored cold owner]} (typed-fixture [:list :text])
        field (ids/slot-id owner :items)
        input-id (get-in cold [:fns owner :input-type-fn-id])
        row (get-in cold [:fns input-id])]
    (is (= (ids/primitive-fn-id :sequence) (get-in cold [:fields field :type-fn-id])))
    (is (receipt/receipt? (:constraint row)))
    (is (= [:list :text] (get (receipt/checked row (get-in cold [:members input-id]) (:fields cold)
                                               #(records/resolve-type-ref % {})) field)))
    (is (= [:list :text] (:type (descriptor/find-node (descriptor/resolve-contract cold owner) [field]))))
    (is (= {} (:aliases cold)))
    (doseq [args [{:items ["x"]} {:items ["x" false]} {:items nil} {}]]
      (is (= (fixture/observe source args) (fixture/observe stored args))))
    (is (= {:value ["x"]} (fixture/observe stored {:items ["x"]})))
    (is (= :execution-error/type-mismatch (:type (fixture/observe stored {:items ["x" false]}))))))


(deftest local-union-map-and-refinement-checks-keep-nil-false-and-domain-errors
  (doseq [[type good bad] [[[:union :null :bool [:list :text]] [nil false [] ["ok"]] [["ok" 4]]]
                           [[:map :keyword [:union :null :bool [:list :text]]]
                            [{:missing nil :flag false :items ["ok"]} {}] [{"bad" false} {:bad ["ok" 4]}]]
                           [[:refine :int [:> 0]] [1 42] [0 -1 false]]]]
    (let [{:keys [source stored]} (typed-fixture type)]
      (doseq [value (concat good bad)]
        (is (= (fixture/observe source {:items value}) (fixture/observe stored {:items value}))))
      (doseq [value good] (is (= {:value value} (fixture/observe stored {:items value}))))
      (doseq [value bad] (is (= :execution-error/type-mismatch (:type (fixture/observe stored {:items value}))))))))


(deftest a-proved-nil-default-enriches-only-the-new-input-membership
  (let [domain [:union :null :bool [:list :text]]
        {:keys [source stored cold owner]} (typed-fixture domain)
        field (ids/slot-id owner :items)
        input-id (get-in cold [:fns owner :input-type-fn-id])
        member (first (filter #(= field (:slot-id %)) (get-in cold [:members input-id])))]
    (is (= {:value nil} (:input-default member)))
    (is (= {:value nil} (fixture/observe source {})))
    (is (= {:value nil} (fixture/observe stored {})))
    (is (thrown? clojure.lang.ExceptionInfo
          (fixture/fixture (assoc-in (forms domain) [1 :input :items :default] false)
                           :typed {:pass (fn [_ _] nil)})))))


(deftest local-guards-remain-lazy
  (let [{:keys [source stored]}
        (fixture/fixture [{:name :choose :input {:gate {:type :bool} :value {:type :any}} :return-type :any}
                          (alias-input :choose [:list :text])]
                         :typed {:choose (fn [args _] (if (runtime/resolve-arg args :gate) (runtime/resolve-arg args :value) false))})]
    (doseq [compiled [source stored]]
      (is (= {:value false} (fixture/observe compiled {:gate false :items ["bad" false]})))
      (is (= {:value ["ok"]} (fixture/observe compiled {:gate true :items ["ok"]})))
      (is (= :execution-error/type-mismatch (:type (fixture/observe compiled {:gate true :items ["bad" false]})))))))


(deftest stale-fk-membership-position-and-owner-receipts-reject
  (let [{:keys [cold owner]} (typed-fixture [:list :text])
        input-id (get-in cold [:fns owner :input-type-fn-id])
        field (ids/slot-id owner :items)
        failure (fn [ctx]
                  (try (descriptor/resolve-contract ctx owner) nil
                       (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
    (doseq [ctx [(assoc-in cold [:fields field :type-fn-id] (ids/primitive-fn-id :any))
                 (assoc-in cold [:fns input-id :constraint 1 0 1] (str (ids/primitive-fn-id :any)))
                 (assoc-in cold [:fns input-id :constraint 1 0 2] (str (random-uuid)))
                 (update-in cold [:fns input-id :constraint 1 0 3] inc)]]
      (is (= :field-type-receipt-mismatch (failure ctx))))
    (is (= :invalid-field-type-receipt (failure (assoc-in cold [:fns input-id :constraint 1 0 4] :text))))))


(deftest list-constructors-retain-the-typed-field-identity
  (doseq [items [["x" "y"] []]]
    (let [program (conj (forms [:list :text])
                        {:name :filled :parent :typed
                         :bind {:items [:list-builder {:tail :closed :items (mapv #(vector :value %) items)}]}})
          {:keys [cold owner trusted]} (fixture/fixture program :filled {:pass (fn [args _] (runtime/resolve-arg args :value))})
          field (ids/slot-id (ids/fn-id "empty-record-fixture" :typed) :items)
          origin (builder/origin owner field)
          built (get-in cold [:fns (:builder-id origin)])]
      (is (= (ids/primitive-fn-id :sequence) (:return-type-fn-id built)))
      (is (= (list-receipt/receipt (assoc origin :resolved-identity? true :items (mapv (constantly {:kind :value}) items))
                                   (ids/primitive-fn-id :text) (ids/primitive-fn-id :sequence) [:list :text]) (:constraint built)))
      (is (= {:value items} (fixture/observe (input/compile-stored cold (:builder-id origin) trusted) {}))))))


(deftest generic-inference-keeps-the-checked-local-domain
  (let [{:keys [source stored]}
        (fixture/fixture [{:name :pass :input {:value {:type 'a}} :return-type 'a}
                          (alias-input :pass [:list :text])]
                         :typed {:pass (fn [args _] (runtime/resolve-arg args :value))})]
    (is (= (get-in source [:analysis :scopes [] :signature]) (get-in stored [:analysis :scopes [] :signature])))
    (is (= [:list :text] (get-in stored [:analysis :scopes [] :signature :return])))))


(deftest an-inherited-nil-default-retains-the-declaring-membership
  (let [domain [:union :null [:list :text]]
        {:keys [source stored cold owner]}
        (fixture/fixture (conj (forms domain) {:name :child :parent :typed})
                         :child {:pass (fn [args _] (runtime/resolve-arg args :value))})
        declaring (ids/fn-id "empty-record-fixture" :typed)
        field (ids/slot-id declaring :items)
        membership (fn [id] (first (filter #(= field (:slot-id %)) (get-in cold [:members (get-in cold [:fns id :input-type-fn-id])]))))]
    (is (= {:value nil} (:input-default (membership declaring)) (:input-default (membership owner))))
    (doseq [args [{} {:items nil} {:items ["x"]} {:items [false]}]]
      (is (= (fixture/observe source args) (fixture/observe stored args))))
    (is (= {:value nil} (fixture/observe stored {})))
    (is (= :execution-error/type-mismatch (:type (fixture/observe stored {:items [false]}))))))
