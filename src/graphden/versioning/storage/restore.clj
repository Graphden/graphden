(ns graphden.versioning.storage.restore
  "Preview and atomic restore of one fn's owned versioned graph. Historical
   values stay server-side; the browser receives only redacted differences."
  (:require
    [graphden.input.access :as access]
    [graphden.input.authority :as authority]
    [graphden.input.storage :as inputs]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.history :as history]
    [graphden.versioning.storage.input :as validation])
  (:import
    (java.math
      BigInteger)
    (java.nio.charset
      StandardCharsets)
    (java.security
      MessageDigest)))


(defn- rows-by-id
  [rows]
  (into {} (map (juxt :id identity)) rows))


(defn- state-token
  [fn-id branch-id revision {:keys [current current-anchors]}]
  (let [fn-identity [(:current-namespace-id current)
                     (:current-parent-ids current)]
        source (pr-str [fn-id branch-id revision fn-identity current-anchors])
        digest (MessageDigest/.digest
                 (MessageDigest/getInstance "SHA-256")
                 (String/.getBytes source StandardCharsets/UTF_8))]
    (format "%064x" (BigInteger. 1 digest))))


(defn- changed-secret-rows?
  [target current]
  (let [before (rows-by-id (:input-bindings current))
        after (rows-by-id (:input-bindings target))]
    (some (fn [{:keys [id resolver-fn-id]}]
            (and resolver-fn-id (not= (before id) (after id))))
          (concat (vals before) (vals after)))))


(defn- changed-owner?
  "Never use a historical identity to overwrite another owner's winner."
  [fn-id target anchors]
  (let [owned (into #{} (map :id) (concat (:fn-slots target) (:input-bindings target)))]
    (some (fn [[_ id _ owner]]
            (and (not= fn-id owner) (contains? owned (parse-uuid id))))
          anchors)))


(defn- plan
  [storage fn-id branch-id revision pair]
  (let [{:keys [target current]} pair
        token (state-token fn-id branch-id revision pair)
        current-revision (apply max 0 (keep last (:current-anchors pair)))
        diff (history/diff-snapshots current target)
        slot-ids (history/referenced-slot-ids target)
        slot-rows (when (seq slot-ids)
                    (sp/read-entities storage :slot (vec slot-ids)))
        refs (history/referenced-fn-ids target (vals slot-rows))
        visible-refs (when (seq refs)
                       (sp/read-entities storage :fn (vec refs)))
        conflict (cond
                   (nil? (:fn current)) :history/current-deleted
                   (nil? (:fn target)) :history/target-deleted
                   (> revision current-revision) :history/future-revision
                   (not= (count slot-ids) (count slot-rows)) :history/missing-slot
                   (not= (count refs) (count visible-refs)) :history/missing-reference
                   (changed-owner? fn-id target (:current-anchors pair)) :history/changed-owner
                   (changed-secret-rows? target current) :history/secret-change)]
    {:status (cond conflict :conflict
                   (empty? (:entries diff)) :no-op
                   :else :ready)
     :reason conflict
     :fn-id (str fn-id)
     :branch-id (str branch-id)
     :revision revision
     :current-revision current-revision
     :expected-current token
     :changes (if conflict [] (:entries diff))
     :dependency-versions (if conflict [] (:to-dependency-versions diff))}))


(defn preview
  "A bounded redacted plan and a CAS token for the current owned graph."
  [storage fn-id branch-id revision]
  (when-not (= branch-id (vs/current-branch-id storage))
    (throw (ex-info "Restore must target the current branch"
                    {:type :history/branch-mismatch})))
  (history/with-restore-snapshots storage fn-id branch-id revision
                                  #(plan %1 fn-id branch-id revision %2)))


(defn- changed-rows
  [current target]
  (let [before (rows-by-id current)]
    (filterv #(not= % (before (:id %))) target)))


(defn- removed-rows
  [current target]
  (let [after (rows-by-id target)]
    (remove #(contains? after (:id %)) current)))


(defn- remove-rows!
  [storage current target]
  (binding [vs/*tombstone-delete?* true]
    (doseq [{:keys [fn-id id]} (removed-rows (:input-bindings current) (:input-bindings target))]
      (access/with-binding-write fn-id id
                                 #(sp/delete-entity storage :input-binding id)))
    (doseq [row (removed-rows (:fn-slots current) (:fn-slots target))]
      (sp/delete-entity storage :fn-slot (:id row)))))


(defn- restore-declarations!
  [storage current target]
  (let [{:keys [id input-type-fn-id] :as owner} (:fn target)
        slots (changed-rows (:fn-slots current) (:fn-slots target))]
    (when (not= owner (:fn current))
      (binding [access/*package-input-types* {id input-type-fn-id}]
        (sp/update-entity storage :fn id (dissoc owner :id))))
    (when (seq slots)
      ;; A default belongs to the descriptor whose own memberships are restored.
      (binding [access/*package-input-types* {id id}]
        (sp/create-entities storage :fn-slot slots)))))


(defn- validate-declarations!
  [storage branch {:keys [id input-type-fn-id]}]
  (let [base (vs/unwrap storage)
        operations (authority/operations base)]
    (if input-type-fn-id
      (if-let [validate! (if operations (:validate-revival! operations) validation/validate-revival!)]
        (validate! base branch id)
        (throw (ex-info "Cannot validate restored inputs" {:type :authz/forbidden})))
      ((or (:validate-candidates! operations) validation/validate-candidates!) base branch []))))


(defn- write-plan!
  [storage {:keys [target current]}]
  (let [branch (vs/current-branch-id storage)
        rows (changed-rows (:input-bindings current) (:input-bindings target))]
    (remove-rows! storage current target)
    (restore-declarations! storage current target)
    ;; Reassert the target winners in one batch. The collision check must see
    ;; the whole postimage, including references and their scoped projections.
    (when (seq rows)
      (access/with-binding-creates branch rows
                                   #(sp/create-entities storage :input-binding rows)))
    ;; A removal or a descriptor change can invalidate unchanged readers.
    (when (or (empty? rows) (not= (:fn target) (:fn current)))
      (validate-declarations! storage branch (:fn target)))))


(defn- apply-locked!
  [storage fn-id branch-id revision expected-current validate!]
  (when-let [pair (history/restore-snapshots-in-transaction storage fn-id branch-id revision)]
    (let [proposal (plan storage fn-id branch-id revision pair)]
      (cond
        (not= expected-current (:expected-current proposal))
        (assoc proposal :status :conflict :reason :history/stale-current)

        (not= :ready (:status proposal)) proposal

        :else
        (do (write-plan! storage pair)
            (assoc proposal :status :committed
                   :type-warning? (boolean (when validate! (validate! storage fn-id)))))))))


(defn apply-restore!
  "Recheck source/read access, dependencies and the exact current-version CAS
   under the graph writer lock, then append all changed rows in one commit."
  ([storage fn-id branch-id revision expected-current]
   (apply-restore! storage fn-id branch-id revision expected-current nil))
  ([storage fn-id branch-id revision expected-current validate!]
   (when-not (= branch-id (vs/current-branch-id storage))
     (throw (ex-info "Restore must target the current branch"
                     {:type :history/branch-mismatch})))
   (inputs/with-binding-transaction!
     storage #(apply-locked! % fn-id branch-id revision expected-current validate!))))
