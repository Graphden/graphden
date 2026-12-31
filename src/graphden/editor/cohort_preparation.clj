(ns graphden.editor.cohort-preparation
  "One validation boundary for fresh personal graph cohorts. Parsing a shipped
   template never grants source or write authority over installed definitions."
  (:require
    [graphden.editor.component-bundle :as bundle]
    [graphden.executor.browser-input :as browser-input]
    [graphden.executor.browser-snapshot :as snapshot]
    [graphden.executor.browser-source :as source]
    [graphden.executor.composition.deps :as deps]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.source-contract :as contract]
    [graphden.input.access :as access]
    [graphden.input.authority :as authority]
    [graphden.input.editor-captures :as captures]
    [graphden.input.editor-constructors :as constructors]
    [graphden.input.editor-projections :as projections]
    [graphden.input.editor-types :as editor-types]
    [graphden.input.storage :as inputs]
    [graphden.packages.rebase :as rebase]
    [graphden.storage.expected-source :as expected-source]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.types.check :as check]
    [graphden.types.check.provenance :as provenance]
    [graphden.versioning.storage.core :as versioned]))


(defn- refuse!
  [reason]
  (throw (ex-info "Personal graph cohort is unavailable"
                  {:type :browser-plan/unsupported :reason reason})))


(defn merge-source
  "Combine source row sets by identity; conflicting snapshots are refused."
  [left right]
  (merge-with
    (fn [a b]
      (:rows
        (reduce (fn [{:keys [rows by-id] :as state} row]
                  (if (contains? by-id (:id row))
                    (do (when-not (= (get by-id (:id row)) row)
                          (refuse! :staged-source-mismatch))
                        state)
                    {:rows (conj rows row) :by-id (assoc by-id (:id row) row)}))
                {:rows (vec a) :by-id (into {} (map (juxt :id identity)) a)} b)))
    left right))


(defn staged-closure
  "Read only newly prepared rows reachable from staged roots."
  [snapshot roots staged-ids]
  (when (seq roots)
    (let [closure (source/project-cohort (:graph snapshot) roots (constantly nil) :client)
          fn-slots (filterv #(contains? staged-ids (:fn-id %)) (:fn-slots closure))
          bindings (filterv #(contains? staged-ids (:fn-id %)) (:bindings closure))
          slot-ids (set (map :slot-id fn-slots))
          binding-ids (set (map :id bindings))]
      ;; A manifest may carry existing fn identities without their bodies.
      ;; Only newly prepared functions may be sourced from this staged view.
      (assoc closure
             :fns (filterv #(contains? staged-ids (:id %)) (:fns closure))
             :fn-slots fn-slots
             :slots (filterv #(contains? slot-ids (:id %)) (:slots closure))
             :bindings bindings
             :list-items (filterv #(contains? binding-ids (:binding-id %)) (:list-items closure))))))


(defn- source-records
  [source]
  (mapcat (fn [[kind key]] (map #(assoc % :kind kind) (get source key)))
          [[:fn :fns] [:slot :slots] [:fn-slot :fn-slots]
           [:binding :bindings] [:binding-list-item :list-items]]))


(defn- projection-addresses
  [installed external records]
  (let [parents (into {} (map (juxt :id identity)) (:fns external))
        owners (into {} (map (juxt :id identity)) (filter #(= :fn (:kind %)) records))
        addresses (projections/public-addresses installed parents owners)]
    (assoc addresses ::captures/external
           (captures/external-aliases installed external parents owners records addresses))))


(defn declare-records
  "Declare fresh inputs against the authorized external graph for components and configurations."
  [records external]
  (if-let [installed source/*installed-inputs*]
    (let [declared (projections/declare-inputs records (partial editor-types/declaration? installed))
          owners (into {} (map (juxt :id identity)) (filter #(= :fn (:kind %)) declared))]
      (when-not (every? #(or (editor-types/declaration? installed %) (browser-input/inherited? installed %)) (vals owners))
        (refuse! :type-source-mismatch))
      (let [records (captures/resolve-receivers installed owners declared)]
        (vary-meta records assoc ::addresses (projection-addresses installed external records))))
    (refuse! :invalid-template-source)))


(defn inherit-input
  "Reuse the exact authorized parent contract on each fresh extension."
  [records external]
  (if-let [installed source/*installed-inputs*]
    (let [parents (into {} (map (juxt :id :input-type-fn-id)) (:fns external))]
      (mapv (fn [row]
              (if (= :fn (:kind row))
                (let [input (browser-input/inherited-input installed row)]
                  (when-not (and input (nil? (:input-type-fn-id row))
                                 (= input (parents (first (:parent-ids row)))))
                    (refuse! :type-source-mismatch))
                  (assoc row :input-type-fn-id input))
                row))
            records))
    (refuse! :type-source-mismatch)))


(def ^:private generated-key (Object.))


(defn- declared-rows
  [installed groups addresses]
  (let [[groups type-rows] (editor-types/split installed groups)
        owners (into {} (map (juxt :id identity)) (:fn groups))
        {lists true other false} (group-by #(true? (:list-append %)) (:binding groups))
        items (group-by :binding-id (:binding-list-item groups))
        anchors (constructors/anchors groups)
        addresses (assoc (or addresses (projections/public-addresses installed {} owners)) ::projections/positional anchors)
        installed (assoc installed ::constructors/parents owners ::constructors/positional anchors)
        sources (into {} (map (juxt :id :source-slot-id)) (:slot groups))
        fields (set (map (juxt :fn-id (comp sources :slot-id)) (:fn-slot groups)))]
    (when-not (and (every? (set (map :id lists)) (keys items))
                   (not-any? #(or (fields [(:fn-id %) (:slot-id %)]) (get-in addresses [(:fn-id %) (:slot-id %)])) lists))
      (refuse! :type-source-mismatch))
    (into (into type-rows (projections/storage-rows (-> groups (dissoc :binding-list-item) (assoc :binding other)) addresses))
          (mapcat #(constructors/materialize installed (owners (:fn-id %)) % (items (:id %))))
          lists)))


(defn storage-rows
  "Keep compiler source and physical declarations separate for fresh cohorts."
  [records]
  (if-let [installed source/*installed-inputs*]
    (let [groups (group-by :kind records)
          owners (into {} (for [row (:fn groups) :when (constructors/native? installed row)]
                            [(:id row) row]))]
      (into (vec (:fn groups))
            (map #(vary-meta % assoc generated-key %))
            (if (some #(= (:input-type-fn-id %) (:id (projections/descriptor %))) (:fn groups))
              (declared-rows installed groups (::addresses (meta records)))
              (do
                (when-not (every? #{:fn :binding :binding-list-item} (keys groups))
                  (refuse! :type-source-mismatch))
                (constructors/storage-rows installed owners (:binding groups) (:binding-list-item groups))))))
    (refuse! :type-source-mismatch)))


(defn- checked-input
  [row]
  (when-let [input (:input-type-fn-id row)]
    (when-not (or (= row (get (meta row) generated-key))
                  (browser-input/inherited? source/*installed-inputs* row))
      (refuse! :type-source-mismatch))
    input))


(defn with-creation
  "Scope extension authority to the validated row and the current branch."
  [storage phase row f]
  (if-let [input (checked-input row)]
    (inputs/authorized-call storage {:operation :extend :phase phase :child (dissoc row :kind)}
                            #(binding [access/*package-input-types* {(:id row) input}] (f)))
    (f)))


(defn create-declarations!
  "Write checked identities through decorated batches. Admit each typed
   child only within its batch, after the descriptors have been created."
  [storage groups]
  (when-not (and source/*installed-inputs*
                 (every? #{:fn :slot :fn-slot :input-binding} (keys groups)))
    (refuse! :type-source-mismatch))
  (let [decorated? (some? (authority/operations (versioned/unwrap storage)))
        typed? (comp boolean :input-type-fn-id)]
    (doseq [entity [:fn :slot :fn-slot]
            group (partition-by typed? (sort-by typed? (groups entity)))
            rows (partition-all (min 512 sp/*max-batch-size*) group)]
      (let [types (into {} (keep (fn [row] (when-let [input (checked-input row)] [(:id row) input]))) rows)
            data (mapv #(dissoc % :kind) rows)
            write! #(binding [access/*package-input-types* types] (sp/create-entities storage entity data))
            created (if decorated?
                      (inputs/authorized-call storage {:operation :editor-declarations :phase :write
                                                       :children (when (seq types) (into {} (map (juxt :id identity)) data))}
                                              write!)
                      (write!))]
        (when-not (= (mapv :id rows) (mapv :id created)) (refuse! :write-refused))))))


(defn prepare
  "Validate source, types, creation ACL and raw identity absence before any
   CREATE. `validate-result!` checks the caller's root-specific shape."
  [storage home parsed {:keys [authorize! policy source-root source-roots validate-result! root-metadata
                               collect-external! normalize-records staged-source staged-function-ids derive-policy?]
                        :or {collect-external! source/collect-manifests}}]
  ;; Unknown decorators may hide tombstones on resolved reads. The supported
  ;; writer stack has VersionedStorage outermost and preserves raw checks.
  (when-not (versioned/versioned-storage? storage) (refuse! :unsupported-storage))
  (let [initial-records (mapv #(cond-> %
                                 (= :fn (:kind %)) (assoc :namespace-id (:id home))
                                 (and (= (:root-id parsed) (:id %))
                                      (contains? root-metadata :description))
                                 (assoc :description (:description root-metadata))) (:records parsed))
        direct-external-ids (bundle/external-identities initial-records)
        staged-ids (set staged-function-ids)
        _ (when-not (every? (set (map :id (get-in staged-source [:graph :fns]))) staged-ids)
            (refuse! :staged-source-mismatch))
        staged-roots (filterv staged-ids direct-external-ids)
        staged (staged-closure staged-source staged-roots staged-ids)
        ;; A staged child can inherit a persisted callback that the new root
        ;; references only through that child. Authorize its full closure too.
        external-ids (into direct-external-ids
                           (bundle/external-identities (source-records staged)))
        external (collect-external! storage (remove staged-ids external-ids) authorize!)
        external (if staged (merge-source external staged) external)
        captured {:graph external :namespaces (source/collect-namespaces storage external)}]
    (doseq [id (or source-roots [source-root])]
      (snapshot/validate-source! captured id policy))
    (let [records (if normalize-records (normalize-records initial-records external) initial-records)
          records (if (and source/*installed-inputs* (some #(= :fn-slot (:kind %)) records))
                    (vary-meta records assoc ::addresses (projection-addresses source/*installed-inputs* external records))
                    records)
          expected (or (expected-source/canonical-graph storage (bundle/graph records))
                       (refuse! :expected-source-unavailable))]
      (validate-result! (merge-with into external expected) (:root-id parsed))
      ;; Retained aliases resolve only to the already source-authorized UUIDs.
      ;; The private registry proves types without publishing uncommitted rows.
      (let [references (:reference-identities parsed)
            definitions (mapv #(rebase/rewrite-references
                                 % (fn [reference]
                                     (or (get references reference)
                                         (when (and (keyword? reference) (nil? (namespace reference)))
                                           (some (fn [[reference-name id]]
                                                   (when (= (name reference-name) (name reference)) id)) references))
                                         reference))) (:definitions parsed))
            rich (atom (:rich policy))]
        ;; Type inference uses the same frozen type view as source validation.
        (binding [registry/*rich-types-override* rich]
          (check/check-all-defs! (deps/topological-sort definitions)))
        (when derive-policy?
          (let [fingerprints (contract/fingerprints expected)]
            (swap! rich
                   (fn [rich]
                     (reduce (fn [rich definition]
                               (let [id (registry/fn-def-registry-id (:name definition) definition)
                                     signature (get-in rich [:by-id id])
                                     fingerprint (get fingerprints id)]
                                 (if (and signature fingerprint)
                                   (assoc-in rich [:by-id id]
                                             (provenance/stamp-storage-input
                                               signature (check/checker-view definition) fingerprint))
                                   rich)))
                             rich definitions)))))
        (let [derived-policy (when derive-policy?
                               (let [new-ids (set (map :id (filter #(= :fn (:kind %)) records)))
                                     derived (snapshot/capture-policy @rich)]
                                 (assoc policy :rich @rich
                                        :classes (merge (:classes policy)
                                                        (select-keys (:classes derived) new-ids)))))]
          (let [physical (if normalize-records (storage-rows records) records)]
            (doseq [row (filter #(= :fn (:kind %)) physical)]
              (with-creation storage :check row
                #(writer/assert-creation-authorized! storage (dissoc row :kind) (versioned/current-branch-id storage))))
            ;; Resolved absence hides tombstones. A replayed nonce must fail here.
            (let [base (versioned/unwrap storage)]
              (when (some (fn [[entity rows]]
                            (seq (sp/read-entities base entity (mapv :id rows))))
                          (group-by :kind physical))
                (refuse! :identity-collision))))
          {:records records :id (:root-id parsed)
           :derived-policy derived-policy
           :snapshot {:graph (merge-with into external expected)}})))))
