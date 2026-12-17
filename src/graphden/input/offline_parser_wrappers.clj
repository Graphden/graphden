(ns graphden.input.offline-parser-wrappers
  "Recover original inputs of wrappers around the migrated request parsers."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as html]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private parser (ids/fn-id "web.crud" :parse-json-body))
(def ^:private request (migration/derived-id :json-request-field parser))


(def ^:private request-ports
  (into #{} (map #(ids/slot-id (ids/fn-id "web.crud" %) :request))
        [:_request-body :_request-content-type]))


(defn- observed
  [trace kind marker]
  (into #{} (keep (fn [{:keys [reader origin]}]
                    (when (and (= kind (:kind origin)) (contains? request-ports (:slot-id reader))
                               (identical? marker (:value origin))
                               (or (= :absent kind) (= (:slot-id reader) (:input-key origin))))
                      reader))) (:reads trace)))


(defn- every-reader
  [graph owner]
  (let [entries (surface/surface-entries owner graph)
        physical (into #{} (keep #(when (= :request (:ext-name %)) (:slot-id %))) entries)]
    (when (= request-ports physical)
      (let [marker (Object.)
            other (zipmap (disj (:accepted (surface/surface-names owner graph)) :request) (repeat (Object.)))
            trace #(routes/origin-cell-index graph owner (surface/translate-arguments entries (merge other %)))
            [present omitted explicit-nil :as runs] (mapv trace [{:request marker} {} {:request nil}])
            readers (observed present :supplied marker)]
        (when (and (seq readers) (every? :complete? runs)
                   (= readers (observed explicit-nil :supplied nil))
                   (every? (observed omitted :absent nil) readers))
          {:readers readers :frames (into #{} (mapcat :frame-fn-ids) runs)})))))


(defn- projected-wrapper?
  [{:keys [graph row-ids members addresses]} scope field n]
  (when-let [callee (:ref-fn-id (row-ids (nth scope (dec n))))]
    (let [type-id (:id (migration/input-type-record {:id callee}))
          member (members [type-id request])
          [projection & others] (filter #(= [request] (:projection-path %))
                                        (addresses [callee (subvec scope n) field]))]
      (and (get-in graph [:fn-map callee])
           (= (:id member) (migration/derived-id :implicit-input-member callee request))
           (= "projection" (:expression-kind projection))
           (empty? (:projection-scope-path projection))
           (empty? others)))))


(defn- targets
  [{:keys [transport list-uses] :as layout} readers]
  (let [parser-paths (mapv (:reader transport) readers)]
    (when (every? some? parser-paths)
      (into #{} (map (fn [[uses field]]
                       (let [[scope] (scoped/replay-address list-uses [uses field])
                             parent (some #(when (projected-wrapper? layout scope field %) (subvec scope 0 %))
                                          (range 1 (count scope)))]
                         [(or parent scope) field])))
            parser-paths))))


(defn- candidate-owners
  [graph source]
  (let [seeds (into #{} (keep #(let [id (:id %)]
                                 (when (some #{parser} (lookups/inheritance-chain* id graph)) id))) (:fn source))
        writer-owners (into {} (map (juxt :id :fn-id)) (:binding source))
        edges (merge-with into
                          (group-by :ref-fn-id (:binding source))
                          (group-by :ref-fn-id (map #(assoc % :fn-id (writer-owners (:binding-id %)))
                                                    (:binding-list-item source))))]
    (loop [seen seeds following seeds]
      (if (seq following)
        (let [parents (into #{} (keep :fn-id) (mapcat edges following))
              pending (reduce disj parents seen)]
          (recur (into seen pending) pending))
        (reduce disj seen seeds)))))


(defn- wrapper-claim
  [{:keys [graph addresses births request-descriptors history root] :as layout} owner]
  (let [type-id (:id (migration/input-type-record {:id owner}))
        [stamp & later] (births owner)
        cutoff (:change-revision stamp)]
    (when (and (= root (:branch-id stamp)) (empty? later) (pos-int? cutoff)
               (nil? (:deleted-at stamp)) (nil? (get-in graph [:fn-map owner :org-id]))
               (not (request-descriptors type-id)))
      (when-let [{:keys [readers frames]} (every-reader graph owner)]
        (let [lineage (into #{} (mapcat #(lookups/inheritance-chain* % graph)) frames)]
          (when (every? #(<= (get history % Long/MAX_VALUE) cutoff) lineage)
            (when-let [claimed (seq (targets layout readers))]
              (when-not (some (fn [[scope path]] (addresses [owner scope path])) claimed)
                {:type-id type-id :shape (set claimed) :stamp stamp}))))))))


(defn- wrapper-claims
  [source plan with-schema history root]
  (let [graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                      :bindings (:binding source) :list-items (:binding-list-item source)})
        rows (get-in plan [:additions :input-binding])
        slots (concat (:slot source) (get-in plan [:additions :slot]))
        request-slots (into #{} (keep #(when (= "request" (:name %)) (:id %))) slots)
        member-rows (get-in plan [:additions :fn-slot])
        request-descriptors (into #{} (keep #(when (request-slots (:slot-id %)) (:fn-id %))) member-rows)
        row-ids (into {} (map (juxt :id identity)) rows)
        migrated (into #{} (keep #(when (and (:list-append %) (= "ref" (:expression-kind (row-ids (:id %))))) (:id %))) (:binding source))
        list-uses (scoped/list-uses source row-ids migrated root)
        members (into {} (map (juxt (juxt :fn-id :slot-id) identity)) member-rows)
        addresses (group-by (juxt :fn-id :scope-path :target-path) rows)
        layout {:transport (scoped/parser-transport source graph row-ids list-uses plan)
                :graph graph :row-ids row-ids :members members :addresses addresses :list-uses list-uses
                :births (group-by :fn-id (:fn-version source))
                :request-descriptors request-descriptors :history history :root root}
        ;; Do not introduce a new intermediate input on a path already
        ;; routed through that wrapper to the parser in a surrounding scope.
        blocked (into #{} (mapcat (fn [{:keys [scope-path target-path expression-kind]}]
                                    (when (and (= [request] target-path) expression-kind)
                                      (keep #(:ref-fn-id (row-ids %)) (butlast scope-path))))) rows)
        inherited (into #{} (mapcat :parent-ids) (:fn source))]
    {:layout layout
     :claims (when (:transport layout)
               (with-schema
                 #(into {} (keep (fn [owner] (when-let [claim (wrapper-claim layout owner)] [owner claim])))
                        (remove (some-fn blocked inherited) (sort (candidate-owners graph source))))))}))


(defn- stamp-row
  [row key stamp]
  (assoc (merge row (select-keys stamp [:branch-id :change-id :change-revision :author-id :author-label :created-at]))
         key (:id row) :id (migration/derived-id :json-wrapper-version (:id row) (:id stamp))))


(defn- install
  [source plan with-schema history root]
  (let [{:keys [claims layout]} (wrapper-claims source plan with-schema history root)
        captured (into {} (map (fn [[owner {:keys [shape]}]] [owner shape])) claims)
        edges (into {} (keep (fn [{:keys [id ref-fn-id]}] (when ref-fn-id [id ref-fn-id]))) (get-in plan [:additions :input-binding]))
        base-members (group-by :fn-id (get-in plan [:additions :fn-slot]))]
    (reduce-kv
      (fn [plan owner {:keys [type-id shape stamp]}]
        (let [position (inc (reduce max -1 (keep :position (base-members type-id))))
              shorten (fn [[scope path]]
                        (let [scope (or (some (fn [n]
                                                (let [callee (edges (nth scope (dec n)))]
                                                  (when (contains? (captured callee) [(subvec scope n) path])
                                                    (subvec scope 0 n))))
                                              (range 1 (count scope)))
                                        scope)
                              existing (some #(when (projected-wrapper? layout scope path %) (subvec scope 0 %))
                                             (range 1 (count scope)))]
                          [(or existing scope) path]))
              requests (into #{} (map shorten) shape)
              member {:id (migration/derived-id :json-wrapper-member owner request)
                      :fn-id type-id :slot-id request :position position}
              rows (mapv (fn [[scope path]]
                           {:id (migration/derived-id :json-wrapper-route owner scope path)
                            :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                            :projection-scope-path [] :projection-path [request] :value-present false}) (sort requests))]
          (-> plan
              (update-in [:additions :fn-slot] conj member)
              (update-in [:additions :fn-slot-version] conj (stamp-row member :fn-slot-id stamp))
              (update-in [:additions :input-binding] into rows)
              (update-in [:additions :input-binding-version] into (map #(stamp-row % :input-binding-id stamp)) rows)
              (update-in [:mapping :binding-origins] into
                         (map (fn [{:keys [scope-path target-path id]}] [[[owner scope-path] target-path] id])) rows))))
      plan claims)))


(defn replay
  "Project a wrapper's original free request into its checked parser calls.
   Reserved port identities and original revision stamps come from the snapshot."
  [source plan with-schema history]
  (let [[root & siblings] (:branch source)]
    (if (and history root (empty? siblings) (nil? (:base-branch-id root)) (empty? (:branch-merge source))
             (some #(= request (:id %)) (get-in plan [:additions :slot])))
      (install source plan with-schema @history (:id root))
      plan)))


(def ^:private mcp-upsert (ids/fn-id "app.mcp" :_mcp-tool-upsert))
(def ^:private mcp-upsert-outcome (ids/fn-id "app.mcp" :_mcp-upsert-outcome))
(def ^:private mcp-upsert-result (ids/fn-id "app.mcp" :_mcp-upsert-result))
(def ^:private try-id (ids/fn-id "core.system" :try))
(def ^:private try-body (ids/slot-id try-id :body))


(defn- upsert-request-reads
  [graph]
  (let [body (get-in graph [:binding-by-fn-slot [mcp-upsert-outcome try-body]])
        id (ids/binding-id mcp-upsert-outcome try-body)
        callback [mcp-upsert-outcome try-body mcp-upsert-result id]]
    (when (and (= [id mcp-upsert-outcome try-body mcp-upsert-result]
                  ((juxt :id :fn-id :slot-id :ref-fn-id) body))
               (= [try-id] (get-in graph [:fn-map mcp-upsert-outcome :parent-ids]))
               (nil? (:org-id body)) (nil? (get-in graph [:fn-map mcp-upsert :org-id])))
      (when-let [{:keys [readers]} (every-reader graph mcp-upsert)]
        (when (every? (fn [{:keys [uses callbacks]}]
                        (or (empty? callbacks) (and (= [callback] callbacks) (some #{id} uses))))
                      readers)
          readers)))))


(defn- outer-request-port
  [{:keys [addresses members row-ids descriptors versions stamp]} [original path]]
  (loop [scope original]
    (if-let [outer
             (some (fn [n]
                     (let [callee (:ref-fn-id (row-ids (nth scope (dec n))))
                           [row & others] (addresses [callee (subvec scope n) path])
                           [version & later] (versions (:id row))
                           fields [:fn-id :scope-path :target-path :expression-kind :value-present
                                   :projection-scope-path :projection-path]
                           origin [:branch-id :change-id :change-revision]]
                       (when (and row version (empty? others) (empty? later)
                                  (nil? (:org-id row)) (nil? (:deleted-at version))
                                  (= [callee (subvec scope n) path "projection" false [] [request]]
                                     (mapv row fields) (mapv version fields))
                                  (= (mapv stamp origin) (mapv version origin))
                                  (members [(descriptors callee) request])
                                  (empty? (addresses [callee [] [request]])))
                         (subvec scope 0 n))))
                   (range 1 (count scope)))]
      (recur outer)
      [scope path])))


(defn replay-mcp-request
  "Preserve the upsert tool's original request in the ordinary and try-body readers."
  [source plan {:keys [graph latest cuts births]}]
  (let [[root & siblings] (:branch source)
        [stamp & newer] (filter #(= mcp-upsert (:fn-id %)) (:fn-version source))
        birth (get births mcp-upsert)]
    (if (and graph root (empty? siblings) (empty? (:branch-merge source)) (nil? (:base-branch-id root))
             stamp (empty? newer) (nil? (:deleted-at stamp)) (uuid? (:change-id stamp))
             (= (:id root) (:branch-id stamp)) (pos-int? birth) (= birth (:change-revision stamp)))
      (let [{:keys [by-id fns fields members]} (ordinary/index-target source plan)
            descriptors (update-vals fns :input-type-fn-id)
            input (descriptors mcp-upsert)
            member-rows (members input)
            original (graph latest)
            readers (upsert-request-reads original)]
        (if (and (seq readers) (uuid? input) (contains? fns input) (contains? fields request)
                 (not-any? #(= "request" (get-in fields [(:slot-id %) :name])) member-rows)
                 (every? #(= readers (upsert-request-reads (graph %))) (subseq cuts >= birth < latest)))
          (let [lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                uses (scoped/list-uses source by-id lists (:id root))
                layout {:graph original :row-ids by-id :list-uses uses :descriptors descriptors
                        :transport (scoped/parser-transport source original by-id uses plan)
                        :members (into {} (map (juxt (juxt :fn-id :slot-id) identity)) (mapcat val members))
                        :addresses (group-by (juxt :fn-id :scope-path :target-path) (vals by-id))
                        :versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
                        :stamp stamp}
                paths (when (:transport layout)
                        (targets layout (map #(assoc % :callbacks []) readers)))
                reads (mapv (fn [[scope path]]
                              {:id (migration/derived-id :archived-mcp-upsert-request mcp-upsert scope path)
                               :fn-id mcp-upsert :scope-path scope :target-path path :expression-kind "projection"
                               :projection-scope-path [] :projection-path [request] :value-present false})
                            (sort (into #{} (map (partial outer-request-port layout)) paths)))
                member {:id (ids/fn-slot-id input request) :fn-id input :slot-id request}
                claim {:name "request" :member member :stamp stamp :reads reads
                       :position (inc (reduce max -1 (keep :position member-rows)))}]
            (if (seq reads)
              (or (ordinary/install-group
                    source plan [claim]
                    (fn [target]
                      (try
                        (doseq [row reads]
                          (inputs/validate-row! (assoc target :bindings (:by-id target)) row))
                        true
                        (catch clojure.lang.ExceptionInfo error
                          (if (= :input/invalid-row (:type (ex-data error))) false (throw error))))))
                  plan)
              plan))
          plan))
      plan)))


(def ^:private method-port (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler))


(defn- parser-method
  [graph owner]
  (let [row (get-in graph [:binding-by-fn-slot [owner method-port]])
        handler (:ref-fn-id row)
        params (mapv keyword (get-in graph [:fn-map handler :lambda-params]))]
    (when (and (= (:id row) (ids/binding-id owner method-port))
               (nil? (:org-id row)) (nil? (get-in graph [:fn-map handler :org-id]))
               (uuid? handler) (= 2 (count params))
               (contains? #{#{:request :default} #{:request :storage-query}} (set params)))
      [row handler params])))


(defn- archived-method-reads
  [graph handler transport list-uses root prefix]
  (let [marker (Object.)
        entries (surface/surface-entries handler graph)
        arguments (surface/translate-arguments entries {:request marker :default (Object.) :storage-query (Object.)})
        trace (routes/origin-cell-index graph handler arguments)
        selected (filter #(request-ports (get-in % [:reader :slot-id])) (:reads trace))]
    (when (and transport (:complete? trace) (seq selected)
               (every? #(identical? marker (get-in % [:origin :value])) selected))
      (let [addresses (mapv (fn [{:keys [reader]}]
                              (when-let [[scope path] (transport reader)]
                                (let [[scope fields] (scoped/replay-address list-uses [scope path])]
                                  [[root (into prefix scope)] fields]))) selected)]
        (when (every? some? addresses) (set addresses))))))


(defn- closed-parser-method
  [{:keys [plan target index trusted history current stamps list-uses transports]} owner]
  (when-let [[writer handler params :as method] (parser-method current owner)]
    (when-let [stamp (ordinary/archived-writer-stamp stamps writer)]
      (let [analyze (fn [indexed] (:analysis (compile/analyze-stored (view/collect-frozen owner indexed) owner trusted)))
            before (analyze index)
            leaves (filter #(= :input-field (:kind %)) (vals (get-in before [:public-input :routes])))
            leaked (set (map :address leaves))
            matching? (fn [edge]
                        (= [(:id writer) handler :graph-callable]
                           ((juxt :binding-id :target-fn-id :mode) edge)))
            [edge & more] (filter matching? (:dependencies before))
            [root prefix] (:to edge)
            port (:from edge)
            shape (fn [analysis]
                    [(select-keys (get-in analysis [:scopes [] :signature]) [:return :effects :execution])
                     (get-in analysis [:closures port :raw-envelope-parameters])])
            cuts (subseq (:cuts history) >= (:change-revision stamp))
            selected (fn [cut]
                       (let [old ((:graph history) cut)]
                         (when (and (= method (parser-method old owner))
                                    (empty? (:accepted (surface/surface-names owner old))))
                           (archived-method-reads old handler (:reader (transports cut)) list-uses owner prefix))))]
        (when (and (= owner root) (= [method-port] (second port)) (empty? more) (seq prefix) (seq cuts) (seq leaked)
                   (= params (second (shape before)))
                   (every? #(= [request false true] ((juxt :origin-field-id :required-now? :whole-bindable?) %)) leaves)
                   (every? (fn [[[owner-id scope] field]]
                             (and (= [owner [request]] [owner-id field])
                                  (= prefix (subvec scope 0 (min (count prefix) (count scope)))))) leaked))
          (let [reads (mapv selected cuts)]
            (when (and (every? seq reads) (apply = reads)
                       (every? (fn [[[root scope] _ :as address]]
                                 (and (= owner root) (not (leaked address))
                                      (get-in before [:scopes scope :bindings address]))) (first reads)))
              (let [rows (mapv (fn [[[_ scope] path]]
                                 {:id (migration/derived-id :archived-parser-method-default owner scope path)
                                  :fn-id owner :scope-path scope :target-path path
                                  :expression-kind "value" :value-present true :value nil})
                               (sort-by pr-str leaked))
                    after (analyze (update-in index [:bindings owner] into rows))]
                (when (and (empty? (get-in after [:public-input :root :fields]))
                           (= (shape before) (shape after)))
                  (let [updated (html/install-projections plan target rows [stamp])]
                    (when-not (identical? updated plan) updated)))))))))))


(defn replay-mounted-parser-defaults
  "Close unused parser inputs at archived method factories with checked raw request handling."
  [source plan history trusted]
  (let [[branch & siblings] (:branch source)]
    (if (and branch (empty? siblings) (nil? (:base-branch-id branch)) (empty? (:branch-merge source)))
      (let [current ((:graph history) (:latest history))
            index (ordinary/index-target source plan)
            target (migration/target-snapshot source plan)
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            list-uses (scoped/list-uses source (:by-id index) lists (:id branch))
            transports (memoize #(scoped/parser-transport source ((:graph history) %) (:by-id index) list-uses plan))
            stamps {:branch (:id branch) :writers (group-by :binding-id (:binding-version source))
                    :functions (group-by :fn-id (:fn-version source))}
            options {:target target :index index :trusted trusted :history history :current current
                     :stamps stamps :list-uses list-uses :transports transports}
            candidates (filter (fn [id]
                                 (let [name (get-in current [:fn-map id :name])]
                                   (and name (= id (ids/fn-id "app.routes" (keyword name))))))
                               (candidate-owners current source))]
        (reduce (fn [current owner]
                  (try
                    (or (closed-parser-method (assoc options :plan current) owner) current)
                    (catch clojure.lang.ExceptionInfo error
                      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                        current
                        (throw error)))))
                plan (sort candidates)))
      plan)))


(def ^:private form-dispatch (ids/fn-id "web.crud" :_create-entity-data-or-error))
(def ^:private form-attempt (ids/fn-id "web.crud" :_create-entity-data-attempt))


(def ^:private form-parsers
  (into #{} (map #(ids/fn-id "web.crud" %))
        [:parse-fn-from-form :parse-ns-from-form :parse-slot-from-form :parse-fn-slot-from-form
         :parse-binding-from-form :parse-binding-list-item-from-form :parse-service-create-from-form]))


(defn- dispatch-readers
  [writer graph]
  (let [row (get-in graph [:binding-by-fn-slot [form-dispatch (:slot-id writer)]])]
    (when (and (= (:id writer) (:id row))
               (= #{:request} (:accepted (surface/surface-names form-dispatch graph))))
      (let [entries (surface/surface-entries form-dispatch graph)
            supplied (fn [value] (surface/translate-arguments entries {:request value}))
            observe (fn [arguments]
                      (let [{:keys [complete? readers-by-origin]}
                            (routes/reference-reader-index graph form-dispatch row arguments)]
                        (when complete?
                          (into #{} (comp (filter (fn [[origin]] (= (:id writer) (:binding-id origin))))
                                          (mapcat val))
                                readers-by-origin))))
            readers (observe {})]
        (when (and (seq readers) (= readers (observe (supplied (Object.))) (observe (supplied nil))))
          readers)))))


(defn- dispatch-projection
  [index graph list-uses form-port [[body clause :as path] _]]
  (let [wrapper (get-in index [:by-id clause :ref-fn-id])
        [local-parser & others] (get-in graph [:fn-map wrapper :parent-ids])
        input (get-in index [:fns wrapper :input-type-fn-id])
        [member & duplicate] (filter #(= "form-data" (get-in index [:fields (:slot-id %) :name])) (get-in index [:members input]))
        field (:slot-id member)
        original (get-in graph [:binding-by-fn-slot [wrapper field]])]
    (when (and (= form-attempt (get-in index [:by-id body :ref-fn-id]))
               (form-parsers local-parser) (empty? others) (empty? duplicate) (uuid? field)
               (= (:id original) (ids/binding-id wrapper field))
               (not-any? some? (map original [:ref-fn-id :type-override-fn-id :resolver-fn-id :value :required :terminal]))
               (not (:value-present original)))
      (let [[scope target] (scoped/replay-address list-uses [path [field]])]
        [local-parser {:id (migration/derived-id :archived-form-dispatch-input form-dispatch scope target)
                       :fn-id form-dispatch :scope-path scope :target-path target
                       :expression-kind "projection" :value-present false
                       :projection-scope-path [] :projection-path [form-port]}]))))


(defn- install-dispatch
  [source plan current branch stamp edge readers]
  (let [index (ordinary/index-target source plan)
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        list-uses (scoped/list-uses source (:by-id index) lists branch)
        groups (group-by #(subvec (:uses %) 0 2) readers)
        projections (mapv (partial dispatch-projection index current list-uses (:slot-id edge)) (sort-by key groups))]
    (when (and (= (count form-parsers) (count projections))
               (= form-parsers (set (map first projections))))
      (reduce (fn [out [_ row]]
                (let [added (ordinary/append-archived-projection out index stamp row)]
                  (if (identical? added out) (reduced nil) added)))
              plan projections))))


(defn replay-form-dispatch
  "Give each lazy parser the original computed form inside the try body."
  [source plan {:keys [graph latest cuts]}]
  (let [[branch & siblings] (:branch source)]
    (or (when (and graph latest (uuid? (:id branch)) (empty? siblings) (nil? (:base-branch-id branch))
                   (empty? (:branch-merge source)))
          (let [current (graph latest)
                [edge & others] (filter #(and (= (ids/fn-id "web.crud" :_create-form-data) (:ref-fn-id %))
                                              (= "form-data" (get-in current [:slot-map (:slot-id %) :name])))
                                        (get-in current [:bindings-by-fn form-dispatch]))
                stamp (ordinary/archived-writer-stamp
                        {:branch (:id branch) :writers (group-by :binding-id (:binding-version source))
                         :functions (group-by :fn-id (:fn-version source))}
                        edge)]
            (when (and stamp (empty? others))
              (let [observe (partial dispatch-readers edge)
                    readers (observe current)]
                (when (and (seq readers) (every? #(<= 2 (count (:uses %))) readers)
                           (every? #(= readers (observe (graph %))) (subseq cuts >= (:change-revision stamp) < latest)))
                  (install-dispatch source plan current (:id branch) stamp edge readers))))))
        plan)))
