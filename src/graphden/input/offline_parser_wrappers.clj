(ns graphden.input.offline-parser-wrappers
  "Recover the single public request of wrappers around the migrated JSON parser."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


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
    (loop [seen seeds next seeds]
      (if (seq next)
        (let [parents (into #{} (keep :fn-id) (mapcat edges next))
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
    (when (:transport layout)
      (with-schema
        #(into {} (keep (fn [owner] (when-let [claim (wrapper-claim layout owner)] [owner claim])))
               (remove (some-fn blocked inherited) (sort (candidate-owners graph source))))))))


(defn- stamp-row
  [row key stamp]
  (assoc (merge row (select-keys stamp [:branch-id :change-id :change-revision :author-id :author-label :created-at]))
         key (:id row) :id (migration/derived-id :json-wrapper-version (:id row) (:id stamp))))


(defn- install
  [source plan with-schema history root]
  (let [claims (wrapper-claims source plan with-schema history root)
        captured (into {} (map (fn [[owner {:keys [shape]}]] [owner shape])) claims)
        edges (into {} (keep (fn [{:keys [id ref-fn-id]}] (when ref-fn-id [id ref-fn-id]))) (get-in plan [:additions :input-binding]))
        base-members (group-by :fn-id (get-in plan [:additions :fn-slot]))]
    (reduce-kv
      (fn [plan owner {:keys [type-id shape stamp]}]
        (let [position (inc (reduce max -1 (keep :position (base-members type-id))))
              shorten (fn [[scope path :as original]]
                        (or (some (fn [n]
                                    (let [callee (edges (nth scope (dec n)))]
                                      (when (contains? (captured callee) [(subvec scope n) path])
                                        [(subvec scope 0 n) path])))
                                  (range 1 (count scope)))
                            original))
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
