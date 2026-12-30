(ns graphden.input.stock-source
  "Authorize shared Ring preparation against the installed package graph."
  (:require
    [graphden.executor.browser-contracts :as contracts]
    [graphden.executor.browser-source :as source]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.callback-storage :as callback-storage]
    [graphden.input.editor-constructors :as constructors]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.stock-catalog :as stock-catalog]
    [graphden.packages.owned :as owned]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as versioned]))


(defrecord ^:private StockSource
  [storage branch fns slots members bindings])


(defn- reject!
  []
  (throw (ex-info "Installed stock source is unavailable" {:type :authz/forbidden})))


(defn- row-data
  [entity row]
  (into {} (remove (comp nil? val))
        (if (= entity :input-binding) (rows/normalize row) row)))


(defn- by-id
  [entity rows]
  (into {} (map (juxt :id (partial row-data entity))) rows))


(defn- same-rows?
  "Compare each installed identity once. A numeric or collection representation
   requiring canonical EDN only needs to serialize the affected row."
  [entity expected actual]
  (let [index (by-id entity actual)]
    (and (= (count expected) (count actual) (count index))
         (every? (fn [[id row]]
                   (when-let [stored (get index id)]
                     (migration/same-edn? row stored)))
                 expected))))


(defn- catalog-rows?
  [rows]
  (and (sequential? rows)
       (let [ids (mapv :id rows)]
         (and (every? uuid? ids) (= (count ids) (count (set ids)))))))


(defn bind-catalog
  "Bind the trusted package installer catalog of resolved rows to this storage.
   The caller supplies the approved installed rows independently of boot reads."
  [storage {:keys [branch] :as catalog}]
  (when-not (and (uuid? branch) (seq (:fn catalog)) (or (nil? (:archive catalog)) (= {} (:archive catalog)))
                 (every? #(catalog-rows? (get catalog %)) [:fn :slot :fn-slot :input-binding]))
    (reject!))
  (let [source (->StockSource storage branch (by-id :fn (:fn catalog)) (by-id :slot (:slot catalog))
                              (group-by :fn-id (:fn-slot catalog)) (group-by :fn-id (:input-binding catalog)))]
    (cond-> (with-meta source {::factories (atom {})})
      (seq (::browser-inputs (meta catalog))) (assoc :browser-inputs (::browser-inputs (meta catalog)))
      (::stock-catalog/graph-fingerprint (meta catalog))
      (assoc :graph-fingerprint (::stock-catalog/graph-fingerprint (meta catalog))))))


(defn bind-installation
  "Bind the approved catalog and its template and constructor metadata from
   the same native generation to one storage handle."
  [storage catalog {:keys [template-modules base-fns]}]
  (assoc (bind-catalog storage catalog)
         :boot-access (into {} (keep (fn [[id signature]]
                                       (when-let [role (:boot-access signature)] [id role])))
                            (::owned/native-signatures (meta base-fns)))
         :template-modules template-modules
         :native-list-fields (constructors/native-list-fields base-fns)
         :native-constructors (constructors/native-constructors base-fns)))


(defn- public-rows?
  [rows]
  (every? #(and (tenancy/platform-tier? (:org-id %)) (not (:branch-local? %))) rows))


(defn- stock-owner?
  [catalog {:keys [id org-id branch-local? parent-ids base-fn-id]}]
  (and (tenancy/platform-tier? org-id)
       (or (not branch-local?)
           (and (= :settings (get-in catalog [:boot-access id]))
                (empty? parent-ids) (nil? base-fn-id)))))


(defn- listener-owner?
  [catalog {:keys [id org-id parent-ids base-fn-id] :as row}]
  (or (stock-owner? catalog row)
      (and (= :listener (get-in catalog [:boot-access id])) (tenancy/platform-tier? org-id)
           (empty? parent-ids) (nil? base-fn-id))))


(defn listener?
  "Identify a listener by installed ancestry. Preparation separately verifies snapshot rows."
  [{:keys [stock-source]} owner]
  (let [{:keys [fns boot-access]} stock-source]
    (loop [pending [owner] seen #{}]
      (if-let [id (peek pending)]
        (cond
          (or (seen id) (nil? (get fns id))) (recur (pop pending) seen)
          (= :listener (get boot-access id)) true
          :else (recur (into (pop pending) (:parent-ids (get fns id))) (conj seen id)))
        false))))


(defn- policy
  [{:keys [fns slots members bindings] :as catalog} owner?]
  (with-meta
    (fn [{:keys [id] :as row}]
      (when-not (and (owner? catalog row) (migration/same-edn? (fns id) (row-data :fn row)))
        (reject!))
      (when (contracts/bare-primitive-owner? row) :bare-type))
    {::factories (::factories (meta catalog))
     ::view/verify-rows!
     (fn [entity owners actual]
       (let [expected (case entity
                        :slot (keep slots owners)
                        :fn-slot (mapcat members owners)
                        :input-binding (mapcat bindings owners))]
         (when-not (and (public-rows? actual) (= (count actual) (count expected))
                        (same-rows? entity (by-id entity expected) actual))
           (reject!))))}))


(defn- expanded-catalog
  "Mirror read-view expansion using only installer data. Boot authorization
   still checks physical rows before the first selector is expanded."
  [catalog owners]
  (let [fns (select-keys (:fns catalog) owners)]
    (if (some callback-map/packed? (vals fns))
      (let [rows (mapcat (:bindings catalog) owners)
            expanded (callback-storage/expand
                       {:fns fns :members (:members catalog) :fields (:slots catalog)
                        :bindings (by-id :input-binding rows)})]
        (assoc catalog :fns (:fns expanded) :bindings (group-by :fn-id (vals (:bindings expanded)))))
      catalog)))


(defn verify-authorized!
  "Compare an authorized closed read-view with the matching installer rows.
   This check does not read storage, grant access or replace the viewer
   policy. A primitive interface is reduced to its UUID by read-view."
  [catalog {:keys [fns members fields bindings]}]
  (when-not (and (instance? StockSource catalog)
                 (= (set (keys fields)) (into #{} (map :slot-id) (mapcat val members)))
                 (every? #(every? (fn [[id row]] (= id (:id row))) %) [fns fields bindings])
                 (every? (fn [[id rows]] (every? #(= id (:fn-id %)) rows)) members))
    (reject!))
  (let [check (policy (expanded-catalog catalog (keys fns)) stock-owner?)
        verify! (::view/verify-rows! (meta check))]
    (doseq [[id row] fns]
      (if (= {:id id} row)
        (let [installed (get-in catalog [:fns id])]
          (when-not (and (stock-owner? catalog installed) (contracts/bare-primitive-owner? installed))
            (reject!)))
        (check row)))
    (verify! :fn-slot (keys fns) (mapcat val members))
    (verify! :slot (keys fields) (vals fields))
    (verify! :input-binding (keys fns) (vals bindings))))


(defn verify-installation!
  "Compare the entire pinned graph in the viewer’s read snapshot. No
   installed value is returned. Branch-local declarations are compared
   as data only and never grant execution or Ring source access."
  [catalog storage authorize! check-ref!]
  (when-not (instance? StockSource catalog) (reject!))
  (let [verify! (::view/verify-rows! (meta (policy catalog stock-owner?)))
        installed (set (keys (:fns catalog)))]
    (view/visit-installed-rows!
      storage installed authorize!
      (fn [rows members fields bindings]
        (when-not (and (every? #(tenancy/platform-tier? (:org-id %)) (vals rows))
                       (same-rows? :fn (select-keys (:fns catalog) (keys rows)) (vals rows)))
          (reject!))
        (verify! :fn-slot (keys rows) members)
        (verify! :input-binding (keys rows) bindings)
        (verify! :slot (keys fields) (vals fields))
        (when check-ref!
          (doseq [id (distinct (keep :ref-fn-id bindings))] (check-ref! id)))))))


(defn with-snapshot
  "Use the installed catalog for server boot when configured. Personal source
   readers continue to obtain their own snapshot policy."
  [{:keys [storage stock-source executor-orgs]} f]
  (if stock-source
    (let [branch (:branch stock-source)]
      (when-not (and (instance? StockSource stock-source)
                     (identical? storage (:storage stock-source))
                     (nil? tenancy/*current-principal*) (tenancy/current-platform-tier?)
                     (or (nil? executor-orgs) (executor-orgs tenancy/public-org))
                     (= branch (versioned/current-branch-id storage)))
        (reject!))
      (source/with-read-snapshot
        storage
        (fn [snapshot]
          (let [row (sp/read-entity snapshot :branch branch)]
            (when-not (and (= branch (:id row)) (= "main" (:name row))
                           (nil? (:base-branch-id row)) (public-rows? [row]))
              (reject!))
            (f snapshot (policy stock-source stock-owner?))))))
    (source/with-snapshot storage f)))


(defn with-listener-snapshot
  "Only the listener segment needs the branch-local HTTP primitive. Keep
   wrappers and the application on the regular policy in the same snapshot."
  [{:keys [stock-source] :as ctx} f]
  (with-snapshot ctx
    (fn [storage authorize!]
      (f storage (if stock-source (policy stock-source listener-owner?) authorize!) authorize!))))


(defn with-shared-application-snapshot
  "Read the sealed main package graph for a branch on the same backend.
   The caller keeps its own branch storage for executing the application."
  [{:keys [storage] :as ctx} catalog f]
  (let [installed (:storage catalog)]
    (when-not (and (instance? StockSource catalog)
                   (versioned/versioned-storage? storage)
                   (identical? (versioned/unwrap storage) (versioned/unwrap installed)))
      (reject!))
    (with-snapshot (assoc ctx :storage installed :stock-source catalog)
      #(view/with-application-reads %1 %2 f))))
