(ns graphden.input.offline-inspector-lint-store
  "Replay the branch-local lint suppression reader from its shipped native declaration."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.util.ns-path :as ns-path]))


(def ^:private editor (partial ids/fn-id "app.editor"))
(def ^:private reader (editor :_plint-suppressed))
(def ^:private legacy-if (ids/fn-id "core.logic" :if))
(def ^:private input-id (migration/derived-id :input-type reader))
(def ^:private fields (mapv #(ids/slot-id legacy-if %) [:test :then :else]))
(def ^:private binding-ids (mapv #(ids/binding-id reader %) fields))
(def ^:private sequence-id (ids/primitive-fn-id :sequence))
(def ^:private result [:list {:rule [:union :null :text] :fn-ids [:list :text]}])
(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn- only
  [[row & others]]
  (when (empty? others) row))


(defn- row-for
  [rows key id]
  (only (filter #(= id (key %)) rows)))


(defn- compact
  [row]
  (into {} (remove (comp nil? val)) row))


(defn- original
  [source]
  (let [branch (only (:branch source))
        owner (row-for (:fn source) :id reader)
        version (row-for (:fn-version source) :fn-id reader)
        writers (filterv #(= reader (:fn-id %)) (:binding source))
        by-id (into {} (map (juxt :id compact)) writers)
        events (group-by :binding-id (filter #(= reader (:fn-id %)) (:binding-version source)))
        proof {:branch (:id branch) :functions {reader [version]} :writers events}
        ordered (mapv by-id binding-ids)]
    (when (and (uuid? (:id branch)) (= "main" (:name branch)) (nil? (:org-id branch))
               (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
               (= "app.editor" (get (ns-path/path-map (:ns source)) (:namespace-id owner)))
               (= "_plint-suppressed" (:name owner) (:name version))
               (nil? (:org-id owner)) (not (:branch-local? owner)) (= [legacy-if] (:parent-ids owner))
               (not-any? some? (mapcat #(map % [:input-type-fn-id :return-type-fn-id :lambda-params]) [owner version]))
               (not (contains? version :parent-ids))
               (= 3 (count writers))
               (= (mapv (fn [id slot body] (assoc body :id id :fn-id reader :slot-id slot))
                        binding-ids fields
                        [{:ref-fn-id (editor :_plint-supp-fn-nil?) :value-present false}
                         {:value [] :value-present true}
                         {:ref-fn-id (editor :_plint-supp-value) :value-present false}])
                  ordered)
               (every? #(ordinary/archived-writer-stamp proof %) ordered)
               (not-any? #(some #{reader} (:parent-ids %)) (:fn source)))
      {:owner owner :version version :writers ordered :events (update-vals events only)})))


(defn- native-declaration?
  [trusted]
  (let [{:keys [impl signature]} (trusted reader)]
    (and (fn? impl)
         (= [reader :_plint-suppressed "app.editor" {} result #{:db}]
            (mapv signature [:fn-id :name :namespace :args :return :effects]))
         (= {:arguments {} :return-type-id sequence-id :nested-fields {}} (:physical-abi signature)))))


(defn verified-parent
  "Verify the single archived reader whose immutable legacy parent is removed."
  [source plan]
  (when-let [receipt (get-in plan [:mapping :inspector-lint-store])]
    (let [{:keys [owner version]} (original source)
          changed (row-for (get-in plan [:changes :fn]) :id reader)
          event (row-for (get-in plan [:changes :fn-version]) :fn-id reader)]
      (when-not (and owner (= receipt (:id version))
                     (= changed (assoc owner :parent-ids [] :input-type-fn-id input-id :return-type-fn-id sequence-id))
                     (= event (assoc version :input-type-fn-id input-id :return-type-fn-id sequence-id)))
        (throw (ex-info "Unverified Inspector lint reader change" {:type :input/invalid-artifact})))
      reader)))


(defn- tombstone
  [row]
  (assoc row :deleted-at (:created-at row)))


(defn- rewrite
  [plan {:keys [owner version writers events]}]
  (let [additions (:additions plan)
        origins (get-in plan [:mapping :binding-origins])
        addresses (mapv (fn [slot] [[reader []] [slot]]) fields)
        writer-ids (set binding-ids)
        members (filterv #(= input-id (:fn-id %)) (:fn-slot additions))
        member-ids (into #{} (map :id) members)
        member-events (filterv #(member-ids (:fn-slot-id %)) (:fn-slot-version additions))
        input (row-for (:fn additions) :id input-id)
        input-version (row-for (:fn-version additions) :fn-id input-id)]
    (when (and (= (assoc owner :input-type-fn-id input-id) (row-for (get-in plan [:changes :fn]) :id reader))
               (= (assoc version :input-type-fn-id input-id) (row-for (get-in plan [:changes :fn-version]) :fn-id reader))
               (= binding-ids (mapv origins addresses))
               (= 3 (count members) (count member-events))
               (= fields (mapv :slot-id (sort-by :position members)))
               (= [0 1 2] (vec (sort (map :position members))))
               (every? (fn [member]
                         (let [event (row-for member-events :fn-slot-id (:id member))
                               columns [:fn-id :slot-id :position :input-default]]
                           (and event (nil? (:deleted-at event)) (= (:branch-id version) (:branch-id event))
                                (<= (:change-revision event) (:change-revision version))
                                (= (mapv member columns) (mapv event columns))))) members)
               (nil? (:constraint input)) (nil? (:constraint input-version)) (uuid? (:id input-version))
               (= writer-ids (into #{} (keep #(when (= reader (:fn-id %)) (:id %))) (:input-binding additions)))
               (every? (fn [raw]
                         (let [id (:id raw)
                               row (row-for (:input-binding additions) :id id)
                               event (row-for (:input-binding-version additions) :input-binding-id id)]
                           (and (= [] (:scope-path row)) (nil? (:deleted-at event))
                                (= raw (compact (migration/legacy-binding row)))
                                (= (:id (events id)) (:id event))
                                (= (select-keys (events id) stamps) (select-keys event stamps))
                                (= (compact (dissoc row :id :org-id))
                                   (compact (apply dissoc event :id :input-binding-id :deleted-at stamps)))))) writers)
               (not-any? #(or (some writer-ids (:scope-path %)) (some writer-ids (:projection-scope-path %)))
                         (:input-binding additions)))
      (-> plan
          (update-in [:changes :fn] #(mapv (fn [row]
                                             (cond-> row (= reader (:id row))
                                                     (assoc :parent-ids [] :return-type-fn-id sequence-id))) %))
          (update-in [:changes :fn-version] #(mapv (fn [row]
                                                     (cond-> row (= reader (:fn-id row))
                                                             (assoc :return-type-fn-id sequence-id))) %))
          (update-in [:additions :fn-slot-version]
                     #(mapv (fn [row] (cond-> row (member-ids (:fn-slot-id row)) tombstone)) %))
          (update-in [:additions :input-binding-version]
                     #(mapv (fn [row] (cond-> row (writer-ids (:input-binding-id row)) tombstone)) %))
          (update-in [:mapping :binding-origins] #(apply dissoc % addresses))
          (assoc-in [:mapping :return-type-origins reader]
                    {:source-type-fn-id nil :target-type-fn-id sequence-id :source-versions {(:id version) nil}})
          (assoc-in [:mapping :inspector-lint-store] (:id version))))))


(defn- checked-reader?
  [snapshot trusted]
  (let [index (ordinary/index-target snapshot {})
        {:keys [analysis]} (compile/compile-stored (view/collect-frozen reader index) reader trusted)]
    (and (empty? (get-in index [:members input-id])) (empty? (get-in index [:bindings reader]))
         (= result (get-in analysis [:scopes [] :signature :return]))
         (= #{:db} (get-in analysis [:scopes [] :signature :effects]))
         (= #{[]} (set (keys (get-in analysis [:public-input :routes])))))))


(defn replay
  "Keep the original reader UUID and retire the obsolete writers at their original cuts."
  [source plan {:keys [cuts births]} trusted]
  (or (when (native-declaration? trusted)
        (when-let [{:keys [version] :as proof} (original source)]
          (let [start (:change-revision version)]
            (when (and (= start (births reader)) (contains? cuts start))
              (when-let [candidate (rewrite plan proof)]
                (try
                  (let [after (revisions/structured-target-at source candidate)]
                    (when (and (verified-parent source candidate)
                               (every? #(checked-reader? (after %) trusted) (subseq cuts >= start)))
                      candidate))
                  (catch clojure.lang.ExceptionInfo error
                    (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                      (throw error)))))))))
      plan))
