(ns graphden.input.offline-inheritance-error
  "Replay the original reason at both readers of the shipped inheritance error."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.field-history :as field-history]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(def ^:private wrapper (ids/fn-id "app.inheritance" :_inheritance-wire-error))


;; The two inline bodies are content-addressed package definitions. The
;; native message alias and the zipmap operand live in different scopes.
(def ^:private exception-owner #uuid "a148acc7-50f0-566b-8814-9f18bb7ca0f3")
(def ^:private data-owner #uuid "d504dd67-826f-5d99-9cb0-3d50868ca2ea")
(def ^:private exception-field (ids/slot-id (ids/fn-id "core.system" :throw) :exception))
(def ^:private ex-info-id (ids/fn-id "core.system" :ex-info))
(def ^:private data-slot (ids/slot-id ex-info-id :data))
(def ^:private vals-slot (ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals))
(def ^:private exception-edge (ids/binding-id wrapper exception-field))
(def ^:private data-edge (ids/binding-id exception-owner data-slot))
(def ^:private vals-edge (ids/binding-id data-owner vals-slot))
(def ^:private item (ids/binding-list-item-id vals-edge 1))
(def ^:private message (ids/slot-id ex-info-id :message))
(def ^:private reason-alias (ids/slot-id exception-owner :reason))
(def ^:private data-field (ids/slot-id data-owner :reason))
(def ^:private label-owner (ids/fn-id "app.inheritance" :_inheritance-wire-field))
(def ^:private label-field (ids/slot-id label-owner :wire-field))


(def ^:private reader-pair
  #{[exception-owner reason-alias [exception-edge] nil []]
    [data-owner data-field [exception-edge data-edge] item []]})


(defn- original-readers
  [graph owner writer]
  (when (and (= [wrapper] (get-in graph [:fn-map owner :parent-ids]))
             (empty? (get-in graph [:children-by-fn owner]))
             (= [(:id writer)] (mapv :id (get-in graph [:bindings-by-fn owner])))
             (= message (get-in graph [:slot-map reason-alias :source-slot-id])))
    (let [trace (if (:value-present writer)
                  (routes/literal-reader-index graph owner writer)
                  (routes/reference-reader-index graph owner writer {}))]
      (when (:complete? trace)
        (into #{} (comp (filter #(= (:id writer) (:binding-id (key %))))
                        (mapcat val) (map (juxt :fn-id :slot-id :uses :item-id (comp vec :callbacks))))
              (:readers-by-origin trace))))))


(defn- only-row
  [[one & more]]
  (when (empty? more) one))


(defn- address
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn- reference?
  [row owner field target]
  (and (= "ref" (:expression-kind row)) (= [] (:scope-path row))
       (= owner (:fn-id row)) (= [field] (:target-path row)) (= target (:ref-fn-id row))))


(defn- projection?
  [row owner scope field]
  (and (= "projection" (:expression-kind row)) (= owner (:fn-id row))
       (= scope (:scope-path row)) (= [] (:projection-scope-path row)) (= [field] (:projection-path row))))


(defn- stored-readers?
  [rows]
  (let [message-row (rows (ids/binding-id exception-owner message))
        item-row (rows item)
        vals-row (rows vals-edge)]
    (and (reference? (rows exception-edge) wrapper exception-field exception-owner)
         (reference? (rows data-edge) exception-owner data-slot data-owner)
         (uuid? (:ref-fn-id vals-row)) (reference? vals-row data-owner vals-slot (:ref-fn-id vals-row))
         (= [message] (:target-path message-row)) (projection? message-row exception-owner [] reason-alias)
         (= [(ids/slot-id (:ref-fn-id vals-row) :item-1)] (:target-path item-row)) (projection? item-row data-owner [vals-edge] data-field))))


(defn- matching-version
  [row foreign versions]
  (let [version (only-row (versions (:id row)))]
    (when (and version (uuid? (:branch-id version)) (uuid? (:change-id version)) (pos-int? (:change-revision version))
               (= (:id row) (foreign version))
               (nil? (:deleted-at version))
               (= (dissoc row :id :org-id) (select-keys version (keys (dissoc row :id :org-id)))))
      version)))


(defn- locations
  [row]
  [(assoc row :scope-path [exception-edge] :target-path [reason-alias])
   (assoc row :scope-path [exception-edge data-edge] :target-path [data-field])])


(defn- claim
  [{:keys [rows versions owner-rows owner-versions origins source-versions check-readers stored-ids shared-revision]} writer]
  (let [{:keys [id fn-id value]} writer
        row (rows id)
        version (matching-version row :input-binding-id versions)
        original (matching-version writer :binding-id source-versions)
        copy (migration/derived-id :literal-reason-item id)
        copy-version (migration/derived-id :literal-reason-item-version (:id version))
        [first-row second-row] (locations row)
        old (address row)
        new-addresses (map address [first-row second-row])]
    (when (and version original (= (:id original) (:id version))
               (= (select-keys original [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                  (select-keys version [:branch-id :change-id :change-revision :created-at :author-id :author-label]))
               (<= shared-revision (:change-revision version))
               (= reason-alias (:slot-id writer)) (true? (:value-present writer)) (string? value)
               (not-any? some? (map writer [:ref-fn-id :type-override-fn-id :terminal :required :resolver-fn-id :list-append :list-closed]))
               (= "value" (:expression-kind row)) (true? (:value-present row)) (= value (:value row))
               (= old [[fn-id []] [reason-alias]]) (= id (origins old)) (not-any? origins new-addresses)
               (= [id] (mapv :id (owner-rows fn-id))) (= [(:id version)] (mapv :id (owner-versions fn-id)))
               (not-any? stored-ids [copy copy-version])
               (check-readers fn-id writer reader-pair original-readers))
      {:original first-row :copy (assoc second-row :id copy)
       :version (first (locations version))
       :copy-version (assoc (second (locations version)) :id copy-version :input-binding-id copy)
       :old old})))


(defn- computed-claim
  [{:keys [rows versions source-versions check-readers stored-ids occupied functions members fields shared-revision]}
   {:keys [id fn-id slot-id ref-fn-id] :as writer}]
  (let [row (rows id)
        stamp (matching-version row :input-binding-id versions)
        original (matching-version writer :binding-id source-versions)
        input (:input-type-fn-id (functions fn-id))
        existing (members input)
        field (when (uuid? input)
                {:id (ids/fn-slot-id input reason-alias) :fn-id input :slot-id reason-alias
                 :position (inc (reduce max -1 (map :position existing)))})
        readers (mapv (fn [{:keys [scope-path target-path]}]
                        {:id (migration/derived-id :inheritance-computed-reason-reader id scope-path target-path)
                         :fn-id fn-id :scope-path scope-path :target-path target-path :value-present false
                         :expression-kind "projection" :projection-scope-path [] :projection-path [reason-alias]})
                      (locations row))
        stamp-keys [:change-id :change-revision :branch-id :created-at :author-id :author-label]
        stamped (fn [foreign value]
                  (assoc (merge (select-keys stamp stamp-keys) value)
                         :id (migration/derived-id :inheritance-computed-reason-version foreign (:id value) (:id stamp))
                         foreign (:id value)))
        additions {:fn-slot [field] :fn-slot-version [(stamped :fn-slot-id field)]
                   :input-binding readers :input-binding-version (mapv (partial stamped :input-binding-id) readers)}]
    (when (and stamp original (= (:id stamp) (:id original))
               (= (mapv stamp stamp-keys) (mapv original stamp-keys))
               (<= shared-revision (:change-revision stamp))
               (= reason-alias slot-id) (uuid? input) (contains? functions input)
               (uuid? ref-fn-id) (reference? row fn-id reason-alias ref-fn-id)
               (false? (:value-present writer))
               (not-any? some? (map writer [:value :type-override-fn-id :required :resolver-fn-id
                                            :terminal :list-append :list-closed :org-id]))
               (= "reason" (get-in fields [reason-alias :name]))
               (not-any? #(= "reason" (get-in fields [(:slot-id %) :name])) existing)
               (not-any? occupied (map address readers))
               (not-any? stored-ids (map :id (mapcat val additions)))
               (check-readers fn-id writer reader-pair original-readers))
      additions)))


(defn- attach-computed
  [source plan context candidates with-schema]
  (let [label-input (:id (migration/input-type-record {:id label-owner}))
        declaration (some #(when (= label-input (:id %)) %) (get-in plan [:additions :fn]))
        revised-label? (some #(= [label-field [field-history/tag (str label-field)]]
                                 ((juxt :field-id :type) %))
                             (receipt/entries (:constraint declaration)))]
    (if (and (seq candidates) revised-label?)
      (let [kinds [:fn :fn-slot :slot :input-binding]
            target (migration/target-snapshot (select-keys source kinds)
                                              (update-vals (select-keys plan [:changes :additions]) #(select-keys % kinds)))
            context (assoc context
                           :functions (into {} (map (juxt :id identity)) (:fn target))
                           :members (group-by :fn-id (:fn-slot target))
                           :fields (into {} (map (juxt :id identity)) (:slot target))
                           :occupied (into #{} (map address) (:input-binding target)))
            claims (with-schema #(into (sorted-map)
                                       (keep (fn [writer]
                                               (when-let [rows (computed-claim context writer)]
                                                 [(:id writer) rows]))) candidates))]
        (if (seq claims)
          (let [additions (apply merge-with into (vals claims))]
            (-> plan
                (update :additions #(merge-with into % additions))
                (update-in [:mapping :binding-origins] into (map (juxt address :id)) (:input-binding additions))
                (update :exceptions #(filterv (fn [{:keys [code id]}]
                                                (not (and (= :cross-reference-input code) (claims id)))) %))))
          plan))
      plan)))


(defn replay
  "Replay immutable strings and shared computed reasons in their original
   reader pair. Keep computed references in their declaration scope."
  [source plan with-schema history]
  (let [issues (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        candidates (filter #(and (issues (:id %)) (= reason-alias (:slot-id %))) (:binding source))
        literals (filter #(string? (:value %)) candidates)
        refs (filter :ref-fn-id candidates)
        root (:id (first (remove :base-branch-id (:branch source))))
        check-readers (when (seq candidates)
                        (if history
                          (partial revisions/same-readers? history)
                          (revisions/fixed-reader-check source root)))]
    (if check-readers
      (let [bindings (get-in plan [:additions :input-binding])
            versions (get-in plan [:additions :input-binding-version])
            rows (into {} (map (juxt :id identity)) bindings)
            by-binding (group-by :input-binding-id versions)
            shared [exception-edge data-edge vals-edge item (ids/binding-id exception-owner message)]
            shared-versions (mapv #(matching-version (rows %) :input-binding-id by-binding) shared)
            context {:rows rows :versions by-binding :owner-rows (group-by :fn-id bindings)
                     :owner-versions (group-by :fn-id versions) :origins (get-in plan [:mapping :binding-origins])
                     :shared-revision (when (every? some? shared-versions) (apply max (map :change-revision shared-versions)))
                     :source-versions (group-by :binding-id (:binding-version source)) :check-readers check-readers
                     :stored-ids (into (set (keys rows)) (map :id) versions)}
            evidenced? (and (stored-readers? rows) (:shared-revision context)
                            (= #{root} (set (map :branch-id shared-versions))))
            claims (when evidenced? (with-schema #(into [] (keep (partial claim context)) literals)))
            replace-rows (fn [existing k copies]
                           (let [by-id (into {} (map (juxt :id identity)) (map k claims))]
                             (into (mapv #(get by-id (:id %) %) existing) (map copies) claims)))
            claimed (set (map (comp :id :original) claims))
            updated (if (seq claims)
                      (-> plan
                          (update-in [:additions :input-binding] replace-rows :original :copy)
                          (update-in [:additions :input-binding-version] replace-rows :version :copy-version)
                          (update-in [:mapping :binding-origins]
                                     #(reduce (fn [m {:keys [old original copy]}]
                                                (assoc (dissoc m old) (address original) (:id original) (address copy) (:id copy)))
                                              % claims))
                          (update :exceptions #(filterv (fn [{:keys [code id]}]
                                                          (not (and (= :cross-reference-input code) (claimed id)))) %)))
                      plan)]
        (if evidenced? (attach-computed source updated context refs with-schema) updated))
      plan)))
