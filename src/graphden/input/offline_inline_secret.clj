(ns graphden.input.offline-inline-secret
  "Recover the archived inline Vault receipt and its guarded try invocation."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private secret (partial ids/fn-id "app.secrets"))
(def ^:private route (ids/fn-id "app.routes" :api-secret-inline-binding))
(def ^:private data (secret :_create-inline-binding-data))
(def ^:private attempt (secret :_inline-bind-apply))
(def ^:private receipt (secret :_anon-6a781058060446fe))
(def ^:private native (secret :_inline-secret-facts))
(def ^:private guarded (migration/derived-id :secret-inline-apply attempt))
(def ^:private assertion (ids/fn-id "core.logic" :ensure-type))
(def ^:private facts #uuid "85f84984-be11-5632-b170-dfade002daa2")
(def ^:private writer (ids/binding-id receipt facts))
(def ^:private request #uuid "fc57ca38-b9f6-323a-ab07-45e1e6e737a0")
(def ^:private parsed #uuid "78c03d86-9e99-532b-bad9-00b1ba0a317a")
(def ^:private journal (ids/slot-id native :journal))
(def ^:private argument (ids/slot-id native :parsed))
(def ^:private parser (ids/binding-id data parsed))


(def ^:private domain
  {:fn-id [:union :null :uuid] :slot-id [:union :null :uuid]
   :path [:union :null :text] :value [:union :null [:secret :text]]})


(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- prove!
  [ok]
  (when-not ok (throw (ex-info "Unverified inline secret capture" {:type ::unproved}))))


(defn- only
  [[one & more]]
  (prove! (and one (empty? more)))
  one)


(defn- sites
  [graph uses]
  (let [row (get-in graph [:binding-by-fn-slot [receipt facts]])
        _ (prove! (= [writer native] ((juxt :id :ref-fn-id) row)))
        trace (routes/reference-reader-index graph receipt row {})
        readers (into #{} (comp (filter #(= writer (:binding-id (key %)))) (mapcat val)) (:readers-by-origin trace))]
    (prove! (and (:complete? trace) (= 4 (count readers))))
    (mapv #(scoped/replay-address uses [(:uses %) [(:slot-id %)]]) (sort-by :uses readers))))


(defn- projection
  [owner scope path field]
  {:id (migration/derived-id :archived-secret-capture owner scope path)
   :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [field]})


(defn- receipt-rows
  [addresses]
  (let [check (migration/derived-id :archived-secret-port receipt argument)
        scope [writer check]
        value (ids/slot-id assertion :value)
        type-slot (ids/slot-id assertion :type)]
    (into [(projection data [parser] [request] request)
           (projection receipt [writer] [journal] journal)
           {:id check :fn-id receipt :scope-path [writer] :target-path [argument]
            :expression-kind "ref" :ref-fn-id assertion :value-present false}
           (projection receipt scope [value] parsed)
           {:id (migration/derived-id check type-slot) :fn-id receipt :scope-path scope
            :target-path [type-slot] :expression-kind "value" :value-present true :value domain}]
          (map (fn [[scope path]] (projection receipt scope path facts))) addresses)))


(defn- member-rows
  [target owner fields]
  (let [record (get-in target [:fns owner :input-type-fn-id])
        members (get-in target [:members record])
        start (inc (reduce max -1 (keep :position members)))]
    (prove! (and (uuid? record) (not-any? (set fields) (map :slot-id members))))
    (map-indexed (fn [n field]
                   {:id (ids/fn-slot-id record field) :fn-id record :slot-id field :position (+ start n)}) fields)))


(defn- guarded-call
  "The standalone try has no request. Only the original successful cond arm
   receives parsed data. Keep its journal local to that invocation."
  [{:keys [by-id bindings]}]
  (let [call (only (filter #(= attempt (:ref-fn-id %)) (vals by-id)))
        downstream (filter #(= writer (peek (:scope-path %))) (vals by-id))
        annotation (only (remove :expression-kind downstream))
        supplied (only (filter #(= [parsed] (:projection-path %)) downstream))
        log-read (only (filter #(= [journal] (:projection-path %)) downstream))
        body (remove #(= (:id annotation) (:id %)) (bindings attempt))
        renamed (into {} (map #(vector (:id %) (migration/derived-id :inline-body guarded (:id %)))) body)
        rebase (fn [path] (mapv #(get renamed % %) path))
        journal-link (update log-read :scope-path pop)
        duplicate (fn [row]
                    (let [row (if (= (:id row) (:id log-read)) journal-link row)]
                      (cond-> (assoc row :id (renamed (:id row)) :fn-id guarded :scope-path (rebase (:scope-path row)))
                        (:projection-scope-path row) (update :projection-scope-path rebase))))]
    (prove! (and (<= 2 (count (:scope-path supplied))) (= 3 (count downstream)) (= 5 (count body))
                 (= [attempt [argument] false] ((juxt :fn-id :target-path :value-present) annotation))
                 (= [data [argument] "projection" []] ((juxt :fn-id :target-path :expression-kind :projection-scope-path) supplied))
                 (= [attempt [journal] "projection" []] ((juxt :fn-id :target-path :expression-kind :projection-scope-path) log-read))
                 (= (:scope-path annotation) (:scope-path log-read) (subvec (:scope-path supplied) 2))
                 (= (:id call) (second (:scope-path supplied)))
                 (= [(:id supplied)] (mapv :id (filter #(some #{(:id call)} (:scope-path %)) (vals by-id))))))
    {:copies (mapv duplicate body)
     :edits {(:id call) {:ref-fn-id guarded}
             (:id annotation) {:scope-path (pop (:scope-path annotation)) :target-path [parsed]
                               :expression-kind "value" :value-present true :value nil}
             (:id log-read) {:scope-path (:scope-path journal-link)}
             (:id supplied) {:scope-path (rebase (pop (:scope-path supplied))) :target-path [parsed]}}}))


(defn- address
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn- install
  [plan target addresses stamp]
  (let [{:keys [copies edits]} (guarded-call target)
        added (into (receipt-rows addresses) (map #(dissoc % :author-id :author-label :org-id)) copies)
        members (concat (member-rows target receipt [facts parsed journal])
                        (member-rows target data [request]))
        template (only (filter #(= attempt (:id %)) (get-in plan [:changes :fn])))
        private-fn (assoc template :id guarded :name nil :description nil)
        private-version (-> (only (filter #(= attempt (:fn-id %)) (get-in plan [:changes :fn-version])))
                            (assoc :id (migration/derived-id guarded (:id stamp)) :fn-id guarded :name nil :description nil))
        versions (get-in plan [:additions :input-binding-version])
        affected (filter #(contains? edits (:input-binding-id %)) versions)
        update-row (fn [key row] (merge row (edits (key row))))
        moved (map #(update-row :id (get-in target [:by-id %])) (keys edits))
        new-origins (into {} (map (juxt address :id)) (concat added moved))
        origins (into {} (remove #(contains? edits (val %))) (get-in plan [:mapping :binding-origins]))]
    (prove! (and (= (frequencies (keys edits)) (frequencies (map :input-binding-id affected)))
                 (every? #(= (:change-revision stamp) (:change-revision %)) affected)
                 (= (count new-origins) (+ (count added) (count edits)))
                 (not-any? #(contains? origins %) (keys new-origins))
                 (not-any? (:by-id target) (map :id added))
                 (not (get-in target [:fns guarded]))))
    (-> plan
        (update-in [:additions :fn] conj private-fn)
        (update-in [:additions :fn-version] conj private-version)
        (update-in [:additions :fn-slot] into members)
        (update-in [:additions :fn-slot-version] into
                   (map (fn [member]
                          (assoc (merge (select-keys stamp stamps) member)
                                 :fn-slot-id (:id member) :id (migration/derived-id (:id member) (:id stamp)))))
                   members)
        (update-in [:additions :input-binding] #(into (mapv (partial update-row :id) %) added))
        (assoc-in [:additions :input-binding-version]
                  (into (mapv (partial update-row :input-binding-id) versions)
                        (map (partial ordinary/projection-version stamp)) added))
        (assoc-in [:mapping :binding-origins] (merge origins new-origins))
        (update :exceptions #(filterv (fn [e] (not= [:cross-reference-input writer] ((juxt :code :id) e))) %)))))


(defn- inline-plan
  [source plan {:keys [graph latest cuts births]} with-original trusted]
  (let [branch (:id (only (:branch source)))
        before (ordinary/index-target ((revisions/structured-target-at source plan) latest) {})
        raw (only (filter #(= writer (:id %)) (:binding source)))
        stamp (ordinary/archived-writer-stamp {:branch branch
                                               :writers {writer (filter #(= writer (:binding-id %)) (:binding-version source))}
                                               :functions {receipt (filter #(= receipt (:fn-id %)) (:fn-version source))}} raw)
        uses (scoped/list-uses source (:by-id before) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
        addresses (with-original #(sites (graph latest) uses))
        owners [receipt attempt data route]
        birth (births receipt)]
    (prove! (and stamp (some? birth) (= native (:ref-fn-id raw)) (= domain (get-in trusted [native :signature :args :parsed]))
                 (= (secret :_inline-bind-parsed) (get-in before [:by-id parser :ref-fn-id]))
                 (= [receipt [] [facts] "ref" native]
                    ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) (get-in before [:by-id writer])))
                 (every? #(= birth (births %)) owners)
                 (not-any? #(some #{attempt} (:parent-ids %)) (:fn source))))
    (let [candidate (install plan before addresses stamp)
          resolve-at (revisions/structured-target-at source candidate)]
      (doseq [cut (subseq cuts >= birth)]
        (let [original (graph cut)
              target (ordinary/index-target (resolve-at cut) {})
              storage (assoc target :bindings (:by-id target))]
          (prove! (= addresses (with-original #(sites original uses))))
          (doseq [owner [receipt attempt data guarded] row (get-in target [:bindings owner])]
            (inputs/validate-row! storage row))
          (doseq [id owners]
            (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id target) id trusted))]
              (prove! (and (= :checked (:status analysis))
                           (= (with-original #(:names (surface/surface-names id original)))
                              (mapv :name (get-in analysis [:public-input :root :fields])))))))))
      candidate)))


(defn replay
  "Restore the original inline receipt only when all archived calls and input surfaces agree."
  [source plan history with-original trusted]
  (if (and (:graph history) (some #(= [:cross-reference-input writer] ((juxt :code :id) %)) (:exceptions plan)))
    (try
      (inline-plan source plan history with-original trusted)
      (catch clojure.lang.ExceptionInfo error
        (if (or (= ::unproved (:type (ex-data error)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> error ex-data :type namespace)))
          plan
          (throw error))))
    plan))
