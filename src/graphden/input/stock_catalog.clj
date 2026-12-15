(ns graphden.input.stock-catalog
  "Materialize the expected stock view from an independently trusted installation."
  (:require
    [graphden.executor.browser-contracts :as contracts]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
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


(defn from-checked-artifact
  "Resolve the exact public main branch of a clean migration artifact in memory.
   Installer evidence supplies the approved source fingerprint, package names,
   branch UUID and function UUIDs, including generated stock declarations.
   The artifact is rechecked against those inputs before any rows are returned."
  [{:keys [source plan] :as artifact} {:keys [source-fingerprint package-names branch-id owner-ids]}]
  (when-not (and (string? source-fingerprint) (= source-fingerprint (:source-fingerprint plan))
                 (seq package-names) (= package-names (:package-names artifact))
                 (uuid? branch-id) (set? owner-ids) (seq owner-ids) (every? uuid? owner-ids))
    (reject! :stock-installation-mismatch))
  (when (seq (:exceptions plan))
    (reject! :migration-incomplete))
  (when-not (= artifact (offline/artifact source {:package-names package-names}))
    (reject! :stock-artifact-mismatch))
  (let [target (migration/target-snapshot source plan)
        [branch & duplicates] (filter #(= branch-id (:id %)) (:branch target))]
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
      {:branch branch-id :fn fns :slot (vec (vals slots)) :fn-slot members :input-binding bindings})))
