(ns ^:serial graphden.input.stored-native-schema-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.generic-runtime :as generic]
    [graphden.input.native-schema :as native]
    [graphden.input.stored-implementations :as implementations]
    [graphden.input.variables :as variables]
    [graphden.packages.native-abi :as native-abi]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.schema.graph.schema :as schema]
    [graphden.storage.postgres.codec :as codec]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.input-rows :as stored-rows]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(use-fixtures :each (fn [run] (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(deftest native-binders-stay-shared-only-within-their-declaration
  (let [[local upstream unrelated value peer spare own] (repeatedly 7 random-uuid)
        physical (ids/primitive-fn-id :any)
        field (fn [id name] {:id id :name name :type-id physical :type :any})
        first-pair [(field value :value) (field peer :peer)]
        other (field spare :spare)
        own (field own :own)
        args '{:value a :peer a :spare a :own a}
        ctx (native/execution-context {} {upstream {:native-schema (native/schema upstream first-pair args physical 'a)}
                                          unrelated {:native-schema (native/schema unrelated [other] args physical 'a)}
                                          local {:native-schema (native/schema local [own] args physical 'a)}})
        fields (:fields (native/input-contract ctx {:type (zipmap (keys args) (repeat :any))
                                                    :fields (conj first-pair other own)}))
        [a b c d] (mapv :type (native/separate-borrowed-binders ctx [local] fields))]
    (is (= a b))
    (is (not= a c))
    (is (not= a d))
    (is (not= c d))
    (is (= 'a d))))


(defn- native-records
  [module native-defs]
  (let [field #(if (and (map? %) (:type %)) % {:type %})]
    (stored-rows/parse-module {:input-format 2 :namespace module
                               :fns (mapv #(update % :input (fn [fields] (update-vals fields field))) native-defs)})))


(defn- register!
  [module base impl]
  (let [label (:name base)]
    (registry/record-rich-types! (ids/fn-id module label) label
                                 (assoc base :namespace module :args (:input base) :impl impl))))


(defn- inherited
  [records parent]
  (let [ctx (stored-rows/collect records parent (constantly nil))]
    (into {} (for [field (:fields (descriptor/resolve-contract ctx parent))]
               [(:name field) (select-keys field [:type :description :required :default])]))))


(defn- fixture
  [base child impl]
  (let [path "stored-native-fixture"
        owner (ids/fn-id path (:name child))
        base-id (ids/fn-id path (:name base))
        roots (:by-id (register! path base impl))
        originals (native-records path [base])
        declaration (merge {:input (inherited originals base-id) :bind {}} child)
        reader (stored-rows/parse-module originals {(:name base) base-id}
                                         {:input-format 2 :namespace path :fns [declaration]})
        frozen (stored-rows/collect (into originals reader) owner (constantly nil))
        rows (select-keys frozen [:fns :fields :members :bindings])
        cold (context/build-context rows)
        trusted {base-id {:signature (get roots base-id) :impl impl}}]
    {:owner owner :base base-id :rows rows :context cold :trusted trusted
     :source #(input/compile-stored frozen owner trusted)
     :stored #(input/compile-stored cold owner trusted)}))


(defn- code
  [f]
  (try (f) (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(deftest a-borrowed-nullable-id-retains-its-stored-domain
  (let [[upstream upstream-type declaration field-id member] (repeatedly 5 random-uuid)
        physical (ids/primitive-fn-id :any)
        domain [:union :null :uuid]
        field {:id field-id :name :target :type-id physical :type :any :required false}
        constraint [receipt/tag [[(str field-id) (str physical) (str member) 0 domain]]]
        ctx (native/execution-context
              {:fns {upstream {:input-type-fn-id upstream-type} declaration {:constraint constraint}}}
              {upstream {:native-schema (native/schema upstream [field] '{:target a} physical :bool)}})
        contract {:type-id declaration :type {:target domain} :fields [(assoc field :type domain)]}]
    (is (= contract (native/input-contract ctx contract)))
    (is (= :native-field-schema-mismatch
           (code #(native/input-contract (update-in ctx [:fns declaration] dissoc :constraint) contract))))
    (is (= :native-field-schema-mismatch
           (code #(native/input-contract (assoc-in ctx [:fns upstream :input-type-fn-id] declaration) contract))))))


(deftest record-parent-contributes-input-without-competing-with-native-implementation
  (let [{:keys [owner rows trusted]}
        (fixture {:name :text-input :input {:value :text} :return-type :text}
                 {:name :with-schema :parent :text-input}
                 (fn [args _] (runtime/resolve-arg args :value)))
        [schema-id label-id member-id] (repeatedly 3 random-uuid)
        rows (-> rows
                 (assoc-in [:fns schema-id] {:id schema-id :name "ExtraInput" :parent-ids []})
                 (assoc-in [:fields label-id] {:id label-id :name "label" :required false
                                               :type-fn-id (ids/primitive-fn-id :text)})
                 (assoc-in [:members schema-id] [{:id member-id :fn-id schema-id :slot-id label-id :position 0}])
                 (update-in [:fns owner :parent-ids] conj schema-id))
        {:keys [invoke analysis]} (input/compile-stored (context/build-context rows) owner trusted)]
    (is (= #{:value :label} (set (map :name (get-in analysis [:public-input :root :fields])))))
    (is (= "native value" (invoke {:value "native value" :label "schema value"} {})))
    (is (= :multiple-implementation-roots
           (code #(input/compile-stored (context/build-context (update rows :members dissoc schema-id)) owner trusted))))))


(deftest an-erased-sequence-inside-a-native-record-retains-its-published-field
  (let [record-id (random-uuid)
        field-id (ids/slot-id record-id :items)
        node {:type-id record-id :type {:items :sequence}
              :fields [{:id field-id :name :items :type-id (ids/primitive-fn-id :sequence) :type :sequence}]}
        compatible? #'implementations/matching-record-storage?]
    (is (compatible? node {:items [:list :any]}))
    (is (not (compatible? node {:items [:list :text]})))
    (is (not (compatible? (assoc-in node [:fields 0 :id] (random-uuid)) {:items [:list :any]})))
    (is (not (compatible? node {:items [:list :any] :other :bool})))))


(deftest cold-generics-keep-nominal-identity-and-native-results
  (doseq [value [nil false 42]]
    (let [{:keys [source stored context rows]}
          (fixture {:name :some? :input {:value 'a} :return-type :bool}
                   {:name :closed :parent :some? :bind {:value [:value value]}}
                   (fn [args _] (some? (runtime/resolve-arg args :value))))]
      (is (= (some? value) ((:invoke (source)) {} {}) ((:invoke (stored)) {} {})))
      (is (= (:fns context) (:fns rows)))
      (is (= #{:fns :fields :members :bindings} (set (keys rows)))))))


(deftest nullable-map-abi-is-reconstructed-with-its-validator
  (let [{:keys [source stored]}
        (fixture {:name :assoc :input {:map [:union :null [:map 'a :any]] :key :any :value :any} :return-type :any}
                 {:name :closed :parent :assoc :bind {:map [:value {:x 1}]}}
                 (fn [args _]
                   (assoc (runtime/resolve-arg args :map)
                          (runtime/resolve-arg args :key) (runtime/resolve-arg args :value))))]
    (doseq [compiled [(source) (stored)]]
      (is (= {:x 1 :y false} ((:invoke compiled) {:key :y :value false} {})))
      (is (= {:x 1 :y nil} ((:invoke compiled) {:key :y :value nil} {}))))))


(deftest generic-return-binder-retains-inferred-result
  (let [{:keys [source stored]}
        (fixture {:name :identity :input {:value 'a} :return-type 'a}
                 {:name :closed :parent :identity :bind {:value [:value 42]}}
                 (fn [args _] (runtime/resolve-arg args :value)))]
    (doseq [compiled [(source) (stored)]]
      (is (= 42 ((:invoke compiled) {} {}))))))


(deftest erased-generics-require-the-exact-physical-abi
  (let [{:keys [base owner context trusted rows]}
        (fixture {:name :some? :input {:value 'a} :return-type :bool}
                 {:name :closed :parent :some? :bind {:value [:value false]}}
                 (fn [args _] (some? (runtime/resolve-arg args :value))))
        field (ids/slot-id base :value)
        alias-id (random-uuid)
        resolve-rows #(implementations/resolve-closure (context/build-context %) owner trusted)]
    (is (map? (implementations/resolve-closure context owner trusted)))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in rows [:fns base :return-type-fn-id] (ids/primitive-fn-id :any))))))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (-> rows (assoc-in [:fns alias-id] {:id alias-id :base-fn-id (ids/primitive-fn-id :any)})
                                    (assoc-in [:fields field :type-fn-id] alias-id))))))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in rows [:fields field :id] (random-uuid))))))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in rows [:fields field :name] "other")))))))


(deftest dictionary-key-and-value-binders-survive-cold-storage
  (let [{:keys [source stored]}
        (fixture {:name :lookup :input {:table [:map 'a 'b] :key 'a :default 'b} :return-type 'b}
                 {:name :closed :parent :lookup :bind {:table [:value {:x 10}]}}
                 (fn [args _]
                   (get (runtime/resolve-arg args :table)
                        (runtime/resolve-arg args :key) (runtime/resolve-arg args :default))))]
    (doseq [compiled [(source) (stored)]]
      (is (= 10 ((:invoke compiled) {:key :x :default 20} {})))
      (is (= 20 ((:invoke compiled) {:key :missing :default 20} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:key "x" :default 20} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:key :x :default "bad"} {}))))))


(deftest nullable-public-map-retains-explicit-nil-and-rejects-scalars
  (let [{:keys [source stored]}
        (fixture {:name :assoc :input {:map [:union :null [:map :keyword :any]] :key :any :value :any} :return-type :any}
                 {:name :typed :parent :assoc}
                 (fn [args _]
                   (assoc (runtime/resolve-arg args :map)
                          (runtime/resolve-arg args :key) (runtime/resolve-arg args :value))))]
    (doseq [compiled [(source) (stored)]]
      (is (= {:x false} ((:invoke compiled) {:map nil :key :x :value false} {})))
      (is (= {:x nil} ((:invoke compiled) {:map {} :key :x :value nil} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:map 42 :key :x :value nil} {}))))))


(deftest nested-generic-record-preserves-field-identities
  (let [{:keys [source stored owner context trusted rows]}
        (fixture {:name :nested :input {:record {:item 'a}} :return-type 'a}
                 {:name :closed :parent :nested :bind {:record [:value {:item 42}]}}
                 (fn [args _] (:item (runtime/resolve-arg args :record))))
        nested-id (ids/anonymous-fn-id (ids/shape-hash {:item 'a}))
        nested-field (ids/slot-id nested-id :item)]
    (doseq [compiled [(source) (stored)]]
      (is (= 42 ((:invoke compiled) {} {}))))
    (is (contains? (:fields context) nested-field))
    ;; An equal printed record shape cannot authorize a different field UUID.
    (is (= :implementation-signature-mismatch
           (code #(implementations/resolve-closure
                    (context/build-context (assoc-in rows [:fields nested-field :id] (random-uuid)))
                    owner trusted))))))


(deftest unresolved-native-values-remain-unrestricted-at-runtime
  (doseq [[name return impl] [[:some? :bool (fn [args _] (some? (runtime/resolve-arg args :value)))]
                              [:identity 'a (fn [args _] (runtime/resolve-arg args :value))]]]
    (let [{:keys [source stored]} (fixture {:name name :input {:value 'a} :return-type return}
                                           {:name :open :parent name} impl)]
      (doseq [compiled [(source) (stored)]]
        (is (= (= :identity name) (types/type-var? (get-in compiled [:analysis :scopes [] :signature :return]))))
        (doseq [value [nil false 42 {:anything [1 false]}]]
          (is (= (if (= :some? name) (some? value) value) ((:invoke compiled) {:value value} {}))))))))


(deftest generic-map-keeps-its-constructors-and-concrete-value-domain
  (let [{:keys [source stored]}
        (fixture {:name :maps :input {:table [:map :text [:map 'a :int]]} :return-type :any}
                 {:name :open :parent :maps}
                 (fn [args _] (runtime/resolve-arg args :table)))]
    (doseq [compiled [(source) (stored)]]
      (is (= {"outer" {:x 1 4 2}} ((:invoke compiled) {:table {"outer" {:x 1 4 2}}} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:table 42} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:table {:outer {:x 1}}} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:table {"outer" 42}} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:table {"outer" {:x "bad"}}} {}))))))


(deftest solved-map-binders-still-reject-incompatible-runtime-values
  (let [{:keys [source stored]}
        (fixture {:name :lookup :input {:table [:map 'a 'b] :key 'a :default 'b} :return-type 'b}
                 {:name :closed :parent :lookup :bind {:table [:value {:x 10}]}}
                 (fn [args _] (get (runtime/resolve-arg args :table) (runtime/resolve-arg args :key) (runtime/resolve-arg args :default))))]
    (doseq [compiled [(source) (stored)]]
      (is (= :int (get-in compiled [:analysis :scopes [] :signature :return])))
      (is (= 10 ((:invoke compiled) {:key :x :default 20} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:key "x" :default 20} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:key :x :default "bad"} {}))))))


(deftest generic-payload-validation-stays-at-its-lazy-read
  (let [{:keys [source stored]}
        (fixture {:name :guarded :input {:enabled :bool :payload [:map 'a :int]} :return-type :any}
                 {:name :open :parent :guarded}
                 (fn [args _] (if (runtime/resolve-arg args :enabled) (runtime/resolve-arg args :payload) false)))]
    (doseq [compiled [(source) (stored)]]
      (is (false? ((:invoke compiled) {:enabled false :payload {:x "bad"}} {})))
      (is (thrown? clojure.lang.ExceptionInfo ((:invoke compiled) {:enabled true :payload {:x "bad"}} {})))
      (is (= {:x 42} ((:invoke compiled) {:enabled true :payload {:x 42}} {}))))))


(deftest unbound-callable-contracts-are-not-validated-as-universal-data
  (let [{:keys [source stored]}
        (fixture {:name :apply :input {:f [:fn {:item 'a} 'b #{}] :item 'a} :return-type 'b}
                 {:name :open :parent :apply}
                 (fn [_ _] (throw (ex-info "Must never execute" {}))))]
    (is (= :supplied-callable-validation-required (code source)))
    (is (= :supplied-callable-validation-required (code stored)))))


(deftest graph-callables-share-their-checked-value-binders
  (let [module-name "generic-hof"
        native-defs [{:name :apply :input {:f [:fn {:item 'a} 'b #{}] :item 'a} :return-type 'b}
                     {:name :identity :input {:value 'a} :return-type 'a}]
        apply-id (ids/fn-id module-name :apply)
        identity-id (ids/fn-id module-name :identity)
        owner (ids/fn-id module-name :owner)
        apply-impl (fn [args _] ((runtime/resolve-arg args :f) (runtime/resolve-arg args :item)))
        identity-impl (fn [args _] (runtime/resolve-arg args :value))
        impls {apply-id apply-impl identity-id identity-impl}
        _ (doseq [base native-defs] (register! module-name base (impls (ids/fn-id module-name (:name base)))))
        roots (:by-id @registry/*rich-types-override*)
        originals (native-records module-name native-defs)
        source {:input-format 2 :namespace module-name
                :fns [{:name :callback :parent :identity :lambda-params [:item]
                       :input (assoc (inherited originals identity-id) :item {:type :any :description nil :required false})
                       :bind {:value [:project [:item]]}}
                      {:name :owner :parent :apply :input (inherited originals apply-id)
                       :bind {:f [:ref :generic-hof/callback]}}]}
        derived (stored-rows/parse-module originals {:apply apply-id :identity identity-id} source)
        frozen (stored-rows/collect (into originals derived) owner (constantly nil))
        cold (context/build-context (select-keys frozen [:fns :fields :members :bindings]))
        value-codec (codec/create-codec)
        json-cold (fn [fields]
                    (context/build-context
                      (update (select-keys frozen [:fns :fields :members :bindings]) :fns
                              #(update-vals % (fn [row]
                                                (sp/decode-row value-codec (sp/encode-row value-codec row schema/fn-fields) fields))))))
        trusted (into {} (for [[id impl] impls] [id {:signature (get roots id) :impl impl}]))]
    (doseq [compiled [(input/compile-stored frozen owner trusted) (input/compile-stored cold owner trusted)
                      (input/compile-stored (json-cold schema/fn-fields) owner trusted)
                      (input/compile-stored (json-cold nil) owner trusted)]
            value [42 "value" false nil]]
      (is (= value ((:invoke compiled) {:item value} {}))))))


(deftest runtime-universal-binders-require-their-native-scope-origin
  (let [{:keys [source]} (fixture {:name :identity :input {:value 'a} :return-type 'a}
                                  {:name :open :parent :identity}
                                  (fn [args _] (runtime/resolve-arg args :value)))
        analysis (:analysis (source))
        scope (:root-scope analysis)
        node (get-in analysis [:scopes []])
        scopes {scope (:signature-source node)}
        expected (get-in node [:signature :return])
        address [scope (get-in node [:signature-source :argument-paths :value])]
        orphan (variables/type-in-scope scope 'z)]
    (is (= :any (generic/read-type analysis scopes address expected)))
    (is (nil? (generic/read-type analysis scopes address orphan)))
    (is (nil? (generic/read-type analysis scopes address [:map :text orphan])))
    (is (nil? (generic/read-type analysis (assoc-in scopes [scope :base-fn-id] (random-uuid)) address expected)))))


(deftest reconstructed-generic-abi-checks-exact-sibling-and-return-fks
  (let [{:keys [base owner rows trusted]}
        (fixture {:name :assoc :input {:map [:union :null [:map 'a :any]] :key :any :value :any} :return-type :any}
                 {:name :closed :parent :assoc :bind {:map [:value {:x 1}]}}
                 (fn [args _]
                   (assoc (runtime/resolve-arg args :map)
                          (runtime/resolve-arg args :key) (runtime/resolve-arg args :value))))
        alias-id (random-uuid)
        aliased (assoc-in rows [:fns alias-id] {:id alias-id :base-fn-id (ids/primitive-fn-id :any)})
        resolve-rows #(implementations/resolve-closure (context/build-context %) owner trusted)]
    (is (map? (resolve-rows rows)))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in aliased [:fields (ids/slot-id base :key) :type-fn-id] alias-id)))))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in aliased [:fns base :return-type-fn-id] alias-id)))))))


(deftest a-trusted-union-may-retain-the-physical-fk-of-one-member
  (let [base-def {:name :head :input {:coll [:list :text]} :return-type [:union :null :text]}
        child-def {:name :closed :parent :head}
        {:keys [base owner rows trusted]}
        (fixture base-def child-def (fn [args _] (first (runtime/resolve-arg args :coll))))
        boot-rows (native-records "stored-native-fixture" [base-def])
        nullable [:union :null [:list :text]]
        signature (assoc-in (get-in trusted [base :signature]) [:args :coll] nullable)
        signed (get (native-abi/with-physical-abis {base signature} boot-rows) base)
        compile-row (fn [candidate evidence]
                      (input/compile-stored (context/build-context candidate) owner
                                            (assoc-in trusted [base :signature] evidence)))
        field (ids/slot-id base :coll)
        sequence-id (ids/primitive-fn-id :sequence)
        invoke (:invoke (compile-row rows signed))]
    (is (= sequence-id (get-in signed [:physical-abi :arguments :coll :type-id])))
    (is (= "first" (invoke {:coll ["first"]} {})))
    (is (nil? (invoke {:coll nil} {})))
    (is (thrown? clojure.lang.ExceptionInfo (invoke {:coll "wrong domain"} {})))
    (is (= :implementation-signature-mismatch (code #(compile-row rows signature))))
    (is (= :implementation-signature-mismatch
           (code #(compile-row (assoc-in rows [:fields field :type-fn-id] (ids/primitive-fn-id :any)) signed))))))


(deftest abbreviated-callable-fks-retain-their-exact-normalized-generic-abi
  (let [{:keys [base owner rows trusted]}
        (fixture {:name :hof :input {:f {:type [:fn {:item 'a} 'b #{}]} :arg 'a} :return-type 'b}
                 {:name :closed :parent :hof :bind {:arg [:value 7]}}
                 (fn [_ _] (throw (ex-info "Resolution must not call native code" {}))))
        field (ids/slot-id base :f)
        type-id (get-in rows [:fields field :type-fn-id])
        alias-id (random-uuid)
        resolve-rows #(implementations/resolve-closure (context/build-context %) owner trusted)]
    (is (map? (resolve-rows rows)))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in rows [:fns type-id :constraint]
                                          [:fn {:item [:graphden.input/value-variable "other"]} 'b #{}])))))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (-> rows
                                    (assoc-in [:fns alias-id] (assoc (get-in rows [:fns type-id]) :id alias-id))
                                    (assoc-in [:fields field :type-fn-id] alias-id))))))
    (is (= :implementation-signature-mismatch
           (code #(resolve-rows (assoc-in rows [:fns type-id :constraint] [:fn {:item 'a} 'b #{:db}])))))))


(deftest abbreviated-callable-spellings-cannot-substitute-nested-any-aliases
  (let [{:keys [base owner rows trusted]}
        (fixture {:name :hof :input {:f {:type [:fn {:item :any} 'b #{}]} :arg 'a} :return-type 'b}
                 {:name :closed :parent :hof :bind {:arg [:value 7]}}
                 (fn [_ _] (throw (ex-info "Resolution must not call native code" {}))))
        field (ids/slot-id base :f)
        raw [:fn {:item :aliased-any} 'b #{}]
        type-id (records/resolve-type-ref raw {})
        changed (-> rows
                    (assoc-in [:fns type-id] {:id type-id :constraint raw})
                    (assoc-in [:fields field :type-fn-id] type-id))
        ctx (assoc (context/build-context changed) :aliases {:aliased-any :any})]
    (is (= :implementation-signature-mismatch
           (code #(implementations/resolve-closure ctx owner trusted))))))


(deftest abbreviated-callback-lists-require-the-published-argument
  (let [callback [:fn {} :null]
        base-def {:name :service :input {:tasks {:type [:list callback]}} :return-type callback}
        child-def {:name :closed :parent :service}
        {:keys [base owner rows trusted]}
        (fixture base-def child-def (fn [_ _] (throw (ex-info "Unexpected invocation" {}))))
        boot-rows (native-records "stored-native-fixture" [base-def])
        signature (get-in trusted [base :signature])
        signed (get (native-abi/with-physical-abis {base signature} boot-rows) base)
        resolve-row #(implementations/resolve-closure (context/build-context rows) owner
                                                      (assoc-in trusted [base :signature] %))]
    (is (= [:list [:fn {} :null :any :unknown]] (get-in signed [:args :tasks])))
    (is (= (ids/primitive-fn-id :sequence) (get-in signed [:physical-abi :arguments :tasks :type-id])))
    (is (map? (resolve-row signed)))
    (doseq [invalid [signature
                     (assoc-in signed [:physical-abi :arguments :tasks :field-id] (random-uuid))
                     (assoc-in signed [:args :tasks 1 4] #{:jvm-server})]]
      (is (= :implementation-signature-mismatch (code #(resolve-row invalid)))))))


(deftest nested-callable-contracts-require-a-function-before-invocation
  (let [{:keys [source stored]}
        (fixture {:name :decorate :input {:options {:suffix :text :transform [:fn {:s :text} :text #{}]}}
                  :return-type :text}
                 {:name :open :parent :decorate}
                 (fn [_ _] (throw (ex-info "Must never execute" {}))))]
    (is (= :supplied-callable-validation-required (code source)))
    (is (= :supplied-callable-validation-required (code stored)))))
