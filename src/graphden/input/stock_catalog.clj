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
       :archive {}
       :fn (vec (sort-by :id fns))
       :slot (vec (sort-by :id (vals slots)))
       :fn-slot (vec (sort-by :id members))
       :input-binding (vec (sort-by :id bindings))})))


(defn image-catalog
  "Resolve the complete structured image without querying a running installation."
  [image]
  (snapshot-catalog image (get-in image [:branch 0 :id]) (into #{} (map :id) (:fn image))))


(defn verify-image-catalog!
  "Verify the resolved rows of an independently checked fresh image against
   the complete installer catalog. No database or package implementation is required."
  [image catalog]
  (let [actual (image-catalog image)]
    (when-not (migration/same-edn? actual catalog)
      (reject! :stock-image-mismatch))
    true))


(defn installation-digest
  [receipt]
  (migration/canonical-sha256 receipt))


(defn installed-catalog
  "Read a deployment-pinned catalog for the current package set and branch."
  [{:keys [package-names catalog] representation :format :as receipt} expected-digest packages branch]
  (when-not (and (= :graphden/stock-installation-v1 representation)
                 (or (nil? (:archive catalog)) (= {} (:archive catalog)))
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
