(ns graphden.input.offline-layout-pipeline
  "Move the handler's proved layout reads down to their shared computation."
  (:require
    [graphden.input.layout-reads :as layout]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(def ^:private app (partial ids/fn-id "app.layout"))
(def ^:private compute (app :_compute-layout))
(def ^:private fetch (app :get-layout-data))
(def ^:private handler (app :_layout-api-handler))
(def ^:private node (app :_layout-node-with-strip-facts))
(def ^:private parsed (ids/slot-id compute :parsed))
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- move
  [idx]
  (let [callers (get (public/callers idx #{fetch}) fetch)
        local (filter #(seq (:scope-path %)) (get-in idx [:bindings fetch]))
        prior (paths/slot idx fetch "parsed")
        writer (paths/local-row idx fetch prior)
        prefix (one (set (map (fn [[row n]] (subvec (:scope-path row) 0 n)) callers)))]
    (prove! (and (= [compute] (get-in idx [:fns fetch :parent-ids]))
                 (= (app :_parse-layout-request) (:ref-fn-id writer))
                 (= 19 (count callers)) (= 4 (count local)) (= 2 (count prefix))
                 (= 3 (count (filter #(= [prior] (:projection-path %)) local)))))
    (into {(:id writer) [writer (assoc writer :target-path [parsed])]}
          (concat
            (for [[row n] callers
                  :let [trim (fn [via] (prove! (= prefix (vec (take n via)))) (subvec via n))]]
              (do
                (prove! (= handler (:fn-id row)))
                [(:id row) [row (cond-> (assoc row :fn-id compute :scope-path (trim (:scope-path row)))
                                  (:projection-scope-path row) (update :projection-scope-path trim))]]))
            (for [row local]
              [(:id row) [row (cond-> (assoc row :fn-id compute)
                                (= [prior] (:projection-path row)) (assoc :projection-path [parsed]))]])))))


(defn- relocate
  [plan edits]
  (let [origins (get-in plan [:mapping :binding-origins])
        shape (juxt address :ref-fn-id :expression-kind :projection-path :projection-scope-path :type-override-fn-id)
        rewrite (fn [key rows]
                  (prove! (= (zipmap (keys edits) (repeat 1)) (frequencies (filter edits (map key rows)))))
                  (mapv (fn [row]
                          (if-let [[prior after] (edits (key row))]
                            (do (prove! (and (= (shape row) (shape prior)) (nil? (:deleted-at row))))
                                (merge row (select-keys after [:fn-id :scope-path :target-path :projection-path :projection-scope-path])))
                            row)) rows))]
    (prove! (and (= 24 (count edits) (count (set (map (comp address second val) edits))))
                 (every? (fn [[id [before after]]]
                           (and (= id (origins (address before))) (not (contains? origins (address after))))) edits)))
    (-> plan
        (update-in [:additions :input-binding] (partial rewrite :id))
        (update-in [:additions :input-binding-version] (partial rewrite :input-binding-id))
        (assoc-in [:mapping :binding-origins]
                  (reduce (fn [acc [id [before after]]]
                            (assoc (dissoc acc (address before)) (address after) id)) origins edits)))))


(defn- declare-parse
  [source plan idx]
  (let [prior (paths/slot idx fetch "parsed")
        field (assoc (get-in idx [:fields prior]) :id parsed :source-slot-id nil)
        input (fn [id] (get-in idx [:fns id :input-type-fn-id]))
        member (fn [id] {:id (ids/fn-slot-id (input id) parsed) :fn-id (input id) :slot-id parsed :position 3})
        old (one (filter #(and (= prior (:slot-id %)) (= (input fetch) (:fn-id %))) (get-in plan [:additions :fn-slot])))
        version (one (filter #(= (:id old) (:fn-slot-id %)) (get-in plan [:additions :fn-slot-version])))
        stripped (-> plan
                     (update-in [:additions :fn-slot] #(filterv (complement #{old}) %))
                     (update-in [:additions :fn-slot-version] #(filterv (complement #{version}) %)))
        add (changes/install source stripped idx [{:slot field :member (member compute)} {:member (member fetch)}]
                             [compute fetch] :layout-parse-member)]
    (prove! (and (= (ids/primitive-fn-id :any) (:type-fn-id field))
                 (= 3 (:position old) (:position version)) (nil? (:deleted-at version))))
    (reduce (fn [p owner]
              (let [claim [(str parsed) (str (:type-fn-id field)) (str (:id (member owner))) 3 layout/parsed]
                    attach (fn [row] (prove! (nil? (:constraint row))) (assoc row :constraint [receipt/tag [claim]]))]
                (-> p
                    (update-in [:additions :fn] changes/revise :id (input owner) attach)
                    (update-in [:additions :fn-version] changes/revise :fn-id (input owner) attach))))
            add [compute fetch])))


(defn- proposal
  [edits idx graph uses original _]
  (let [readers (original #(:readers (routes/supplied-reader-ownership graph node :item)))
        item (paths/slot idx node "item")
        rows (for [reader readers :when (seq (:uses reader))] [(:slot-id reader) (:uses reader)])]
    (prove! (and (= 5 (count readers)) (= 4 (count rows))
                 (every? (fn [[id [_ after]]]
                           (= (address after) (address (get-in idx [:by-id id])))) edits)))
    [{:callers [handler (ids/fn-id "app.routes" :layout-api)]
      :changes [{:rows (vec (sort-by :id (for [[slot path] rows]
                                           (paths/project node item (scoped/replay-address uses [path [slot]])))))}]}]))


(defn replay
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (= 1 (count (:branch source))) (pending compute) (pending fetch))
      (try
        (let [idx (ordinary/index-target source plan)
              edits (move idx)
              _ (prove! (= 1 (count (set (map (:births history) [compute fetch handler node])))))
              base (declare-parse source (relocate plan edits) idx)
              candidate (mounted/replay source base history original trusted
                                        {:operations {compute true fetch true} :companions {node true}
                                         :labels {compute [:graph :parsed] fetch [:parsed] node [:test :then :item]}
                                         :observe-at (partial proposal edits) :version-kind :layout-node-item})]
          (if (identical? candidate base) plan candidate))
        (catch clojure.lang.ExceptionInfo error
          (if (= "graphden.input.offline-reader-paths" (some-> error ex-data :type namespace)) plan (throw error))))
      plan)))


(defn- stage-history
  "When a reference gains an intermediate stage, the existing readers
   initially descend straight into its child. Keep both paths on the same
   identities. Readers introduced by the new stage have no earlier row."
  [steps edge via start change routes]
  (let [path (fn [xs]
               (if (= edge (first xs))
                 (when (= via (second xs)) (into [edge] (drop 2 xs)))
                 xs))
        by-id (into {} (map (juxt :id identity)) routes)
        step (fn [id]
               (or (steps id)
                   (when-let [adapter (by-id id)]
                     (prove! (= (ids/fn-id "core.logic" :const) (:ref-fn-id adapter)))
                     (steps (peek (:scope-path adapter))))))
        record (fn [{:keys [scope-path projection-scope-path] :as row}]
                 (let [before (path scope-path)
                       source (path projection-scope-path)
                       prior (when (and before (or (nil? projection-scope-path) source))
                               (cond-> (assoc row :scope-path before)
                                 source (assoc :projection-scope-path source)))
                       events (mapv step (remove #{edge via} (concat scope-path projection-scope-path)))
                       _ (prove! (every? some? events))
                       stamp (last (sort-by (juxt :created-at :id) (conj events start)))
                       earlier? (neg? (compare (:created-at stamp) (:created-at change)))
                       changed? (not= prior row)]
                   {:stamp (if (and earlier? changed?) change stamp)
                    :prior (when (and prior changed? earlier?) (ordinary/projection-version stamp prior))}))
        entries (mapv record routes)]
    {:adapter-stamps (zipmap (map :id routes) (map :stamp entries))
     :prior-readers (vec (keep :prior entries))}))


(defn- parse-member
  [{:keys [target stock input-events root]} owner stamp]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        member (one (filter #(= parsed (:slot-id %)) (get-in stock [:members input])))
        field (get-in stock [:fields parsed])
        birth (revisions/single-root-event root (input-events input))
        constraint (get-in stock [:fns input :constraint])]
    (prove! (and birth (neg? (compare (:created-at birth) (:created-at stamp)))
                 (nil? (:constraint birth)) (nil? (get-in target [:fns input :constraint]))
                 (not (get-in target [:fields parsed]))
                 (= [receipt/tag [[(str parsed) (str (:type-fn-id field)) (str (:id member)) 3 layout/parsed]]]
                    constraint)))
    (cond-> {:owner owner :input input :members [member] :events [stamp]
             :constraint constraint
             :input-revision (merge birth (select-keys stamp [:created-at :branch-id :change-id :change-revision :author-id :author-label])
                                    {:id (migration/derived-id :layout-input-version input (:id stamp))
                                     :constraint constraint})}
      (= compute owner) (assoc :slots {parsed field}))))


(defn- stage-frames
  [{:keys [target stock projected root origins] :as ctx} {:keys [candidate route-steps]} parser]
  (let [node-frame (candidate node)
        edge (:id (one (get-in target [:bindings compute])))
        [start change :as versions] (sort-by :created-at (projected edge))
        via (one (get-in target [:bindings (:ref-fn-id change)]))
        stamp (revisions/historical-event root (projected (:id parser)))
        routes (filterv (comp seq :scope-path) (get-in stock [:bindings compute]))
        steps (route-steps routes [] true true)]
    (prove! (and node-frame stamp (= 2 (count versions))
                 (neg? (compare (:created-at start) (:created-at change)))
                 (get steps (:id via))
                 (not (pos? (compare (:created-at (steps (:id via))) (:created-at change))))
                 (every? #(revisions/historical-event root [%]) versions)
                 (= (:created-at stamp) (:created-at start))
                 (= (:ref-fn-id start) (:ref-fn-id via))
                 (= (:ref-fn-id change) (get-in target [:by-id edge :ref-fn-id]))
                 (= (:id parser) (origins (address parser)))
                 (= (app :_parse-layout-request) (:ref-fn-id parser))
                 (not (origins [[fetch []] [parsed]]))
                 (every? #(not (or (origins (address %)) (projected (:id %)))) routes)))
    [node-frame
     (merge (parse-member ctx compute stamp) {:routes routes}
            (stage-history steps edge (:id via) start change routes))
     (assoc (parse-member ctx fetch stamp) :edits {(:id parser) {:target-path [parsed]}})]))


(defn- observed-inputs
  [graph lists]
  (let [{:keys [complete? reads]} (routes/origin-cell-index graph compute {})
        port #(scoped/replay-address lists [(:uses %) [(:slot-id %)]])
        entries (for [{:keys [reader origin]} reads
                      :let [k (:name reader)]
                      :when (#{:elements :graph :parsed} k)
                      :let [dst (port reader)
                            src (case (:kind origin)
                                  :writer (port origin)
                                  :absent (when (#{:graph :parsed} k) [[] [(ids/slot-id compute k)]])
                                  nil)]
                      :when (not= dst src)]
                  (do (prove! src) [dst src]))
        distinct-reads (into {} entries)]
    (prove! (every? (set distinct-reads) entries))
    [complete? distinct-reads]))


(defn- connections
  [rows]
  (let [adapters (into {} (keep #(when (:ref-fn-id %) [(:id %) %])) rows)
        projections (filter #(= "projection" (:expression-kind %)) rows)
        port (juxt :scope-path :target-path)
        reads (into {} (for [r projections
                             :let [adapter (adapters (peek (:scope-path r)))]]
                         [(port (or adapter r)) [(:projection-scope-path r) (:projection-path r)]]))]
    (prove! (= (count projections) (count reads)))
    reads))


(defn- verify-history!
  [{:keys [timeline list-paths]} {:keys [routes prior-readers adapter-stamps]}]
  (let [{:keys [graph cuts]} @timeline
        changes (concat (map #(vector (:created-at (adapter-stamps (:id %))) %) routes)
                        (map #(vector (:created-at %) (assoc % :id (:input-binding-id %))) prior-readers))
        snapshots (reduce (fn [m [cut row]]
                            (assoc m cut (assoc (or (some-> m rseq first val) {}) (:id row) row)))
                          (sorted-map) (sort-by first changes))
        by-cut (into (sorted-map) (map (fn [[cut rows]] [cut (connections (vals rows))])) snapshots)]
    (prove! (every? cuts (keys by-cut)))
    (loop [[cut & more] (subseq cuts >= (ffirst by-cut)) previous {} pending nil]
      (if cut
        (let [[complete? seen] (observed-inputs (graph cut) @list-paths)
              expected (val (first (rsubseq by-cut <= cut)))]
          (if complete?
            (do (prove! (and (= expected seen) (every? (set seen) pending)))
                (recur more seen nil))
            ;; The list constructor and its operands can arrive at separate
            ;; timestamps. Only retain reads proved on both sides of the gap.
            (let [missing (remove (set seen) expected)]
              (prove! (and (seq seen) (every? (set expected) seen) (every? (set previous) missing)))
              (recur more previous (into (or pending {}) missing)))))
        (prove! (nil? pending))))))


(defn installed-stages
  "Recover the computation and its request parser from their installed
   declarations, including the earlier path before the extra stage."
  [{:keys [stock target installed original] :as ctx} plan
   {:keys [analyze closure contract add-frame install] :as ops}]
  (let [parser (first (filter #(= (app :_parse-layout-request) (:ref-fn-id %)) (get-in target [:bindings fetch])))
        issues [{:entity :fn :code :rename-projection-required :id compute}
                {:entity :fn :code :rename-projection-required :id fetch}
                {:entity :binding :code :cross-reference-input :id (:id parser)}]]
    (if (and parser (every? (set (:exceptions plan)) issues))
      (try
        (let [owners [node compute fetch]
              _ (prove! (and (closure fetch)
                             (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) owners)))
              frames (stage-frames ctx ops parser)
              trial (reduce add-frame target frames)]
          (doseq [id owners]
            (prove! (and (migration/same-edn? (contract stock id) (contract trial id))
                         (= :checked (:status (analyze trial id))))))
          (let [ports (get-in (analyze trial compute) [:public-input :routes])]
            (doseq [k [:graph :parsed]]
              (prove! (= [:input-field true true [[compute []] [(ids/slot-id compute k)]]]
                         ((juxt :kind :whole-bindable? :required :address) (ports [k]))))))
          (verify-history! ctx (second frames))
          (install target plan frames issues))
        (catch clojure.lang.ExceptionInfo error
          (if (= ::paths/unsupported (:type (ex-data error))) plan (throw error))))
      plan)))
