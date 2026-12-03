(ns ^:serial graphden.input.precise-storage-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as list-receipt]
    [graphden.input.source :as source]
    [graphden.input.stored-named-types-test :as fixture]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(use-fixtures :each (fn [run]
                      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                                types/*type-aliases-override* (atom {})] (run))))


(defn- forms
  [type]
  [{:name :pass :args {:value {:type :any}} :return-type :any}
   {:name :typed :parent :pass :args {:value {:as :items :type type}}}])


(defn- typed-fixture
  [type]
  (fixture/fixture (forms type) :typed {:pass (fn [args _] (runtime/resolve-arg args :value))}))


(deftest precise-domains-never-change-an-original-slot-or-membership
  (let [{:keys [source stored records cold prepared owner]} (typed-fixture [:list :text])
        originals (parse/parse-prepared-module prepared)
        emitted (into {} (map (juxt (juxt :kind :id) identity)) records)
        field (ids/slot-id owner :items)
        input-id (get-in cold [:fns owner :input-type-fn-id])
        row (get-in cold [:fns input-id])]
    (doseq [original originals :when (contains? #{:slot :fn-slot} (:kind original))]
      (is (= original (get emitted [(:kind original) (:id original)]))))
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
        {:keys [source stored records cold prepared owner]} (typed-fixture domain)
        original (parse/parse-prepared-module prepared)
        emitted (into {} (map (juxt (juxt :kind :id) identity)) records)
        field (ids/slot-id owner :items)
        input-id (get-in cold [:fns owner :input-type-fn-id])
        member (first (filter #(= field (:slot-id %)) (get-in cold [:members input-id])))]
    (doseq [row original :when (#{:slot :fn-slot} (:kind row))]
      (is (= row (get emitted [(:kind row) (:id row)]))))
    (is (= {:value nil} (:input-default member)))
    (is (= {:value nil} (fixture/observe source {})))
    (is (= {:value nil} (fixture/observe stored {})))
    (let [plan (source/plan-module (mapv #(assoc % :namespace "empty-record-fixture") (forms domain)) prepared)
          changed (update plan :definitions
                          (fn [entries]
                            (mapv #(if (= owner (:identity %))
                                     (assoc-in % [:proposed :input :items :default] false) %) entries)))
          checked (source/verify-module changed prepared)
          entry (first (filter #(= owner (:identity %)) (:definitions checked)))]
      (is (not= :authored-source-equivalent (:verification entry))))))


(deftest local-guards-remain-lazy
  (let [{:keys [source stored]}
        (fixture/fixture [{:name :choose :args {:gate {:type :bool} :value {:type :any}} :return-type :any}
                          {:name :typed :parent :choose :args {:value {:as :items :type [:list :text]}}}]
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


(deftest immutable-field-ids-still-drive-original-cold-list-constructors
  (doseq [type [[:list :text] [:union [:list :text] [:set :text]]]
          value [["x" "y"] {:append [] :closed true}]]
    (let [{:keys [cold prepared records owner trusted]}
          (fixture/fixture [{:name :pass :args {:value {:type :any}} :return-type :any}
                            {:name :typed :parent :pass :args {:items {:type type}}}
                            {:name :filled :parent :typed :args {:items value}}]
                           :filled {:pass (fn [args _] (runtime/resolve-arg args :value))})
          field (ids/slot-id (ids/fn-id "empty-record-fixture" :typed) :items)
          original (some #(when (= field (:id %)) %) (parse/parse-prepared-module prepared))
          origin (builder/origin owner field)
          built (get-in cold [:fns (:builder-id origin)])
          items (if (vector? value) value (:append value))]
      (is (= original (some #(when (= field (:id %)) %) records)))
      (is (= (ids/primitive-fn-id :sequence) (:return-type-fn-id built)))
      (is (= (list-receipt/receipt (assoc origin :items (mapv (constantly {:kind :value}) items))
                                   (ids/primitive-fn-id :text) (ids/primitive-fn-id :sequence) [:list :text]) (:constraint built)))
      (is (= {:value items} (fixture/observe (input/compile-stored cold (:builder-id origin) trusted) {}))))))


(deftest generic-inference-keeps-the-checked-local-domain
  (let [{:keys [source stored]}
        (fixture/fixture [{:name :pass :args {:value {:type 'a}} :return-type 'a}
                          {:name :typed :parent :pass :args {:value {:as :items :type [:list :text]}}}]
                         :typed {:pass (fn [args _] (runtime/resolve-arg args :value))})]
    (is (= (get-in source [:analysis :scopes [] :signature]) (get-in stored [:analysis :scopes [] :signature])))
    (is (= [:list :text] (get-in stored [:analysis :scopes [] :signature :return])))))


(deftest candidate-source-cannot-rewrite-the-original-receipt-domain
  (let [originals (mapv #(assoc % :namespace "fixture") (forms [:list :text]))
        prepared (parse/prepare-module originals {} {})
        planned (source/plan-module originals prepared)
        index (first (keep-indexed (fn [i entry] (when (= :typed (get-in entry [:source :name])) i)) (:definitions planned)))
        changed (assoc-in planned [:definitions index :proposed :input :items :type] [:list :any])]
    (is (seq (:blockers (source/verify-module changed prepared))))))
