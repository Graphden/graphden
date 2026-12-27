(ns graphden.input.offline-try-captures
  "Locate empty try annotations at the exact native read already supplied by an enclosing writer."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private attempt (ids/fn-id "core.system" :try))
(def ^:private body (ids/slot-id attempt :body))


(defn body-reader
  "Recover the unique native read below the original try body callback."
  [graph owner {:keys [slot-id]}]
  (when (and (= [attempt] (get-in graph [:fn-map owner :parent-ids]))
             (empty? (:accepted (surface/surface-names owner graph))))
    (let [[reader & others] (filter #(= slot-id (:slot-id %)) (:readers (routes/absent-reader-ownership graph owner)))
          edge (get-in graph [:binding-by-fn-slot [owner body]])]
      (when (and reader (empty? others) (nil? (:item-id reader))
                 (= (:id edge) (first (:uses reader)) (ids/binding-id owner body))
                 (= [[owner body (:ref-fn-id edge) (:id edge)]] (:callbacks reader)))
        reader))))


(defn- matches-reader?
  [by-id owner scope {:keys [scope-path]}]
  (let [offset (- (count scope-path) (count scope))]
    (and (pos? offset)
         (= owner (:ref-fn-id (by-id (nth scope-path (dec offset)))))
         (= scope (subvec scope-path offset)))))


(defn- unchanged?
  [writer stamp row versions]
  (let [shape (-> writer
                  (dissoc :slot-id :list-closed :list-append)
                  (assoc :scope-path [] :target-path [(:slot-id writer)] :expression-kind nil))
        version (-> stamp
                    (dissoc :slot-id :binding-id :list-closed :list-append)
                    (assoc :scope-path [] :target-path [(:slot-id writer)] :expression-kind nil
                           :input-binding-id (:id writer)))]
    (and stamp (false? (:value-present writer))
         (not-any? some? (map writer [:org-id :ref-fn-id :value :type-override-fn-id :resolver-fn-id
                                      :terminal :required :description :list-append :list-closed]))
         (= shape row) (= [version] versions))))


(defn- relocation
  [{:keys [target history trusted provenance lists projections versions origins]} {:keys [fn-id slot-id id] :as writer}]
  (let [{:keys [by-id]} target
        row (by-id id)
        stamp (ordinary/archived-writer-stamp provenance writer)
        path [slot-id]]
    (when (and (= id (origins [[fn-id []] path])) (unchanged? writer stamp row (versions id)))
      (when-let [reader (body-reader ((:graph history) (:latest history)) fn-id writer)]
        (let [[scope] (scoped/replay-address lists [(:uses reader) path])
              [projection & others] (filter (partial matches-reader? by-id fn-id scope) (projections path))
              address [[fn-id scope] path]]
          (when (and projection (empty? others)
                     (contains? trusted (:fn-id reader))
                     (= (:fn-id reader) (:ref-fn-id (by-id (peek scope))))
                     (not (contains? origins address))
                     (not-any? #(= [scope path] ((juxt :scope-path :target-path) %)) (get-in target [:bindings fn-id]))
                     (revisions/same-readers? history fn-id writer reader body-reader))
            (try
              (inputs/validate-row! (assoc target :bindings by-id) (assoc row :scope-path scope))
              [id scope]
              (catch clojure.lang.ExceptionInfo error
                (when-not (= :input/invalid-row (:type (ex-data error))) (throw error))))))))))


(defn- relocate
  [plan scopes]
  (let [move (fn [id row] (if-let [scope (scopes id)] (assoc row :scope-path scope) row))]
    (-> plan
        (update :exceptions #(filterv (fn [{:keys [code id]}] (not (and (= :cross-reference-input code) (scopes id)))) %))
        (update-in [:additions :input-binding] #(mapv (fn [row] (move (:id row) row)) %))
        (update-in [:additions :input-binding-version] #(mapv (fn [row] (move (:input-binding-id row) row)) %))
        (update-in [:mapping :binding-origins]
                   #(into {} (map (fn [[[[owner scope] path] id]] [[[owner (get scopes id scope)] path] id])) %)))))


(defn replay
  "Restore reachable values first. Move only inert annotations whose unique physical
   reader has just been proved by that same replay, preserving all writer identities."
  [source plan history with-original trusted roots]
  (let [restored (ordinary/replay-reachable-value-captures source plan history with-original trusted roots)]
    (if (identical? plan restored)
      plan
      (let [target (ordinary/index-target source restored)
            old (into #{} (map :id) (get-in plan [:additions :input-binding]))
            projections (filter #(and (= "projection" (:expression-kind %)) (not (old (:id %))))
                                (get-in restored [:additions :input-binding]))
            issues (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions restored))
            parents (into #{} (mapcat :parent-ids) (:fn source))
            candidates (filter #(and (issues (:id %)) (not (parents (:fn-id %)))
                                     (= [attempt] (get-in target [:fns (:fn-id %) :parent-ids])))
                               (:binding source))
            branch (get-in source [:branch 0 :id])
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            context {:target target :history history :trusted trusted
                     :provenance {:branch branch :writers (group-by :binding-id (:binding-version source))
                                  :functions (group-by :fn-id (:fn-version source))}
                     :origins (get-in restored [:mapping :binding-origins])
                     :versions (group-by :input-binding-id (get-in restored [:additions :input-binding-version]))
                     :lists (scoped/list-uses source (:by-id target) lists branch)
                     :projections (group-by :target-path projections)}
            scopes (with-original #(into {} (keep (partial relocation context)) candidates))]
        (if (seq scopes) (relocate restored scopes) restored)))))


(defn- journal-readers
  [graph trusted owner journal site]
  (let [writer (get-in graph [:binding-by-fn-slot [owner (:slot-id journal)]])
        {:keys [complete? reads]} (routes/reference-reader-index graph owner writer {})
        readers (mapv :reader reads)
        [inside] (filter #(= (:uses site) (:uses %)) readers)
        [handler] (remove #(= (:uses site) (:uses %)) readers)
        slot (ids/slot-id attempt :on-throw)
        edge (get-in graph [:binding-by-fn-slot [owner slot]])]
    (when (and (= (:id writer) (:id journal)) complete? (= 2 (count readers)) inside handler
               (= :journal (:name inside) (:name handler))
               (= (:slot-id journal) (:slot-id inside))
               (= (:callbacks site) (:callbacks inside))
               (= [(:id edge)] (:uses handler))
               (= [[owner slot (:ref-fn-id edge) (:id edge)]] (:callbacks handler))
               (every? #(contains? trusted (:fn-id %)) readers))
      handler)))


(defn- journal-frame
  [ctx trusted owner annotation journal member stamps]
  (let [{:keys [graph target origins]} ctx
        site (body-reader graph owner annotation)
        scope (:uses site)
        path [(:slot-id annotation)]
        label (get-in target [:fields (:slot-id annotation) :name])]
    (when (and (= 1 (count scope)) (= :parsed (:name site) (keyword label))
               (= (:id annotation) (origins [[owner []] path]))
               (not (contains? origins [[owner scope] path])))
      (when-let [{:keys [uses slot-id]} (journal-readers graph trusted owner journal site)]
        (let [id (migration/derived-id :public-reader owner uses [slot-id])]
          (when-not (or (get-in target [:by-id id]) (contains? origins [[owner uses] [slot-id]]))
            {:owner owner :input (:fn-id member) :members [member]
             :events stamps :steps (into {} (map (juxt :binding-id identity)) stamps)
             :edits {(:id annotation) {:scope-path scope :public-name label :public-root true}}
             :routes [{:id id :fn-id owner :scope-path uses :target-path [slot-id]
                       :value-present false :expression-kind "projection"
                       :projection-scope-path [] :projection-path [(:slot-id journal)]}]}))))))


(defn shared-journal
  "Match a pinned try with one additional empty record annotation. Both
   native callbacks must read the same writer from one installation event."
  [{:keys [installed original target stock graph timeline] :as ctx} trusted owner issues events]
  (when (and (= 2 (count issues)) (= [attempt] (get-in graph [:fn-map owner :parent-ids])))
    (let [frame (installed owner)
          bindings (nth frame 3 nil)
          [annotation & more] (remove :ref-fn-id bindings)
          pending (set (map :id issues))
          [journal] (filter #(and (:ref-fn-id %) (pending (:id %))) bindings)
          input (get-in stock [:fns owner :input-type-fn-id])
          known (set (map :id (get-in target [:members input])))
          [member & others] (remove #(known (:id %)) (get-in stock [:members input]))
          stamps (filterv :binding-id (events owner))]
      (when (and annotation journal member (empty? more) (empty? others)
                 (= input (get-in target [:fns owner :input-type-fn-id]))
                 (= (:slot-id member) (:slot-id journal))
                 (= pending #{(:id annotation) (:id journal)})
                 (= 4 (count bindings) (count stamps))
                 (= 1 (count (set (map (juxt :created-at :branch-id :change-id :change-revision) stamps))))
                 (= annotation (assoc (select-keys annotation [:id :fn-id :slot-id]) :value-present false))
                 (migration/same-edn? (original owner) (assoc frame 3 (filterv :ref-fn-id bindings)))
                 ((:root-only? @timeline) owner)
                 (every? (fn [{:keys [id slot-id ref-fn-id]}]
                           (let [row (get-in target [:by-id id])]
                             (= [owner [] [slot-id] ref-fn-id (when ref-fn-id "ref")]
                                ((juxt :fn-id :scope-path :target-path :ref-fn-id :expression-kind) row)))) bindings))
        (journal-frame ctx trusted owner annotation journal member stamps)))))


(defn- captured-site
  [graph owner field]
  (filter #(= field (:slot-id %)) (:readers (routes/absent-reader-ownership graph owner))))


(defn- original-site
  [{:keys [graph root origins timeline histories projected] :as ctx}
   {:keys [fn-id target-path id] :as row}]
  (let [[field] target-path
        writer (get-in graph [:binding-by-fn-slot [fn-id field]])
        stamp (revisions/single-root-event root (get-in histories [:binding id]))
        event (revisions/single-root-event root (projected id))]
    (when (and (= [field] target-path) (= id (:id writer) (origins [[fn-id []] target-path]))
               event (unchanged? writer stamp row [event])
               ((:reader-isolated? @timeline) fn-id)
               (some #(and (= field (:slot-id %)) (:captured? %))
                     (surface/public-free-entries fn-id graph)))
      (let [birth ((:graph @timeline) (:created-at stamp))
            [site & others] (captured-site birth fn-id field)
            scope (:uses site)
            stable? (fn [edge]
                      (let [step (revisions/single-root-event root (projected edge))]
                        (and (= "ref" (:expression-kind step))
                             (= (:ref-fn-id step) (get-in ctx [:target :by-id edge :ref-fn-id]))
                             (not (pos? (compare (:created-at step) (:created-at stamp)))))))]
        (when (and (seq scope) (empty? others) (nil? (:item-id site))
                   (every? stable? scope)
                   (some #{site} (captured-site graph fn-id field))
                   (not (origins [[fn-id scope] target-path])))
          {:scope-path scope})))))


(defn- capture-frame
  [ctx analyze target owner rows]
  (let [edits (into {} (keep (fn [row] (when-let [edit (original-site ctx row)] [(:id row) edit]))) rows)]
    (when (= (count rows) (count edits))
      (let [original (get-in target [:bindings owner])
            strip #(filterv (complement (comp edits :id)) %)
            base (-> target (update-in [:bindings owner] strip)
                     (update :by-id #(apply dissoc % (keys edits))))
            moved (mapv #(merge % (edits (:id %))) original)
            trial (-> target (assoc-in [:bindings owner] moved)
                      (update :by-id into (map (juxt :id identity) moved)))
            before (analyze base owner)
            after (analyze trial owner)
            ports (set (keep (fn [[_ r]] (when (= :input-field (:kind r)) (:address r)))
                             (get-in after [:public-input :routes])))]
        (when (and (= :checked (:status before) (:status after))
                   (= (dissoc (:public-input before) :snapshot-id) (dissoc (:public-input after) :snapshot-id))
                   (every? #(ports [[owner (:scope-path (edits (:id %)))] (:target-path %)]) rows))
          {:owner owner :edits edits})))))


(defn installed-annotations
  "Retain an inert captured annotation at the unique read present when
   it was written. Resolve inner owners before enclosing callbacks."
  [{:keys [target] :as ctx} plan {:keys [analyze add-frame install]}]
  (let [issues (into {} (keep #(when (= :cross-reference-input (:code %)) [(:id %) %])) (:exceptions plan))
        candidates (->> (keys issues)
                        (keep (:by-id target))
                        (filter #(and (= [] (:scope-path %)) (nil? (:expression-kind %))
                                      (nil? (:type-override-fn-id %))))
                        (group-by :fn-id)
                        (sort-by key))]
    (loop [left candidates trial target frames []]
      (let [found (keep (fn [[owner rows]] (capture-frame ctx analyze trial owner rows)) left)
            done (set (map :owner found))]
        (cond
          (seq done) (recur (remove (comp done key) left) (reduce add-frame trial found) (into frames found))
          (seq frames) (install target plan frames (map issues (mapcat (comp keys :edits) frames)))
          :else plan)))))
