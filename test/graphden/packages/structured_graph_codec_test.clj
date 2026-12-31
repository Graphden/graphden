(ns graphden.packages.structured-graph-codec-test
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.test :refer [deftest is testing]]
    [graphden.auth.provider :as auth]
    [graphden.executor.browser-source :as browser-source]
    [graphden.input.analysis :as analysis]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.binding-domains :as domains]
    [graphden.input.context :as context]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-records :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as view]
    [graphden.input.scoped-source :as scoped]
    [graphden.input.stock-catalog :as stock-catalog]
    [graphden.input.stock-source :as stock]
    [graphden.packages.export :as export]
    [graphden.packages.function-source :as function-source]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.packages.records.wire :as wire]
    [graphden.packages.structured-bundle :as structured]
    [graphden.packages.structured-graph-codec :as codec]
    [graphden.packages.structured-layout :as layout]
    [graphden.packages.structured-module :as installed-module]
    [graphden.packages.structured-shared :as shared]
    [graphden.storage.remote.core :as remote]
    [graphden.versioning.storage.input :as inputs]
    [graphden.web.errors :as errors]))


(def ^:private module-path "demo@v2")
(def ^:private module-id (random-uuid))
(def ^:private paths {module-id module-path})
(def ^:private root (ids/fn-id module-path :root))
(def ^:private source (ids/fn-id module-path :source))
(def ^:private consumer (ids/fn-id module-path :consumer))
(def ^:private field (ids/slot-id root :value))
(def ^:private source-binding (ids/binding-id source field))
(def ^:private link (ids/binding-id consumer field))


(defn- member
  [input slot position]
  {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position position})


(defn- graph
  []
  (let [input (migration/input-type-record {:id root})
        owner (fn [id name parents]
                {:id id :namespace-id module-id :name name :input-type-fn-id (:id input) :parent-ids parents})]
    {:fn [(owner root "root" []) (owner source "source" [root]) (owner consumer "consumer" [root]) input]
     :slot [{:id field :name "value" :type-fn-id (ids/primitive-fn-id :text) :required true}]
     :fn-slot [(member (:id input) field 0)]
     :input-binding [{:id source-binding :fn-id source :scope-path [] :target-path [field]
                      :expression-kind "value" :value-present true :value "Ada"}
                     {:id link :fn-id consumer :scope-path [] :target-path [field]
                      :expression-kind "ref" :value-present false :ref-fn-id source}]}))


(defn- frozen
  [data]
  (let [index #(into {} (map (juxt :id identity)) (data %))]
    (context/build-context {:fns (index :fn) :fields (index :slot)
                            :members (group-by :fn-id (:fn-slot data)) :bindings (index :input-binding)})))


(defn- catalog
  [data]
  (stock/bind-catalog {} (assoc data :branch (random-uuid))))


(defn- round-trip
  [definitions]
  (:fns (edn/read-string {:readers wire/wire-readers}
                         (pr-str (wire/encode-unreadable-kws {:fns definitions})))))


(deftest subtree-read-uses-structured-bodies-and-honors-concealment
  (let [data (-> (graph)
                 (assoc :ns [{:id module-id :name module-path}])
                 (update :fn conj {:id (ids/primitive-fn-id :text) :name "text" :parent-ids []}))
        storage (remote/from-bundle data)
        collect view/collect-source
        read! #(function-source/read-subtree {} storage consumer %)]
    (with-redefs [browser-source/with-context-snapshot (fn [_ db f] (f db (constantly nil)))]
      (let [defs (into {} (map (juxt :name identity)) (read! identity))]
        (is (= [:ref (keyword module-path "source")] (get-in defs [:consumer :bind :value])))
        (is (= [:value "Ada"] (get-in defs [:source :bind :value])))
        (is (not-any? :args (vals defs))))
      (testing "a renamed target keeps its stored identity"
        (let [renamed (remote/from-bundle (assoc-in data [:fn 1 :name] "renamed"))
              defs (function-source/read-subtree {} renamed consumer identity)
              body (first (filter #(= :consumer (:name %)) defs))]
          (is (= [:ref (keyword module-path "renamed")] (get-in body [:bind :value])))))
      (testing "a large closure exposes the inspected body and direct names"
        (with-redefs [view/collect-source (fn [db inspected authorize! expand?]
                                            (if expand?
                                              (throw (ex-info "budget" {:code :stored-input-function-limit}))
                                              (collect db inspected authorize! false)))]
          (let [defs (into {} (map (juxt :name identity)) (read! identity))]
            (is (= [:ref (keyword module-path "source")] (get-in defs [:consumer :bind :value])))
            (is (= :source (get-in defs [:source :name])))
            (is (not (contains? (:source defs) :bind))))))
      (testing "a rejected source read cannot downgrade to a declaration"
        (with-redefs [view/collect-source (fn [& _] (throw (ex-info "denied" {:code :input-source-interface-only})))]
          (is (thrown? clojure.lang.ExceptionInfo (read! identity)))))
      (let [hidden (read! #(assoc-in % [:fns 0 :parent-ids] []))]
        (is (= [:consumer] (mapv :name hidden)))
        (is (not (contains? (first hidden) :bind)))))))


(deftest owned-bodies-are-compared-before-skip
  (let [installed (catalog (graph))
        resolved (frozen (graph))
        owners [source consumer]
        defs (round-trip (mapv #(codec/checked-body resolved paths %) owners))
        verify #(codec/verify-stock! installed %1 paths %2)]
    (is (= [{:value [:value "Ada"]} {:value [:ref (keyword module-path "source")]}] (mapv :bind defs)))
    (is (true? (verify resolved (vec (reverse defs)))))
    (testing "a matching identity cannot cover a missing or altered body"
      (doseq [changed [(pop defs) (conj defs (first defs)) (update defs 0 dissoc :bind)
                       (assoc-in defs [0 :bind :value] [:value nil])
                       (assoc-in defs [1 :bind :value] [:ref (keyword module-path "consumer")])
                       (assoc-in defs [1 :name] 123)
                       (assoc-in defs [1 :args] {})]]
        (is (thrown? clojure.lang.ExceptionInfo (verify resolved changed)))))
    (testing "a matching wire payload and database mutation cannot replace the independent catalog"
      (let [changed (assoc-in resolved [:bindings source-binding :value] "Bea")]
        (is (thrown? clojure.lang.ExceptionInfo (verify changed (assoc-in defs [0 :bind :value] [:value "Bea"])))))
      (is (thrown? clojure.lang.ExceptionInfo (verify (update resolved :bindings dissoc link) defs))))))


(deftest archived-local-identities-come-only-from-the-verified-view
  (let [data (-> (graph)
                 (assoc-in [:input-binding 0 :id] (random-uuid))
                 (assoc-in [:input-binding 1 :id] (random-uuid)))
        snapshot (frozen data)
        bodies (mapv #(codec/checked-body snapshot paths %) [source consumer])]
    (is (= (mapv #(codec/checked-body (frozen (graph)) paths %) [source consumer]) bodies))
    (is (true? (codec/verify-stock! (catalog data) snapshot paths bodies)))
    (is (thrown? clojure.lang.ExceptionInfo (codec/verify-stock! (catalog (graph)) snapshot paths bodies)))
    (is (thrown? clojure.lang.ExceptionInfo
          (codec/checked-body (assoc-in (frozen (graph)) [:bindings link :id] (random-uuid)) paths consumer)))))


(deftest require-explicit-representation-of-every-row
  (let [resolved (frozen (graph))]
    (doseq [mutation [{:terminal true} {:resolver-fn-id (random-uuid)}
                      {:expression-kind nil :value-present false :value nil :required true}
                      {:scope-path [(random-uuid)]}]]
      (is (thrown? clojure.lang.ExceptionInfo
            (codec/checked-body (update-in resolved [:bindings source-binding] merge mutation) paths source))))))


(deftest vault-resolvers-and-secret-markers-never-enter-portable-bindings
  (let [resolved (frozen (graph))
        secret (random-uuid)
        hidden (-> resolved
                   (assoc-in [:type-bodies secret] [:secret :text])
                   (assoc-in [:fields field :type-fn-id] secret))
        resolver (assoc-in resolved [:bindings source-binding :resolver-fn-id] (random-uuid))]
    (doseq [snapshot [resolver hidden]]
      (is (= :concealed-export-binding
             (try
               (codec/checked-body snapshot paths source)
               (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))))


(deftest partial-list-export-follows-the-actual-operand
  (let [edge-id (random-uuid)
        item (random-uuid)
        label (keyword module-path "consumer")
        form [:list-builder {:tail :append-only :items [[:ref label] [:input :item-1]]}]
        template {:owner-id source :target-id field :binding-id edge-id :item-id item :ref-fn-id consumer}
        fragment (builder/partial-fragment template form {label consumer})
        list-type {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        records (lists/materialize-chain [fragment] list-type {})
        data (-> (graph)
                 (assoc-in [:slot 0 :type-fn-id] (:type-id list-type))
                 (assoc :input-binding []))
        snapshot (frozen (reduce (fn [g row] (update g (:kind row) conj (dissoc row :kind))) data records))]
    (is (= form (get-in (codec/checked-body snapshot paths source) [:bind :value])))
    (doseq [changed [(update snapshot :bindings dissoc item)
                     (assoc-in snapshot [:bindings item :target-path] [(random-uuid)])
                     (assoc-in snapshot [:bindings item :scope-path] [edge-id])]]
      (is (thrown? clojure.lang.ExceptionInfo (codec/checked-body changed paths source))))))


(deftest list-constructor-retains-rich-type-and-physical-identity
  (let [fragment (merge (builder/origin source field)
                        (builder/parse-fragment source-binding [:list-builder {:tail :append-only :items [[:value "Ada"]]}] {})
                        {:resolved-identity? true})
        list-type {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        records (lists/materialize-chain [fragment] list-type {})
        data (-> (graph)
                 (assoc-in [:slot 0 :type-fn-id] (:type-id list-type))
                 (assoc :input-binding []))
        data (reduce (fn [g row] (update g (:kind row) conj (dissoc row :kind))) data records)
        snapshot (frozen data)
        body (codec/checked-body snapshot paths source)]
    (is (= [:list-builder {:tail :append-only :items [[:value "Ada"]]}] (get-in body [:bind :value])))
    (is (true? (codec/verify-stock! (catalog data) snapshot paths [body (codec/checked-body snapshot paths consumer)])))
    (testing "SQL null columns are absent metadata, false and non-null changes remain significant"
      (let [builder-id (:builder-id fragment)
            sql (-> snapshot
                    (assoc-in [:fns builder-id :description] nil)
                    (assoc-in [:fns builder-id :name] nil)
                    (assoc-in [:fns builder-id :org-id] nil)
                    (assoc-in [:fields (:tail-id fragment) :description] nil))]
        (is (= body (codec/checked-body sql paths source)))
        (doseq [changed [(assoc-in sql [:fns builder-id :description] "extra")
                         (assoc-in sql [:fields (:tail-id fragment) :required] true)
                         (update-in sql [:fns builder-id :constraint] pop)]]
          (is (thrown? clojure.lang.ExceptionInfo (codec/checked-body changed paths source))))))))


(deftest inherited-list-fragments-retain-their-own-items-and-seal
  (let [form (fn [value tail] [:list-builder {:tail tail :items [[:value value]]}])
        fragment (fn [owner spec]
                   (merge (builder/origin owner field)
                          (builder/parse-fragment (ids/binding-id owner field) spec {})
                          {:resolved-identity? true}))
        first-form (form "Ada" :open)
        last-form (form "Bea" :closed)
        fragments [(fragment source first-form) (fragment consumer last-form)]
        list-type {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        records (lists/materialize-chain fragments list-type {})
        data (-> (graph)
                 (assoc-in [:slot 0 :type-fn-id] (:type-id list-type))
                 (assoc-in [:fn 2 :parent-ids] [source])
                 (assoc :input-binding []))
        data (reduce (fn [g row] (update g (:kind row) conj (dissoc row :kind))) data records)
        snapshot (frozen data)
        bodies (mapv #(codec/checked-body snapshot paths %) [source consumer])]
    (is (= [first-form last-form] (mapv #(get-in % [:bind :value]) bodies)))
    (is (true? (codec/verify-stock! (catalog data) snapshot paths bodies)))
    (doseq [changed [(assoc-in snapshot [:bindings link :scope-path] [])
                     (assoc-in snapshot [:fns consumer :parent-ids] [root])
                     (assoc-in snapshot [:bindings link :target-path] [field])]]
      (is (thrown? clojure.lang.ExceptionInfo (codec/checked-body changed paths consumer))))))


(defn- export-installed
  [data installed]
  (let [storage (remote/from-bundle data)
        token (str (random-uuid))
        ctx {:storage storage :stock-source installed :auth-provider (auth/single-token-provider token)}
        request {:headers {"authorization" (str "Bearer " token)}}]
    (principal/with-standalone-request ctx request
                                       #(export/export-graph storage identity (partial structured/export-stock-definitions ctx)))))


(deftest exporting-stock-still-requires-an-authenticated-reader
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Authentication required"
        (structured/export-stock-definitions {:stock-source (catalog (graph))} [] (:fn (graph)) paths))))


(deftest whole-graph-export-without-legacy-bindings
  (let [data (-> (graph)
                 (assoc :ns [{:id module-id :name module-path}])
                 (update :fn conj {:id (ids/primitive-fn-id :text) :name "text" :parent-ids []}))
        installed (catalog data)
        definitions (round-trip (export-installed data installed))
        bodies (filterv :bind definitions)]
    (is (= #{:source :consumer :root} (set (map :name definitions))))
    (is (true? (codec/verify-stock! installed (frozen data) paths bodies)))
    (testing "a partial installation or a different installed identity cannot be exported"
      (is (thrown? clojure.lang.ExceptionInfo (export-installed (update data :fn pop) installed)))
      (is (thrown? clojure.lang.ExceptionInfo (export-installed (assoc-in data [:input-binding 0 :value] "Bea") installed))))
    (testing "even an independently installed body must be representable"
      (doseq [unsupported [(assoc-in data [:input-binding 0 :terminal] true)
                           (assoc-in data [:fn 1 :base-fn-id] root)
                           (assoc-in data [:input-binding 0 :fn-id] root)]]
        (is (thrown? clojure.lang.ExceptionInfo (export-installed unsupported (catalog unsupported))))))))


(deftest physical-forwarding-identity-belongs-to-the-installation
  (let [input (migration/input-type-record {:id consumer})
        prefix (ids/slot-id consumer :prefix)
        route {:id (random-uuid) :fn-id consumer :scope-path [link] :target-path [field]
               :expression-kind "projection" :value-present false :projection-scope-path [] :projection-path [prefix]}
        data (-> (graph)
                 (assoc-in [:fn 2 :input-type-fn-id] (:id input))
                 (update :fn conj input)
                 (update :slot conj {:id prefix :name "prefix" :type-fn-id (ids/primitive-fn-id :text) :required true})
                 (update :fn-slot conj (member (:id input) field 0) (member (:id input) prefix 1))
                 (update :input-binding (fn [[_ edge]] [edge route])))
        resolved (frozen data)
        body (codec/checked-body resolved paths consumer)
        installed (catalog data)
        bodies [body (codec/checked-body resolved paths source)]]
    (is (= [:project [:prefix]] (get-in body [:bind [:value :value]])))
    (let [pinned #(codec/checked-body (assoc-in resolved [:bindings (:id route) :type-override-fn-id] (ids/primitive-fn-id %)) paths consumer)]
      (is (= {:type :text} (get-in (pinned :text) [:configure [:value :value]])))
      (is (thrown? clojure.lang.ExceptionInfo (pinned :bool))))
    (is (true? (codec/verify-stock! installed resolved paths bodies)))
    (testing "a stored reference edge may have a JSONB string UUID path"
      (is (true? (codec/verify-stock! installed (assoc-in resolved [:bindings link :target-path] [(str field)])
                                      paths bodies))))
    (let [replaced (frozen (assoc-in data [:input-binding 1 :id] (random-uuid)))]
      (is (thrown? clojure.lang.ExceptionInfo (codec/verify-stock! installed replaced paths bodies))))))


(deftest export-keeps-explicit-false-distinct-from-an-absent-default
  (let [data (-> (graph)
                 (assoc-in [:slot 0 :type-fn-id] (ids/primitive-fn-id :bool))
                 (assoc-in [:slot 0 :required] false)
                 (assoc-in [:fn-slot 0 :input-default] {:value false})
                 (assoc :input-binding []))
        snapshot (frozen data)
        bodies (mapv #(codec/checked-body snapshot paths %) [source consumer])]
    (is (false? (get-in bodies [0 :input :value :default])))
    (is (true? (codec/verify-stock! (catalog data) snapshot paths (round-trip bodies))))
    (is (thrown? clojure.lang.ExceptionInfo
          (codec/verify-stock! (catalog data) snapshot paths (update-in bodies [0 :input :value] dissoc :default))))
    (is (thrown? clojure.lang.ExceptionInfo
          (codec/checked-body (frozen (assoc-in data [:fn-slot 0 :input-default :value] true)) paths source)))))


(deftest appended-list-reference-requires-the-actual-tail-and-position
  (let [child (ids/fn-id module-path :child)
        fragment (fn [id item]
                   (merge (builder/origin id field)
                          (builder/parse-fragment (ids/binding-id id field)
                                                  [:list-builder {:tail :append-only :items [item]}] {:root root})
                          {:resolved-identity? true}))
        fragments [(fragment source [:value "first"]) (fragment consumer [:ref :root])]
        list-type {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        records (lists/materialize-chain fragments list-type {})
        item (ids/binding-list-item-id link 0)
        route {:id (random-uuid) :fn-id child :scope-path [source-binding link item] :target-path [field]
               :expression-kind "value" :value-present true :value []}
        data (-> (graph)
                 (assoc-in [:fn 2 :parent-ids] [source])
                 (assoc-in [:slot 0 :type-fn-id] (:type-id list-type))
                 (update :fn conj (assoc (get-in (graph) [:fn 2]) :id child :name "child" :parent-ids [consumer]))
                 (assoc :input-binding [route]))
        snapshot (frozen (reduce (fn [g row] (update g (:kind row) conj (dissoc row :kind))) data records))
        body #(codec/checked-body % paths child)]
    (is (= [:value []] (get-in (body snapshot) [:bind [:value :tail :item-0 :value]])))
    (doseq [changed [(assoc-in snapshot [:bindings link :scope-path] [])
                     (assoc-in snapshot [:bindings item :id] (random-uuid))
                     (assoc-in snapshot [:fns (:builder-id (second fragments)) :constraint] nil)]]
      (is (thrown? clojure.lang.ExceptionInfo (body changed))))))


(deftest inherited-list-reference-keeps-its-physical-item-id
  (let [fragment (merge (builder/origin source field)
                        (builder/parse-fragment source-binding
                                                [:list-builder {:tail :append-only :items [[:ref :root]]}]
                                                {:root root})
                        {:resolved-identity? true})
        list-type {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        records (lists/materialize-chain [fragment] list-type {})
        input (migration/input-type-record {:id consumer})
        prefix (ids/slot-id consumer :prefix)
        item (ids/binding-list-item-id source-binding 0)
        route {:id (random-uuid) :fn-id consumer :scope-path [source-binding item] :target-path [field]
               :expression-kind "projection" :value-present false :projection-scope-path [] :projection-path [prefix]}
        data (-> (graph)
                 (assoc-in [:fn 2 :parent-ids] [source])
                 (assoc-in [:fn 2 :input-type-fn-id] (:id input))
                 (assoc-in [:slot 0 :type-fn-id] (:type-id list-type))
                 (update :fn conj input)
                 (update :slot conj {:id prefix :name "prefix" :type-fn-id (:type-id list-type) :required true})
                 (update :fn-slot conj (member (:id input) field 0) (member (:id input) prefix 1))
                 (assoc :input-binding [route]))
        data (reduce (fn [g row] (update g (:kind row) conj (dissoc row :kind))) data records)
        snapshot (frozen data)
        body #(codec/checked-body % paths consumer)]
    (is (= [:project [:prefix]] (get-in (body snapshot) [:bind [:value :item-0 :value]])))
    (doseq [changed [(assoc-in snapshot [:fns consumer :parent-ids] [root])
                     (assoc-in snapshot [:fns (:builder-id fragment) :constraint] nil)
                     (assoc-in snapshot [:bindings item :id] (random-uuid))]]
      (is (thrown? clojure.lang.ExceptionInfo (body changed))))))


(deftest nested-forwarding-follows-each-installed-reference
  (let [input (migration/input-type-record {:id consumer})
        prefix (ids/slot-id consumer :prefix)
        route {:id (random-uuid) :fn-id consumer :scope-path [link source-binding] :target-path [field]
               :expression-kind "projection" :value-present false :projection-scope-path [] :projection-path [prefix]}
        data (-> (graph)
                 (assoc-in [:fn 2 :input-type-fn-id] (:id input))
                 (update :fn conj input)
                 (update :slot conj {:id prefix :name "prefix" :type-fn-id (ids/primitive-fn-id :text) :required true})
                 (update :fn-slot conj (member (:id input) field 0) (member (:id input) prefix 1))
                 (assoc-in [:input-binding 0] {:id source-binding :fn-id source :scope-path [] :target-path [field]
                                               :expression-kind "ref" :value-present false :ref-fn-id root})
                 (update :input-binding conj route))
        snapshot (frozen data)
        body #(codec/checked-body % paths consumer)
        exported (body snapshot)]
    (is (= [:project [:prefix]] (get-in exported [:bind [:value :value :value]])))
    (is (true? (codec/verify-stock! (catalog data) snapshot paths
                                    (round-trip [exported (codec/checked-body snapshot paths source)]))))
    (let [archived (random-uuid)
          archived-data (-> data (assoc-in [:input-binding 0 :id] archived)
                            (assoc-in [:input-binding 2 :scope-path] [link archived]))]
      (is (= exported (body (frozen archived-data))))
      (is (thrown? clojure.lang.ExceptionInfo
            (body (frozen (assoc-in archived-data [:input-binding 0 :fn-id] consumer))))))
    (let [cross (-> data (assoc-in [:fn 1 :input-type-fn-id] (:id input))
                    (assoc-in [:input-binding 2 :projection-scope-path] [link]))]
      (is (= [:project [:value :prefix]] (get-in (body (frozen cross)) [:bind [:value :value :value]])))
      (is (thrown? clojure.lang.ExceptionInfo
            (body (frozen (assoc-in cross [:input-binding 2 :projection-scope-path] [source-binding]))))))
    (let [nested-id (ids/binding-id consumer prefix)
          nested (-> data
                     (assoc-in [:fn 1 :input-type-fn-id] (:id input))
                     (assoc-in [:input-binding 0] {:id nested-id :fn-id consumer :scope-path [link] :target-path [prefix]
                                                   :expression-kind "ref" :value-present false :ref-fn-id root})
                     (assoc-in [:input-binding 2 :scope-path] [link nested-id]))
          result (body (frozen nested))]
      (is (= [:ref (keyword module-path "root")] (get-in result [:bind [:value :prefix]])))
      (is (= [:project [:prefix]] (get-in result [:bind [:value :prefix :value]])))
      (is (thrown? clojure.lang.ExceptionInfo
            (body (frozen (assoc-in nested [:input-binding 0 :scope-path] [(random-uuid)])))))
      (is (thrown? clojure.lang.ExceptionInfo
            (body (frozen (update nested :input-binding conj
                                  {:id (ids/binding-id source prefix) :fn-id source :scope-path [] :target-path [prefix]
                                   :expression-kind "ref" :value-present false :ref-fn-id root}))))))
    (doseq [changed [(assoc-in snapshot [:bindings link :ref-fn-id] root)
                     (assoc-in snapshot [:bindings source-binding :fn-id] consumer)
                     (assoc-in snapshot [:bindings (:id route) :scope-path] [link link])
                     (update snapshot :bindings dissoc source-binding)]]
      (is (thrown? clojure.lang.ExceptionInfo (body changed))))))


(defn- projected-record
  [type-id]
  (let [input (migration/input-type-record {:id consumer})
        item (ids/slot-id consumer :item)
        record (ids/fn-id module-path :record)
        label (ids/slot-id record :label)
        text (ids/primitive-fn-id :text)]
    (-> (graph)
        (assoc :ns [{:id module-id :name module-path}])
        (assoc-in [:fn 2 :input-type-fn-id] (:id input))
        (assoc-in [:slot 0 :type-fn-id] (ids/primitive-fn-id :any))
        (update :fn conj input {:id text :name "text" :parent-ids []}
                {:id (ids/primitive-fn-id :any) :name "any" :parent-ids []}
                {:id record :namespace-id module-id :name "record" :parent-ids []})
        (update :slot conj {:id item :name "item" :type-fn-id type-id :required true}
                {:id label :name "label" :type-fn-id text :required true})
        (update :fn-slot conj (member record label 0) (member (:id input) field 0) (member (:id input) item 1))
        (assoc-in [:input-binding 1] {:id link :fn-id consumer :scope-path [] :target-path [field]
                                      :expression-kind "projection" :value-present false
                                      :projection-scope-path [] :projection-path [item] :type-override-fn-id type-id}))))


(deftest callable-pins-need-the-original-anonymous-declaration
  (let [type [:fn {:arg :text} :text]
        [row] (records/inline-fn-type-rows-from-form type)
        id (:id row)
        projection (-> (projected-record id)
                       (assoc-in [:slot 1 :source-slot-id] field)
                       (update :fn conj (dissoc row :kind)))
        reference (assoc-in projection [:input-binding 1] (assoc (second (:input-binding (graph))) :type-override-fn-id id))
        body #(codec/checked-body % paths consumer)]
    (doseq [snapshot (map frozen [projection reference])]
      (is (= type (get-in (body snapshot) [:configure [:value] :type])))
      (is (thrown? clojure.lang.ExceptionInfo (body (assoc-in snapshot [:fns id :anonymous-hash] "different"))))
      (is (thrown? clojure.lang.ExceptionInfo (body (assoc-in snapshot [:fns id :constraint] [:fn {:arg :int} :text])))))
    (is (thrown? clojure.lang.ExceptionInfo
          (body (frozen (update-in projection [:slot 1] dissoc :source-slot-id)))))))


(deftest literal-and-reference-pins-are-part-of-the-installed-body
  (let [id (ids/primitive-fn-id :text)
        data (update (graph) :input-binding #(mapv (fn [row] (assoc row :type-override-fn-id id)) %))
        snapshot (frozen data)
        bodies (mapv #(codec/checked-body snapshot paths %) [source consumer])]
    (is (every? #(= {[:value] {:type :text}} (:configure %)) bodies))
    (is (true? (codec/verify-stock! (catalog data) snapshot paths (round-trip bodies))))
    (doseq [index [0 1]]
      (is (thrown? clojure.lang.ExceptionInfo
            (codec/verify-stock! (catalog data) snapshot paths (update bodies index dissoc :configure)))))
    (let [hidden (random-uuid)
          masked (-> snapshot (assoc-in [:type-bodies hidden] [:secret :text])
                     (assoc-in [:bindings link :type-override-fn-id] hidden))]
      (is (= :concealed-export-binding
             (try (codec/checked-body masked paths consumer)
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))))


(deftest local-projection-preserves-the-installed-source-type
  (let [text (ids/primitive-fn-id :text)
        record (ids/fn-id module-path :record)]
    (doseq [[id name] [[text :text] [record (keyword module-path "record")]]]
      (let [data (projected-record id)
            installed (catalog data)
            snapshot (frozen data)
            definitions (filterv :bind (round-trip (export-installed data installed)))
            body (first (filter #(= :consumer (:name %)) definitions))
            verify #(codec/verify-stock! installed %1 paths %2)]
        (is (= {:value [:project [:item]]} (:bind body)))
        (is (= {[:value] {:type name}} (:configure body)))
        (is (true? (verify snapshot definitions)))
        (doseq [changed [(dissoc body :configure) (assoc-in body [:configure [:value] :type] :int)]]
          (is (thrown? clojure.lang.ExceptionInfo (verify snapshot (replace {body changed} definitions)))))
        (is (thrown? clojure.lang.ExceptionInfo
              (verify (frozen (assoc-in data [:input-binding 1 :id] (random-uuid))) definitions)))
        (is (thrown? clojure.lang.ExceptionInfo
              (codec/checked-body (assoc-in snapshot [:bindings link :type-override-fn-id]
                                            (if (= id text) record text)) paths consumer)))))
    (testing "the target may retain its own annotation while reading a narrower field"
      (let [data (assoc-in (projected-record text) [:input-binding 1 :type-override-fn-id] (ids/primitive-fn-id :any))
            body (codec/checked-body (frozen data) paths consumer)]
        (is (= :any (get-in body [:configure [:value] :type])))
        (is (= :text (get-in body [:input :item :type])))
        (is (= [:project [:item]] (get-in body [:bind :value])))))
    (testing "a projection keeps the checked structural domain erased by its primitive type"
      (let [type [:map :text :any]
            fk (records/resolve-type-ref type {})
            data (projected-record fk)
            policy {:type type :type-override-fn-id fk :target-path [field]}
            domain (domains/authored consumer [(second (:input-binding data))] {[:value] policy} identity)
            pinned (assoc-in data [:fn 4 :constraint] [:graphden.input/binding-types-v1 [] domain])
            body (codec/checked-body (frozen pinned) paths consumer)]
        (is (= type (get-in body [:configure [:value] :type])))
        (testing "cold linking validates binding domains only after rebuilding their rows"
          (let [base (frozen pinned)
                forms (mapv #(dissoc (codec/checked-body base paths %) :namespace) [source consumer])
                text (pr-str (wire/encode-unreadable-kws {:namespace module-path :input-format 2 :fns forms}))
                entry {:payload (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                       :admission {:sha256 (ids/digest-hex "SHA-256" text) :generated-ids []}}]
            (is (= (:bindings base) (:bindings (layout/link (layout/capture base paths) [entry]))))))
        (is (thrown? clojure.lang.ExceptionInfo
              (codec/checked-body (frozen (assoc-in pinned [:fn 4 :constraint 2 0 6] "invalid")) paths consumer)))))
    (testing "binding domains round-trip a qualified record name without exposing storage tokens"
      (let [type [:list (keyword module-path "record")]
            fk (ids/primitive-fn-id :sequence)
            data (projected-record fk)
            policy {:type type :type-override-fn-id fk :target-path [field]}
            domain (domains/authored consumer [(second (:input-binding data))] {[:value] policy}
                                     (constantly [:list [:graphden.input/nominal (str record)]]))
            pinned (assoc-in data [:fn 4 :constraint] [:graphden.input/binding-types-v1 [] domain])
            body (codec/checked-body (frozen pinned) paths consumer)]
        (is (= type (get-in body [:configure [:value] :type])))))
    (testing "a pinned record cannot disclose a nested secret field"
      (let [hidden (random-uuid)
            data (assoc-in (projected-record record) [:slot 2 :type-fn-id] hidden)
            resolved (assoc-in (frozen data) [:type-bodies hidden] [:secret :text])]
        (is (= :concealed-export-binding
               (try (codec/checked-body resolved paths consumer)
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))))


(defn- wide-graph
  []
  ;; The first 128 owners reach 1024 compositions and one shared source.
  ;; Each individual owner reaches only its eight-link chain and the source.
  (let [base (graph)
        label (fn [level i] (str "reader-" level "-" i))
        at (fn [level i] (ids/fn-id module-path (keyword (label level i))))
        addresses (for [level (range 8) i (range 128)] [level i])
        readers (mapv (fn [[level i]]
                        (assoc (get-in base [:fn 2]) :id (at level i) :name (label level i))) addresses)
        edges (mapv (fn [[level i]]
                      (let [id (at level i)]
                        (assoc (get-in base [:input-binding 1]) :id (ids/binding-id id field) :fn-id id
                               :ref-fn-id (if (= level 7) source (at (inc level) i))))) addresses)]
    (-> base
        (assoc :ns [{:id module-id :name module-path}])
        (assoc :fn (into readers [(first (:fn base)) (second (:fn base)) (peek (:fn base))
                                  {:id (ids/primitive-fn-id :text) :name "text" :parent-ids []}]))
        (assoc :input-binding (conj edges (first (:input-binding base)))))))


(deftest overlapping-stock-closures-are-exported-once
  (let [data (wide-graph)
        installed (catalog data)
        storage (remote/from-bundle data)
        token (str (random-uuid))
        checked (atom [])
        ctx {:storage storage :stock-source installed :auth-provider (auth/single-token-provider token)
             :execute-guard (fn [_ id] (swap! checked conj id))}
        request {:headers {"authorization" (str "Bearer " token)}}
        declarations (mapv (fn [{:keys [name]}] {:namespace module-path :name (keyword name)})
                           (filter #(seq (:parent-ids %)) (:fn data)))
        export! #(principal/with-standalone-request ctx request
                                                    (fn [] (structured/export-stock-definitions ctx declarations % paths)))
        definitions (round-trip (export! (:fn data)))]
    (is (= 1025 (count definitions) (count (set (map :name definitions)))))
    (is (= 1 (count (filter #{source} @checked))))
    (is (= [:value "Ada"] (get-in (peek definitions) [:bind :value])))
    (is (true? (codec/verify-stock! installed (frozen data) paths definitions)))
    (testing "a dependency hidden by the view policy blocks the entire export"
      (is (thrown? clojure.lang.ExceptionInfo (export! (remove #(= source (:id %)) (:fn data))))))))


(deftest named-list-elements-preserve-their-installed-type
  (let [element (ids/fn-id module-path :element)
        qualified (keyword module-path "element")
        form [:list-builder {:tail :append-only :items [[:value "Ada"] [:value 42]]}]
        fragment (merge (builder/origin source field)
                        (builder/parse-fragment source-binding form {})
                        {:resolved-identity? true})
        list-type {:type [:list qualified] :type-id (ids/primitive-fn-id :sequence)}
        records (lists/materialize-chain [fragment] list-type {qualified element})
        base (-> (graph)
                 (assoc :ns [{:id module-id :name module-path}])
                 (assoc-in [:slot 0 :type-fn-id] (:type-id list-type))
                 (update :fn conj {:id element :namespace-id module-id :name "element"
                                   :parent-ids [] :constraint [:union :text :int]}
                         {:id (:type-id list-type) :name "sequence" :parent-ids []})
                 (assoc :input-binding []))
        data (reduce (fn [g row] (update g (:kind row) conj (dissoc row :kind))) base records)
        snapshot (frozen data)
        installed (catalog data)
        definitions (filterv :bind (round-trip (export-installed data installed)))
        body (first (filter #(= :source (:name %)) definitions))
        item (ids/slot-id (:builder-id fragment) :item-0)]
    (is (= form (get-in body [:bind :value])))
    (is (= [:list qualified] (get-in body [:input :value :type])))
    (is (true? (codec/verify-stock! installed snapshot paths definitions)))
    (testing "a matching erased list FK does not prove the nominal declaration"
      (let [changed (assoc-in body [:input :value :type] [:list :any])]
        (is (thrown? clojure.lang.ExceptionInfo
              (codec/verify-stock! installed snapshot paths (replace {body changed} definitions)))))
      (doseq [changed [(assoc-in snapshot [:fields item :type-fn-id] (ids/primitive-fn-id :any))
                       (assoc-in snapshot [:fns element :name] "other")
                       (assoc-in snapshot [:bindings (ids/binding-list-item-id source-binding 0) :id] (random-uuid))]]
        (is (thrown? clojure.lang.ExceptionInfo (codec/checked-body changed paths source)))))
    (testing "disclosure follows the resolved element and the frozen marker policy"
      (doseq [marker [:secret :ui-view]]
        (let [hidden (-> snapshot
                         (assoc-in [:markers marker] {:monotone? true :hide-result? true})
                         (assoc-in [:type-bodies element] [marker :text]))]
          (is (= :unsupported-export-list
                 (try (codec/checked-body hidden paths source)
                      (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))))))


(deftest replacement-occupancy-distinguishes-uses-of-the-same-field
  (let [row {:id source-binding :fn-id source :scope-path [link] :target-path [field]
             :expression-kind "value" :value-present true :value {:class "cta"}}
        shape (fn [binding] (#'structured/literal-shape source [binding]))]
    (is (= (shape row) (shape (assoc row :value {:class "secondary"}))))
    (is (not= (shape row) (shape (assoc row :scope-path [(random-uuid)]))))
    (is (not= (shape row) (shape (assoc row :scope-path []))))
    (is (thrown? clojure.lang.ExceptionInfo
          (shape (assoc (dissoc row :value) :expression-kind "ref" :value-present false :ref-fn-id consumer))))))


(deftest pinned-installations-verify-the-complete-graph-before-skipping
  (let [data (-> (graph)
                 (assoc :ns [{:id module-id :name module-path}])
                 (update :fn conj {:id (ids/primitive-fn-id :text) :name "text" :parent-ids []}))
        branch (random-uuid)
        receipt {:format :graphden/stock-installation-v1 :package-names ["demo"]
                 :catalog (assoc (dissoc data :ns) :branch branch)}
        local-catalog (stock-catalog/installed-catalog receipt (stock-catalog/installation-digest receipt) ["demo"] branch)
        storage (remote/from-bundle data)
        token (str (random-uuid))
        ctx {:storage storage :stock-source (stock/bind-catalog storage local-catalog)
             :auth-provider (auth/single-token-provider token)}
        request {:headers {"authorization" (str "Bearer " token)}}
        export! #(export/export-graph storage identity (partial structured/export-whole-definitions ctx))
        verify #(structured/verify-skipped-definitions! ctx %1 %2)]
    (with-redefs [owned/owned-fn-id? #{root source consumer}
                  browser-source/with-read-snapshot (fn [db f] (f db))]
      (is (thrown? clojure.lang.ExceptionInfo (export!)))
      (principal/with-standalone-request
        ctx request
        (fn []
          (let [definitions (round-trip (export!))
                changed (remote/from-bundle (assoc-in data [:input-binding 0 :value] "Other"))]
            (is (= #{root source consumer} (set (map #(get-in % [:installed :id]) definitions))))
            (let [destination "demo@v3"
                  relocate (fn [defs] (structured/registry-module defs (constantly destination)))
                  plan (fn [defs] (#'structured/registry-definitions ctx storage (relocate defs)))
                  selected (filterv #(= source (get-in % [:installed :id])) definitions)
                  child (first (plan selected))]
              (is (= (ids/fn-id destination :source) (:fn-id child)))
              (is (= [source] (get-in child [:declaration-records 0 :parent-ids])))
              (is (= (:id (migration/input-type-record {:id root}))
                     (get-in child [:declaration-records 0 :input-type-fn-id])))
              (let [ns-id (random-uuid)
                    row (assoc (first (:declaration-records child)) :namespace-id ns-id)
                    entry {:namespace destination :name :source :input-format 2 :installed-parent (first selected)}
                    export-alias #(get (#'structured/exported-aliases ctx (:stock-source ctx)
                                                                      {ns-id destination} definitions [%])
                                       [destination "source"])]
                (is (= entry (export-alias row)))
                (is (= [destination [child]] (#'structured/reference-group ctx storage [destination [entry]])))
                (is (thrown? clojure.lang.ExceptionInfo (export-alias (assoc row :name "changed"))))
                (is (thrown? clojure.lang.ExceptionInfo (export-alias (assoc row :id (random-uuid)))))
                (doseq [changed [(assoc entry :bind {})
                                 (assoc entry :name :different)
                                 (assoc entry :bind {:value [:value "replacement"]})
                                 (assoc entry :bind {:value [:ref :other]})
                                 (assoc entry :bind {:value [:value "Ada"]} :args {})
                                 (assoc-in entry [:installed-parent :installed :graph] "other")]]
                  (is (thrown? clojure.lang.ExceptionInfo
                        (#'structured/reference-group ctx storage [destination [changed]])))))
              (is (empty? (:bindings child)))
              (is (= [child] (plan (update-in selected [0 :installed :id] str))))
              (is (thrown? clojure.lang.ExceptionInfo (structured/registry-module selected)))
              (is (thrown? clojure.lang.ExceptionInfo (structured/registry-module selected identity)))
              (doseq [mutation [(into selected selected)
                                (assoc-in selected [0 :installed :id] consumer)
                                (assoc-in selected [0 :installed :id] (str consumer))
                                (assoc-in selected [0 :installed :id] "bad")
                                (assoc-in selected [0 :installed :graph] "other")
                                (assoc-in selected [0 :bind] {})]]
                (is (thrown? clojure.lang.ExceptionInfo (plan mutation)))))
            (is (nil? (verify storage definitions)))
            (is (thrown? clojure.lang.ExceptionInfo (verify changed definitions)))
            (doseq [mutation [(pop definitions) (conj definitions (first definitions))
                              (assoc-in definitions [0 :installed :graph] "other")
                              (assoc-in definitions [0 :bind] {})]]
              (is (thrown? clojure.lang.ExceptionInfo (verify storage mutation))))))))))


(deftest nested-values-and-references-keep-their-occurrence
  (let [input (migration/input-type-record {:id source})
        ;; A shared input member keeps its stored UUID, even when it
        ;; predates the function that now consumes the record.
        prefix (random-uuid)
        base (-> (graph)
                 (assoc-in [:fn 1 :input-type-fn-id] (:id input))
                 (update :fn conj input)
                 (update :slot conj {:id prefix :name "prefix" :type-fn-id (ids/primitive-fn-id :text) :required true})
                 (update :fn-slot conj (member (:id input) field 0) (member (:id input) prefix 1)))
        route {:id (random-uuid) :fn-id consumer :scope-path [link] :target-path [prefix]}
        body #(codec/checked-body (frozen (update base :input-binding conj %)) paths consumer)
        literal (assoc route :expression-kind "value" :value-present true :value "")
        reference (assoc route :expression-kind "ref" :value-present false :ref-fn-id root)
        path [:value :prefix]]
    (let [policy (assoc route :value-present false :type-override-fn-id (ids/primitive-fn-id :text))
          definition (body policy)]
      (is (= {:type :text} (get-in definition [:configure path])))
      (is (not (contains? (:bind definition) path)))
      (is (= {:type :text :description "Help"}
             (get-in (body (assoc policy :description "Help")) [:configure path])))
      (let [id (random-uuid)
            text (ids/primitive-fn-id :text)
            typed (update base :input-binding conj (assoc policy :type-override-fn-id id))
            configured #(get-in (codec/checked-body (frozen %) paths consumer) [:configure path :type])
            record (-> typed
                       (update :fn conj {:id id :parent-ids []})
                       (update :fn-slot conj (member id prefix 0)))]
        (is (= [:list :text] (configured (update typed :fn conj {:id id :parent-ids [] :element-fn-id text}))))
        (is (= {:prefix :text} (configured record)))
        (let [shape {:prefix [:list :any]}
              digest (ids/shape-hash shape)
              key-id (ids/anonymous-fn-id digest)
              data (-> base
                       (update :input-binding conj (assoc policy :type-override-fn-id key-id))
                       (update :fn conj {:id key-id :parent-ids [] :anonymous-hash digest})
                       (update :slot conj {:id (ids/slot-id key-id :prefix) :name "prefix"
                                           :type-fn-id (ids/primitive-fn-id :sequence) :required true})
                       (update :fn-slot conj (member key-id (ids/slot-id key-id :prefix) 0)))]
          (is (= shape (configured data)))
          (is (thrown? clojure.lang.ExceptionInfo (configured (update data :fn #(conj (pop %) (assoc (peek %) :anonymous-hash "changed")))))))
        (is (thrown? clojure.lang.ExceptionInfo (configured (update record :slot #(mapv (fn [s] (assoc s :required false)) %))))))
      (is (thrown? clojure.lang.ExceptionInfo (body (assoc policy :terminal true)))))
    (let [fallback (assoc route :value-present false :projection-scope-path [] :projection-path [field])
          definition (body fallback)]
      (is (= {:default [:project [:value]]} (get-in definition [:configure path])))
      (is (not (contains? (:bind definition) path)))
      (is (thrown? clojure.lang.ExceptionInfo (body (assoc fallback :projection-path [prefix])))))
    (is (= [:value ""] (get-in (body literal) [:bind path])))
    (is (= [:ref (keyword module-path "root")] (get-in (body reference) [:bind path])))
    (is (= {:type :text} (get-in (body (assoc reference :type-override-fn-id (ids/primitive-fn-id :text)))
                                 [:configure path])))
    (let [other (assoc literal :target-path [field] :value "inner")
          snapshot (frozen (assoc (graph) :input-binding [(second (:input-binding (graph))) other]))]
      (is (= [:value "inner"] (get-in (codec/checked-body snapshot paths consumer) [:bind [:value :value]])))
      (is (thrown? clojure.lang.ExceptionInfo
            (codec/checked-body (assoc-in snapshot [:bindings (:id other) :id] (random-uuid)) paths consumer))))
    (let [hidden (random-uuid)
          snapshot (-> (frozen (update base :input-binding conj literal))
                       (assoc-in [:type-bodies hidden] [:secret :text])
                       (assoc-in [:fields prefix :type-fn-id] hidden))]
      (is (= :concealed-export-binding
             (try (codec/checked-body snapshot paths consumer)
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
    (is (thrown? clojure.lang.ExceptionInfo (body (assoc literal :target-path [(random-uuid)]))))
    (is (thrown? clojure.lang.ExceptionInfo (body (assoc literal :scope-path [source-binding]))))
    (is (thrown? clojure.lang.ExceptionInfo (body (assoc reference :ref-fn-id (random-uuid)))))))


(deftest installed-bindings-keep-descriptions-and-local-projected-defaults
  (let [base (graph)
        second-slot (ids/slot-id root :fallback)
        input (get-in base [:fn 3 :id])
        target (ids/binding-id source second-slot)
        policy {:id target :fn-id source :scope-path [] :target-path [second-slot]
                :expression-kind nil :value-present false :projection-path [field] :projection-scope-path []}
        data (-> base
                 (update :slot conj {:id second-slot :name "fallback" :type-fn-id (ids/primitive-fn-id :text) :required false})
                 (update :fn-slot conj (member input second-slot 1))
                 (assoc-in [:input-binding 0 :description] "Label")
                 (update :input-binding conj policy))
        snapshot (frozen data)
        body (codec/checked-body snapshot paths source)
        verify #((codec/installed-body-reader snapshot paths) source %)]
    (is (= {[:value] {:description "Label"} [:fallback] {:default [:project [:value]]}} (:configure body)))
    (is (= #{source-binding target} (set (map :id (:records (verify body))))))
    (let [historic (random-uuid)
          open (frozen (assoc data :input-binding [(assoc policy :id historic)]))
          declaration (codec/checked-body open paths source)
          check #((codec/installed-body-reader open paths) source %)]
      (is (= {:default [:project [:value]]} (get-in declaration [:configure [:fallback]])))
      (is (= [historic] (mapv :id (:records (check declaration)))))
      (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in declaration [:configure [:fallback] :default] [:project [:fallback]])))))
    (is (thrown? clojure.lang.ExceptionInfo (verify (assoc-in body [:configure [:value] :description] "Other"))))
    (is (thrown? clojure.lang.ExceptionInfo (verify (update-in body [:configure [:fallback]] dissoc :default))))
    (is (thrown? clojure.lang.ExceptionInfo
          (codec/checked-body (assoc-in snapshot [:bindings target :projection-path] [second-slot]) paths source)))))


(deftest free-field-policies-do-not-become-bindings
  (let [policy {:id source-binding :fn-id source :scope-path [] :target-path [field]
                :expression-kind nil :value-present false}
        body #(codec/checked-body (frozen (assoc-in (graph) [:input-binding 0] %)) paths source)
        typed (assoc policy :type-override-fn-id (ids/primitive-fn-id :text) :description "Prompt")]
    (is (= {} (:bind (body typed))))
    (is (= {[:value] {:type :text :description "Prompt"}} (:configure (body typed))))
    (is (= {[:value] {}} (:configure (body policy))))
    (let [data (assoc-in (graph) [:input-binding 0] policy)
          snapshot (frozen data)
          verify #(codec/verify-stock! (catalog data) snapshot paths [% (codec/checked-body snapshot paths consumer)])]
      (is (true? (verify (body policy))))
      (is (thrown? clojure.lang.ExceptionInfo (verify (dissoc (body policy) :configure)))))
    (is (thrown? clojure.lang.ExceptionInfo (body (assoc typed :terminal true))))))


(deftest reader-policy-must-originate-in-verified-projection-pairs
  (let [base (frozen (graph))
        load-body (codec/installed-body-reader base paths)
        body (codec/checked-body base paths consumer)
        policy {:prefer-local {[:value :value] :demo/source}}]
    (is (thrown? clojure.lang.ExceptionInfo (load-body consumer (assoc body :reader-policy policy))))
    (doseq [pairs [[] [[(str link) (str source-binding)]] [["unknown" "unknown"]]]]
      (let [unproved (assoc-in base [:fns consumer :constraint] [:graphden.input/alias-reader-precedence-v1 pairs])]
        (is (thrown? clojure.lang.ExceptionInfo (codec/checked-body unproved paths consumer)))))))


(deftest public-label-and-writer-share-an-address-with-distinct-identities
  (let [label {:id (random-uuid) :fn-id consumer :scope-path [] :target-path [field]
               :public-name "display" :value-present false}
        snapshot (frozen (update (graph) :input-binding conj label))
        body (codec/checked-body snapshot paths consumer)
        read-body (codec/installed-body-reader snapshot paths)
        records (:records (read-body consumer body))]
    (is (= {:value :display} (:public-names body)))
    (is (= #{link (:id label)} (set (map :id records))))
    (doseq [changed [(dissoc body :public-names) (assoc body :public-names {:value :other})
                     (assoc body :public-names {:other :display})]]
      (is (thrown? clojure.lang.ExceptionInfo (read-body consumer changed))))))


(deftest unnamed-helpers-require-one-owning-namespace
  (let [base (frozen (update-in (graph) [:fn 1] dissoc :namespace-id :name))
        label (keyword (str "_private-" source))
        approved (codec/with-generated-owners base paths #{root consumer})
        ambiguous (-> base
                      (assoc-in [:fns root :namespace-id] (random-uuid))
                      (assoc-in [:bindings source-binding :fn-id] root)
                      (assoc-in [:bindings source-binding :ref-fn-id] source))]
    (is (= label (:name (codec/checked-body approved paths source))))
    (is (= [:ref (keyword module-path (name label))] (get-in (codec/checked-body approved paths consumer) [:bind :value])))
    (doseq [snapshot [ambiguous (assoc base :bindings {})]]
      (is (empty? (::codec/generated-owners (codec/with-generated-owners snapshot paths #{root consumer})))))))


(deftest generated-private-declarations-include-name-derived-owners
  (let [id (ids/fn-id module-path :_new)
        snapshot {:fns {id {:id id :name "_new" :namespace-id module-id :parent-ids [root]}}}
        collect #(::codec/generated-owners (codec/with-generated-owners snapshot paths %))]
    (is (= {[module-path :_new] id} (collect #{root})))
    (is (empty? (collect #{root id})))))


(deftest generated-private-identity-requires-an-independent-migration-inventory
  (let [base (frozen (assoc-in (graph) [:fn 1 :name] "_helper"))
        approved (codec/with-generated-owners base paths #{root consumer})
        original (codec/with-generated-owners base paths #{root consumer source})
        body #(dissoc (codec/checked-body approved paths %) :namespace)
        module {:namespace module-path :input-format 2 :private-fns [(body source)] :fns [(body consumer)]}
        load-pinned (fn [snapshot form ids]
                      (let [text (pr-str (wire/encode-unreadable-kws form))]
                        ((installed-module/reader snapshot paths)
                         (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                         {:sha256 (ids/digest-hex "SHA-256" text) :generated-ids ids})))
        result (load-pinned approved module [source])]
    (is (= source (get-in result [:bindings link :ref-fn-id])))
    (is (= :_helper (get-in result [:generated source :name])))
    (is (not (contains? (:declarations result) :_helper)))
    (doseq [snapshot [base original]]
      (is (thrown? clojure.lang.ExceptionInfo (load-pinned snapshot module [source]))))
    (is (thrown? clojure.lang.ExceptionInfo (load-pinned approved module [consumer])))
    (is (thrown? clojure.lang.ExceptionInfo (load-pinned approved (assoc-in module [:private-fns 0 :name] :other) [source])))
    (is (thrown? clojure.lang.ExceptionInfo
          (codec/with-generated-owners base paths #{root consumer (ids/fn-id module-path :_helper)})))))


(deftest pinned-module-loads-stored-interfaces-and-rejects-body-substitution
  (let [snapshot (frozen (graph))
        load-module (installed-module/reader snapshot paths)
        body (codec/checked-body snapshot paths consumer)
        module {:namespace module-path :input-format 2
                :private-fns [(dissoc (codec/checked-body snapshot paths source) :namespace)]
                :fns [(assoc (dissoc body :namespace) :parent :root)]}
        encode #(pr-str (wire/encode-unreadable-kws %))
        payload #(String/.getBytes (encode %) java.nio.charset.StandardCharsets/UTF_8)
        pin {:sha256 (ids/digest-hex "SHA-256" (encode module)) :generated-ids [source]}
        check (fn [form]
                (load-module (payload form) (assoc pin :sha256 (ids/digest-hex "SHA-256" (encode form)))))
        loaded (check module)]
    (is (= {:id consumer :definition body} (get-in loaded [:declarations :consumer])))
    (is (= (codec/checked-body snapshot paths source) (get-in loaded [:generated source])))
    (is (= source (get-in loaded [:bindings link :ref-fn-id])))
    (is (= "Ada" (get-in loaded [:bindings source-binding :value])))
    (is (thrown? clojure.lang.ExceptionInfo (load-module (payload (assoc module :description "changed")) pin)))
    (doseq [changed [(dissoc module :private-fns)
                     (assoc-in module [:private-fns 0 :bind :value] [:value "changed"])
                     (assoc-in module [:fns 0 :parent] :other)
                     (assoc-in module [:fns 0 :bind :value] [:value nil])
                     (assoc-in module [:fns 0 :input] {})
                     (assoc-in module [:fns 0 :args] {})
                     (update module :fns conj (first (:fns module)))]]
      (is (thrown? clojure.lang.ExceptionInfo (check changed))))
    (is (thrown? clojure.lang.ExceptionInfo (load-module (payload module) (assoc pin :generated-ids [consumer]))))))


(deftest installed-parent-order-survives-export
  (let [other (ids/fn-id module-path :other)
        data (-> (graph)
                 (update :fn conj (assoc (first (:fn (graph))) :name "other" :id other))
                 (assoc-in [:fn 2 :parent-ids] [other root]))
        snapshot (frozen data)
        body (codec/checked-body snapshot paths consumer)
        check (fn [definition]
                (let [text (pr-str (wire/encode-unreadable-kws
                                     {:input-format 2 :namespace module-path :fns [definition]}))]
                  ((installed-module/reader snapshot paths)
                   (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                   {:sha256 (ids/digest-hex "SHA-256" text) :generated-ids []})))]
    (is (= [(keyword module-path "other") (keyword module-path "root")] (:parents body)))
    (is (= body (get-in (check body) [:declarations :consumer :definition])))
    (is (thrown? clojure.lang.ExceptionInfo (check (update body :parents (comp vec reverse)))))
    (is (thrown? clojure.lang.ExceptionInfo
          (codec/checked-body (assoc-in snapshot [:fns consumer :parent-ids] [other other]) paths consumer)))))


(deftest local-input-can-address-an-ancestor-without-copying-the-slot
  (let [input (migration/input-type-record {:id source})
        data (-> (graph)
                 (assoc-in [:fn 1 :input-type-fn-id] (:id input))
                 (update :fn conj (assoc input :constraint {})))
        read-body #(codec/checked-body (frozen %) paths source)
        body (read-body data)]
    (is (= {:value {:type :text :required true}} (:input body)))
    (is (= [:value "Ada"] (get-in body [:bind :value])))
    (is (= [source-binding] (mapv :id (:records ((codec/installed-body-reader (frozen data) paths) source body)))))
    (is (thrown? clojure.lang.ExceptionInfo (read-body (assoc-in data [:fn 1 :parent-ids] []))))
    (is (thrown? clojure.lang.ExceptionInfo (read-body (assoc-in data [:input-binding 0 :target-path] [(random-uuid)]))))))


(deftest nested-field-can-belong-to-the-referenced-functions-parent
  (let [input (migration/input-type-record {:id source})
        nested {:id (random-uuid) :fn-id consumer :scope-path [link] :target-path [field]
                :expression-kind "value" :value-present true :value "inherited"}
        data (-> (graph)
                 (assoc-in [:fn 1 :input-type-fn-id] (:id input))
                 (update :fn conj (assoc input :constraint {}))
                 (assoc-in [:input-binding 0] nested))
        read-body #(codec/checked-body (frozen %) paths consumer)]
    (is (= [:value "inherited"] (get-in (read-body data) [:bind [:value :value]])))
    (is (thrown? clojure.lang.ExceptionInfo (read-body (assoc-in data [:fn 1 :parent-ids] []))))
    (let [own-id (random-uuid)
          own (-> data
                  (update-in [:fn 4] dissoc :constraint)
                  (update :slot conj (assoc (first (:slot data)) :id own-id))
                  (update :fn-slot conj (member (:id input) own-id 0)))]
      (is (thrown? clojure.lang.ExceptionInfo (read-body own)))
      (is (= [:value "inherited"]
             (get-in (read-body (assoc-in own [:input-binding 0 :target-path] [own-id])) [:bind [:value :value]]))))))


(deftest nested-field-can-be-reached-through-an-inherited-call
  (let [id (ids/fn-id module-path :derived)
        input (assoc (migration/input-type-record {:id id}) :constraint {})
        derived {:id id :namespace-id module-id :name "derived" :input-type-fn-id (:id input) :parent-ids [consumer]}
        nested {:id (random-uuid) :fn-id id :scope-path [link] :target-path [field]
                :expression-kind "value" :value-present true :value "nested"}
        data (-> (graph)
                 (update :fn conj derived input)
                 (assoc-in [:input-binding 0] nested))
        read-body #(codec/checked-body (frozen %) paths id)]
    (is (= [:value "nested"] (get-in (read-body data) [:bind [:value :value]])))
    (is (thrown? clojure.lang.ExceptionInfo (read-body (assoc-in data [:fn 4 :parent-ids] [root]))))))


(deftest collection-pin-retains-the-nominal-element
  (let [record (ids/fn-id module-path :record)
        id (random-uuid)
        shape [:union :null [:list [:graphden.input/nominal (str record)]]]
        data (-> (projected-record record)
                 (update :fn conj {:id id :constraint shape :parent-ids []})
                 (assoc-in [:input-binding 1] (assoc (second (:input-binding (graph))) :type-override-fn-id id)))
        snapshot (frozen data)
        body (codec/checked-body snapshot paths consumer)]
    (is (= [:union :null [:list (keyword module-path "record")]] (get-in body [:configure [:value] :type])))
    (is (thrown? clojure.lang.ExceptionInfo
          (codec/checked-body (assoc-in snapshot [:fns record :name] "other") paths consumer)))))


(deftest lexical-writers-stay-in-the-declaring-input
  (let [writer (random-uuid)
        private (migration/derived-id :lexical-field writer)
        input (migration/input-type-record {:id root})
        slot {:id private :name "capture" :type-fn-id (ids/primitive-fn-id :text) :required false}
        lexical (assoc (member (:id input) private 1) :id (migration/derived-id :lexical-member writer))
        data (-> (graph)
                 (update :fn #(vector (first %) (last %)))
                 (update :slot conj slot)
                 (update :fn-slot conj lexical)
                 (assoc :input-binding [{:id writer :fn-id root :scope-path [] :target-path [private]
                                         :expression-kind "value" :value-present true :value "Ada"}]))
        text (pr-str {:namespace module-path :input-format 2
                      :fns [{:name :source :parent :root :input {:value {:type :text :required true}} :bind {}}]})
        parse #(installed-module/parse-derived (frozen %) {:root root}
                                               (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                               {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})]
    (is (= [field] (vec (keep :slot-id (:records (parse data))))))
    (is (thrown? clojure.lang.ExceptionInfo (parse (assoc data :input-binding []))))
    (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in data [:fn-slot 1 :id] (random-uuid)))))))


(deftest native-declarations-preserve-authored-descriptions
  (let [path "core.collections"
        slot (ids/slot-id (ids/fn-id path :sort) :coll)
        read-field (fn [t]
                     (let [text (pr-str {:namespace path :input-format 2
                                         :fns [{:name :sort :return-type :any
                                                :input {:coll {:type t :description "List or set to sort."}}}]})
                           parsed (installed-module/parse-derived (frozen (graph)) {}
                                                                  (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                                  {:namespace-id module-id :namespace path :sha256 (ids/digest-hex "SHA-256" text)})]
                       (some #(when (= slot (:id %)) %) (:records parsed))))]
    (is (= "List or set to sort." (:description (read-field '[:union [:list a] [:set a]]))))
    (is (= "List or set to sort." (:description (read-field :text))))))


(deftest migrated-list-memberships-keep-the-original-constructor
  (let [old (random-uuid)
        new (migration/derived-id :paired-list-port old)
        sequence-id (ids/primitive-fn-id :sequence)
        fields {old {:name "columns" :type-fn-id sequence-id :required true}}
        origin {:target-id old :return-id sequence-id :list-type [:list :keyword]}
        active {:id new :name :columns :type [:union :null [:list :keyword]] :required false}
        edge {:kind :input-binding :id link :fn-id consumer :expression-kind "ref" :scope-path [] :target-path [old]}
        move #(lists/retarget-edge % consumer link old new)]
    (is (#'codec/migrated-target? fields origin active))
    (doseq [changed [(assoc active :id old) (assoc active :name :other) (assoc active :required true)
                     (assoc active :type [:union :null [:list :text]])]]
      (is (not (#'codec/migrated-target? fields origin changed))))
    (let [item (assoc edge :id (random-uuid) :scope-path [link])]
      (is (= [(assoc edge :target-path [new]) item] (move [edge item]))))
    (doseq [records [[] [edge edge] [(assoc edge :scope-path [link])] [(assoc edge :fn-id root)]
                     [(assoc edge :target-path [new])] [(assoc edge :expression-kind "value")]]]
      (is (thrown? clojure.lang.ExceptionInfo (move records))))))


(deftest new-memberships-keep-defaults-separate-from-shared-slots
  (let [[one two three] (repeatedly 3 random-uuid)
        inherited {:slot-id three :input-default {:value "parent"}}
        members [{:slot-id one} {:slot-id two} inherited]
        apply-defaults #(#'installed-module/member-defaults % [{:id one :name "local"}] {:shared two} members)]
    (is (= members (apply-defaults {:local {} :shared {}})))
    (is (= [{:slot-id one :input-default {:value false}} {:slot-id two :input-default {:value nil}} inherited]
           (apply-defaults {:local {:default false} :shared {:default nil}})))))


(deftest inherited-forwarding-requires-the-actual-parent-writer
  (let [[parent slot target] (repeatedly 3 random-uuid)
        writer (ids/binding-id parent slot)
        row {:id writer :fn-id parent :scope-path [] :target-path [slot] :expression-kind "ref" :ref-fn-id target}
        path [:test :request]
        resolve-path #(shared/inherited-routes {:bindings {writer %1}} parent {:fields [{:name :test :id slot}]}
                                               {:alias-sources {:request {:path path :shared true}} :bind %2} {})]
    (is (= {path target} (resolve-path row {})))
    (is (= {} (resolve-path row {:test [:value nil]})))
    (doseq [changed [(assoc row :fn-id target) (assoc row :id target) (assoc row :expression-kind "value")
                     (assoc row :scope-path [writer]) (assoc row :target-path [target])]]
      (is (= {} (resolve-path changed {}))))))


(deftest shared-order-covers-projected-and-borrowed-fields-once
  (let [slot-a (random-uuid)
        slot-b (random-uuid)
        order #(shared/ordered-slots {:shared-order %} [{:name "a" :id slot-a}] {:b slot-b})]
    (is (= [slot-b slot-a] (order [:b :a])))
    (doseq [changed [nil [] [:a] [:a :a] [:a :other] [:a :b :a]]]
      (is (thrown? clojure.lang.ExceptionInfo (order changed))))))


(deftest derived-module-keeps-an-identical-interned-callable
  (let [row (first (records/inline-fn-type-rows-from-form '[:fn {} a]))
        prior (assoc (dissoc row :kind) :author-id "installer" :org-id nil)
        existing {(:id row) prior}
        extend-index #'installed-module/extend-index]
    (is (= existing (extend-index existing [row])))
    (doseq [changed [(assoc row :constraint [:fn {} :bool]) (assoc row :name "named")
                     (assoc row :kind :slot) (assoc row :anonymous-hash "other")]]
      (is (thrown? clojure.lang.ExceptionInfo (extend-index existing [changed]))))))


(deftest derived-module-rebuilds-owners-and-forward-references-from-parents-alone
  (let [dependencies (frozen (-> (graph)
                                 (update :fn #(vector (first %) (last %)))
                                 (assoc :input-binding [])))
        input {:value {:type :text :required true}}
        module {:namespace module-path :input-format 2
                :fns [{:name :consumer :parent :root :input input :bind {:value [:ref (keyword module-path "source")]}}
                      {:name :source :parent :root :input input :bind {:value [:value "Ada"]}}]}
        parse (fn [m]
                (let [text (pr-str (wire/encode-unreadable-kws m))]
                  (installed-module/parse-derived dependencies {:root root}
                                                  (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                  {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})))
        records (:records (parse module))
        rows (into {} (map (juxt :id identity)) records)]
    (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in module [:fns 0 :return-type-wide?] true))))
    (is (thrown? clojure.lang.ExceptionInfo (parse (update-in module [:fns 0] assoc :return-type :text :return-type-wide? :yes))))
    (is (= source (get-in rows [link :ref-fn-id])))
    (is (= module-id (get-in rows [(get-in rows [source :input-type-fn-id]) :namespace-id])))
    (is (= "Ada" (get-in rows [source-binding :value])))
    (testing "public labels may expose a verified local free field, never an occupied or missing path"
      (let [exposed (-> module
                        (assoc-in [:fns 1 :bind] {})
                        (assoc-in [:fns 0 :public-names] {[:value :value] :message}))
            row (first (filter :public-root (:records (parse exposed))))]
        (is (= "message" (:public-name row)))
        (is (= [link] (:scope-path row)))
        (is (= consumer (:fn-id row)))
        (doseq [bad [(assoc-in exposed [:fns 1 :bind] {:value [:value "taken"]})
                     (assoc-in exposed [:fns 0 :public-names] {[:value :unknown] :bad})
                     (assoc-in exposed [:fns 0 :public-names] {[:value :value] [:project [:value :unknown]]})]]
          (is (thrown? clojure.lang.ExceptionInfo (parse bad))))))
    (testing "a public alias retains a separately typed physical source on a checked path"
      (let [path [:value :argument]
            port {:type :text :required false :description nil}
            alias-id (ids/slot-id consumer :argument)
            call (-> module
                     (assoc-in [:fns 1 :bind :value] [:project [:argument]])
                     (assoc-in [:fns 1 :input :argument] port)
                     (assoc-in [:fns 0 :input :argument] (assoc port :required true))
                     (assoc-in [:fns 0 :alias-sources :argument] {:path path :type :text})
                     (assoc-in [:fns 0 :bind path] [:project [:argument]]))
            rows (:records (parse call))
            slot (some #(when (= alias-id (:id %)) %) rows)]
        (let [shared (-> call
                         (assoc-in [:fns 0 :input :argument] port)
                         (assoc-in [:fns 0 :alias-sources :argument] {:path path :shared true}))
              shared-rows (:records (parse shared))]
          (let [attached (assoc-in shared [:fns 0 :bind :argument] [:ref :root])
                field-id (ids/slot-id source :argument)
                writer (ids/binding-id consumer field-id)
                reader (migration/derived-id :archived-ordinary-lexical-reader writer [link] [field-id])]
            (is (some #(= reader (:id %)) (:records (parse attached)))))
          (is (not-any? #(= alias-id (:id %)) shared-rows))
          (is (some #(= [(ids/slot-id source :argument)] (:projection-path %)) shared-rows))
          (doseq [changed [{:path path :shared false} {:path path :shared true :type :text}]]
            (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in shared [:fns 0 :alias-sources :argument] changed))))))
        (doseq [[via origin] [[:direct link] [:membership [[link] [(ids/slot-id source :argument)]]]]]
          (let [pinned (parse (assoc-in call [:fns 0 :alias-sources :argument :via] via))
                expected (migration/derived-id :forwarded-input (ids/fn-slot-id consumer alias-id) origin)]
            (is (some #(= expected (:id %)) (:records pinned)))))
        (is (= (ids/slot-id source :argument) (:source-slot-id slot)))
        (is (true? (:required slot)))
        (doseq [changed [{:path [:value :value] :type :text} {:path path :type :bool} {:path path :type :text :id alias-id}]]
          (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in call [:fns 0 :alias-sources :argument] changed)))))))
    (testing "a reference can supply a port of an immediate local call"
      (let [argument (ids/slot-id source :argument)
            port {:type :text :required false :description nil}
            call (-> module
                     (assoc-in [:fns 1 :bind :value] [:project [:argument]])
                     (assoc-in [:fns 1 :input :argument] port)
                     (assoc-in [:fns 0 :input :argument] port)
                     (assoc-in [:fns 0 :bind :argument] [:ref :root]))
            rows (:records (parse call))]
        (is (some #(and (= [argument] (:target-path %)) (= root (:ref-fn-id %))) rows))
        (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in call [:fns 0 :bind :value] [:ref :root]))))))
    (testing "multiple aliases follow the declared order even when labels sort differently"
      (let [spec {:type :text :required false :description nil}
            dual {:name :source :parent :pair
                  :input {:x {:type :text :required true :description nil}
                          :y {:type :text :required true :description nil}
                          :last spec :first spec}
                  :alias-order [:last :first]
                  :bind {:x [:project [:last]] :y [:project [:first]]}}
            pair {:name :pair :input {:x :text :y :text} :return-type :text}
            body (assoc module :fns [dual pair])
            records (:records (parse body))
            slot (ids/slot-id source :last)]
        (is (zero? (some #(when (= slot (:slot-id %)) (:position %)) records)))
        (doseq [order [[:first :first] [:first] [:last :other]]]
          (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in body [:fns 0 :alias-order] order)))))))
    (testing "a nested reference shares the exact public slot across declarations"
      (let [shared (ids/slot-id source :argument)
            port {:type :text :required false :description nil}
            call (-> module
                     (assoc-in [:fns 1 :bind :value] [:project [:argument]])
                     (assoc-in [:fns 1 :input :argument] port)
                     (assoc-in [:fns 0 :input :argument] port)
                     (assoc-in [:fns 0 :bind [:value :argument]] [:project [:argument]]))
            rows (:records (parse call))
            input-id (:id (migration/input-type-record {:id consumer}))
            reader (some #(when (= [link] (:scope-path %)) %) rows)]
        (is (= [[shared] [shared]] ((juxt :target-path :projection-path) reader)))
        (is (= 1 (count (filter #(= shared (:id %)) rows))))
        (is (some #(= (ids/fn-slot-id input-id shared) (:id %)) rows))
        (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in call [:fns 0 :input :argument :type] :int))))))
    (testing "inline callable assertions declare the same anonymous type across readers"
      (let [shape [:fn {:arg :text} :text]
            id (:id (first (records/inline-fn-type-rows-from-form shape)))
            spec {:type (into shape [:any :unknown]) :description nil :required false}
            projected (-> module
                          (assoc-in [:fns 0 :bind :value] [:project [:handler]])
                          (assoc-in [:fns 0 :input :handler] spec))
            configured #(assoc-in % [:fns 0 :configure] {[:value] {:type shape}})]
        (doseq [form [module projected (assoc-in module [:fns 0 :bind] {})]]
          (let [rows (into {} (map (juxt :id identity)) (:records (parse (configured form))))]
            (is (= id (get-in rows [link :type-override-fn-id])))
            (is (= shape (get-in rows [id :constraint])))))
        (is (thrown? clojure.lang.ExceptionInfo
              (parse (assoc-in (configured projected) [:fns 0 :input :handler :type] :any))))))
    (let [shape '[:fn {:existing a} b]
          native {:name :apply-update :input {:f {:type shape}} :return-type :any}
          parsed (parse (assoc module :fns [native]))
          type-id (:id (first (records/inline-fn-type-rows-from-form shape)))]
      (is (= shape (some #(when (= type-id (:id %)) (:constraint %)) (:records parsed)))))
    (testing "a callback parameter can feed a deeper input of the same invocation"
      (let [port (ids/slot-id (ids/fn-id module-path :pair) :arg)
            result (ids/slot-id (ids/fn-id module-path :pair) :result)
            spec {:type :text :required true :description nil}
            callback {:name :source :parent :pair :input {:arg spec :result spec}
                      :bind {:result [:ref (keyword module-path "leaf")]}}
            path [:value :result :value]
            body (-> module
                     (assoc-in [:fns 0 :bind path] [:project [:value :arg]])
                     (assoc-in [:fns 1] callback)
                     (update :fns conj {:name :pair :input {:arg :text :result :text} :return-type :text}
                             {:name :leaf :parent :root :input input :bind {}}))
            prefix [link (ids/binding-id source result)]
            id (migration/derived-id :archived-unary-parameter link prefix [field])
            projected (some #(when (= id (:id %)) %) (:records (parse body)))]
        (is (= [prefix [field] [link] [port]]
               ((juxt :scope-path :target-path :projection-scope-path :projection-path) projected)))
        (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in body [:fns 0 :bind path] [:project [:value :result]]))))
        (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in body [:fns 0 :bind path] [:project path]))))))
    (let [configured (-> module
                         (assoc-in [:fns 1 :configure] {[:value] {:type :text}})
                         (assoc-in [:fns 1 :return-type] {:answer :text}))
          rows (into {} (map (juxt :id identity)) (:records (parse configured)))
          answer (get-in rows [source :return-type-fn-id])]
      (is (= (ids/primitive-fn-id :text) (get-in rows [source-binding :type-override-fn-id])))
      (is (= :fn (get-in rows [answer :kind])))
      (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in configured [:fns 1 :configure] {[:bad] {:type :text}})))))
    (let [empty-policy (-> module
                           (assoc-in [:fns 1 :bind] {})
                           (assoc-in [:fns 1 :configure] {[:value] {}}))
          policy (some #(when (= source-binding (:id %)) %) (:records (parse empty-policy)))
          annotated (assoc-in module [:fns 1 :configure] {[:value] {:type :text :description "Input label"}})
          writer (some #(when (= source-binding (:id %)) %) (:records (parse annotated)))]
      (is (= [source [field] false nil] ((juxt :fn-id :target-path :value-present :expression-kind) policy)))
      (is (= ["Ada" "Input label" (ids/primitive-fn-id :text)]
             ((juxt :value :description :type-override-fn-id) writer))))
    (let [payload (assoc module :fns [(first (:fns module))] :private-fns [(second (:fns module))])
          private (parse payload)
          text (pr-str (wire/encode-unreadable-kws payload))
          pinned (fn [generated]
                   (installed-module/parse-derived dependencies {:root root}
                                                   (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                   {:namespace-id module-id :namespace module-path
                                                    :sha256 (ids/digest-hex "SHA-256" text) :generated-ids generated}))]
      (is (= private (pinned [source])))
      (doseq [bad [nil [] [consumer] [source source]]]
        (is (thrown? clojure.lang.ExceptionInfo (pinned bad))))
      (is (= [consumer] (mapv :fn-id (:definitions private))))
      (is (= #{source} (set (keys (:private-definitions private)))))
      (is (= records (:records private))))
    (let [branch (fn [n] {:name n :parent :root :input input})
          join {:name :join :parents [:left :right] :input input}
          diamond (assoc module :fns [join (branch :right) (branch :left)])
          parents (fn [m] (some #(when (= "join" (:name %)) (:parent-ids %)) (:records (parse m))))]
      (is (= (mapv #(ids/fn-id module-path %) [:left :right]) (parents diamond)))
      (doseq [bad [[:left :left] [:left :join] [:unknown :right] [] :left]]
        (is (thrown? clojure.lang.ExceptionInfo (parents (assoc-in diamond [:fns 0 :parents] bad)))))
      (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in diamond [:fns 0 :parent] :root)))))
    (let [signature {:name :lookup :input {:value :text} :return-type :text}
          schema {:name :profile :type {:label :text :scores [:list :int]}}
          child {:name :view :parent :lookup :input (assoc-in input [:value :description] nil) :bind {:value [:value "Ada"]}}
          mixed (assoc module :fns [child schema signature])
          result (parse mixed)
          id #(ids/fn-id module-path %)
          owners (into {} (map (juxt :id identity)) (filter #(= :fn (:kind %)) (:records result)))]
      (let [projected (-> child
                          (assoc :bind {:value [:project [:person]]} :configure {[:value] {:type :profile}})
                          (assoc-in [:input :person] {:type {:label :text :scores [:list :int]} :required false :description nil}))
            parsed (parse (assoc mixed :fns [projected signature schema]))
            alias-id (ids/slot-id (id :view) :person)
            records (into {} (map (juxt :id identity)) (:records parsed))]
        (is (= (id :profile) (get-in records [alias-id :type-fn-id])))
        (is (= (ids/slot-id (id :lookup) :value) (get-in records [alias-id :source-slot-id])))
        (is (thrown? clojure.lang.ExceptionInfo
              (parse (assoc-in mixed [:fns 0] (assoc-in projected [:input :person :type] :int))))))
      (is (= [(id :lookup)] (:parent-ids (owners (id :view)))))
      (is (= module-id (:namespace-id (owners (id :profile)))))
      (is (nil? (:input-type-fn-id (owners (id :profile)))))
      (is (uuid? (:input-type-fn-id (owners (id :lookup)))))
      (doseq [invalid [(assoc schema :args {}) (assoc schema :parent :root)
                       (assoc schema :bind {}) (assoc signature :args {})]]
        (is (thrown? clojure.lang.ExceptionInfo (parse (assoc module :fns [invalid]))))))
    (is (= [root] (get-in rows [source :parent-ids])))
    (is (= 2 (count (filter #(= :fn-slot (:kind %)) records))))
    (doseq [changed [(assoc-in module [:fns 0 :input :value :type] :int)
                     (assoc-in module [:fns 1 :parent] :other)
                     (assoc-in module [:fns 1 :args] {})
                     (assoc-in module [:fns 1 :name] :consumer)
                     (update module :fns pop)]]
      (is (thrown? clojure.lang.ExceptionInfo (parse changed))))))


(deftest fresh-scopes-follow-inherited-reference-edges
  (let [base (graph)
        dependencies (frozen (assoc base :input-binding [(second (:input-binding base))]))
        input {:value {:type :text :required true}}
        child (ids/fn-id module-path :child)
        entry {:name :child :parent :consumer :input input :bind {[:value :value] [:value "Ada"]}}
        parse (fn [deps d]
                (let [text (pr-str {:input-format 2 :namespace module-path :fns [d]})]
                  (installed-module/parse-derived deps {:consumer consumer}
                                                  (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                  {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})))
        parsed (parse dependencies entry)
        [row] (filter #(= :input-binding (:kind %)) (:records parsed))]
    (let [policy (assoc entry :bind {} :configure {[:value :value] {:type :text :description "Help"}})
          field-row (first (filter #(= :input-binding (:kind %)) (:records (parse dependencies policy))))]
      (is (= (:id row) (:id field-row)))
      (is (= [[link] [field] nil "Help" (ids/primitive-fn-id :text)]
             ((juxt :scope-path :target-path :expression-kind :description :type-override-fn-id) field-row)))
      (is (thrown? clojure.lang.ExceptionInfo (parse dependencies (assoc policy :configure {[:value :missing] {:type :text}}))))
      (is (thrown? clojure.lang.ExceptionInfo (parse dependencies (assoc policy :bind (:bind entry))))))
    (let [writer (ids/binding-id child field)
          private :captured
          capture (fn [label]
                    (-> entry
                        (assoc-in [:input label] {:type :text :required false})
                        (assoc :bind {label [:value "Ada"] [:value :value] [:project [label]]})))
          rows (into {} (map (juxt :id identity)) (:records (parse dependencies (capture private))))
          slot (migration/derived-id :lexical-field writer)
          reader (migration/derived-id :lexical-read writer [link] [field])]
      (is (= [slot] (get-in rows [writer :target-path])))
      (is (= [slot] (get-in rows [reader :projection-path])))
      (is (= slot (get-in rows [(migration/derived-id :lexical-member writer) :slot-id])))
      (doseq [label [:renamed (keyword (str "$lexical-" (random-uuid)))]]
        (let [renamed (:records (parse dependencies (capture label)))]
          (is (= [slot] (:target-path (first (filter #(= writer (:id %)) renamed)))))))
      (is (thrown? clojure.lang.ExceptionInfo (parse dependencies (assoc-in (capture private) [:bind [:value :unknown]] [:project [private]])))))
    (is (= [child [link] [field] "Ada"] ((juxt :fn-id :scope-path :target-path :value) row)))
    (is (= (reduce ids/binding-id child [link field]) (:id row)))
    (is (thrown? clojure.lang.ExceptionInfo (parse (frozen base) entry)))
    (is (thrown? clojure.lang.ExceptionInfo (parse (assoc dependencies :bindings {}) entry)))
    (is (thrown? clojure.lang.ExceptionInfo (parse dependencies (assoc entry :bind {[:value :unknown] [:value "Ada"]}))))))


(deftest fresh-scopes-project-a-unique-local-record
  (let [base (graph)
        dependencies (frozen (-> base (assoc :input-binding [(second (:input-binding base))])
                                 (assoc-in [:slot 0 :type-fn-id] (ids/primitive-fn-id :any))))
        label {:name :label :type {:text :text}}
        labels {:name :labels :list :label}
        schema {:name :profile :type {:labels :labels}}
        entry {:name :child :parent :consumer
               :input {:value {:type :any :required true}
                       :person {:type {:labels [:list {:text :text}]} :required true}}
               :bind {[:value :value] [:project [:person]]}}
        parse (fn [defs]
                (let [text (pr-str (wire/encode-unreadable-kws {:input-format 2 :namespace module-path :fns (into defs [labels label])}))]
                  (installed-module/parse-derived dependencies {:consumer consumer}
                                                  (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                  {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})))
        child (ids/fn-id module-path :child)
        slot (ids/slot-id child :person)
        records (into {} (map (juxt :id identity)) (:records (parse [entry schema])))
        row (records (migration/derived-id :inherited-reader child [link] [field]))]
    (is (= [[link] [field] [] [slot]] ((juxt :scope-path :target-path :projection-scope-path :projection-path) row)))
    (is (= (ids/fn-id module-path :profile) (get-in records [slot :type-fn-id])))
    (is (= 1 (get-in records [(ids/fn-slot-id (get-in records [child :input-type-fn-id]) slot) :position])))
    (testing "a child can supply its parent's projected field through one verified private writer"
      (let [owner (ids/fn-id module-path :component)
            getter {:name :lookup :input {:arg :text} :return-type :profile}
            argument (ids/slot-id (ids/fn-id module-path :lookup) :arg)
            writer (ids/binding-id owner field)
            component (fn [private]
                        {:name :component :parent :child
                         :input {:value {:type :any :required true}
                                 :arg {:type :text :required true :description nil}
                                 :person (get-in entry [:input :person])
                                 private {:type (get-in entry [:input :person :type]) :required false}}
                         :bind {private [:ref (keyword module-path "lookup")]
                                :person [:project [private]]
                                [private :arg] [:project [:arg]]}})
            load-component #(parse [(component %) entry schema getter])
            bindings (into {} (map (juxt :id identity)) (:records (load-component :selected)))]
        (is (= [(migration/derived-id :lexical-field writer)] (get-in bindings [writer :target-path])))
        (is (= [argument] (get-in bindings [(migration/derived-id :lexical-read writer [writer] [argument]) :projection-path])))
        (is (= [slot] (get-in bindings [(migration/derived-id :lexical-read writer [link] [field]) :projection-path])))
        (is (thrown? clojure.lang.ExceptionInfo (parse [(assoc-in (component :selected) [:bind [:selected :arg]] [:project [:person]]) entry schema getter])))))
    (is (thrown? clojure.lang.ExceptionInfo (parse [entry schema (assoc schema :name :duplicate)])))
    (is (thrown? clojure.lang.ExceptionInfo (parse [entry])))))


(deftest source-entry-resolves-private-dependencies-without-exporting-them
  (let [primitive (ids/primitive-fn-id :text)
        dependencies (frozen (-> (graph)
                                 (update :fn #(vector (first %) (last %) {:id primitive :name "text"}))
                                 (assoc :input-binding [])))
        input {:value {:type :text :required true}}
        text (pr-str (wire/encode-unreadable-kws {:input-format 2 :namespace module-path
                                                  :fns [{:name :consumer :parent :root :return-type :text :input input :bind {:value [:ref (keyword module-path "source")]}}]
                                                  :private-fns [{:name :source :parent :root :input input :bind {:value [:value "Ada"]}}]}))
        load-source #(installed-module/load-derived % {:root root}
                                                    (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                    {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})
        loaded (load-source dependencies)
        entry ((:resolve loaded) :consumer)]
    (let [base (update dependencies :fns dissoc primitive)
          lookup (fn [id] (is (= primitive id)) {:fns {id {:id id :name "text"}}})
          pin {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)}
          payload (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
          reread #(installed-module/load-derived base {:root root} payload pin %)]
      (is (= "Ada" (get-in ((:resolve (reread lookup)) :consumer) [:context :bindings source-binding :value])))
      (is (thrown? clojure.lang.ExceptionInfo (reread (constantly {}))))
      (is (thrown? clojure.lang.ExceptionInfo
            (reread #(assoc-in (lookup %) [:fns root] {:id root :name "collision"})))))
    (is (= {:consumer consumer} (:public loaded)))
    (is (= consumer (:fn-id entry)))
    (is (= source (get-in entry [:context :bindings link :ref-fn-id])))
    (is (= "Ada" (get-in entry [:context :bindings source-binding :value])))
    (is (thrown? clojure.lang.ExceptionInfo ((:resolve loaded) :source)))
    (is (thrown? clojure.lang.ExceptionInfo (load-source (assoc-in dependencies [:bindings link] {:id link :fn-id root}))))
    (is (thrown? clojure.lang.ExceptionInfo
          ((:resolve (load-source (update dependencies :fns dissoc primitive))) :consumer)))))


(deftest fresh-list-contributions-use-the-parent-chain
  (let [dependencies (frozen (-> (graph)
                                 (update :fn #(vector (first %) (last %)))
                                 (assoc-in [:slot 0 :type-fn-id] (ids/primitive-fn-id :sequence))
                                 (assoc :input-binding [])))
        contribution (fn [label parent tail n]
                       {:name label :parent parent :input {:value {:type :sequence :required true}}
                        :bind {:value [:list-builder {:tail tail :items [[:value n]]}]}})
        definitions [(contribution :consumer :source :closed 2) (contribution :source :root :append-only 1)]
        parse (fn [defs]
                (let [text (pr-str {:input-format 2 :namespace module-path :fns defs})]
                  (installed-module/parse-derived dependencies {:root root}
                                                  (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                  {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})))
        rows (into {} (map (juxt :id identity)) (:records (parse definitions)))]
    (is (= [source-binding] (get-in rows [link :scope-path])))
    (is (= [(:tail-id (builder/origin source field))] (get-in rows [link :target-path])))
    (is (thrown? clojure.lang.ExceptionInfo (parse (conj definitions (contribution :late :consumer :open 3)))))))


(deftest derived-sequence-declares-its-own-list-constructor
  (doseq [[schema element] [[:sequence :any] [[:list :numeric] :numeric]]]
    (let [dependencies (frozen (-> (graph)
                                   (update :fn #(vector (first %) (last %)))
                                   (assoc-in [:slot 0 :type-fn-id] (ids/primitive-fn-id :sequence))
                                   (assoc :input-binding [])))
          text (pr-str {:input-format 2 :namespace module-path
                        :fns [{:name :source :parent :root :input {:value {:type schema :required true}}
                               :bind {:value [:list-builder {:tail :append-only :items [[:value 1] [:value 2]]}]}}]})
          parsed (installed-module/parse-derived dependencies {:root root}
                                                 (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                 {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})
          rows (into {} (map (juxt :id identity)) (:records parsed))
          builder-id (:builder-id (builder/origin source field))]
      (is (= builder-id (get-in rows [source-binding :ref-fn-id])))
      (is (= (pr-str [:list element]) (get-in rows [builder-id :constraint 6])))
      (is (= (ids/primitive-fn-id element) (get-in rows [(ids/slot-id builder-id :item-0) :type-fn-id])))
      (is (= (str source-binding) (get-in rows [builder-id :constraint 7])))
      (is (= [1 2] (mapv #(get-in rows [(ids/binding-list-item-id source-binding %) :value]) [0 1]))))))


(deftest derived-list-projections-keep-independent-field-identities
  (let [dependencies (frozen (-> (graph)
                                 (update :fn #(vector (first %) (last %)))
                                 (assoc-in [:slot 0 :type-fn-id] (ids/primitive-fn-id :sequence))
                                 (assoc :input-binding [])))
        text (pr-str {:input-format 2 :namespace module-path
                      :fns [{:name :source :parent :root
                             :input {:value {:type :sequence :required true}
                                     :arg {:type :any :required false :description nil}}
                             :bind {:value [:list-builder {:tail :append-only :items [[:project [:arg]] [:value 2]]}]}}]})
        parsed (installed-module/parse-derived dependencies {:root root}
                                               (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                               {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})
        rows (into {} (map (juxt :id identity)) (:records parsed))
        arg (ids/slot-id source :arg)]
    (is (= (ids/primitive-fn-id :any) (get-in rows [arg :type-fn-id])))
    (is (nil? (get-in rows [arg :source-slot-id])))
    (is (= [arg] (get-in rows [(ids/binding-list-item-id source-binding 0) :projection-path])))))


(deftest list-alias-order-is-independent-of-item-order-and-annotations
  (let [dependencies (frozen (-> (graph)
                                 (update :fn #(vector (first %) (last %)))
                                 (assoc-in [:slot 0 :type-fn-id] (ids/primitive-fn-id :sequence))
                                 (assoc :input-binding [])))
        spec {:type :any :required false :description nil}
        input {:value {:type :sequence :required true} :defaults spec :existing spec}
        items [[:project [:defaults] {:description "Fallback"}] [:project [:existing] {:description "Override"}]]
        read-slots (fn [items]
                     (let [text (pr-str {:input-format 2 :namespace module-path
                                         :fns [{:name :source :parent :root :input input
                                                :bind {:value [:list-builder {:tail :append-only :items items}]}}]})
                           result (installed-module/parse-derived dependencies {:root root}
                                                                  (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                                  {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})]
                       (mapv :slot-id (get-in result [:definitions 0 :origin-ledger :alias-memberships]))))]
    (is (= [(ids/slot-id source :existing) (ids/slot-id source :defaults)]
           (read-slots items) (read-slots (vec (reverse items)))))))


(deftest narrowing-a-free-inherited-field-retains-the-source-slot
  (let [dependencies (frozen (-> (graph)
                                 (update :fn #(vector (first %) (last %)))
                                 (assoc-in [:slot 0 :type-fn-id] (ids/primitive-fn-id :any))
                                 (assoc :input-binding [])))
        definition {:name :source :parent :root :input {:value {:type :keyword :description nil :required true}} :bind {}}
        parse (fn [d]
                (let [text (pr-str {:input-format 2 :namespace module-path :fns [d]})]
                  (installed-module/parse-derived dependencies {:root root}
                                                  (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                  {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})))
        rows (into {} (map (juxt :id identity)) (:records (parse definition)))
        local (ids/slot-id source :value)]
    (is (= field (get-in rows [local :source-slot-id])))
    (is (= (ids/primitive-fn-id :keyword) (get-in rows [local :type-fn-id])))
    (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in definition [:input :value :required] false))))
    (is (thrown? clojure.lang.ExceptionInfo (parse (assoc-in definition [:bind :value] [:value :ok]))))))


(deftest derived-alias-preserves-field-origin-and-explicit-purity
  (let [dependencies (frozen (-> (graph)
                                 (update :fn #(vector (first %) (last %)))
                                 (assoc :input-binding [])))
        text (pr-str {:input-format 2 :namespace module-path
                      :fns [{:name :source :parent :root :expects-effects #{}
                             :input {:value {:type :text :required true}
                                     :arg {:type :text :required false :description nil}}
                             :bind {:value [:project [:arg]]}}]})
        parsed (installed-module/parse-derived dependencies {:root root}
                                               (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                               {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})
        rows (into {} (map (juxt :id identity)) (:records parsed))
        alias-id (ids/slot-id source :arg)]
    (is (= [] (get-in rows [source :expects-effects])))
    (let [[origin] (get-in parsed [:definitions 0 :origin-ledger :alias-memberships])
          copied (migration/input-membership-record {:id source} origin)]
      (is (= (ids/fn-slot-id source alias-id) (:id origin)))
      (is (not (contains? rows (:id origin))))
      (is (= copied (rows (:id copied)))))
    (is (= field (get-in rows [alias-id :source-slot-id])))
    (is (= [alias-id] (get-in rows [source-binding :projection-path])))))


(deftest derived-list-retains-its-precise-element-schema
  (let [base (graph)
        parent-member (get-in base [:fn-slot 0 :id])
        seq-id (ids/primitive-fn-id :sequence)
        value [:list :text]
        entry [(str field) (str seq-id) (str parent-member) 0 value]
        dependencies (frozen (-> base
                                 (update :fn #(vector (first %) (last %)))
                                 (assoc-in [:fn 1 :constraint] [:graphden.input/field-types-v1 [entry]])
                                 (assoc-in [:slot 0 :type-fn-id] seq-id)
                                 (assoc :input-binding [])))
        text (pr-str {:input-format 2 :namespace module-path
                      :fns [{:name :source :parent :root :input {:value {:type value :required true}} :bind {}}
                            {:name :consumer :parent :source
                             :input {:value {:type value :required true}
                                     :values {:type value :required false :description nil}}
                             :bind {:value [:project [:values]]}}]})
        parsed (installed-module/parse-derived dependencies {:root root}
                                               (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                               {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})
        rows (group-by :kind (:records parsed))
        id (:id (first (:fn-slot rows)))
        input (some :constraint (:fn rows))]
    (let [domains (second (last (keep :constraint (:fn rows))))]
      (is (= #{(str field) (str (ids/slot-id consumer :values))} (set (map first domains))))
      (is (= [value value] (mapv last domains))))
    (is (uuid? id))
    (is (not= parent-member id))
    (is (= [:graphden.input/field-types-v1 [(assoc entry 2 (str id))]] input))))


(deftest derived-local-parents-are-order-independent-and-preserve-occupancy
  (let [dependencies (frozen (-> (graph)
                                 (update :fn #(vector (first %) (last %)))
                                 (assoc-in [:fn-slot 0] (migration/input-membership-record
                                                          {:id root} (member root field 0)))
                                 (assoc :input-binding [])))
        input {:value {:type :text :required true}}
        child {:name :consumer :parent :source :input input :bind {}}
        parent {:name :source :parent :root :input input :bind {:value [:value "Ada"]}}
        parse (fn [defs]
                (let [text (pr-str {:input-format 2 :namespace module-path :fns defs})]
                  (installed-module/parse-derived dependencies {:root root}
                                                  (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                  {:namespace-id module-id :namespace module-path :sha256 (ids/digest-hex "SHA-256" text)})))
        rows (into {} (map (juxt :id identity)) (:records (parse [child parent])))]
    (is (= [source] (get-in rows [consumer :parent-ids])))
    (is (= (set (vals rows)) (set (:records (parse [parent child])))))
    (is (thrown? clojure.lang.ExceptionInfo (parse [child (assoc parent :parent :consumer)])))
    (is (thrown? clojure.lang.ExceptionInfo (parse [(assoc child :bind (:bind parent)) parent])))))


(deftest private-callback-argument-requires-the-actual-carrier
  (let [writer (random-uuid)
        carrier (migration/derived-id :callback-envelope-input source writer)
        slot (migration/derived-id :callback-envelope-field source writer)
        context {:owner source :callback {:writer writer :local-bindings [link]}
                 :fields {slot {:name "arg"}} :members {carrier [{:fn-id carrier :slot-id slot}]}}
        row {:id link :projection-path [slot] :projection-scope-path []}
        carrier? #(#'codec/callback-argument? % row)]
    (is (carrier? context))
    (doseq [changed [(assoc context :owner root) (assoc context :members {})
                     (assoc-in context [:callback :local-bindings] [])
                     (assoc-in context [:contract :fields] [{:name :$callback-arg}])]]
      (is (not (carrier? changed))))))


(deftest scoped-list-input-replays-the-original-positions
  (let [origin (builder/origin source field)
        edge (:binding-id origin)
        slot (random-uuid)
        form [:list-builder {:tail :append-only :items [[:ref :target]]}]
        names {:target root}
        descriptor {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        fragment (merge origin (builder/parse-fragment edge form names source) {:explicit-binding? true})
        records (lists/retarget-edge (lists/materialize-chain [fragment] descriptor {}) source edge field slot)
        certificate {:row {:id edge :ref-fn-id (:builder-id origin) :target-path [slot]}
                     :scoped-list {:field descriptor :active-target slot :target-id field :form form :records records :type-names {}}}
        parse #(#'scoped/scoped-list-records {:fn-id source :name->id names ::scoped/installed-contract identity} % [:page :head] form)]
    (is (= (dec (count records)) (count (parse certificate))))
    (doseq [changed [(assoc-in certificate [:row :target-path] [field])
                     (assoc-in certificate [:scoped-list :records 0 :id] (random-uuid))
                     (assoc-in certificate [:scoped-list :form 1 :items] [])]]
      (is (thrown? clojure.lang.ExceptionInfo (parse changed))))))


(defn- module-file
  [form]
  (let [text (pr-str (wire/encode-unreadable-kws form))]
    {:path "demo/fns.edn"
     :payload (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
     :admission {:sha256 (ids/digest-hex "SHA-256" text) :generated-ids []}}))


(deftest cold-layout-links-only-pinned-source-expressions
  (let [base (frozen (graph))
        body #(dissoc (codec/checked-body base paths %) :namespace)
        module {:namespace module-path :input-format 2 :fns (mapv body [source consumer])}
        entry (module-file module)
        files {(:path entry) (:payload entry)}
        physical (layout/capture base paths)
        {:keys [payload sha256]} (layout/pack base paths [entry])
        loaded (layout/load-pinned payload sha256 files)]
    (is (nil? (get-in physical [:locations source-binding :value])))
    (is (nil? (get-in physical [:locations link :ref-fn-id])))
    (is (= (:bindings base) (:bindings loaded)))
    (doseq [changed [(assoc-in physical [:declarations :bindings] (:bindings base))
                     (assoc-in physical [:locations link :ref-fn-id] source)
                     (assoc-in physical [:locations link :id] source-binding)]]
      (is (thrown? clojure.lang.ExceptionInfo (layout/link changed [entry]))))
    (doseq [entries [[] [entry entry] [(module-file (update module :fns pop))]]]
      (is (thrown? clojure.lang.ExceptionInfo (layout/link physical entries))))
    (is (thrown? clojure.lang.ExceptionInfo (layout/load-pinned payload "wrong" files)))
    (is (thrown? clojure.lang.ExceptionInfo (layout/load-pinned payload sha256 {})))
    (let [changed (module-file (assoc-in module [:fns 0 :bind :value] [:value "Bea"]))
          altered {(:path changed) (:payload changed)}
          repacked (layout/pack base paths [changed])]
      (is (= "Bea" (get-in (layout/link physical [changed]) [:bindings source-binding :value])))
      (is (thrown? clojure.lang.ExceptionInfo (layout/load-pinned payload sha256 altered)))
      (is (thrown? clojure.lang.ExceptionInfo
            (layout/load-pinned (:payload repacked) (:sha256 repacked) altered))))))


(deftest root-label-identifies-a-specific-scoped-reader
  (let [label {:id (random-uuid) :fn-id consumer :scope-path [link] :target-path [field]
               :public-name "display" :public-root true :value-present false}
        snapshot (frozen (update (graph) :input-binding #(conj (subvec % 1) label)))
        body (codec/checked-body snapshot paths consumer)
        read-body (codec/installed-body-reader snapshot paths)
        records (:records (read-body consumer body))]
    (is (= {[:value :value] :display} (:public-names body)))
    (is (= [label] (mapv #(dissoc % :kind) (filter :public-root records))))
    (doseq [changed [(dissoc body :public-names)
                     (assoc body :public-names {:value :display})
                     (assoc body :public-names {[:other :value] :display})]]
      (is (thrown? clojure.lang.ExceptionInfo (read-body consumer changed))))))


(deftest shared-public-readers-are-local-to-the-exposed-call
  (let [other (ids/slot-id consumer :other)
        input (migration/input-type-record {:id consumer})
        ref-id (ids/binding-id consumer other)
        label {:id (random-uuid) :fn-id consumer :scope-path [link] :target-path [field]
               :public-name "display" :public-root true :value-present false}
        reader {:id (random-uuid) :fn-id consumer :scope-path [ref-id] :target-path [field]
                :expression-kind "projection" :projection-scope-path [link] :projection-path [field]
                :public-root true :value-present false}
        data (-> (graph)
                 (assoc-in [:fn 2 :input-type-fn-id] (:id input))
                 (assoc-in [:fn 1 :return-type-fn-id] (ids/primitive-fn-id :text))
                 (update :fn conj input)
                 (update :slot conj {:id other :name "other" :type-fn-id (ids/primitive-fn-id :text) :required true})
                 (update :fn-slot conj (member (:id input) other 0))
                 (update :input-binding #(conj (subvec % 1) label reader
                                               (assoc (second %) :id ref-id :target-path [other]))))
        snapshot (frozen data)
        body (codec/checked-body snapshot paths consumer)
        read-body (codec/installed-body-reader snapshot paths)
        records (:records (read-body consumer body))]
    (is (= {[:value :value] :display [:other :value] [:project [:value :value]]} (:public-names body)))
    (let [definition #(dissoc (codec/checked-body snapshot paths %) :namespace)
          module {:namespace module-path :input-format 2 :fns (mapv definition [source consumer])}
          physical (layout/capture snapshot paths)
          load-file! #(layout/link physical [(module-file %)])]
      (is (= (:bindings snapshot) (:bindings (load-file! module))))
      (doseq [changed [(update-in module [:fns 1 :public-names] dissoc [:other :value])
                       (assoc-in module [:fns 1 :public-names [:other :value]] [:project [:other :value]])]]
        (is (thrown? clojure.lang.ExceptionInfo (load-file! changed)))))
    (is (= #{label reader} (set (map #(dissoc % :kind) (filter :public-root records)))))
    (is (= snapshot (inputs/validate-view! snapshot)))
    (is (thrown? clojure.lang.ExceptionInfo (inputs/validate-view! (update snapshot :bindings dissoc (:id label)))))
    (is (thrown? clojure.lang.ExceptionInfo
          (read-body consumer (assoc-in body [:public-names [:other :value]] [:project [:other :value]]))))
    (let [analyze #(analysis/analyze-input snapshot consumer {:scope %})]
      (is (= #{(:id reader) (:id label)} (set (map :id (:scoped-rows (analyze [consumer []]))))))
      (is (empty? (:scoped-rows (analyze [(random-uuid) [(random-uuid)]])))))))


(deftest nested-use-preserves-only-the-enclosing-public-readers
  (let [data (graph)
        snapshot (frozen data)
        reader {:id (random-uuid) :scope-path [link] :target-path [field]
                :projection-scope-path [(random-uuid)] :projection-path [field]
                :expression-kind "projection" :public-root true :value-present false}
        local (assoc reader :fn-id consumer)
        inherited (assoc reader :id (random-uuid) :fn-id root)
        regular (dissoc (assoc reader :id (random-uuid) :fn-id consumer) :public-root)
        ctx (assoc snapshot :owner consumer
                   :by-owner (group-by :fn-id (into (:input-binding data) [local inherited regular])))
        step (fn [prefix enclosing]
               (let [context (assoc ctx :owner (if (seq prefix) (random-uuid) consumer))
                     context (assoc context :contract (#'codec/call-contract context consumer [field]))]
                 (last (#'codec/checked-step context [consumer [] enclosing] prefix link))))]
    (is (= [(:id local) (:id regular)] (mapv :id (step [] []))))
    (let [outer (assoc reader :id (random-uuid) :fn-id (random-uuid))]
      (is (= [(:id outer) (:id regular)] (mapv :id (step [(random-uuid)] [outer])))))))


(deftest shared-public-reader-can-use-a-distinct-field-of-another-call
  (let [other (ids/slot-id consumer :other)
        input (migration/input-type-record {:id consumer})
        ref-id (ids/binding-id consumer other)
        second-source (ids/fn-id module-path :second-source)
        second-input (migration/input-type-record {:id second-source})
        key-id (ids/slot-id second-source :key)
        label {:id (random-uuid) :fn-id consumer :scope-path [link] :target-path [field]
               :public-name "display" :public-root true :value-present false}
        reader {:id (random-uuid) :fn-id consumer :scope-path [ref-id] :target-path [key-id]
                :expression-kind "projection" :projection-scope-path [link] :projection-path [field]
                :public-root true :value-present false}
        text (ids/primitive-fn-id :text)
        data (-> (graph)
                 (assoc-in [:fn 2 :input-type-fn-id] (:id input))
                 (assoc-in [:fn 1 :return-type-fn-id] text)
                 (update :fn conj input second-input
                         {:id second-source :namespace-id module-id :name "second-source" :parent-ids []
                          :input-type-fn-id (:id second-input) :return-type-fn-id text})
                 (update :slot conj {:id other :name "other" :type-fn-id text :required true}
                         {:id key-id :name "key" :type-fn-id text :required true})
                 (update :fn-slot conj (member (:id input) other 0) (member (:id second-input) key-id 0))
                 (update :input-binding #(conj (subvec % 1) label reader
                                               (assoc (second %) :id ref-id :target-path [other] :ref-fn-id second-source))))
        snapshot (frozen data)
        body (codec/checked-body snapshot paths consumer)
        read-body (codec/installed-body-reader snapshot paths)
        records (:records (read-body consumer body))
        analyze #(analysis/analyze-input snapshot consumer {:scope %})]
    (is (= {[:value :value] :display [:other :key] [:project [:value :value]]} (:public-names body)))
    (is (= #{label reader} (set (map #(dissoc % :kind) (filter :public-root records)))))
    (is (= snapshot (inputs/validate-view! snapshot)))
    (is (= #{(:id reader) (:id label)} (set (map :id (:scoped-rows (analyze [consumer []]))))))
    (is (empty? (:scoped-rows (analyze [(random-uuid) [(random-uuid)]]))))
    (doseq [path [[key-id] [field field] []]]
      (is (thrown? clojure.lang.ExceptionInfo
            (inputs/validate-view! (assoc-in snapshot [:bindings (:id reader) :projection-path] path)))))))


(deftest parent-refusal-is-an-author-error
  (let [id (ids/fn-id "app" :private-parent)
        input (random-uuid)
        module-spec {:namespace "example" :fns [{:name :child :parent :app/private-parent :bind {}}]}
        attempt (errors/wrap-error-boundary
                  (fn [registry]
                    (let [ctx {:base-fns (with-meta {} {::owned/primitive-input-types registry})}]
                      (#'structured/parse-module ctx nil module-spec))))]
    (with-redefs [view/collect-roots (constantly {:fns {}})]
      (let [missing (attempt {})
            unavailable (attempt {id input})
            body (json/parse-string (:body unavailable) true)]
        (is (= 400 (:status missing) (:status unavailable)))
        (is (= (:body missing) (:body unavailable)))
        (is (= "validation-error/structured-parent" (:error body)))
        (is (re-find #"installed parent" (:message body)))
        (is (not (re-find #"private-parent" (:body unavailable))))))))


(deftest direct-alias-can-preserve-an-unconstrained-generic-input
  (let [domain '[:union :null [:list a]]
        field-id (random-uuid)
        physical (random-uuid)
        resolve-row (fn [t]
                      (first (#'installed-module/alias-fields
                              {} (ids/primitive-fn-ids) source
                              {:input {:items {:type :any :required false :description nil}}
                               :bind {:coll [:project [:items]]}}
                              {:fields [{:name :coll :id field-id :type t :type-id physical}]})))
        row (resolve-row domain)]
    (is (= (ids/primitive-fn-id :any) (:type-fn-id row)))
    (is (= field-id (:source-slot-id row)))
    (is (= physical (:type-fn-id (resolve-row :text))))
    (is (= physical (:type-fn-id (resolve-row '[:secret a]))))
    (is (= physical (:type-fn-id (resolve-row '[:fn {:item a} a]))))))
