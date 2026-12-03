(ns ^:serial graphden.input.precise-storage-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.migration :as migration]
    [graphden.input.precise-storage :as precise]
    [graphden.input.source :as source]
    [graphden.input.stored-named-types-test :as fixture]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]))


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


(deftest a-rich-alias-keeps-original-identities-and-the-native-physical-abi
  (let [{:keys [source stored records cold frozen prepared]} (typed-fixture [:list :text])
        originals (parse/parse-prepared-module prepared)
        slot-id (ids/slot-id (ids/fn-id "empty-record-fixture" :typed) :items)
        before (some #(when (= slot-id (:id %)) %) originals)
        after (some #(when (= slot-id (:id %)) %) records)
        expected (precise/schema-row [:list :text] {} nil)
        changed (into {} (map (juxt (juxt :kind :id) identity)) records)]
    (is (= {} (:aliases cold)))
    (is (= (ids/primitive-fn-id :sequence) (:type-fn-id before)))
    (is (= before (assoc after :type-fn-id (:type-fn-id before))))
    (is (= (:id expected) (:type-fn-id after)))
    (is (= [:list :text] (:type (descriptor/resolve-descriptor cold (:type-fn-id after)))))
    (is (= expected (get changed [:fn (:id expected)])))
    (is (= (:constraint expected) (get-in frozen [:fns (:id expected) :constraint])))
    (doseq [row originals :when (contains? #{:fn :fn-slot :slot} (:kind row))
            :let [emitted (get changed [(:kind row) (:id row)])]]
      (is emitted)
      (is (= row (cond-> emitted
                   (= slot-id (:id row)) (assoc :type-fn-id (:type-fn-id row))
                   (= :fn (:kind row)) (dissoc :input-type-fn-id)))))
    (doseq [args [{:items ["x" "y"]} {:items ["x" false]} {:items nil} {}]]
      (is (= (fixture/observe source args) (fixture/observe stored args))))
    (is (= {:value ["x"]} (fixture/observe stored {:items ["x"]})))
    (is (= :execution-error/type-mismatch (:type (fixture/observe stored {:items ["x" false]}))))))


(deftest precise-map-union-and-refinement-values-survive-the-four-table-boundary
  (doseq [[type values invalid]
          [[[:union :null :bool [:list :text]] [nil false [] ["ok"]] [["ok" 4]]]
           [[:map :keyword [:union :null :bool [:list :text]]]
            [{:missing nil :flag false :items ["ok"]} {}] [{"bad-key" false} {:bad ["ok" 4]}]]
           [[:refine :int [:> 0]] [1 42] [0 -1 false]]]]
    (let [{:keys [source stored]} (typed-fixture type)]
      (doseq [value (concat values invalid)]
        (is (= (fixture/observe source {:items value}) (fixture/observe stored {:items value}))))
      (doseq [value values] (is (= {:value value} (fixture/observe stored {:items value}))))
      (doseq [value invalid] (is (= :execution-error/type-mismatch (:type (fixture/observe stored {:items value}))))))))


(deftest precise-field-checks-are-still-lazy
  (let [{:keys [source stored]}
        (fixture/fixture [{:name :choose :args {:gate {:type :bool} :value {:type :any}} :return-type :any}
                          {:name :typed :parent :choose :args {:value {:as :items :type [:list :text]}}}]
                         :typed {:choose (fn [args _]
                                           (if (runtime/resolve-arg args :gate)
                                             (runtime/resolve-arg args :value) false))})]
    (doseq [compiled [source stored]]
      (is (= {:value false} (fixture/observe compiled {:gate false :items ["bad" false]})))
      (is (= {:type :input/compile-rejected :code :missing-required-input}
             (fixture/observe compiled {:gate false})))
      (is (= {:value ["ok"]} (fixture/observe compiled {:gate true :items ["ok"]})))
      (is (= :execution-error/type-mismatch (:type (fixture/observe compiled {:gate true :items ["bad" false]})))))))


(deftest candidate-schema-and-generated-row-drift-do-not-become-source-proof
  (let [originals (mapv #(assoc % :namespace "fixture") (forms [:list :text]))
        prepared (parse/prepare-module originals {} {})
        planned (source/plan-module originals prepared)
        index (first (keep-indexed (fn [index entry] (when (= :typed (get-in entry [:source :name])) index)) (:definitions planned)))
        changed (assoc-in planned [:definitions index :proposed :input :items :type] [:list :any])
        result (source/verify-module changed prepared)]
    (is (seq (:blockers result))))
  (let [{:keys [frozen prepared]} (typed-fixture [:list :text])
        verified (source/verify-module (source/plan-module (mapv #(assoc % :namespace "empty-record-fixture") (forms [:list :text])) prepared) prepared)
        entry (:v2 (some #(when (= :typed (get-in % [:source :name])) %) (:definitions verified)))
        field (first (get-in entry [:contract :fields]))
        type-rows (group-by :id (:declaration-records entry))
        field-id (ids/slot-id (ids/fn-id "empty-record-fixture" :typed) :items)
        type-id (get-in frozen [:fields field-id :type-fn-id])]
    (is (not= (precise/schema-row [:list :text] {} nil) (precise/schema-row [:list :any] {} nil)))
    (is (= [:list :text] (get-in frozen [:fns type-id :constraint])))
    (is (precise/proved-field? type-rows {} entry field))
    (is (not (precise/proved-field? (update type-rows type-id #(mapv (fn [row] (assoc row :constraint [:list :any])) %))
                                    {} entry field)))
    (is (not (precise/proved-field? (dissoc type-rows type-id) {} entry field)))
    (let [context (assoc entry :type-name->id {})
          rejection (fn [ctx]
                      (try (precise/builder-field ctx field) nil
                           (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
      (is (= (ids/primitive-fn-id :sequence) (:type-id (precise/builder-field context field))))
      (is (= field (precise/builder-field (dissoc context :origin-ledger) field)))
      (is (= :precise-list-origin-required
             (rejection (update context :declaration-records #(filterv (fn [row] (not= type-id (:id row))) %)))))
      (is (= :precise-list-origin-required
             (rejection (assoc-in context [:origin-ledger :precise-fields field-id :original-row :type-fn-id]
                                  (ids/primitive-fn-id :any))))))))


(deftest inherited-alias-fields-use-the-same-exact-schema
  (let [{:keys [source stored cold]}
        (fixture/fixture (conj (forms [:list :text]) {:name :child :parent :typed})
                         :child {:pass (fn [args _] (runtime/resolve-arg args :value))})
        own (ids/slot-id (ids/fn-id "empty-record-fixture" :typed) :items)
        type-id (get-in cold [:fields own :type-fn-id])]
    (is (= [:list :text] (get-in cold [:fns type-id :constraint])))
    (doseq [args [{:items ["ok"]} {:items ["bad" false]}]]
      (is (= (fixture/observe source args) (fixture/observe stored args))))
    (is (= :execution-error/type-mismatch (:type (fixture/observe stored {:items ["bad" false]}))))))


(deftest exact-schema-named-leaves-use-persisted-nominal-foreign-keys
  (let [{:keys [source stored cold]}
        (fixture/fixture (into [{:name :leaf :union [:null :text]}] (forms [:list :leaf]))
                         :typed {:pass (fn [args _] (runtime/resolve-arg args :value))})
        leaf (ids/fn-id "empty-record-fixture" :leaf)
        own (ids/slot-id (ids/fn-id "empty-record-fixture" :typed) :items)
        type-id (get-in cold [:fields own :type-fn-id])]
    (is (= {} (:aliases cold)))
    (is (contains? (:fns cold) leaf))
    (is (= [:list [:graphden.input/nominal (str leaf)]] (get-in cold [:fns type-id :constraint])))
    (is (= {:value ["ok" nil]} (fixture/observe source {:items ["ok" nil]}) (fixture/observe stored {:items ["ok" nil]})))
    (is (= :execution-error/type-mismatch (:type (fixture/observe stored {:items ["bad" false]}))))))


(deftest exact-fields-preserve-generic-native-inference-without-changing-its-abi
  (let [{:keys [source stored]}
        (fixture/fixture [{:name :pass :args {:value {:type 'a}} :return-type 'a}
                          {:name :typed :parent :pass :args {:value {:as :items :type [:list :text]}}}]
                         :typed {:pass (fn [args _] (runtime/resolve-arg args :value))})]
    (is (= (get-in source [:analysis :scopes [] :signature])
           (get-in stored [:analysis :scopes [] :signature])))
    (is (= [:list :text] (get-in stored [:analysis :scopes [] :signature :return])))
    (is (= {:value ["ok"]} (fixture/observe source {:items ["ok"]}) (fixture/observe stored {:items ["ok"]})))
    (is (= :execution-error/type-mismatch (:type (fixture/observe stored {:items ["bad" false]}))))))


(deftest precise-own-fields-preserve-original-list-builder-abi
  (doseq [type [[:list :text] [:union [:list :text] [:set :text]]]
          value [["x" "y"] {:append [] :closed true}]]
    (let [{:keys [source stored records cold prepared owner trusted]}
          (fixture/fixture [{:name :pass :args {:value {:type :any}} :return-type :any}
                            {:name :typed :parent :pass :args {:items {:type type}}}
                            {:name :filled :parent :typed :args {:items value}}]
                           :filled {:pass (fn [args _] (runtime/resolve-arg args :value))})
          field (ids/slot-id (ids/fn-id "empty-record-fixture" :typed) :items)
          original (some #(when (= field (:id %)) %) (parse/parse-prepared-module prepared))
          origin (builder/origin owner field)
          built (get-in cold [:fns (:builder-id origin)])
          items (if (vector? value) value (:append value))
          expected (receipt/receipt (assoc origin :items (mapv (fn [_] {:kind :value}) items))
                                    (ids/primitive-fn-id :text) (ids/primitive-fn-id :sequence) [:list :text])]
      (is (= {:value "ok"} (fixture/observe source {:value "ok"}) (fixture/observe stored {:value "ok"})))
      (is (= (ids/primitive-fn-id :sequence) (:return-type-fn-id built)))
      (is (= expected (:constraint built)))
      ;; Force the actual cold constructor rather than the unrelated :pass
      ;; result. The builder's literal operands are its stored input bindings.
      (is (= {:value items} (fixture/observe (input/compile-stored cold (:builder-id origin) trusted) {})))
      (when (seq items)
        (let [invalid (assoc-in cold [:bindings (ids/binding-list-item-id (:binding-id origin) 1) :value] false)
              failure (try (fixture/observe (input/compile-stored invalid (:builder-id origin) trusted) {})
                           (catch clojure.lang.ExceptionInfo error {:type (:type (ex-data error)) :code (:code (ex-data error))}))]
          (is (= :types/check-failed (:type failure)))))
      (is (= (:id (migration/input-type-record {:id (:builder-id origin)})) (:input-type-fn-id built)))
      (is (= (ids/primitive-fn-id :sequence) (get-in cold [:fields (:tail-id origin) :type-fn-id])))
      (doseq [position (range (count items))]
        (is (some #(= (ids/binding-list-item-id (:binding-id origin) position) (:id %)) records)))
      (when (= :union (first type))
        ;; Set-containing rich rows already have an exact FK. Do not invent a
        ;; second schema or rewrite the authored field's physical ABI.
        (is (= original (get-in cold [:fields field])))))))


(deftest exact-callable-reference-pins-do-not-acquire-erased-data-witnesses
  (let [callable [:fn {:arg :int} :text]
        {:keys [source stored frozen]}
        (fixture/fixture [{:name :apply :args {:func {:type callable} :arg :int} :return-type :text}
                          {:name :producer :args {} :return-type callable}
                          {:name :host :parent :apply :args {:func {:ref :producer :type callable} :arg {:value 7}}}]
                         :host {:apply (fn [args _] ((runtime/resolve-arg args :func) (runtime/resolve-arg args :arg)))
                                :producer (fn [_ _] str)})]
    (is (not-any? types/fn-type? (vals (:source-binding-types frozen))))
    (is (= {:value "7"} (fixture/observe source {}) (fixture/observe stored {})))))


(deftest an-already-equivalent-primitive-fk-needs-no-extra-schema
  (let [{:keys [source stored records cold prepared]}
        (typed-fixture [:union :any :null])
        field (ids/slot-id (ids/fn-id "empty-record-fixture" :typed) :items)
        original (some #(when (= field (:id %)) %) (parse/parse-prepared-module prepared))]
    (is (= original (get-in cold [:fields field])))
    (is (not-any? #(= (:id (precise/schema-row [:union :any :null] {} nil)) (:id %)) records))
    (is (= {:value false} (fixture/observe source {:items false}) (fixture/observe stored {:items false})))))
