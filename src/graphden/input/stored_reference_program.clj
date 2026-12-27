(ns graphden.input.stored-reference-program
  "Prepare a checked reference count at equivalent CRUD callback occurrences."
  (:require
    [clojure.set :as set]
    [graphden.executor.runtime :as executor]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.callback-storage :as callback-storage]
    [graphden.input.capture :as capture]
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.runtime :as input]
    [graphden.packages.records.ids :as ids]))


(def ^:private handler (ids/fn-id "web.crud" :delete-entity-handler))
(def ^:private total (ids/fn-id "web.crud" :_delete-fn-refs-total))
(def ^:private process (ids/fn-id "web.crud" :process-delete-entity))
(def ^:private parse-delete (ids/fn-id "web.crud" :_delete-parsed))
(def ^:private handler-field (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler))
(def ^:private branch-default (ids/slot-id (ids/fn-id "core.collections" :get) :default))
(def ^:private numeric (ids/primitive-fn-id :numeric))
(def ^:private any-id (ids/primitive-fn-id :any))
(def ^:private domain [:map :any :any])
(def ^:private callback-type [:fn {:arg [:map :any :any]} :numeric :any :unknown])
(def ^:private pg-query (ids/fn-id "storage.pg" :pg-query))


(def ^:private reference-reads
  {pg-query [:hsql]
   (ids/fn-id "storage.pg" :storage-query-identities) [:entity-type :where]})


(def ^:private other-read-native-ids
  #{(ids/fn-id "storage.pg" :decode-row) (ids/fn-id "storage.branches" :current-branch-id)})


(defn- check!
  [proved? stage data]
  (when-not proved?
    (throw (ex-info "Cannot reuse the stored reference count" (assoc data :type ::unproved-program :stage stage)))))


(defn- path-prefix?
  [prefix path]
  (and (vector? path) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- slot
  [id name type]
  {:id id :name name :type-fn-id type :required true})


(defn- add-input
  [ctx record fields]
  (-> ctx
      (assoc-in [:fns record] {:id record :parent-ids []})
      (update :fields into (map (juxt :id identity) fields))
      (assoc-in [:members record]
                (mapv (fn [position field]
                        {:id (ids/fn-slot-id record (:id field)) :slot-id (:id field)
                         :fn-id record :position position}) (range) fields))))


(defn- abi
  [id label args impl effects]
  {:impl impl :signature {:fn-id id :name (keyword label) :args args :return :numeric
                          :execution #{:jvm-server} :effects effects}})


(defn- forwarded-parsed
  "A reference count can receive parsed through a process-level projection.
   Remove it only when the selector at that exact site already carries the
   same parsed source. The child receives that source as a lazy capture."
  [bindings via source forwarded removed]
  (into #{}
        (keep (fn [[id projection]]
                (when (removed id)
                  (let [row (bindings projection)
                        choice (bindings id)
                        fallback (bindings (callback-storage/operand-id id :fallback))]
                    (when (and choice (= process (:fn-id row))
                               (= [source] (callback-map/forwarding-source row))
                               (= [handler callback-map/selector-id (into [via] (:scope-path row)) (:target-path row)]
                                  (mapv choice [:fn-id :ref-fn-id :scope-path :target-path]))
                               fallback (callback-map/exact-projection-fallback? [via] [source] fallback))
                      projection)))))
        forwarded))


(defn- source-proof
  [{:keys [fns bindings members fields]}]
  (let [[receipt & extras] (callback-map/entries (fns handler))
        [edge owner carrier locals forwarded] receipt
        [member & others] (members carrier)
        arg (:slot-id member)
        refs (into #{} (comp (filter #(= total (:ref-fn-id %))) (map :id)) (vals bindings))
        incoming (bindings edge)
        grouped (group-by (fn [{:keys [scope-path]}]
                            (when-let [index (first (keep-indexed (fn [i id] (when (refs id) i)) scope-path))]
                              (subvec scope-path 0 (inc index))))
                          (filter #(= handler (:fn-id %)) (vals bindings)))
        groups (dissoc grouped nil)
        first-links (set (map first (keys groups)))
        via (first first-links)
        externals (set (for [[prefix group] groups, row group
                             :let [path (:projection-scope-path row)]
                             :when (and (seq path) (not (path-prefix? prefix path)))]
                         [path (:projection-path row)]))
        default-address [[via] [branch-default]]
        default? (contains? externals default-address)
        [[_ [source]] & more] (seq (disj externals default-address))
        writers (filter #(and (= process (:fn-id %)) (= [] (:scope-path %))
                              (= [source] (:target-path %))) (vals bindings))
        removed (into #{} (mapcat #(map :id %)) (vals groups))
        parsed-links (forwarded-parsed bindings via source forwarded removed)]
    (check! (and (every? package-identity/known? [owner handler total process parse-delete])
                 receipt (empty? extras) member (empty? others) (= "arg" (:name (fields arg)))
                 (= [owner handler "ref" [handler-field]]
                    ((juxt :fn-id :ref-fn-id :expression-kind :target-path) incoming)))
            :receipt {:incoming incoming})
    (check! (and (< 1 (count groups))
                 (= refs (set (map peek (keys groups)))) (every? locals removed)
                 (= 1 (count first-links)) (= process (:ref-fn-id (bindings via))))
            :groups {:refs refs :counts (mapv count (vals groups)) :links first-links})
    (check! (and (empty? more) (= #{[[via] [source]]} (disj externals default-address))
                 (= 1 (count writers)) (= parse-delete (:ref-fn-id (first writers))))
            :external {:externals externals :writers (mapv :ref-fn-id writers)})
    (check! (and (not-any? #(some #{total} (:parent-ids %)) (vals fns))
                 (not-any? #(= total (:resolver-fn-id %)) (vals bindings))
                 (every? #(= "ref" (:expression-kind (bindings %))) refs)) :non-value-use {})
    (check! (not-any? (fn [row]
                        (and (not (removed (:id row))) (not (parsed-links (:id row)))
                             (or (some refs (:projection-scope-path row)) (some refs (:scope-path row)))))
                      (vals bindings)) :crossing-projection {})
    {:receipt receipt :groups groups :via via :source source :arg arg :parsed-links parsed-links :removed (into removed parsed-links)
     :default-id (when default? (random-uuid)) :parsed (random-uuid) :value (random-uuid) :holder (random-uuid) :body-edge (random-uuid)}))


(defn- rebase-bindings
  [{:keys [bindings] :as ctx} {:keys [receipt body-edge parsed source via arg parsed-links default-id]} prefix group]
  (let [[_ _ _ _ forwarded] receipt
        relative #(into [body-edge] (subvec % (count prefix)))
        selectors (filterv #(= callback-map/selector-id (:ref-fn-id %)) group)
        operand->port (into {} (for [r selectors port callback-storage/ports]
                                 [(callback-storage/operand-id (:id r) port) [(:id r) port]]))
        ids (into {} (for [{:keys [id target-path scope-path] :as r} group
                           :when (not (operand->port id))]
                       (let [selector? (= callback-map/selector-id (:ref-fn-id r))]
                         (check! (if selector?
                                   (and (callback-storage/encode-selector ctx handler receipt r)
                                        (= [arg] (callback-map/forwarding-source (bindings (callback-storage/operand-id id :envelope)))))
                                   (callback-map/original-capture? r)) :unproved-local {:id id :path scope-path})
                         [id (migration/derived-id (if selector? :callback-envelope-lookup
                                                       :callback-envelope-original-read)
                                                   handler (relative scope-path) target-path)])))
        rewrites (into ids (map (fn [[id [s port]]] [id (callback-storage/operand-id (ids s) port)])) operand->port)
        claims (into {} (keep (fn [[k v]] (when-not (parsed-links v) (when-let [new (ids k)] [new v])))) forwarded)
        rebased (mapv (fn [{:keys [id scope-path projection-scope-path projection-path] :as row}]
                        (let [[s port] (operand->port id)
                              path (if s (conj (relative (pop scope-path)) (ids s)) (relative scope-path))
                              r (assoc row :id (rewrites id) :scope-path path)]
                          (cond
                            (not (seq projection-scope-path)) r
                            (path-prefix? prefix projection-scope-path)
                            (assoc r :projection-scope-path (relative projection-scope-path))
                            :else
                            (do (check! (and (= port :fallback) (= [via] projection-scope-path)
                                             (or (= [source] projection-path)
                                                 (and default-id (= [branch-default] projection-path)))) :external-fallback {:id id})
                                (assoc r :projection-scope-path [] :projection-path [(if (= [source] projection-path) parsed default-id)])))))
                      group)]
    (check! (and (seq claims)
                 (= (count rewrites) (count group) (count (set (vals rewrites))))
                 (every? :id rebased)) :row-counts {:claims (count claims) :selectors (count selectors)})
    {:rows (into {} (map (juxt :id identity)) rebased) :claims claims}))


(defn- common-program
  [ctx {:keys [groups] :as proof}]
  (let [programs (mapv (fn [[prefix group]] (rebase-bindings ctx proof prefix group)) groups)
        shape (fn [{:keys [rows claims]}]
                [claims (update-vals rows #(dissoc % :author-id :author-label :created-at :updated-at))])]
    (check! (apply = (map shape programs)) :nonidentical-programs {})
    (first programs)))


(defn- capture-fields
  [fields {:keys [parsed default-id]}]
  (cond-> (conj fields (slot parsed "parsed" any-id))
    default-id (conj (slot default-id "branch-default" any-id))))


(defn- capture-args
  [args {:keys [default-id]}]
  (cond-> (assoc args :parsed :any)
    default-id (assoc :branch-default :any)))


(defn- child-snapshot
  [{:keys [fns fields bindings] :as ctx} {:keys [holder arg value receipt body-edge] :as proof} {:keys [rows claims]}]
  ;; Keep the callback edge within the compiled snapshot. The reader consumes
  ;; the original envelope and one lazy lexical capture.
  (let [[edge _ carrier] receipt
        holder-in (random-uuid)
        child-in (random-uuid)
        fn-type (random-uuid)
        body (-> ctx
                 (add-input holder-in (capture-fields [(slot handler-field "handler" fn-type) (fields arg)] proof))
                 (add-input child-in (capture-fields [(slot value "value" numeric)] proof))
                 (assoc-in [:fns fn-type] {:id fn-type :parent-ids [] :constraint callback-type})
                 (assoc-in [:fns holder] {:id holder :name "prepared-total-holder" :parent-ids []
                                          :input-type-fn-id holder-in :return-type-fn-id numeric})
                 (assoc-in [:fns handler] {:id handler :name "prepared-total-reader" :parent-ids []
                                           :input-type-fn-id child-in :return-type-fn-id numeric
                                           :lambda-params (:lambda-params (fns handler))
                                           :constraint (callback-map/declaration edge holder carrier (set (keys rows)) claims)})
                 (assoc :bindings
                        (assoc (group-by :fn-id (vals bindings))
                               holder [{:id edge :fn-id holder :scope-path [] :target-path [handler-field]
                                        :expression-kind "ref" :ref-fn-id handler :value-present false}]
                               handler (conj (vec (vals rows))
                                             {:id body-edge :fn-id handler :scope-path [] :target-path [value]
                                              :expression-kind "ref" :ref-fn-id total :value-present false}))))]
    (view/collect-frozen holder body)))


(defn- child-implementations
  [trusted {:keys [holder] :as proof}]
  (assoc trusted
         holder (abi holder "prepared-total-holder"
                     (capture-args {:handler callback-type :arg domain} proof)
                     (fn [{:keys [arg] local-handler :handler} _] ((local-handler) (arg))) #{:db :raw-sql})
         handler (abi handler "prepared-total-reader"
                      (capture-args {:value :numeric} proof) (fn [{:keys [value]} _] (value)) #{})))


(defn- reference-select?
  [{:keys [select from where] :as query}]
  (when (and (= [:*] select) (= #{:select :from :where} (set (keys query)))
             (vector? where) (= 3 (count where)))
    (let [[op column value] where]
      (or (and (= [from op column] [:branch := :id]) (uuid? value))
          (and (contains? #{:fn-version :binding-version :binding-list-item-version} from)
               (= [op column] [:in :branch-id]) (sequential? value) (every? uuid? value))))))


(defn- with-reference-read-memo
  [trusted]
  ;; The three reference scans revisit identical read arguments from their
  ;; nested predicates. The memo exists only during this read-only count.
  (reduce-kv
    (fn [trusted id ports]
      (if-let [original (get-in trusted [id :impl])]
        (assoc-in trusted [id :impl]
                  (fn [thunks {::keys [read-memo] :as runtime}]
                    (if (and read-memo (identical? (:storage runtime) (:storage read-memo)))
                      (let [args (into {} (keep (fn [port]
                                                  (when (contains? thunks port)
                                                    [port (executor/resolve-arg thunks port)]))) ports)
                            fixed (into thunks (map (fn [[port value]] [port (executor/thunk (constantly value))])) args)
                            results (:results read-memo)
                            key [id args]]
                        (locking results
                          (if (and (capture/safe-value? args)
                                   (or (not= pg-query id) (reference-select? (:hsql args))))
                            (if-let [entry (find @results key)]
                              (val entry)
                              (let [rows (original fixed runtime)]
                                (vswap! results assoc key rows)
                                rows))
                            (do (vreset! results {})
                                (original fixed runtime)))))
                      (original thunks runtime))))
        trusted))
    trusted reference-reads))


(defn- replace-reference-count
  [{:keys [bindings fns fields] :as ctx} {:keys [receipt parsed source arg removed groups via default-id] :as proof}]
  (let [[edge owner carrier locals forwarded] receipt
        combined (random-uuid)
        projected (for [prefix (keys groups) [dest path src] (cond-> [[arg [] arg] [parsed [via] source]]
                                                               default-id (conj [default-id [via] branch-default]))]
                    {:id (random-uuid) :fn-id handler :scope-path prefix :target-path [dest]
                     :expression-kind "projection" :value-present false :projection-path [src]
                     :projection-scope-path path})
        claims (callback-map/declaration edge owner carrier (into (set/difference locals removed) (map :id) projected)
                                         (apply dissoc forwarded removed))
        kept (remove #(or (removed (:id %)) (= total (:fn-id %))) (vals bindings))]
    (-> ctx
        (add-input combined (capture-fields [(fields arg)] proof))
        (assoc-in [:fns handler :constraint] claims)
        (assoc-in [:fns total] (assoc (fns total) :parent-ids [] :input-type-fn-id combined :return-type-fn-id numeric))
        (assoc :bindings (into {} (map (juxt :id identity)) (concat kept projected)) :snapshot-id (random-uuid))
        context/build-context)))


(defn- prepare-program
  [frozen trusted compile-stored]
  (let [ctx (update frozen :bindings #(update-vals % rows/normalize))
        {:keys [holder receipt body-edge arg] :as proof} (source-proof ctx)
        program (common-program ctx proof)
        child (child-snapshot ctx proof program)
        native (with-reference-read-memo (child-implementations trusted proof))
        {:keys [analysis invoke]} (compile-stored child holder native [[holder []] [arg]])
        path [(first receipt) body-edge]
        signature (get-in analysis [:scopes path :signature])
        closure (get-in analysis [:closures [[holder []] [handler-field]]])
        stats {:size (count (:scopes analysis)) :inputs (get-in analysis [:scopes [] :signature :args])
               :signature (select-keys signature [:return :effects :call-time-effects :execution :args])
               :closure (select-keys closure [:captures :external-captures :parameters :raw-envelope-parameters])}
        read-only? (every? (fn [scope]
                             (let [{:keys [base-fn-id root-entry]} (:signature-source scope)]
                               (or (= #{} (:effects root-entry))
                                   (= holder base-fn-id)
                                   (contains? reference-reads base-fn-id)
                                   (contains? other-read-native-ids base-fn-id))))
                           (vals (:scopes analysis)))
        implementation (fn [thunks runtime]
                         (let [runtime (cond-> runtime read-only?
                                               (assoc ::read-memo {:storage (:storage runtime) :results (volatile! {})}))]
                           (invoke (input/record-view (update-vals thunks input/field-cell)) runtime)))]
    (check! (and (= :checked (:status analysis)) (= :numeric (:return signature))
                 (= (capture-args {:arg domain} proof) (:inputs stats))
                 (= #{} (:call-time-effects signature))
                 (= #{:db :raw-sql} (:effects signature))
                 (empty? (:args signature))
                 (= [:arg] (:parameters closure))
                 (= [:storage-query :request] (:raw-envelope-parameters closure))
                 (empty? (:external-captures closure))
                 (= (frequencies (map (fn [id] [[holder []] [id]]) (keep proof [:parsed :default-id])))
                    (frequencies (map :source (:captures closure)))))
            :child-contract stats)
    {:context (replace-reference-count ctx proof) :private-fields (into #{arg} (keep proof) [:parsed :default-id])
     :trusted (assoc trusted total
                     {:impl implementation
                      :signature (merge {:fn-id total :name :_delete-fn-refs-total
                                         :args (capture-args {:arg domain} proof)}
                                        (select-keys signature [:return :effects :call-time-effects :execution]))})}))


(defn prepare
  "Compile one copy of the archived reference count in the authorized snapshot.
   Each use retains the original callback envelope and lazy parsed request."
  [frozen owner trusted compile-stored]
  (when (and (contains? #{(ids/fn-id "app.routes" :entity-delete)
                          (ids/fn-id "app.routes" :entity-by-id)} owner)
             (package-identity/known? owner))
    (try
      (prepare-program frozen trusted compile-stored)
      (catch clojure.lang.ExceptionInfo error
        (let [type (:type (ex-data error))]
          (when-not (or (= ::unproved-program type)
                        (contains? #{"input" "types" "compile"} (some-> type namespace)))
            (throw error)))))))
