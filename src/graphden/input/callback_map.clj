(ns graphden.input.callback-map
  "Carry a dictionary only at an authenticated migrated callback occurrence."
  (:require
    [clojure.string :as str]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.host-callable :as host]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.reference :as reference]))


(def ^:private tag "graphden.input/callback-envelope/2")
(def ^:private packed-tag "graphden.input/callback-envelope/3")
(def ^:private domain [:map :any :any])
(def ^:private handler-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)])
(def selector-id (ids/fn-id "core.collections" :_callback-envelope-value))
(def ^:private action-response-id (ids/fn-id "web.crud" :html-action-response))


(def ^:private action-result-ports
  (into #{} (map #(ids/slot-id (ids/fn-id "web.crud" %) :result))
        [:_action-status :_action-body :_action-headers-raw]))


(def ^:private published-form-parsers
  (into #{} (map #(ids/fn-id "web.crud" %))
        [:parse-ns-from-form :parse-fn-from-form :parse-slot-from-form :parse-fn-slot-from-form
         :parse-binding-from-form :parse-binding-list-item-from-form :parse-service-from-form :parse-service-create-from-form]))


(defn- canonical-id
  [text]
  (when (string? text)
    (let [id (parse-uuid text)]
      (when (= text (str id)) id))))


(defn route-writer-id
  "The package binding identity for an incoming route handler."
  [caller]
  (ids/binding-id caller (first handler-path)))


(defn declaration
  [binding owner carrier local-ids forwarded]
  [tag [(cond-> [(str binding) (str owner) (str carrier) (mapv str (sort local-ids))]
          (seq forwarded) (conj (mapv #(mapv str %) (sort-by key forwarded))))]])


(defn- forwarding-receipt
  [locals entries]
  (when (vector? entries)
    (let [pairs (mapv #(when (and (vector? %) (= 2 (count %))) (mapv canonical-id %)) entries)
          selectors (into #{} (map first) pairs)]
      (when (and (= (count pairs) (count selectors))
                 (every? (fn [[selection projection]]
                           (and (locals selection) projection (not (locals projection)))) pairs))
        (into {} pairs)))))


(defn- receipt-entry
  [item]
  (when (and (vector? item) (<= 4 (count item) 5) (vector? (get item 3)))
    (let [[binding owner carrier local-ids forwarded] item
          ids (mapv canonical-id [binding owner carrier])
          local-ids (mapv canonical-id local-ids)
          locals (set local-ids)
          forwarded (forwarding-receipt locals (if (= 4 (count item)) [] forwarded))]
      (when (and (every? some? ids) (seq locals) (every? some? locals)
                 (= (count locals) (count local-ids)) (some? forwarded))
        (conj ids locals forwarded)))))


(defn entries
  "Read occurrence identities without opening their generated operands."
  [{:keys [constraint]}]
  (when (and (vector? constraint) (vector? (second constraint))
             (or (= [tag 2] [(first constraint) (count constraint)])
                 (= [packed-tag 3] [(first constraint) (count constraint)])))
    (into [] (keep receipt-entry) (second constraint))))


(defn with-receipt-index
  "Parse occurrence receipts once for the current immutable declarations."
  [{:keys [fns] :as ctx}]
  (assoc ctx ::receipts {:source fns
                         :by-owner (into {} (keep (fn [[owner row]]
                                                    (when-let [claims (seq (entries row))]
                                                      [owner claims]))) fns)}))


(defn- owner-entries
  [{:keys [fns] {:keys [source by-owner]} ::receipts} owner]
  (if (and by-owner (identical? fns source))
    (get by-owner owner)
    (entries (get fns owner))))


(defn packed?
  [{:keys [constraint]}]
  (and (vector? constraint) (= packed-tag (first constraint))))


(defn pack
  "Store the generated selector operands alongside the existing receipt."
  [row selectors]
  (assoc row :constraint [packed-tag (second (:constraint row)) selectors]))


(defn unpack
  [row]
  (assoc row :constraint [tag (second (:constraint row))]))


(defn references
  [row]
  ;; A public reader stores its selector inside the packed constraint.
  ;; The read view must collect its executable before expanding the rows.
  (cond-> (map #(nth % 2) (entries row))
    (and (packed? row) (vector? (get-in row [:constraint 2]))
         (some #(and (vector? %) (= 5 (count %))) (get-in row [:constraint 2])))
    (conj selector-id)))


(defn with-forwarding-claims
  "Add offline-proved read replacements for a single migrated occurrence."
  [row claims]
  (let [[[binding owner carrier locals prior :as entry] & others] (entries row)]
    (if (and (seq claims) entry (empty? others) (every? locals (keys claims))
             (not-any? locals (vals claims))
             (every? (fn [[selection projection]]
                       (= projection (get prior selection projection))) claims))
      (let [constraint (declaration binding owner carrier locals (merge prior claims))]
        (assoc row :constraint (if (packed? row)
                                 [packed-tag (second constraint) (get-in row [:constraint 2])]
                                 constraint)))
      row)))


(defn without-local-bindings
  "Remove receipts for redundant generated bindings dropped by offline replay."
  [row removed]
  (let [claims (entries row)]
    (if (some (fn [[_ _ _ locals forwarded]] (or (some removed locals) (some removed (vals forwarded)))) claims)
      (assoc-in row [:constraint 1]
                (into []
                      (keep (fn [[binding owner carrier locals forwarded]]
                              (when-let [retained (seq (remove removed locals))]
                                (let [forwarded (into {} (remove (fn [[reader source]]
                                                                   (or (removed reader) (removed source))))
                                                      forwarded)]
                                  (first (second (declaration binding owner carrier retained forwarded)))))))
                      claims))
      row)))


(defn- expected-dictionary?
  [expected]
  (and (types/fn-type? expected)
       (= #{:arg} (set (keys (types/fn-args expected))))))


(defn occurrence
  [ctx target [root uses] {:keys [binding-id expected-type address origin-fn-id] :as incoming} contract]
  (let [claims (owner-entries ctx target)
        row (some-> (get-in ctx [:bindings binding-id]) rows/normalize)
        use? (and (= :graph-callable (get-in incoming [:reference :mode]))
                  (expected-dictionary? (reference/expected-callable expected-type))
                  (= binding-id (peek uses))
                  (= "ref" (:expression-kind row))
                  (= target (:ref-fn-id row))
                  (= handler-path (:target-path row))
                  (= [root (pop uses)] (first address))
                  (= (:target-path row) (second address)))
        accepted (when use?
                   (filter (fn [[binding owner]]
                             (and (= binding-id binding) (= owner origin-fn-id (:fn-id row))))
                           claims))
        active (when (= 1 (count accepted)) (first accepted))
        excluded (into #{} (mapcat #(nth % 3)) (remove #{active} claims))]
    {:excluded excluded
     :contract (if-let [[_ _ carrier] active]
                 (let [{t :type [arg :as fields] :fields} (descriptor/resolve-descriptor ctx carrier)]
                   (when-not (and (= {:arg domain} t) (= 1 (count fields)) (= :arg (:name arg))
                                  (not-any? #(= :arg (:name %)) (:fields contract)))
                     (context/reject! :invalid-callback-envelope {:fn-id target}))
                   (-> contract (update :fields conj arg) (assoc-in [:type :arg] domain)))
                 contract)}))


(defn forwarding-source
  "A projection with no independent expression or metadata."
  [{:keys [target-path projection-path projection-scope-path] :as row}]
  (when (and (= "projection" (:expression-kind row)) (= [] projection-scope-path)
             (= 1 (count target-path) (count projection-path)) (uuid? (first projection-path))
             (false? (:value-present row))
             (not-any? some? (map row [:type-override-fn-id :required :description :terminal :public-name
                                       :value :ref-fn-id :resolver-fn-id :org-id])))
    projection-path))


(defn action-result-reader?
  [{:keys [id fn-id scope-path target-path] :as row}]
  (and (= action-response-id fn-id)
       (= [(ids/slot-id action-response-id :result)] (forwarding-source row))
       (action-result-ports (first target-path))
       (= id (migration/derived-id :action-result-reader action-response-id scope-path (first target-path)))))


(defn form-data-reader?
  [{:keys [id fn-id scope-path target-path] :as row}]
  (and (published-form-parsers fn-id)
       (= [(ids/slot-id fn-id :form-data)] (forwarding-source row))
       (= id (migration/derived-id :form-data-reader fn-id scope-path (first target-path)))))


(def ^:private branch-reader-kinds
  (into {(ids/fn-id "storage.branches" :branch-chain) [:branch-initial-reader]}
        (map (fn [[owner kinds]] [(ids/fn-id "storage.versioned" owner) kinds]))
        {:resolve-versioned-rows [:archived-version-resolver-input]
         :_rv-mapped-rows [:archived-version-resolver-callback-input :archived-version-resolver-index-read]
         :_rv-resolved-version-for-eid [:archived-version-resolver-index-read]
         :resolve-fn-rows [:archived-version-query-input]
         :resolve-binding-rows [:archived-version-query-input]
         :resolve-binding-list-item-rows [:archived-version-query-input]}))


(defn- nil-branch-default?
  [{:keys [expression-kind value-present value] :as row}]
  (and (= "value" expression-kind) (true? value-present) (nil? value)
       (not-any? some? (map row [:type-override-fn-id :required :description :terminal
                                 :public-name :resolver-fn-id :ref-fn-id :org-id
                                 :projection-path :projection-scope-path]))))


(defn- branch-default-reader?
  [{:keys [id fn-id scope-path target-path] :as row}]
  (and (= fn-id (ids/fn-id "storage.branches" :branch-chain))
       (= target-path [(ids/slot-id (ids/fn-id "core.collections" :get) :default)])
       (= id (migration/derived-id :branch-native-default fn-id scope-path target-path))
       (nil-branch-default? row)))


(def ^:private reference-index-owners
  (into #{} (map #(ids/fn-id "web.crud" %))
        [:ref-owner-bindings :ref-owner-list-items :resolver-owner-bindings :_ref-owner-item-owner-live]))


(def ^:private reference-owner-queries
  (into #{} (map #(ids/fn-id "web.crud" %))
        [:_ref-owner-bind-owner-index :_resolver-owner-bind-owner-index :_ref-owner-item-owner-fn-index]))


(defn installed-usage-reader?
  "Identify the installed equality predicate's unmodified target relay."
  [{:keys [id fn-id scope-path target-path public-root] :as row}]
  (when-let [kind (cond
                    (reference-index-owners fn-id) :installed-reference-filter
                    (reference-owner-queries fn-id) :installed-reference-target)]
    (and (seq scope-path) (not public-root)
         (= [(ids/slot-id (ids/fn-id "web.crud" :_ref-owner-eq?) :target-fn-id)]
            target-path (forwarding-source row))
         (= id (migration/derived-id kind fn-id scope-path target-path)))))


(defn- reference-index-reader?
  [{:keys [id fn-id scope-path target-path] :as row}]
  (when (reference-index-owners fn-id)
    (when-let [[field :as source] (forwarding-source row)]
      (and (= source target-path)
           (= id (migration/derived-id :archived-ordinary-lexical-reader
                                       (ids/binding-id fn-id field) scope-path target-path))))))


(defn- reference-owner-ids-reader?
  [{:keys [id fn-id scope-path target-path] :as row}]
  (when (reference-owner-queries fn-id)
    (and (= [(ids/slot-id (ids/fn-id "web.crud" :_owner-fn-ids-empty?) :owner-fn-ids)]
            (forwarding-source row))
         (= id (migration/derived-id :archived-reference-query-owner-ids fn-id scope-path target-path)))))


(defn- reference-query-target-reader?
  [{:keys [id fn-id scope-path target-path] :as row}]
  (when (and (reference-index-owners fn-id) (forwarding-source row))
    (= id (migration/derived-id :archived-reference-query-target fn-id scope-path target-path))))


(defn- branch-row-reader?
  [{:keys [id fn-id scope-path target-path] :as row}]
  (let [template (ids/fn-id "app.branches" :as-json-branch)]
    (and (= template fn-id)
         (= [(ids/slot-id template :branch-row)] (forwarding-source row))
         (= id (migration/derived-id :branch-row-reader template scope-path (first target-path))))))


(defn branch-reader?
  "Recognize a generated branch read, including a versioned query default."
  [{:keys [id fn-id scope-path target-path] :as row}]
  (and (seq scope-path)
       (or (branch-row-reader? row) (branch-default-reader? row) (reference-index-reader? row)
           (reference-owner-ids-reader? row) (reference-query-target-reader? row)
           (and (forwarding-source row)
                (some #(= id (migration/derived-id % fn-id scope-path target-path)) (branch-reader-kinds fn-id))))))


(def archived-branch-commands
  (mapv (fn [commands] (mapv (partial ids/fn-id "app.branches") commands))
        [[:set-review-state! :set-branch-archived! :set-branch-policy! :create-branch!
          :_add-branch-comment-row :add-branch-comment! :_branch-comment-add :_create-branch-apply-row
          :_anon-3dea6295a681c3b7 :_branch-policy-apply-set :_branch-propose-apply-set :_branch-archive-apply-set]
         [:_set-branch-review-policy-row :set-branch-review-policy! :_branch-rp-apply-set]]))


(def ^:private branch-command-ids (into #{} cat archived-branch-commands))


(defn branch-command-reader?
  "Recognize the archived command's projection from its newly explicit operand."
  [{:keys [id fn-id scope-path target-path] :as row}]
  (and (branch-command-ids fn-id) (seq scope-path) (forwarding-source row)
       (= id (migration/derived-id :branch-reader fn-id scope-path target-path))))


(defn- version-resolver-source
  [bindings relative-scope {:keys [fn-id target-path projection-path]}]
  (let [mapper (ids/fn-id "storage.versioned" :_rv-mapped-rows)
        resolver (ids/fn-id "storage.versioned" :resolve-versioned-rows)]
    (when (and (= mapper fn-id) (= target-path projection-path) (seq relative-scope))
      (let [edge (peek relative-scope)
            row (some-> (get bindings edge) rows/normalize)
            link-id (migration/derived-id :archived-version-resolver-input resolver [edge] projection-path)
            link (some-> (get bindings link-id) rows/normalize)]
        (when (and (= [resolver [] "ref" mapper] ((juxt :fn-id :scope-path :expression-kind :ref-fn-id) row))
                   (= [link-id resolver [edge] projection-path]
                      ((juxt :id :fn-id :scope-path :target-path) link))
                   (forwarding-source link))
          [(pop relative-scope) (:projection-path link)])))))


(defn- branch-override-default?
  "A comparison callback can override each JSON field separately. On
   omission it must read the same branch as the renderer's default."
  [bindings via stored fallback]
  (when (and (branch-row-reader? stored) (> (count via) 1) (uuid? (:ref-fn-id (get bindings (peek via))))
             (= [(first via)] (:projection-scope-path fallback)))
    (let [row #(some-> (get bindings %) rows/normalize)
          parent (:ref-fn-id (row (first via)))
          shaped (:ref-fn-id (row (peek via)))
          port (first (:projection-path stored))
          source (row (ids/binding-id shaped port))
          path (:projection-path source)
          relative (subvec via 1)
          lookup (fn [scope target]
                   (row (migration/derived-id :branch-override parent scope target)))
          call (lookup relative path)
          getter (ids/fn-id "core.collections" :get)
          target [(ids/slot-id getter :default)]
          scope (conj relative (:id call))
          default (lookup scope target)]
      (and source call default (uuid? parent) (uuid? shaped)
           (rows/default-source? source)
           (= [shaped [] [port] []] (mapv source [:fn-id :scope-path :target-path :projection-scope-path]))
           (= 1 (count path))
           (= [parent relative path "ref" getter]
              (mapv call [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
           (= [parent scope target] (mapv default [:fn-id :scope-path :target-path]))
           (= (:projection-path fallback) (forwarding-source default))))))


(defn branch-fallback-matches?
  "Match the original nil or lexical source at this exact branch read."
  [bindings relative-scope stored fallback]
  (when (branch-reader? stored)
    (if (branch-default-reader? stored)
      (nil-branch-default? fallback)
      (and (= "projection" (:expression-kind fallback))
           (false? (:value-present fallback))
           (not-any? some? (map fallback [:org-id :type-override-fn-id :required :description
                                          :terminal :public-name :ref-fn-id :resolver-fn-id :value]))
           (let [source ((juxt :projection-scope-path :projection-path) fallback)]
             (or (= source [relative-scope (:projection-path stored)])
                 (= source (version-resolver-source bindings relative-scope stored))
                 (branch-override-default? bindings relative-scope stored fallback)))))))


(def ^:private execution-relay-fields
  (into {}
        (map (fn [[ns-label name fields]]
               (let [owner (ids/fn-id ns-label name)]
                 [owner (into #{} (map #(ids/slot-id owner %)) fields)])))
        [["app.execution" :_er-body [:exec]]
         ["app.execution" :get-execution [:id]]
         ["app.execution" :recent-failures [:limit]]
         ["app.reprs" :render-value-repr [:fn-id :value]]]))


(defn execution-input-reader?
  "Recognize an archived execution-input relay at its physical reader."
  [{:keys [id fn-id scope-path target-path] :as row}]
  (when-let [[field] (forwarding-source row)]
    (and (seq scope-path) (contains? (execution-relay-fields fn-id) field)
         (= id (migration/derived-id :archived-execution-input-relay fn-id scope-path target-path)))))


(defn exact-projection-fallback?
  "Match an unmodified, rebased lexical fallback."
  [scope source fallback]
  (and (= [scope source "projection" false]
          (mapv fallback [:projection-scope-path :projection-path :expression-kind :value-present]))
       (not-any? some? (map fallback [:org-id :type-override-fn-id :required :description
                                      :terminal :public-name :ref-fn-id :resolver-fn-id :value]))))


(defn branch-command-fallback?
  "Match an archived callback's scoped read of the same typed command operand."
  [fields reader stored fallback]
  (when (branch-command-reader? stored)
    (let [source (:projection-scope-path fallback)
          route (:scope-path reader)
          original (get fields (first (:projection-path fallback)))
          operand (get fields (first (:projection-path stored)))
          entity-id (juxt :name :type-fn-id :org-id)]
      (and (vector? source) (vector? route) (< (count source) (count route))
           (= source (subvec route 0 (count source)))
           (= 1 (count (:projection-path fallback)))
           (exact-projection-fallback? source (:projection-path fallback) fallback)
           (string? (:name original)) (uuid? (:type-fn-id original))
           (nil? (:org-id original)) (= (entity-id original) (entity-id operand))))))


(defn- aligned-validation-reader?
  "The installed validation list lacks one earlier test/result pair.
   Check the installed clause and parser, not just the old item position."
  [bindings writer {:keys [fn-id id scope-path target-path]}]
  (when (and (= fn-id (ids/fn-id "app.editor" :_pv-validation))
             (= (ids/fn-id "app.editor" :_pv-parsed) (:ref-fn-id writer))
             (< 2 (count scope-path)))
    (let [[via item] scope-path
          clauses (some-> (bindings via) rows/normalize)
          operand (some-> (bindings item) rows/normalize)
          execution (partial ids/fn-id "app.execution")
          branch (execution :_execute-validation)
          pairs [:_execute-unknown-arg-rej? :_execute-unknown-arg-err
                 :_execute-malformed-ref-rej? :_execute-malformed-ref-err]]
      (and (= branch (:fn-id clauses)) (= (:ref-fn-id clauses) (:fn-id operand))
           (= via (ids/binding-id branch (first (:target-path clauses))))
           (= "ref" (:expression-kind clauses) (:expression-kind operand))
           (some (fn [[index k]]
                   (let [position (+ 10 index)
                         previous (assoc scope-path 1 (ids/binding-list-item-id via (+ 2 position)))]
                     (and (= (execution k) (:ref-fn-id operand))
                          (= item (ids/binding-list-item-id via position))
                          (or (= id (migration/derived-id :archived-ordinary-lexical-reader (:id writer) previous target-path))
                              ;; Unknown-argument checks also cross a rebuilt nested list.
                              ;; Verify its final consumer and exact parser field.
                              (and (< index 2)
                                   (some (fn [[leaf source]]
                                           (and (= (execution leaf) (:ref-fn-id (bindings (peek scope-path))))
                                                (= target-path [(ids/slot-id (execution source) :parsed)])))
                                         [[:_execute-fn-row :resolve-fn]
                                          [:_execute-parsed-args :_execute-parsed-args]]))))))
                 (map-indexed vector pairs))))))


(def ^:private mcp-reader-sources
  (let [mcp #(ids/fn-id "app.mcp" %)]
    {(mcp :_mcp-exec-validation) [:archived-reference-reader #{(mcp :_mcp-exec-parsed)}]
     (mcp :_anon-9fc8e6e0a85dd0ae) [:inherited-reader #{(mcp :_mcp-create-branch-parsed)}]
     (mcp :_anon-0799a8c77e1fec85) [:inherited-reader #{(mcp :_mcp-diff-parsed)
                                                        (ids/fn-id "app.branches" :_target-branch)
                                                        (ids/fn-id "app.branches" :_diff-source-branch)}]}))


(defn ordinary-lexical-reader?
  "Recognize a projection of an archived writer that kept its declared field."
  [bindings {:keys [id fn-id scope-path target-path] :as row}]
  (when-let [[field] (forwarding-source row)]
    (let [writer (some-> (get bindings (ids/binding-id fn-id field)) rows/normalize)
          writer-id (:id writer)]
      (and writer (seq scope-path)
           (= [fn-id [] [field]] (mapv writer [:fn-id :scope-path :target-path]))
           (#{"ref" "value"} (:expression-kind writer))
           (not-any? some? (map writer [:org-id :resolver-fn-id :required :terminal :public-name]))
           (or (= id (migration/derived-id :archived-ordinary-lexical-reader writer-id scope-path target-path))
               (and (not (:public-root row)) (aligned-validation-reader? bindings writer row))
               (and (= "ref" (:expression-kind writer)) (= writer-id (ids/binding-id fn-id field))
                    (not (:public-root writer)) (not (:public-root row))
                    (or (= id (migration/derived-id :public-reader fn-id scope-path target-path))
                        (when-let [[kind producers] (mcp-reader-sources fn-id)]
                          (and (producers (:ref-fn-id writer))
                               (= id (migration/derived-id kind fn-id scope-path target-path)))))))))))


(defn cohort-reader?
  "Recognize a projection of the stock search selector's positional cohort."
  [bindings {:keys [id fn-id scope-path target-path] :as row}]
  (let [owner (ids/fn-id "web.crud" :graph-search)
        port (ids/slot-id (ids/fn-id "web.crud" :_project-graph-cohort) :selector)
        writer-id (ids/binding-id owner port)
        writer (some-> (get bindings writer-id) rows/normalize)
        selection (ids/fn-id "web.crud" :_search-selection)]
    (and writer (= selection fn-id) (seq scope-path)
         (= [owner [] [port] "ref" selection]
            (mapv writer [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
         (= [(ids/slot-id selection :cohort)] (forwarding-source row))
         (= id (migration/derived-id :archived-cohort-input writer-id selection scope-path target-path)))))


(defn lexical-reader?
  "Recognize a projection emitted for a relocated root writer or its public input."
  [{:keys [bindings fields]} {:keys [id fn-id scope-path target-path] :as row}]
  (when-let [[source] (forwarding-source row)]
    (let [name (get-in fields [source :name])
          lexical-writer (when (and (string? name) (str/starts-with? ^String name "$lexical-"))
                           (canonical-id (subs name (count "$lexical-"))))
          writer-id (or lexical-writer (first scope-path))
          writer (when writer-id (some-> (get bindings writer-id) rows/normalize))
          hidden-field (when writer-id (migration/derived-id :lexical-field writer-id))]
      (and writer (= fn-id (:fn-id writer)) (= [] (:scope-path writer))
           (= [hidden-field] (:target-path writer))
           (#{"ref" "value"} (:expression-kind writer))
           (or (nil? lexical-writer) (= source hidden-field))
           (or (= id (migration/derived-id :lexical-read writer-id scope-path target-path))
               (and (nil? lexical-writer) (= [writer-id] scope-path)
                    (= "ref" (:expression-kind writer))
                    (= target-path [(get-in fields [source :source-slot-id])])
                    (uuid? (first target-path))
                    (= id (migration/derived-id :forwarded-input (ids/fn-slot-id fn-id source) writer-id))))))))


(defn query-reader
  "Recognize a projection of one named query parameter onto its stored reader."
  [fields {:keys [fn-id id scope-path target-path] :as row}]
  (let [query (ids/fn-id "web.crud" :query-param)]
    (when (and (= query fn-id) (seq scope-path)
               (or (= id (migration/derived-id :query-projection query scope-path target-path))
                   (and (not (:public-root row))
                        (= id (migration/derived-id :inherited-reader query scope-path target-path)))))
      (let [source (forwarding-source row)
            target (get-in fields [(first target-path) :name])]
        (cond
          (and (= source [(ids/slot-id query :request)]) (= "request" target)) :request
          (and (= source [(ids/slot-id query :param-name)])
               (or (= "param-name" target)
                   (= target-path [(ids/slot-id (ids/fn-id "core.strings" :str-to-keyword) :string)]))) :param-name)))))


(def ^:private error-response (ids/fn-id "web.crud" :html-error-response))


(def ^:private error-body-via
  (ids/binding-id error-response (ids/slot-id (ids/fn-id "core.collections" :assoc) :value)))


(defn- execution-parser-read?
  [{:keys [fn-id id scope-path target-path public-root]} source]
  (let [execution (partial ids/fn-id "app.execution")
        kind (cond
               (= fn-id (execution :execute)) :inherited-reader
               (= fn-id (execution :_execute-validation-http)) :archived-reference-reader)]
    (and kind (not public-root) (seq scope-path)
         (= source [(ids/slot-id (execution :_anon-8b04f6b9b342a24e) :parsed)])
         (= id (migration/derived-id kind fn-id scope-path target-path)))))


(defn- branch-command-read?
  [{:keys [fn-id id scope-path target-path public-root]} source]
  (let [branch (partial ids/fn-id "app.branches")]
    (and (= fn-id (branch :_create-branch-data-http))
         (not public-root) (seq scope-path)
         (or (= source [(ids/slot-id (branch :_create-branch-id-invalid?) :parsed)])
             (= source [(ids/slot-id (branch :_anon-fd8ceb3386f85c9e) :resolved-parent)]))
         (= id (migration/derived-id :inherited-reader fn-id scope-path target-path)))))


(def ^:private execution-list-readers
  (let [execution (partial ids/fn-id "app.execution")]
    {(execution :_list-executions-by-fn)
     [:archived-reference-reader (ids/slot-id (execution :_anon-f21114a96d6a6c16) :parsed)]
     (execution :_list-exec-apply-by-fn)
     [:archived-reference-reader (ids/slot-id (execution :_list-exec-by-fn-version-found?) :version-id)]
     (execution :_list-exec-apply-by-fn-with-version)
     [:public-reader (ids/slot-id (execution :_list-exec-version-id) :parsed)]}))


(defn generated-forwarding?
  [{:keys [id fn-id scope-path target-path] :as row}]
  (when-let [source (forwarding-source row)]
    (let [field (first target-path)]
      (or (= id (migration/derived-id :forwarded-field fn-id scope-path field))
          (and (= source [(migration/derived-id :json-request-field fn-id)])
               (= id (migration/derived-id :json-request-reader fn-id scope-path field)))
          (and (= fn-id error-response) (= scope-path [error-body-via])
               (= source [(ids/slot-id fn-id :reason)])
               (= field (ids/slot-id (ids/fn-id "web.crud" :_html-error-body) :reason))
               (not (:public-root row))
               (= id (migration/derived-id :html-error-input fn-id scope-path field)))
          (and (seq scope-path) (not (:public-root row))
               (= field (ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request))
               (= source [(ids/slot-id fn-id :request)])
               (= id (migration/derived-id :inherited-reader fn-id scope-path target-path)))
          (when-let [[kind port] (execution-list-readers fn-id)]
            (and (seq scope-path) (not (:public-root row)) (= [port] source)
                 (= id (migration/derived-id kind fn-id scope-path target-path))))
          (execution-parser-read? row source)
          (branch-command-read? row source)
          (action-result-reader? row)
          (form-data-reader? row)))))


(defn- covered-row
  [ctx path {:keys [id origin-fn-id origin-use-path] :as row}]
  (let [stored (some-> (get-in ctx [:bindings id]) rows/normalize)
        columns [:id :target-path :expression-kind :ref-fn-id :projection-path :projection-scope-path]]
    (when (and stored (= origin-fn-id (:fn-id stored)) (vector? origin-use-path)
               (= path (into origin-use-path (:scope-path stored)))
               (= (mapv stored columns) (mapv row columns)))
      stored)))


(def ^:private query (ids/fn-id "web.crud" :query-param))
(def ^:private original-key (ids/fn-id "web.crud" :_query-param-keyword-key))
(def ^:private nullable-key (ids/fn-id "web.crud" :_query-param-nullable-key))
(def ^:private coalesce-value (ids/slot-id (ids/fn-id "core.logic" :coalesce) :value))
(def ^:private query-via (ids/binding-id query (ids/slot-id (ids/fn-id "core.logic" :coalesce) :default)))


(defn- plain-reference?
  [row owner scope path target]
  (and (= [owner scope path "ref" target false]
          (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :value-present]))
       (not-any? some? (map row [:type-override-fn-id :required :description :terminal :public-name
                                 :value :resolver-fn-id :org-id :projection-path :projection-scope-path]))))


(defn- query-projection
  [ctx owner locals forwarded prefix branch native field parameter old-path]
  (let [scope (conj prefix branch (ids/binding-id nullable-key (ids/slot-id (ids/fn-id "core.collections" :get) native)))
        id (migration/derived-id :callback-envelope-lookup owner scope [field])
        selection (some-> (get-in ctx [:bindings id]) rows/normalize)
        original (some-> (get-in ctx [:bindings (forwarded id)]) rows/normalize)]
    (when (and selection original (locals id) (= id (:id selection))
               (plain-reference? selection owner scope [field] selector-id)
               (= old-path (:scope-path original)) (= parameter (query-reader (:fields ctx) original)))
      (:id original))))


(defn- query-replacements
  [ctx path {:keys [id origin-fn-id origin-use-path scope-path] :as row}]
  (let [stored (covered-row ctx (into path scope-path) row)
        prefix (:scope-path stored)
        [[binding owner _ locals forwarded :as receipt] & more]
        (filter (fn [[edge _ _ local]] (and (= edge (peek origin-use-path)) (local id)))
                (owner-entries ctx origin-fn-id))
        binding-at #(some-> (get-in ctx [:bindings %]) rows/normalize)
        handler (binding-at binding)
        via (binding-at query-via)
        original (when receipt (binding-at (forwarded id)))]
    (when (and receipt (empty? more) stored handler via original (= query-via (peek prefix))
               (= id (migration/derived-id :callback-query-key origin-fn-id prefix))
               (plain-reference? stored origin-fn-id prefix [coalesce-value] nullable-key)
               (plain-reference? handler owner (:scope-path handler) handler-path origin-fn-id)
               (plain-reference? via query [] [(ids/slot-id (ids/fn-id "core.logic" :coalesce) :default)] (:ref-fn-id via))
               (plain-reference? original (:ref-fn-id via) [] [coalesce-value] original-key)
               (= (:id original) (ids/binding-id (:ref-fn-id via) coalesce-value)))
      (let [old-path [query-via (:id original)]
            list-id (ids/binding-id original-key (ids/slot-id (ids/fn-id "core.collections" :get-in) :path))
            request (query-projection ctx origin-fn-id locals forwarded prefix id :coll
                                      (ids/slot-id original-key :request) :request old-path)
            label (query-projection ctx origin-fn-id locals forwarded prefix id :key
                                    (ids/slot-id (ids/fn-id "core.strings" :str-to-keyword) :string)
                                    :param-name (conj old-path list-id (ids/binding-list-item-id list-id 1)))]
        (when (and request label)
          (if (empty? scope-path) #{(:id original)} #{request label}))))))


(defn local-query-reader?
  "The verified replacement evaluates where the original coalesce reads
   its value. Its selector fallback belongs to that invocation."
  [ctx [_ path] row]
  (and (= nullable-key (:ref-fn-id row)) (= [] (:scope-path row))
       (some? (query-replacements ctx path row))))


(defn with-query-readers
  "Only the certified callback occurrence uses the local key reader.
   Leave the shared template visible to every other invocation."
  [ctx [_ path] owned]
  (if-let [edge (some #(when (and (= nullable-key (:ref-fn-id %))
                                  (or (= [] (:scope-path %)) (= [query-via] (:scope-path %)))) %) owned)]
    (if-let [removed (query-replacements ctx path edge)]
      (filterv #(not (and (= path (:origin-use-path %)) (removed (:id %))
                          (covered-row ctx (into path (:scope-path %)) %))) owned)
      owned)
    owned))


(defn original-capture?
  "Recognize a projected read of the original writer inside a callback."
  [{:keys [id fn-id scope-path target-path projection-scope-path projection-path] :as row}]
  (and (= "projection" (:expression-kind row)) (false? (:value-present row))
       (= 1 (count target-path) (count projection-path))
       (vector? scope-path) (vector? projection-scope-path)
       (< (count projection-scope-path) (count scope-path))
       (= projection-scope-path (subvec scope-path 0 (count projection-scope-path)))
       (not-any? some? (map row [:type-override-fn-id :required :description :terminal :public-name
                                 :value :ref-fn-id :resolver-fn-id :org-id]))
       (= id (migration/derived-id :callback-envelope-original-read fn-id scope-path target-path))))


(defn- selector?
  [row]
  (and (= "ref" (:expression-kind row)) (= selector-id (:ref-fn-id row))))


(defn- closed-preview-query?
  "The preview handler closes unused query aliases after installing the
   actual request selectors. Only its generated nil initializer can do so."
  [{:keys [fn-id id scope-path target-path value-present value expression-kind] :as row}]
  (and (= "value" expression-kind) value-present (nil? value)
       (= fn-id (ids/fn-id "app.editor" :_pv-handler))
       (= 1 (count target-path))
       (contains? #{(ids/slot-id query :request)
                    (migration/derived-id :query-request-field (ids/fn-id "app.lookups" :fn-id-param))}
                  (first target-path))
       (= id (migration/derived-id :closed-query fn-id scope-path (first target-path)))
       (not-any? some? (map row [:ref-fn-id :type-override-fn-id :resolver-fn-id :terminal :required :public-name]))))


(defn- inactive-route?
  [{:keys [bindings fns]} [writer caller carrier] owner]
  (and (uuid? caller) (uuid? owner)
       (not (contains? bindings writer))
       (not (contains? fns caller))
       (= writer (route-writer-id caller))
       (= carrier (migration/derived-id :callback-envelope-input owner writer))))


(defn- claimed-forwarding
  [structural? ctx path {:keys [id origin-fn-id origin-use-path] :as row}]
  (when (or (selector? row) (= "projection" (:expression-kind row)) (= "value" (:expression-kind row)))
    (let [[claim & others] (filter (fn [[binding _ _ _ forwarded]]
                                     (and (= binding (peek origin-use-path)) (contains? forwarded id)))
                                   (owner-entries ctx origin-fn-id))]
      (when (and claim (empty? others))
        (when-let [{:keys [scope-path target-path] :as stored} (covered-row ctx path row)]
          (let [[binding owner _ _ forwarded] claim
                edge (some-> (get-in ctx [:bindings binding]) rows/normalize)]
            (when (and (seq scope-path)
                       (or (and (selector? stored)
                                (= id (migration/derived-id :callback-envelope-lookup origin-fn-id scope-path target-path)))
                           (closed-preview-query? stored)
                           (original-capture? stored))
                       (or (and edge (= [binding owner "ref" origin-fn-id handler-path]
                                        (mapv edge [:id :fn-id :expression-kind :ref-fn-id :target-path])))
                           (and structural? (inactive-route? ctx claim origin-fn-id))))
              (forwarded id))))))))


(defn- parser-string-reader?
  [{:keys [id fn-id scope-path target-path] :as row}]
  (let [field (ids/slot-id (ids/fn-id "core.logic" :coalesce) :value)]
    (and (= fn-id (ids/fn-id "core.strings" :parse-query-string)) (seq scope-path)
         (= [field] target-path)
         (= (forwarding-source row) [(migration/derived-id :archived-parser-string (ids/slot-id fn-id :string))])
         (= id (migration/derived-id :archived-query-parser-input fn-id scope-path field)))))


(def ^:private delete-handler (ids/fn-id "web.crud" :delete-entity-handler))


(def ^:private delete-relays
  (conj (into #{} (map #(ids/fn-id "web.crud" %))
              [:process-delete-entity :_delete-apply :ref-owner-bindings :ref-owner-list-items :resolver-owner-bindings])
        (ids/fn-id "storage.versioned" :_rv-mapped-rows)))


(defn- delete-default?
  [{:keys [bindings fields]} reader stored fallback]
  (let [field (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        via (first (:scope-path reader))
        path (:projection-path fallback)
        child (get fields (first path))]
    (and (branch-default-reader? stored) (selector? reader)
         (= [field] (:target-path reader) (:target-path stored))
         (or (and (= (ids/fn-id "web.crud" :process-delete-entity) (:ref-fn-id (bindings via)))
                  (exact-projection-fallback? [via] [field] fallback))
             (and (= (ids/fn-id "web.crud" :_delete-fn-refs-total) (:ref-fn-id (bindings via)))
                  (= 1 (count path)) (= "branch-default" (:name child))
                  (= (ids/primitive-fn-id :any) (:type-fn-id child))
                  (exact-projection-fallback? [] path fallback))))))


(defn- delete-fallback?
  [ctx scope reader stored fallback]
  (let [source (forwarding-source stored)
        extractor (ids/fn-id "web.crud" :extract-entity-params)]
    (and source (selector? reader) (= delete-handler (:fn-id reader))
         (= (:scope-path reader) (into scope (:scope-path stored)))
         (= (:target-path reader) (:target-path stored))
         (or (and (delete-relays (:fn-id stored))
                  (exact-projection-fallback? scope source fallback))
             (and (= extractor (:fn-id stored))
                  (= [(ids/slot-id extractor :request)] source)
                  (= "request" (get-in ctx [:fields (first (:target-path reader)) :name]))
                  (nil-branch-default? fallback))))))


(defn- archived-fallback?
  [ctx replacement old stored]
  (let [bindings (:bindings ctx)
        branch? (branch-reader? stored)
        command? (branch-command-reader? stored)
        lexical? (or (ordinary-lexical-reader? bindings stored) (cohort-reader? bindings stored)
                     (execution-input-reader? stored) (parser-string-reader? stored) (generated-forwarding? stored))]
    (when (or branch? command? lexical? (= delete-handler (:origin-fn-id replacement)))
      (let [id (:id replacement)
            reader (some-> (get bindings id) rows/normalize)
            fallback (cond
                       (original-capture? reader) reader
                       (selector? reader)
                       (let [fallback-id (migration/derived-id :callback-envelope-operand id :fallback)
                             operand (some-> (get bindings fallback-id) rows/normalize)]
                         (when (= [(:fn-id reader) (conj (:scope-path reader) id) [(ids/slot-id selector-id :fallback)]]
                                  ((juxt :fn-id :scope-path :target-path) operand))
                           operand)))
            old-scope (:origin-use-path old)
            prefix (:origin-use-path replacement)
            offset (count prefix)]
        (when (and fallback (< offset (count old-scope)) (= prefix (subvec old-scope 0 offset)))
          (let [scope (subvec old-scope offset)]
            (or (and (= delete-handler (:origin-fn-id replacement))
                     (or (delete-fallback? ctx scope reader stored fallback)
                         (delete-default? ctx reader stored fallback)))
                (and branch? (branch-fallback-matches? bindings scope stored fallback))
                (and command? (branch-command-fallback? (:fields ctx) reader stored fallback))
                (and lexical? (exact-projection-fallback? scope (:projection-path stored) fallback)))))))))


(def ^:private mcp-dispatch (ids/fn-id "app.mcp" :_mcp-dispatch))


(def ^:private diff-renderer-ports
  {(ids/fn-id "app.branches" :_diff-source-branch)
   (ids/slot-id (ids/fn-id "app.branches" :_diff-apply-source-shaped) :source-branch)
   (ids/fn-id "app.branches" :_target-branch)
   (ids/slot-id (ids/fn-id "app.branches" :_diff-apply-target-shaped) :target-branch)})


(defn- redundant-renderer-default?
  "An authenticated MCP selector already falls back to this same archived branch writer."
  [{:keys [bindings fields] :as ctx} path replacement reader default]
  (when (and (= mcp-dispatch (:origin-fn-id replacement))
             (selector? replacement) (branch-row-reader? (covered-row ctx path reader))
             (= (:target-path replacement) (:target-path default)))
    (when-let [{:keys [fn-id id scope-path target-path projection-path] :as stored} (covered-row ctx path default)]
      (when (and (rows/default-source? stored) (false? (:value-present stored))
                 (= [] (:projection-scope-path stored)) (= 1 (count projection-path) (count target-path))
                 (not-any? some? (map stored [:org-id :type-override-fn-id :required :description
                                              :terminal :public-name :resolver-fn-id :ref-fn-id])))
        (let [writer-id (ids/binding-id fn-id (first projection-path))
              writer (some-> (bindings writer-id) rows/normalize)
              dest (diff-renderer-ports (:ref-fn-id writer))
              origin (:origin-use-path replacement)
              renderer-scope (:origin-use-path reader)
              relative (subvec renderer-scope (count origin))
              donor (:origin-use-path default)]
          (when (and dest (= id (migration/derived-id :archived-ordinary-lexical-reader writer-id scope-path target-path))
                     (= [fn-id [] projection-path "ref"]
                        (mapv writer [:fn-id :scope-path :target-path :expression-kind]))
                     (= (:projection-path reader) [(get-in fields [dest :source-slot-id])])
                     (<= (count origin) (count donor) (count renderer-scope))
                     (= origin (subvec donor 0 (count origin))
                        (subvec renderer-scope 0 (count origin)))
                     (= donor (subvec renderer-scope 0 (count donor))))
            (let [relay-id (migration/derived-id :archived-branch-renderer-input mcp-dispatch relative [dest] writer-id)
                  relay (some-> (bindings relay-id) rows/normalize)]
              (and relay (= [mcp-dispatch relative [dest] "projection" false]
                            (mapv relay [:fn-id :scope-path :target-path :expression-kind :value-present]))
                   (= [(subvec donor (count origin)) projection-path]
                      (mapv relay [:projection-scope-path :projection-path]))
                   (not-any? some? (map relay [:org-id :type-override-fn-id :required :description
                                               :terminal :public-name :resolver-fn-id :ref-fn-id]))))))))))


(defn- preview-fallback?
  "The preview callback can override only an archived nil lookup default
   or the page title alias. Both must keep their exact original fallback."
  [ctx replacement old stored]
  (let [handler (ids/fn-id "app.editor" :_pv-handler)
        id (:id replacement)
        prefix (:origin-use-path replacement)
        site (:origin-use-path old)
        row (some-> (get-in ctx [:bindings id]) rows/normalize)]
    (when (and (= handler (:origin-fn-id replacement)) (selector? row)
               (< (count prefix) (count site)) (= prefix (subvec site 0 (count prefix)))
               (not-any? some? (map stored [:org-id :type-override-fn-id :required :description
                                            :terminal :public-name :resolver-fn-id :ref-fn-id :value])))
      (let [scope (:scope-path stored)
            owner (:fn-id stored)
            field (ids/slot-id (ids/fn-id "core.collections" :get) :default)
            page (ids/fn-id "app.editor" :_pv-page-html)
            title (ids/slot-id (ids/fn-id "web.html" :html-page) :title)
            label (ids/slot-id page :pv-title)
            operand (fn [port]
                      (let [key (migration/derived-id :callback-envelope-operand id port)
                            arg (some-> (get-in ctx [:bindings key]) rows/normalize)]
                        (when (= [handler (conj (:scope-path row) id) [(ids/slot-id selector-id port)]]
                                 ((juxt :fn-id :scope-path :target-path) arg)) arg)))
            literal? (fn [port value]
                       (= ["value" true value] ((juxt :expression-kind :value-present :value) (operand port))))]
        (cond
          (= owner (ids/fn-id "app.lookups" :fn-ns-path))
          (and (= ["value" true [field] (migration/derived-id :archived-ns-path-default owner scope field)]
                  (mapv stored [:expression-kind :value-present :target-path :id]))
               (literal? :preferred field) (literal? :secondary :default) (literal? :fallback nil))

          (= owner page)
          (and (= [(ids/binding-id page title) [] [(migration/derived-id :public-html-field title)] [label]]
                  (mapv stored [:id :scope-path :target-path :projection-path]))
               (exact-projection-fallback? [] [label] stored)
               (literal? :preferred (ids/slot-id (ids/fn-id "web.html" :_html-title-children) :title))
               (literal? :secondary nil)
               (when-let [fallback (operand :fallback)]
                 (exact-projection-fallback? (subvec site (count prefix)) [label] fallback))))))))


(def ^:private action-handlers
  #{(ids/fn-id "web.crud" :create-entity-handler)
    (ids/fn-id "web.crud" :update-entity-handler)})


(defn form-projection?
  "Only the form handler may supply these generated parser projections."
  [handler {:keys [fn-id id scope-path target-path public-root] :as row}]
  (and (action-handlers handler) (seq scope-path) (not public-root)
       (forwarding-source row)
       (or (= id (migration/derived-id :entity-parser-input fn-id scope-path target-path))
           (and (= id (migration/derived-id :inherited-reader fn-id scope-path target-path))
                (or (and (= fn-id (ids/fn-id "web.crud" :parse-service-from-form))
                         (= [(ids/slot-id fn-id :form-data)] (:projection-path row)))
                    (and (= fn-id (ids/fn-id "web.crud" :extract-entity-params))
                         (= [(ids/slot-id fn-id :request)] (:projection-path row))))))))


(def ^:private form-end (ids/slot-id (ids/fn-id "core.strings" :subs) :end))


(defn- captured-form-end?
  "The generated omission belongs to the standalone unary map. At a
   proved handler occurrence the same port has an explicit outer capture."
  [{:keys [bindings]} path local {:keys [id origin-fn-id target-path terminal required] :as omission}]
  (when (and terminal (false? required) (seq path) (= [form-end] target-path)
             (= id (migration/derived-id :omitted-callback-input origin-fn-id (peek path) form-end))
             (not-any? some? (map omission [:expression-kind :value :public-name :public-root :description
                                            :projection-path :projection-scope-path :type-override-fn-id]))
             (= origin-fn-id (:fn-id (bindings (peek path))))
             (= (ids/fn-id "web.crud" :_parse-fn-form-effects-strip-colon) (:ref-fn-id (bindings (peek path)))))
    (some (fn [{owner :origin-fn-id prefix :origin-use-path :as row}]
            (when (and (action-handlers owner) (= target-path (:target-path row))
                       (vector? prefix) (< (count prefix) (count path)) (= prefix (subvec path 0 (count prefix))))
              (let [via (subvec path (count prefix))
                    reader (migration/derived-id :public-reader owner via target-path)
                    selection (migration/derived-id :callback-envelope-lookup owner via target-path)
                    direct (bindings reader)
                    operand #(bindings (migration/derived-id :callback-envelope-operand selection %))]
                (and (true? (:public-root direct)) (= owner (:fn-id direct)) (= via (:scope-path direct))
                     (= target-path (:target-path direct) (forwarding-source direct))
                     (some-> (bindings selection) (plain-reference? owner via target-path selector-id))
                     (= form-end (:value (operand :preferred))) (= :end (:value (operand :secondary)))
                     (= target-path (forwarding-source (operand :fallback)))
                     (or (= reader (:id row)) (= selection (:id row))))))) local)))


(defn- forwarded-rows
  [structural? ctx [_ path] local]
  (let [claims (into {} (keep (fn [row]
                                (when-let [id (claimed-forwarding structural? ctx path row)]
                                  [(:id row) id]))) local)]
    (if (seq claims)
      (let [by-field (group-by :target-path (filter rows/occupied? local))
            defaults (group-by :target-path (filter rows/default-source? local))
            removed (into #{}
                          (mapcat (fn [{:keys [id target-path origin-use-path origin-fn-id] :as replacement}]
                                    (when-let [projection (claims id)]
                                      (let [[old & extra] (remove #(= id (:id %)) (by-field target-path))
                                            stored (when (= projection (:id old)) (covered-row ctx path old))
                                            lexical? (lexical-reader? ctx stored)
                                            archived? (or (archived-fallback? ctx replacement old stored)
                                                          (and stored (preview-fallback? ctx replacement old stored)))]
                                        (when (and (= projection (:id old)) (empty? extra)
                                                   (vector? (:origin-use-path old))
                                                   (or lexical? (generated-forwarding? stored) (form-projection? origin-fn-id stored)
                                                       (and (= origin-fn-id (ids/fn-id "app.secrets" :delete-secret-handler))
                                                            (installed-usage-reader? stored))
                                                       archived?
                                                       (query-reader (:fields ctx) stored))
                                                   (or lexical? archived? (selector? replacement) (form-data-reader? stored)
                                                       (and (= "value" (:expression-kind replacement))
                                                            (generated-forwarding? stored)
                                                            (some #{(ids/fn-id "app.editor" :_pv-page-html)}
                                                                  (inheritance/declaration-order ctx (:fn-id stored)))))
                                                   (or (< (count origin-use-path) (count (:origin-use-path old)))
                                                       (and (= origin-use-path (:origin-use-path old))
                                                            (action-result-reader? stored)
                                                            (some #{(:origin-fn-id old)}
                                                                  (butlast (inheritance/declaration-order ctx origin-fn-id))))))
                                          (cond-> [projection]
                                            archived? (into (comp (filter (partial redundant-renderer-default?
                                                                                   ctx path replacement old))
                                                                  (map :id))
                                                            (defaults target-path))))))))
                          local)]
        (filterv #(not (removed (:id %))) local))
      local)))


(defn with-forwarding
  "An executable callback requires a live, matching incoming route."
  [ctx scope local]
  (forwarded-rows false ctx scope
                  (if (some :terminal local)
                    (filterv #(not (captured-form-end? ctx (second scope) local %)) local)
                    local)))


(defn effective-action-rows
  "Use the same inherited action reader as compilation for structural
   collision checks. Every declared callback use must select the same
   local operand. Extra writers and unproved overlaps remain conflicts."
  [ctx owner inherited own]
  (let [all (concat inherited own)]
    (if-let [uses (seq (entries (get-in ctx [:fns owner])))]
      (let [by-address (group-by (juxt :scope-path :target-path) (filter rows/occupied? all))
            covered? (fn [{:keys [scope-path target-path id] :as row}]
                       (when (action-result-reader? row)
                         (let [peers (by-address [scope-path target-path])
                               [replacement] (remove #(= id (:id %)) peers)]
                           (and (= 2 (count peers)) (= owner (:fn-id replacement))
                                (= (count uses) (count (get-in ctx [:fns owner :constraint 1])))
                                (plain-reference? replacement owner scope-path target-path selector-id)
                                (every? (fn [[edge parent]]
                                          (let [local (mapv #(assoc % :scope-path [] :origin-fn-id (:fn-id %)
                                                                    :origin-use-path [edge]) peers)]
                                            (= [(:id replacement)]
                                               (mapv :id (forwarded-rows true ctx [parent (into [edge] scope-path)] local)))))
                                        uses)))))]
        (concat (remove covered? inherited) own))
      all)))


(defn parameters
  [ctx {:keys [binding-id target-fn-id]} original declarations expected]
  (let [row (some-> (get-in ctx [:bindings binding-id]) rows/normalize)
        {:keys [origin-field-id type kind]} (get declarations :arg)]
    (when (and (expected-dictionary? expected) (= "ref" (:expression-kind row))
               (= target-fn-id (:ref-fn-id row)) (= domain type) (= :input-field kind)
               (vector? original) (< 1 (count original)) (every? simple-keyword? original)
               (some (fn [[binding owner carrier]]
                       (and (= binding-id binding) (= (:fn-id row) owner)
                            (some #(= origin-field-id (:slot-id %)) (get-in ctx [:members carrier]))))
                     (owner-entries ctx target-fn-id)))
      original)))


(defn private-source-record
  "Resolve only the authorized selector's own projection into its envelope."
  [{:keys [bindings members fields] :as ctx} {:keys [fn-id id projection-scope-path projection-path]}]
  (when (and (= [] projection-scope-path) (= 1 (count projection-path)))
    (let [[field] projection-path
          candidates (into #{}
                           (keep (fn [[binding owner carrier local-ids]]
                                   (let [row (some-> (get bindings binding) rows/normalize)
                                         [member & more] (get members carrier)]
                                     (when (and (local-ids id) (= fn-id (:ref-fn-id row))
                                                (= owner (:fn-id row)) (= "ref" (:expression-kind row))
                                                (= handler-path (:target-path row))
                                                (= field (:slot-id member)) (empty? more)
                                                (= "arg" (get-in fields [field :name])))
                                       carrier))))
                           (owner-entries ctx fn-id))]
      (when (= 1 (count candidates)) (first candidates)))))


(defn- selector-operand
  [ctx locals selection port]
  (let [id (migration/derived-id :callback-envelope-operand (:id selection) port)
        row (some-> (get-in ctx [:bindings id]) rows/normalize)]
    (when (and (locals id)
               (= [id (:fn-id selection) (conj (:scope-path selection) (:id selection))
                   [(ids/slot-id selector-id port)]]
                  (mapv row [:id :fn-id :scope-path :target-path]))
               (not-any? some? (map row [:org-id :type-override-fn-id :required :description
                                         :terminal :public-name :resolver-fn-id :ref-fn-id])))
      row)))


(defn- selector-literal?
  [row predicate]
  (and (= "value" (:expression-kind row)) (true? (:value-present row))
       (predicate (:value row))))


(defn selector-lookup
  "Recognize the native lookup emitted at one authenticated callback read."
  [ctx [_ path] row]
  (when (selector? row)
    (when-let [{:keys [id fn-id scope-path target-path] :as selection} (covered-row ctx path row)]
      (when (and (vector? scope-path)
                 (= id (migration/derived-id :callback-envelope-lookup fn-id scope-path target-path)))
        (let [binding (peek (:origin-use-path row))
              [claim & extra] (filter (fn [[edge _ _ locals]] (and (= binding edge) (locals id)))
                                      (owner-entries ctx fn-id))
              [_ owner carrier locals] claim
              edge (some-> (get-in ctx [:bindings binding]) rows/normalize)]
          (when (and claim (empty? extra)
                     (= [binding owner "ref" fn-id handler-path]
                        (mapv edge [:id :fn-id :expression-kind :ref-fn-id :target-path])))
            (let [[envelope preferred secondary fallback]
                  (map #(selector-operand ctx locals selection %) [:envelope :preferred :secondary :fallback])]
              (when (and (or (seq scope-path)
                             ;; At the handler root require both identities of the same input.
                             (and (= target-path [(:value secondary)])
                                  (simple-keyword? (:value preferred))
                                  (= (name (:value preferred)) (get-in ctx [:fields (first target-path) :name]))
                                  (selector-literal? fallback nil?)))
                         (forwarding-source envelope)
                         (= carrier (private-source-record ctx envelope))
                         (selector-literal? preferred #(or (simple-keyword? %) (uuid? %)))
                         (selector-literal? secondary #(or (nil? %) (simple-keyword? %) (uuid? %)))
                         (or (= "projection" (:expression-kind fallback))
                             (selector-literal? fallback nil?)))
                {:host? (and (or (selector-literal? secondary #(or (nil? %) (uuid? %)))
                                 (and (= target-path [(:value preferred)])
                                      (= (get-in ctx [:fields (first target-path) :name])
                                         (when (simple-keyword? (:value secondary)) (name (:value secondary))))))
                             (selector-literal? fallback nil?))
                 :scoped-fallback? (= "projection" (:expression-kind fallback))}))))))))


(defn host-selector?
  "Recognize a callback's exact stored read of a supplied JVM callable."
  [ctx scope row]
  (:host? (selector-lookup ctx scope row)))


(defn classify-reference
  [local-host-selector? expected signature]
  (if (and local-host-selector? (= :any (:return signature)) (host/read-type expected))
    {:mode :callable-producer :actual-type :any}
    (reference/classify expected signature)))
