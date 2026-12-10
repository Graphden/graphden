(ns graphden.input.offline-native-links
  "Prove same-name native input replacements on the original package graph."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.source-context :as source]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-rename :as rename]
    [graphden.packages.records.ids :as ids]
    [graphden.util.ns-path :as ns-path]))


(defn- declared-links
  [{:keys [fn-map slot-map fn-slots-by-fn namespace-paths]} {:keys [native-ids prepared declarations]}]
  (let [prepared (rename/prepare-context
                   (update prepared :defs-by-name update-vals
                           (fn [{:keys [namespace name] :as definition}]
                             (cond-> definition
                               (and (string? namespace) (simple-keyword? name))
                               (assoc :fn-id (ids/fn-id namespace name))))))]
    (into {}
          (keep (fn [{:keys [fn-id parent namespace] :as definition}]
                  (let [row (fn-map fn-id)
                        base (get-in prepared [:defs-by-name parent :fn-id])
                        members (fn-slots-by-fn fn-id)]
                    (when (and (native-ids base) (= [base] (:parent-ids row))
                               (= namespace (namespace-paths (:namespace-id row))))
                      (let [records {:slot (mapv #(assoc (slot-map (:slot-id %)) :kind :slot) members)
                                     :fn-slot (mapv #(assoc % :kind :fn-slot) members)}]
                        (when-let [links (not-empty (source/native-field-links prepared definition records))]
                          [fn-id links]))))))
          declarations)))


(defn- port-link
  [{:keys [graph versions birth]} lineage owner declaring [local native]]
  (let [base (first (get-in graph [:fn-map declaring :parent-ids]))
        field (get-in graph [:slot-map local])
        target (get-in graph [:slot-map native])
        name (keyword (:name field))
        [member & more] (filter #(= local (:slot-id %)) (get-in graph [:fn-slots-by-fn declaring]))
        [port & duplicate] (filter #(= native (:slot-id %)) (get-in graph [:fn-slots-by-fn base]))
        org (get-in graph [:fn-map declaring :org-id])
        birth-revision (birth owner)]
    (when (and member port birth-revision (empty? more) (empty? duplicate)
               (= local (ids/slot-id declaring name)) (= native (ids/slot-id base name) (:source-slot-id field))
               (= (:id member) (ids/fn-slot-id declaring local)) (= (:id port) (ids/fn-slot-id base native))
               (= (:name field) (:name target))
               (nil? (:input-default port)) (nil? (:input-default member))
               (= org (:org-id field) (:org-id target) (:org-id member) (:org-id port)
                  (get-in graph [:fn-map owner :org-id]))
               (not-any? versions (map #(vector % native) lineage)))
      (try
        (let [[reader & others] (:readers (routes/supplied-reader-ownership graph owner name))]
          (when (and reader (empty? others) (= [] (:uses reader) (:callbacks reader))
                     (= owner (:fn-id reader)) (contains? #{native local} (:slot-id reader)))
            [(:id member) native]))
        (catch clojure.lang.ExceptionInfo _ nil)))))


(defn claims
  "Omit only the redundant inherited membership in the migrated owner's type.
   The native declaration retains its own physical field and version rows."
  [raw domains with-schema history]
  (let [[root & more] (:branch raw)]
    (when (and domains root (empty? more) (nil? (:base-branch-id root)) (empty? (:branch-merge raw)))
      (let [graph (assoc (lookups/build-lookups {:fns (:fn raw) :slots (:slot raw) :fn-slots (:fn-slot raw)
                                                 :bindings (:binding raw) :list-items (:binding-list-item raw)})
                         :namespace-paths (ns-path/path-map (:ns raw)))
            links (declared-links graph domains)
            birth (update-vals (group-by :fn-id (:fn-version raw))
                               #(when (every? (comp pos-int? :change-revision) %)
                                  (reduce min (map :change-revision %))))
            context {:graph graph :versions (group-by (juxt :fn-id :slot-id)
                                                      (concat (:binding raw) (:binding-version raw)))
                     :birth birth}]
        (when (seq links)
          (with-schema
            #(into {}
                   (keep (fn [owner]
                           (let [lineage (lookups/inheritance-chain* owner graph)
                                 cutoff (birth owner)]
                             (when (and cutoff (some links lineage)
                                        (every? (fn [id] (<= (@history id Long/MAX_VALUE) cutoff)) lineage))
                               (let [accepted (into {}
                                                    (mapcat (fn [id]
                                                              (keep (partial port-link context lineage owner id) (links id))))
                                                    lineage)]
                                 (when (seq accepted) [owner accepted]))))))
                   (keys (:fn-map graph)))))))))
