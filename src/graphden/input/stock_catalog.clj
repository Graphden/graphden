(ns graphden.input.stock-catalog
  "Materialize the expected stock view from an independently trusted installation."
  (:require
    [graphden.executor.browser-contracts :as contracts]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as view]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.remote.core :as remote]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as versioned]))


(defn- reject!
  [code]
  (throw (ex-info "Stock installation catalog could not be verified"
                  {:type :input/invalid-stock-catalog :code code})))


(defn- public-rows?
  [rows]
  (every? #(tenancy/platform-tier? (:org-id %)) rows))


(defn- expected-functions
  [snapshot target owner-ids]
  (let [resolved (sp/query-entities snapshot :fn {:id (vec owner-ids)})
        present (into #{} (map :id) resolved)
        with-history (into #{} (map :fn-id) (:fn-version target))
        ;; Type identities with no version are visible to bounded ID reads.
        ;; A type with history still has to resolve on the selected branch.
        bare (filter #(and (owner-ids (:id %)) (not (contains? present (:id %)))
                           (not (contains? with-history (:id %))) (contracts/bare-primitive-owner? %))
                     (:fn target))
        fns (into (vec resolved) bare)]
    (when-not (= owner-ids (into #{} (map :id) fns))
      (reject! :missing-stock-owner))
    fns))


(defn- archive-digest
  [bindings items]
  (when (seq bindings)
    (when-not (and (public-rows? bindings) (public-rows? items))
      (reject! :stock-relationship-mismatch))
    (migration/fingerprint {:binding bindings :binding-list-item items})))


(defn archived-bindings
  "Check one bounded batch of pre-conversion rows retained for restore."
  [storage owners]
  (let [bindings (sp/query-bounded-entities storage :binding {:fn-id (vec owners)} 8192)]
    (when (seq bindings)
      (archive-digest bindings (sp/query-bounded-entities storage :binding-list-item
                                                          {:binding-id (mapv :id bindings)} 8192)))))


(defn- archive-index
  "The installer already owns the complete verified snapshot. Resolve each
   history table once and retain only digests of the matching rows."
  [snapshot owners]
  (let [rows (group-by :fn-id (sp/query-entities snapshot :binding {:fn-id (vec owners)}))
        items (group-by :binding-id (sp/query-entities snapshot :binding-list-item {}))]
    (into {}
          (keep (fn [batch]
                  (let [bindings (mapcat rows batch)]
                    (when-let [digest (archive-digest bindings (mapcat (comp items :id) bindings))]
                      [(first batch) digest]))))
          (view/installation-batches owners))))


(defn- check-admission!
  [{:keys [plan] :as artifact} {:keys [source-fingerprint package-names branch-id owner-ids]}]
  (when-not (and (string? source-fingerprint) (= source-fingerprint (:source-fingerprint plan))
                 (seq package-names) (= package-names (:package-names artifact))
                 (uuid? branch-id) (set? owner-ids) (seq owner-ids) (every? uuid? owner-ids))
    (reject! :stock-installation-mismatch))
  (when-let [issues (seq (:exceptions plan))]
    (throw (ex-info "Stock migration has unresolved inputs"
                    {:type :input/invalid-stock-catalog :code :migration-incomplete
                     :issue-count (count issues)
                     :issues (mapv #(select-keys % [:code :id :fn-id]) (take 10 issues))}))))


(defn- installation-owners
  "Only a complete single-branch source can opt into owning all generated
   declarations. The additions come from a freshly built or rechecked plan."
  [{:keys [source plan]} {:keys [branch-id owner-ids include-generated-owners?]}]
  (if (true? include-generated-owners?)
    (let [original (:fn source)
          additions (get-in plan [:additions :fn])
          owners (into owner-ids (map :id) additions)]
      (when-not (and (= [branch-id] (mapv :id (:branch source)))
                     (= (count owner-ids) (count original))
                     (= owner-ids (into #{} (map :id) original))
                     (= (count owners) (+ (count original) (count additions)))
                     (every? uuid? owners)
                     (public-rows? original) (public-rows? additions))
        (reject! :stock-installation-mismatch))
      owners)
    owner-ids))


(defn- snapshot-catalog
  [target branch-id owner-ids]
  (let [[branch & duplicates] (filter #(= branch-id (:id %)) (:branch target))]
    (when-not (and (= "main" (:name branch)) (nil? (:base-branch-id branch))
                   (not (:branch-local? branch)) (empty? duplicates) (public-rows? [branch]))
      (reject! :stock-main-branch-mismatch))
    (let [snapshot (versioned/->VersionedStorage (remote/from-bundle target) branch-id)
          fns (expected-functions snapshot target owner-ids)
          members (vec (sp/query-entities snapshot :fn-slot {:fn-id (vec owner-ids)}))
          bindings (vec (sp/query-entities snapshot :input-binding {:fn-id (vec owner-ids)}))
          slot-ids (into #{} (map :slot-id) members)
          slots (sp/read-entities snapshot :slot (vec slot-ids))]
      (when-not (and (every? public-rows? [fns members bindings (vals slots)])
                     (= slot-ids (set (keys slots))))
        (reject! :stock-relationship-mismatch))
      {:branch branch-id
       :archive (archive-index snapshot owner-ids)
       :fn (vec (sort-by :id fns))
       :slot (vec (sort-by :id (vals slots)))
       :fn-slot (vec (sort-by :id members))
       :input-binding (vec (sort-by :id bindings))})))


(defn- resolve-catalog
  [{:keys [source plan] :as artifact} {:keys [branch-id] :as admission}]
  (let [owners (installation-owners artifact admission)]
    (snapshot-catalog (migration/target-snapshot source plan) branch-id owners)))


(defn verify-image-catalog!
  "Verify the resolved rows of an independently checked fresh image against
   the complete installer catalog. No database or package implementation is required."
  [image catalog]
  (let [owners (into #{} (map :id) (:fn image))
        actual (snapshot-catalog image (get-in image [:branch 0 :id]) owners)]
    (when-not (migration/same-edn? actual catalog)
      (reject! :stock-image-mismatch))
    true))


(defn from-checked-artifact
  "Resolve the exact public main branch of a clean migration artifact in memory.
   Installer evidence supplies the approved source fingerprint, package names,
   branch UUID and function UUIDs. A complete fresh installation can opt into
   including all declarations generated by the checked migration.
   The artifact is rechecked against those inputs before any rows are returned."
  [{:keys [source package-names] :as artifact} admission]
  (check-admission! artifact admission)
  (when-not (= artifact ((requiring-resolve 'graphden.input.offline/artifact) source {:package-names package-names}))
    (reject! :stock-artifact-mismatch))
  (resolve-catalog artifact admission))


(defn installation-receipt
  "Record the verified package catalog for an installation. The deployment
   supplies its digest from the installer along with the receipt."
  [artifact admission]
  {:format :graphden/stock-installation-v1
   :package-names (:package-names admission)
   :catalog (from-checked-artifact artifact admission)})


(defn prepare-installation
  "Build the migration artifact and its receipt together from an approved
   source. Never accept a caller-supplied plan on this path."
  [source {:keys [package-names source-fingerprint] :as admission}]
  (when-not (and (seq package-names) (= source-fingerprint (migration/fingerprint source)))
    (reject! :stock-installation-mismatch))
  (let [artifact ((requiring-resolve 'graphden.input.offline/artifact) source {:package-names package-names})]
    (check-admission! artifact admission)
    {:artifact artifact
     :receipt {:format :graphden/stock-installation-v1 :package-names package-names
               :catalog (resolve-catalog artifact admission)}}))


(defn installation-digest
  [receipt]
  (migration/canonical-sha256 receipt))


(defn installed-catalog
  "Read a deployment-pinned catalog for the current package set and branch."
  [{:keys [package-names catalog] representation :format :as receipt} expected-digest packages branch]
  (when-not (and (= :graphden/stock-installation-v1 representation)
                 (= packages package-names)
                 (uuid? branch) (= branch (:branch catalog))
                 (string? expected-digest) (= expected-digest (installation-digest receipt)))
    (reject! :stock-installation-mismatch))
  ;; The graph fingerprint excludes the installation-specific branch UUID.
  ;; Carry it only on the in-process result of deployment pin verification.
  (with-meta catalog {::graph-fingerprint (migration/fingerprint
                                            (select-keys catalog [:fn :slot :fn-slot :input-binding]))}))


(defn verify-linked!
  "Compare a cold package link to the independently pinned stock catalog,
   including empty input types and physical row identity. Never consult the
   current editable storage graph for the expected declarations."
  [catalog graph]
  (let [index (fn [rows]
                (let [result (into {} (map (juxt :id identity)) rows)]
                  (when-not (and (= (count rows) (count result)) (every? uuid? (keys result)))
                    (reject! :stock-relationship-mismatch))
                  result))
        functions (:fn catalog)
        members (:fn-slot catalog)
        _ (index members)
        expected {:fns (index functions) :fields (index (:slot catalog))
                  :members (view/input-members functions (group-by :fn-id members))
                  :bindings (index (:input-binding catalog))}]
    (when-not (and (seq functions)
                   (every? (fn [[key rows]]
                             (let [actual (get graph key)]
                               (and (map? actual) (= (count actual) (count rows))
                                    (every? (fn [[id row]] (migration/same-edn? row (get actual id))) rows))))
                           expected))
      (reject! :stock-relationship-mismatch))
    true))
