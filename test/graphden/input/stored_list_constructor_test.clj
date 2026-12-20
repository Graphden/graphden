(ns ^:serial graphden.input.stored-list-constructor-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.list-constructor :as constructor]
    [graphden.input.list-records :as list-records]
    [graphden.input.migration :as migration]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as record-types]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]))


(deftest only-the-published-list-field-can-reuse-its-previous-type-id
  (let [field-id (ids/slot-id (ids/fn-id "core.hof" :every?) :coll)
        sequence-id (ids/primitive-fn-id :sequence)
        nullable-collection '[:union :null [:list a] [:set a]]
        current (record-types/resolve-type-ref nullable-collection {})
        field {:id field-id :type nullable-collection :type-id sequence-id}]
    (doseq [descriptor [field (assoc field :type-id current)]]
      (is (= {:id field-id :type '[:list a] :type-id sequence-id}
             (list-records/constructor-field descriptor {}))))
    (doseq [descriptor [(assoc field :id (random-uuid) :type '[:union [:list a] [:set a]])
                        (assoc field :type-id (ids/primitive-fn-id :text))]]
      (is (= :list-element-declarations-required
             (try (list-records/constructor-field descriptor {}) nil
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(use-fixtures :each (fn [run]
                      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                                types/*type-aliases-override* (atom {})] (run))))


(defn- fixture
  ([] (fixture [:list :any] [1 {:value nil} {:value false}]))
  ([list-type items] (fixture list-type items []))
  ([list-type items declarations] (fixture list-type items declarations :closed))
  ([list-type items declarations target]
   (let [base {:name :collect :namespace "stored-list-fixture" :args {:xs {:type list-type}} :return-type list-type}
         source (into (mapv #(assoc % :namespace "stored-list-fixture") declarations) [base {:name :closed :namespace "stored-list-fixture" :parent :collect
                                                                                             :args {:xs {:append items :closed true}}}])
         _ (sync/register-type-aliases! source)
         prepared (parse/prepare-module source {} {})
         root (ids/fn-id "stored-list-fixture" target)
         base-id (ids/fn-id "stored-list-fixture" :collect)
         impl (fn [args _] (runtime/resolve-arg args :xs))
         _ (registry/record-rich-types! base-id :collect (assoc base :impl impl))
         signatures (:by-id @registry/*rich-types-override*)
         parsed (group-by :kind (parse/parse-prepared-module prepared))
         graph (lookups/build-lookups {:fns (:fn parsed) :slots (:slot parsed) :fn-slots (:fn-slot parsed)
                                       :bindings (:binding parsed) :list-items (:binding-list-item parsed)})
         package (assoc (snapshot/package-index prepared source) :legacy-graph graph)
         rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
         trusted {base-id {:signature (get signatures base-id) :impl impl}}]
     {:rows rows :root root :trusted trusted
      :source #(execution/compile-package package root signatures {base-id impl})
      :stored #(input/compile-stored (context/build-context %) root trusted)})))


(deftest explicit-list-constructor-receipts-run-in-normal-source-and-cold-entrypoints
  (let [{:keys [rows source stored]} (fixture)]
    (is (= [1 nil false] (vec ((:invoke (source)) {} {}))))
    (is (= [1 nil false] (vec ((:invoke (stored rows)) {} {}))))))


(defn- rejection
  [f]
  (try (f) (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(deftest list-constructor-receipts-reject-tampered-physical-declarations
  (let [{:keys [rows stored]} (fixture)
        builder (some (fn [[id row]] (when (:constraint row) id)) (:fns rows))
        input-id (get-in rows [:fns builder :input-type-fn-id])
        field (ids/slot-id builder :item-0)]
    (is (= :implementation-signature-required
           (rejection #(stored (assoc-in rows [:fns builder :constraint] nil)))))
    (doseq [changed [(assoc-in rows [:fns builder :constraint 1] (str (random-uuid)))
                     (assoc-in rows [:fns builder :constraint 6] "[:list :text]")
                     (assoc-in rows [:fns builder :constraint 6] "[:list :any] :trailing")
                     (assoc-in rows [:fns builder :constraint 6] (str (str/join (repeat 10000 "["))
                                                                      (str/join (repeat 10000 "]"))))
                     (assoc-in rows [:fields field :id] (random-uuid))
                     (assoc-in rows [:fields field :type-fn-id] (ids/primitive-fn-id :text))
                     (assoc-in rows [:fields (ids/slot-id builder :tail) :required] true)
                     (update-in rows [:members input-id] #(mapv (fn [m] (update m :position inc)) %))]]
      (is (= :invalid-list-constructor (rejection #(stored changed)))))))


(deftest cold-list-builders-retain-native-lazy-element-delivery
  (let [calls (atom 0)
        base {:namespace "core.logic" :name :cond :args {:clauses {:type [:list :any]}}
              :return-type :any :lazy-seq-args #{:clauses}}
        bomb {:namespace "core.logic" :name :fixture-bomb :args {} :return-type :any}
        source [base bomb {:namespace "core.logic" :name :fixture-choose :parent :cond
                           :args {:clauses {:append [true 42 false :fixture-bomb] :closed true}}}]
        prepared (parse/prepare-module source {} {})
        rows (group-by :kind (parse/parse-prepared-module prepared))
        graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                      :bindings (:binding rows) :list-items (:binding-list-item rows)})
        root (ids/fn-id "core.logic" :fixture-choose)
        natives {:cond (fn [args _]
                         (let [clauses (runtime/resolve-arg args :clauses)]
                           (if @(first clauses) @(second clauses) @(nth clauses 3))))
                 :fixture-bomb (fn [_ _] (swap! calls inc) (throw (ex-info "Unselected branch forced" {})))}
        _ (doseq [{:keys [name] :as declaration} [base bomb]]
            (registry/record-rich-types! (ids/fn-id "core.logic" name) name
                                         (assoc declaration :impl (get natives name))))
        signatures (:by-id @registry/*rich-types-override*)
        impls (into {} (map (fn [[name impl]] [(ids/fn-id "core.logic" name) impl])) natives)
        package (assoc (snapshot/package-index prepared source) :legacy-graph graph)
        frozen (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
        trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) impls)]
    (doseq [compiled [(execution/compile-package package root signatures impls)
                      (input/compile-stored (context/build-context frozen) root trusted)]]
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
        (fixture [:list :fixture-path] [{:value :word} 1]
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
        base {:namespace scope :name :take-row :args {:rows {:type [:list element]}} :return-type :any}
        good {:namespace scope :name :good :args {} :return-type element}
        next-row {:namespace scope :name :next-row :args {} :return-type element}
        source [base good next-row {:namespace scope :name :page :parent :take-row :args {:rows [:good :next-row]}}]
        root (ids/fn-id scope :page)
        prepared (parse/prepare-module source {} {})
        parsed (group-by :kind (parse/parse-prepared-module prepared))
        graph (lookups/build-lookups {:fns (:fn parsed) :slots (:slot parsed) :fn-slots (:fn-slot parsed)
                                      :bindings (:binding parsed) :list-items (:binding-list-item parsed)})
        index (atom 0)
        later (atom false)
        natives {:take-row (fn [args _] (nth (runtime/resolve-arg args :rows) @index))
                 :good (fn [_ _] [:first])
                 :next-row (fn [_ _] (swap! calls inc) @later)}
        _ (doseq [{:keys [name] :as declaration} [base good next-row]]
            (registry/record-rich-types! (ids/fn-id scope name) name (assoc declaration :impl (natives name))))
        signatures (:by-id @registry/*rich-types-override*)
        impls (into {} (map (fn [[name impl]] [(ids/fn-id scope name) impl])) natives)
        package (assoc (snapshot/package-index prepared source) :legacy-graph graph)
        rows (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
        trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) impls)]
    (doseq [{:keys [invoke analysis]} [(execution/compile-package package root signatures impls)
                                       (input/compile-stored (context/build-context rows) root trusted)]]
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
  (doseq [[type value] [[:nullable-map nil] [:any false] [:nullable-map {:answer 42}]]]
    (let [{:keys [rows source stored]}
          (fixture [:list :any] [{:as :payload :type type}]
                   [{:name :nullable-map :union [:null [:map :keyword :any]]}
                    {:name :sealed :parent :closed :args {:payload {:value value}}}]
                   :sealed)]
      (doseq [compiled [(source) (stored rows)]]
        (is (= [value] (vec ((:invoke compiled) {} {})))))
      (when (= :nullable-map type)
        (let [field (some (fn [[id row]] (when (= "payload" (:name row)) id)) (:fields rows))
              binding (some (fn [[id row]]
                              (when (and (= "value" (:expression-kind row)) (= [field] (:target-path row))) id))
                            (:bindings rows))]
          (is (uuid? binding))
          (is (thrown? clojure.lang.ExceptionInfo (stored (assoc-in rows [:bindings binding :value] false)))))))))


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
  (let [base (ids/fn-id "core.collections" :list)
        field (ids/slot-id base :items)
        owner {:parent-ids [base]}
        infer? #'constructor/infer-items?]
    (is (infer? owner field true :any))
    (is (not (infer? owner field false :any)))
    (is (not (infer? owner (random-uuid) true :any)))
    (is (not (infer? owner field true :numeric)))
    (is (not (infer? {:parent-ids [(random-uuid)]} field true :any)))
    (is (= [:list :text]
           (#'constructor/result-type {:item-0 {:type :text} :item-1 {:type :text}
                                       :tail {:value-present true :value []}} [:list :any])))))
