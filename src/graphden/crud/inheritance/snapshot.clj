(ns graphden.crud.inheritance.snapshot
  (:require
    [graphden.accounts.crypto :as crypto]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.storage :as inputs]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as res]))


(defn required-fn
  [storage id]
  (or (sp/read-entity storage :fn id)
      (throw (ex-info "Function is not available" {:type :not-found}))))


(defn closure
  "Bounded ancestry, rejecting incomplete or inaccessible parent identities."
  [storage seeds]
  (loop [seen {} frontier (set (remove nil? seeds))]
    (if (empty? frontier) seen
        (let [rows (sp/read-entities storage :fn (vec frontier))]
          (when-not (= frontier (set (keys rows)))
            (throw (ex-info "The inheritance source is incomplete or unavailable"
                            {:type :inheritance/incomplete-source})))
          (let [all (merge seen rows)]
            (recur all (into #{} (comp (mapcat :parent-ids) (remove #(contains? all %))) (vals rows))))))))


(defn collect
  "Read all old and proposed sources under one bounded, authorized view."
  [storage roots]
  (-> (view/collect-roots storage roots (tenancy/browser-source-policy storage))
      (update :bindings update-vals rows/normalize)))


(defn graph-rows
  [{:keys [fns fields members bindings]}]
  {:fn (vals fns) :slot (vals fields) :fn-slot (mapcat val members)
   :input-binding (vals bindings)})


(defn own-bindings
  [frozen owner]
  (->> (:bindings frozen) vals (filter #(= owner (:fn-id %))) (sort-by :id) vec))


(defn namespace-view
  "One namespace read per inheritance request, inside its decorated transaction."
  [storage]
  (let [rows (sp/query-entities storage :ns {})]
    {:paths (ns-path/path-map rows)
     :namespaces (sort-by (comp str :id) rows)}))


(defn descriptors
  "Return scoped identity/name facts for preview presentation. The package
   graph derives qualified names from these safe facts."
  [{:keys [paths]} fn-rows]
  (into {} (map (fn [row]
                  [(:id row) (assoc (select-keys row [:id :name :namespace-id])
                                    :namespace-path (get paths (:namespace-id row)))]))
        fn-rows))


(defn- canonical
  [value]
  (cond (map? value) (into (sorted-map-by #(compare (pr-str %1) (pr-str %2)))
                           (map (fn [[key v]] [key (canonical v)])) value)
        (set? value) (sort-by pr-str (map canonical value))
        (sequential? value) (mapv canonical value)
        :else value))


(defn fingerprint-basis
  "Read winning versions once for the union of authorized rows in this plan.
   Foreign branches matter because branch sharing restricts parent replacement."
  [storage view rows]
  (let [base (vs/unwrap storage)
        versions (into {}
                       (keep (fn [[entity {:keys [version-entity version-id-field]}]]
                               (when-let [ids (seq (map :id (get rows entity)))]
                                 [entity
                                  (sp/query-latest-per-group base version-entity
                                                             {version-id-field (vec ids)}
                                                             [version-id-field :branch-id])])))
                       (dissoc res/entity-config :input-binding))
        owners (into {} (map (juxt :id :fn-id)) (:input-binding rows))
        branch-ids (into #{(:branch-id storage)} (keep :branch-id) (mapcat val versions))]
    {:versions (into {} (map (fn [[entity records]]
                               [entity (group-by (get-in res/entity-config [entity :version-id-field]) records)]))
                     versions)
     :winners (when (seq owners) (inputs/binding-versions storage owners))
     :branches (sp/read-entities base :branch (vec (remove nil? branch-ids)))
     :branch-id (:branch-id storage)
     :namespaces (:namespaces view)}))


(defn fingerprint
  "Each target keeps its standalone fingerprint. Include only that target's
   version rows, binding winners and branches, even in a batch."
  [{:keys [versions winners branches branch-id namespaces]} command rows]
  (let [selected (into {}
                       (keep (fn [[entity by-id]]
                               (when-let [ids (seq (distinct (map :id (get rows entity))))]
                                 [(get-in res/entity-config [entity :version-entity])
                                  (sort-by (comp str :id) (mapcat by-id ids))])))
                       versions)
        branch-ids (into #{branch-id} (keep :branch-id) (mapcat val selected))
        shape {:command (dissoc command :expected-state :accepted-orphan-binding-ids)
               :org (tenancy/current-org) :user (:user-id (principal/current))
               :input-versions (when (seq (:input-binding rows))
                                 (select-keys winners (map :id (:input-binding rows))))
               :branch-id branch-id :rows (update-vals rows #(sort-by (comp str :id) %))
               :versions selected :branches (select-keys branches branch-ids)
               :namespaces namespaces}]
    (crypto/sha256-hex (pr-str (canonical shape)))))


(defn- visit-group!
  [storage ids visit!]
  ;; Independent siblings may jointly exceed the budget for a single source
  ;; view. Split that read only, retaining the per-root execution limits.
  (if-let [frozen (try (collect storage ids)
                       (catch clojure.lang.ExceptionInfo error
                         (let [{:keys [code type]} (ex-data error)]
                           (when-not (and (next ids)
                                          (or (= :stored-input-function-limit code)
                                              (= :storage-error/candidate-limit type)))
                             (throw error)))))]
    (visit! frozen ids)
    (doseq [part (split-at (quot (count ids) 2) ids)]
      (visit-group! storage part visit!))))


(defn visit-descendants!
  "Follow the branch's live parent junctions once per reachable identity.
   Share bounded source reads among siblings, also deduplicating diamonds."
  [storage roots visit!]
  (loop [seen (set roots) frontier roots]
    (when (seq frontier)
      (let [owners (sp/query-ref-many-owners-batch storage :fn :parent-ids frontier)
            children (into #{} (remove seen) owners)]
        (doseq [group (partition-all 32 children)]
          (visit-group! storage group visit!))
        (recur (into seen children) children)))))
