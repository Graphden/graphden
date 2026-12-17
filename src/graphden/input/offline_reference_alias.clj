(ns graphden.input.offline-reference-alias
  "Retain the original identity of a view onto an occupied reference's input."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.offline-forward :as forward]
    [graphden.input.source-reference-alias :as alias]
    [graphden.util.ns-path :as ns-path]))


(defn- same-use?
  [graph compact owner {:keys [field target-id reference-binding-id occupied-address reader-address] input-alias :alias}]
  (let [before (alias/reader-state graph owner target-id)
        after (alias/reader-state compact owner target-id)
        occupied (first (second occupied-address))
        inner (first (second reader-address))
        [edge & more] (filter #(= occupied (:slot-id %)) (:arguments before))
        [reader & other] (remove #(= :value (:kind %)) (:callee-arguments before))]
    (and edge (empty? more) (= reference-binding-id (:id (::bindings/origin (meta edge))))
         (= [:ref target-id field input-alias] ((juxt :kind :ref-id :base-name :ext-name) edge))
         (not (:is-fn edge)) (not (:produces-callable? edge))
         (empty? other) (= :free (:kind reader)) (= input-alias (:ext-name reader))
         (= inner (lookups/effective-reader-slot-id target-id (:slot-id reader) graph))
         (alias/same-readers? before after edge field))))


(defn- item-read?
  [raw owners field]
  (let [lists (into #{} (comp (filter #(owners (:fn-id %))) (map #(or (:binding-id %) (:id %))))
                    (concat (:binding raw) (:binding-version raw)))]
    (some (fn [{:keys [binding-id projection-slot-id value literal]}]
            (or (= (:id field) projection-slot-id)
                (and (lists binding-id) (not literal) (map? value)
                     (some? (:as value)) (= (keyword (:name field)) (keyword (:as value))))))
          (concat (:binding-list-item raw) (:binding-list-item-version raw)))))


(defn- birth-revision
  [versions]
  (let [revisions (map :change-revision versions)]
    (when (and (seq revisions) (every? pos-int? revisions))
      (apply min revisions))))


(defn- claim
  [{:keys [raw graph fields current-bindings histories versions definitions prepared paths]} member]
  (let [owner (:fn-id member)
        slot (:slot-id member)
        field (fields slot)
        source (fields (:source-slot-id field))
        binding (get-in graph [:binding-by-fn-slot [owner (:id source)]])
        declaration (definitions owner)
        birth (birth-revision (versions (:id member)))]
    (when (and declaration birth (:ref-fn-id binding)
               (= (:namespace declaration) (paths (:namespace-id (get-in graph [:fn-map owner]))))
               (= (:org-id member) (:org-id field) (:org-id binding) (get-in graph [:fn-map owner :org-id]))
               (not-any? #(= slot (:slot-id %)) current-bindings)
               (not-any? #(= slot (:source-slot-id %)) (vals fields))
               (every? #(= (:id member) (:fn-slot-id %)) (filter #(= slot (:slot-id %)) (:fn-slot-version raw)))
               (= [(:id member)] (mapv :id (filter #(= slot (:slot-id %)) (:fn-slot raw)))))
      (when-let [{:keys [membership alias-slot target-id reference-binding-id reader-address occupied-address] :as proof}
                 (alias/witness prepared declaration (keyword (:name source)))]
        (when (and (= (:id binding) reference-binding-id) (= (:ref-fn-id binding) target-id)
                   (= (mapv field [:id :name :source-slot-id :type-fn-id :required])
                      (mapv alias-slot [:id :name :source-slot-id :type-fn-id :required]))
                   (= (mapv member [:id :fn-id :slot-id :position :input-default])
                      (mapv membership [:id :fn-id :slot-id :position :input-default])))
          (let [descendant-ids (into #{} (filter #(some #{owner} (lookups/inheritance-chain* % graph))) (keys (:fn-map graph)))
                compact (lookups/build-lookups
                          {:fns (:fn raw) :bindings (:binding raw) :list-items (:binding-list-item raw)
                           :slots (remove #(= slot (:id %)) (:slot raw))
                           :fn-slots (remove #(= (:id member) (:id %)) (:fn-slot raw))})
                target-lineage (lookups/inheritance-chain* target-id graph)
                fn-births (group-by :fn-id (:fn-version raw))]
            (when (and (not (item-read? raw descendant-ids field))
                       (every?
                         (fn [id]
                           (let [fn-birth (birth-revision (fn-births id))
                                 cutoff (when fn-birth (max birth fn-birth))]
                             (and cutoff (every? #(<= (histories % Long/MAX_VALUE) cutoff)
                                                 (concat target-lineage (lookups/inheritance-chain* id graph)))
                                  (same-use? graph compact id proof))))
                         descendant-ids))
              {:membership-id (:id member) :alias-id slot
               :reader-address reader-address :occupied-address occupied-address})))))))


(defn claims
  "Use shipped source and stable original rows to certify dormant memberships.
   A stored write to the outer UUID, including a historical write, needs its own migration."
  [source prepared with-schema]
  (let [[root & more] (:branch source)
        fields (into {} (map (juxt :id identity)) (:slot source))
        edges (into #{} (keep #(when (:ref-fn-id %) [(:fn-id %) (:slot-id %)])) (:binding source))
        candidates (filterv #(edges [(:fn-id %) (:source-slot-id (fields (:slot-id %)))]) (:fn-slot source))]
    (when (and prepared (seq candidates) root (empty? more) (nil? (:base-branch-id root)) (empty? (:branch-merge source)))
      (let [ctx {:raw source :prepared prepared :fields fields :paths (ns-path/path-map (:ns source))
                 :definitions (into {} (map (juxt :fn-id identity)) (:fn-defs prepared))
                 :versions (group-by :fn-slot-id (:fn-slot-version source)) :histories (forward/history source (:id root))
                 :current-bindings (concat (:binding source) (:binding-version source))
                 :graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                                :bindings (:binding source) :list-items (:binding-list-item source)})}]
        (with-schema #(into [] (keep (fn [member]
                                       (try (claim ctx member) (catch clojure.lang.ExceptionInfo _ nil)))) candidates))))))
