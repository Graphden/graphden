(ns graphden.crud.inheritance.plan
  "Transient inheritance intent: exact use-site, projected rows and guards."
  (:require
    [graphden.crud.entities.input-references :as references]
    [graphden.crud.inheritance.check :as check]
    [graphden.crud.inheritance.overlay :as overlay]
    [graphden.crud.inheritance.snapshot :as snap]
    [graphden.crud.package-guard :as pkg]
    [graphden.crud.secret-shape :as secret-shape]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.validation :as validation]
    [graphden.input.context :as context]
    [graphden.input.rows :as rows]
    [graphden.input.storage :as inputs]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as res]))


(defn reject!
  [type reason]
  (throw (ex-info reason {:type type :reason reason})))


(defn- own-ref!
  [frozen command]
  (let [row (get-in frozen [:bindings (:binding-id command)])]
    (when-not (and (= "ref" (:expression-kind row))
                   (= (:owner-fn-id command) (:fn-id row))
                   (= (:slot-id command) (rows/display-slot-id row))
                   (= (:source-fn-id command) (:expected-old-ref-id command) (:ref-fn-id row)))
      (reject! :inheritance/use-site-changed "The own reference binding no longer matches this source"))
    row))


(defn selected-parent-index!
  "Resolve the exact direct edge named by a command. Multi-parent targets
   require an index; single-parent commands retain their original wire shape."
  [target command]
  (let [parents (vec (:parent-ids target))
        index (or (:parent-edge-index command)
                  (when (= 1 (count parents)) 0))]
    (when-not (and (some? index) (<= 0 index) (< index (count parents))
                   (= (:source-fn-id command)
                      (or (:expected-parent-id command) (:source-fn-id command))
                      (nth parents index)))
      (reject! :inheritance/use-site-changed
               "The selected parent edge no longer matches the source"))
    index))


(defn- normalized-command
  [command target]
  (if (= "variation" (:action command))
    (let [id (or (:proposed-fn-id command) (random-uuid))]
      (when (and (contains? command :namespace-id)
                 (not= (:namespace-id command) (:namespace-id target)))
        (reject! :inheritance/namespace-changed "Local variation uses the writable target's namespace"))
      (assoc command :proposed-fn-id id :namespace-id (:namespace-id target)
             :proposed-name (or (:proposed-name command) (str "_variation-" (subs (str id) 0 12)))))
    command))


(defn- slot-impact
  [before after]
  (let [old (into {} (map (juxt :slot-id identity)) before)
        new (into {} (map (juxt :slot-id identity)) after)
        old-names (into {} (map (juxt :slot-id :name)) before)
        new-names (into {} (map (juxt :slot-id :name)) after)]
    {:added-slot-ids (->> (keys new) (remove old) (sort-by str) vec)
     :removed-slot-ids (->> (keys old) (remove new) (sort-by str) vec)
     :renamed-slot-ids (->> (keys new)
                            (filter #(and (contains? old %)
                                          (not= (get old-names %) (get new-names %))))
                            (sort-by str) vec)}))


(defn- check-row!
  [storage entity data]
  (when-let [rejection (validation/write-rej storage entity data)]
    (reject! (:type rejection) (:reason rejection)))
  (when (and (= entity :fn)
             (some (secret-shape/find-admin-only-vault-base-fn-ids storage) (:parent-ids data)))
    (reject! :capability/secret-leaf-restricted "Admin-only secret sources require the Secrets flow")))


(defn- source-eligible!
  [storage command source]
  (when (= "variation" (:action command))
    (when-not (and (:input-type-fn-id source) (seq (:parent-ids source))
                   (nil? (:base-fn-id source)) (nil? (:constraint source)))
      (reject! :inheritance/unsupported-source "Local variation requires a composed source"))
    (when (or (owned/owned-fn-id? (:proposed-fn-id command))
              (sp/read-entity (vs/unwrap storage) :fn (:proposed-fn-id command)))
      (reject! :inheritance/identity-exists "The proposed local identity already exists"))))


(defn- variation-path
  [command target source fn-rows]
  (let [path (or (:occurrence-path command) [(:id target) (:id source)])]
    (when-not (and (<= 2 (count path))
                   (= (:id target) (first path))
                   (= (:id source) (last path))
                   (= (:expected-parent-id command) (second path)))
      (reject! :inheritance/use-site-changed "The occurrence path does not match its target and source"))
    (doseq [[depth [child-id parent-id]] (map-indexed vector (partition 2 1 path))]
      (let [child (get fn-rows child-id)]
        (when-not child
          (reject! :inheritance/incomplete-source "An occurrence path function is unavailable"))
        (selected-parent-index!
          child {:source-fn-id parent-id
                 :expected-parent-id parent-id
                 :parent-edge-index (if (zero? depth)
                                      (:parent-edge-index command)
                                      (first (keep-indexed #(when (= %2 parent-id) %1)
                                                           (:parent-ids child))))})))
    path))


(defn- copied-bindings
  "Remap occurrence paths. Field paths still address the shared input type.
   Values may contain UUIDs and must never be rewritten."
  [frozen clone-ids]
  (let [source (filter #(contains? clone-ids (:fn-id %)) (vals (:bindings frozen)))
        ids (into {} (map (fn [{:keys [fn-id id]}]
                            [id (ids/uuid-v5 (clone-ids fn-id) (str "input-binding/" id))])) source)
        remap (fn [path] (mapv #(get ids % %) path))
        fields (get-in res/entity-config [:input-binding :version-data-fields])]
    (mapv (fn [{:keys [id fn-id projection-scope-path] :as row}]
            (cond-> (-> (select-keys row fields)
                        (assoc :id (ids id) :fn-id (clone-ids fn-id))
                        (update :scope-path remap))
              projection-scope-path (update :projection-scope-path remap)))
          ;; Each creation validates the complete snapshot. Install reference
          ;; occurrences before their nested expressions and projections.
          (sort-by (juxt #(not= "ref" (:expression-kind %)) (comp count :scope-path) :id) source))))


(defn- variation-clones
  [storage command path frozen]
  (let [source-id (:source-fn-id command)
        proposed (:proposed-fn-id command)
        clone-ids (into {source-id proposed}
                        (map (fn [id] [id (ids/uuid-v5 proposed (str "path/" id))]))
                        (butlast path))
        edges (zipmap path (rest path))
        clone (fn [id]
                (let [source (get-in frozen [:fns id])
                      clone-id (clone-ids id)
                      clone-name (if (= id source-id) (:proposed-name command)
                                     (str "_variation-" (subs (str clone-id) 0 12)))
                      next-id (edges id)]
                  (source-eligible! storage (assoc command :proposed-fn-id clone-id :proposed-name clone-name) source)
                  (when (seq (get-in frozen [:members id]))
                    (reject! :inheritance/unsupported-source "A type declaration cannot be cloned as a function"))
                  (cond-> (-> (select-keys source (keys (sp/current-fields storage :fn)))
                              (dissoc :anonymous-hash :org-id)
                              (assoc :id clone-id :name clone-name :namespace-id (:namespace-id command)))
                    next-id (update :parent-ids #(replace {next-id (clone-ids next-id)} (vec %))))))]
    {:fn (mapv clone (reverse path))
     :input-binding (copied-bindings frozen clone-ids)}))


(defn- index-rows
  [rows]
  (into {} (map (juxt :id identity)) rows))


(defn- projected-plan
  [ctx storage command target source]
  (let [variation? (= "variation" (:action command))
        target-id (:id target)
        frozen (snap/collect storage (cond-> (conj (vec (:parent-ids command)) target-id) source (conj (:id source))))
        input-change (when (= "reparent" (:action command))
                       (authoring/inherited-input-change ctx storage frozen target (:parent-ids command)))
        _ (when-not (or input-change (authoring/editable-input? storage frozen target-id))
            (reject! :authz/forbidden "The target is not editable"))
        selected (when (and variation? (= "own-ref" (:kind command))) (own-ref! frozen command))
        path (when variation?
               (if selected [(:id source)] (rest (variation-path command target source (:fns frozen)))))
        clones (when variation? (variation-clones storage command path frozen))
        parents (if variation?
                  (when-not selected
                    (assoc (vec (:parent-ids target))
                           (selected-parent-index! target (assoc command :source-fn-id (first path)))
                           (:id (peek (:fn clones)))))
                  (:parent-ids command))
        fn-change (when-not selected
                    (cond-> (assoc target :parent-ids parents)
                      input-change (merge input-change)))
        replacement (when selected (assoc selected :ref-fn-id (:proposed-fn-id command)))
        changes (cond-> (update-vals clones index-rows)
                  fn-change (update :fn assoc target-id fn-change)
                  selected (update :input-binding assoc (:id selected) replacement))
        projected (-> frozen
                      (update :fns merge (:fn changes))
                      (update :bindings merge (:input-binding changes)))
        own (snap/own-bindings projected target-id)
        detached? (and input-change (empty? parents))
        orphans (if detached? own (check/orphans projected target-id own))
        _ (when (and variation? (seq orphans))
            (reject! :inheritance/use-site-changed "The variation would disconnect a scoped expression"))
        removed (set (map :id orphans))
        after (-> projected
                  (update :bindings #(reduce dissoc % removed))
                  (dissoc :snapshot-id)
                  context/build-context)]
    {:command command :target target :source source :selected selected :replacement replacement
     :rows (snap/graph-rows frozen) :before frozen :after after
     :input-change input-change :detached? detached? :fn-change fn-change :changes changes :clones clones :orphans orphans
     :projected (overlay/project storage changes {:input-binding removed})}))


(defn- authorize-plan!
  [storage {:keys [target selected fn-change clones orphans input-change]}]
  (when-let [reason (pkg/write-rejection storage :fn {:id (:id target)})]
    (reject! :inheritance/package-owned reason))
  (writer/assert-write-authorized! storage :fn (cond-> (select-keys fn-change [:parent-ids])
                                                 input-change (merge input-change))
                                   (:id target))
  (when input-change
    (let [id (:id target)]
      (when (seq (sp/query-ref-many-owners-batch storage :fn :parent-ids [id]))
        (reject! :inheritance/invalid-input "A descendant still inherits this input"))
      (references/assert-unused! storage #{id})
      (when (or (seq (sp/query-entities storage :slot {:type-fn-id id}))
                (some #(seq (sp/query-entities storage :fn {% id}))
                      [:return-type-fn-id :base-fn-id :element-fn-id]))
        (reject! :inheritance/invalid-input "A type in use cannot become a function"))))
  (when fn-change
    ;; Compare the real current identity, never the projected new row.
    (when-let [rejection (validation/reparent-cross-branch-rej storage :fn fn-change)]
      (reject! :constraint-violation/reparent-cross-branch (:reason rejection))))
  (doseq [row (:fn clones)]
    (inputs/authorized-call storage {:operation :extend :phase :check :child row}
                            #(writer/assert-creation-authorized! storage row (:branch-id storage))))
  (doseq [{:keys [fn-id id]} (cond-> orphans selected (conj selected))]
    (inputs/binding-call storage :check fn-id id
                         #(writer/assert-write-authorized! storage :input-binding {} id))))


(defn- validate-plan!
  [ctx {:keys [projected clones replacement fn-change target before after detached?]}]
  (when fn-change (check-row! projected :fn fn-change))
  (doseq [[entity new-rows] clones row new-rows] (check-row! projected entity row))
  (when replacement (check-row! projected :input-binding replacement))
  (doseq [row (:fn clones)]
    (check/checked! ctx before after (:id row)))
  (when-not detached? (check/checked! ctx before after (:id target))))


(defn- project-descendants
  [current plans]
  (context/build-context
    (reduce (fn [view {:keys [target after orphans]}]
              (if (contains? (:fns current) (:id target))
                (-> (merge-with merge view (select-keys after [:fns :fields :members :bindings]))
                    (update :bindings #(reduce dissoc % (map :id orphans))))
                view))
            (dissoc current :snapshot-id) plans)))


(defn checked-descendants
  "Check the combined result, including diamonds shared by independent batch
   targets. A command never edits or drops a descendant's own expressions."
  [ctx storage {:keys [model plans] :as plan}]
  (if-not (:allowed model)
    plan
    (let [items (or plans [plan])
          roots (mapv (comp :id :target) items)]
      (try
        (snap/visit-descendants! storage roots
                                 (fn [current group]
                                   (let [projected (project-descendants current items)]
                                     (doseq [owner group]
                                       (check/checked! (assoc ctx :storage storage) current projected owner)))))
        plan
        (catch clojure.lang.ExceptionInfo error
          (let [type (:type (ex-data error))]
            (if (contains? #{:input/unresolved-contract :input/invalid-binding :input/invalid-row
                             :types/check-failed :input/compile-rejected :inheritance/invalid-input} type)
              {:model (-> model (dissoc :expected-state)
                          (assoc :allowed false :type :inheritance/dependent-input
                                 :reason "This change would invalidate a descendant's input"))}
              (throw error))))))))


(defn build
  "Build a transient plan from current decorated reads. Readable source/target
   descriptors survive writable and unsupported-source refusals."
  [ctx storage view requested]
  (let [target (snap/required-fn storage (or (:target-fn-id requested) (:owner-fn-id requested)))
        source-id (or (:source-fn-id requested) (first (:parent-ids target)))
        source (when source-id (snap/required-fn storage source-id))
        ;; Namespace mismatch is a readable refusal, so normalize only after
        ;; assembling the descriptors that the source-navigation action uses.
        command (normalized-command (dissoc requested :namespace-id) target)
        descriptors (snap/descriptors view (remove nil? [source target]))
        model (cond-> {:ok true :request command :target (get descriptors (:id target))}
                source (assoc :source (get descriptors source-id))
                (= "variation" (:action command))
                (assoc :proposed {:id (:proposed-fn-id command) :name (:proposed-name command)
                                  :namespace-id (:namespace-id command)}))]
    (try
      (when (and (= "variation" (:action command)) (contains? requested :namespace-id)
                 (not= (:namespace-id requested) (:namespace-id target)))
        (reject! :inheritance/namespace-changed "Local variation uses the writable target's namespace"))
      (let [plan (projected-plan ctx storage command target source)
            _ (authorize-plan! storage plan)
            _ (validate-plan! ctx plan)
            before-slots (if (and (:input-change plan) (empty? (:parent-ids target))) [] (check/effective-slots (:before plan) (:id target)))
            after-slots (if (:detached? plan) [] (check/effective-slots (:after plan) (:id target)))]
        (assoc plan :model (assoc model :allowed true
                                  :effective-slots after-slots
                                  :slot-impact (slot-impact before-slots after-slots)
                                  :orphan-binding-ids (mapv :id (:orphans plan)))))
      (catch clojure.lang.ExceptionInfo e
        {:model (assoc model :allowed false :type (:type (ex-data e))
                       :reason (or (:reason (ex-data e)) (ex-message e)))}))))
