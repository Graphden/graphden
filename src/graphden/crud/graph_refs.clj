(ns graphden.crud.graph-refs
  "Structural fn references in a viewer-visible graph dump. Both Used-by and
   root traversal consume this edge list so a new reference kind cannot appear
   in one view while remaining invisible in the other.")


(defn- declaration-edges
  [fns fn-slots slot-by-id edge target-id]
  (let [input-owners (delay (group-by :input-type-fn-id (filter :input-type-fn-id fns)))
        declaration (fn [id type-id kind]
                      (when (or (nil? target-id) (= target-id type-id))
                        (edge id type-id kind nil)))]
    (concat
      (keep (fn [{:keys [id base-fn-id]}]
              (declaration id base-fn-id :base-of))
            fns)
      (keep (fn [{:keys [id element-fn-id]}]
              (declaration id element-fn-id :element-of))
            fns)
      (keep (fn [{:keys [id input-type-fn-id]}]
              (declaration id input-type-fn-id :input-of))
            fns)
      (keep (fn [{:keys [id return-type-fn-id]}]
              (declaration id return-type-fn-id :return-of))
            fns)
      (mapcat (fn [{:keys [fn-id slot-id]}]
                (when-let [slot (get slot-by-id slot-id)]
                  (when (or (nil? target-id) (= target-id (:type-fn-id slot)))
                    (let [owners (if-let [callers (get @input-owners fn-id)] (map :id callers) [fn-id])]
                      (keep #(edge % (:type-fn-id slot) :slot-of (:name slot)) owners)))))
              fn-slots))))


(defn- collect-edges
  "One edge per semantic use. The caller must pass a graph already filtered for
   its viewer; this pure index does not make authorization decisions."
  [{:keys [fns slots fn-slots input-bindings]} execution-only? target-id]
  (let [visible-owners (into #{} (map :id) fns)
        slot-by-id (when (or (seq input-bindings) (not execution-only?))
                     (into {} (map (juxt :id identity)) slots))
        edge (fn [owner target kind slot-name]
               (when (and (contains? visible-owners owner) target)
                 (cond-> {:fn-id owner :target-id target :kind kind}
                   slot-name (assoc :slot-name slot-name))))]
    (vec
      (distinct
        (concat
          (mapcat (fn [{:keys [id parent-ids]}]
                    (keep #(edge id % :parent-of nil) parent-ids))
                  fns)
          (mapcat (fn [{:keys [fn-id target-path ref-fn-id resolver-fn-id type-override-fn-id]}]
                    (let [field (peek target-path)
                          id (if (string? field) (parse-uuid field) field)
                          label (:name (slot-by-id id))]
                      (keep identity [(edge fn-id ref-fn-id :ref-of label)
                                      (edge fn-id resolver-fn-id :resolver-of label)
                                      (when (and (not execution-only?) (or (nil? target-id) (= target-id type-override-fn-id)))
                                        (edge fn-id type-override-fn-id :binding-of label))])))
                  input-bindings)
          (when-not execution-only?
            (declaration-edges fns fn-slots slot-by-id edge target-id)))))))


(defn edges
  "All visible semantic uses, including declaration and type dependencies."
  [graph]
  (collect-edges graph false nil))


(defn execution-edges
  "Only parents, references and resolvers contribute to reverse counts.
   Never expand the shared input declarations for those counts."
  [graph]
  (collect-edges graph true nil))


(defn usage-edges
  "Keep every execution edge for shortest paths. Declaration and type
   override edges matter only when they point at the requested identity."
  [graph target-id]
  (collect-edges graph false target-id))


(defn by-source
  "Owner fn-id -> referenced fn-ids. Traversal treats every edge kind equally."
  [graph]
  (reduce (fn [index {:keys [fn-id target-id]}]
            (update index fn-id (fnil conj #{}) target-id))
          {}
          (edges graph)))


(defn execution-link?
  [edge]
  (contains? #{:parent-of :ref-of :resolver-of} (:kind edge)))


(defn shortest-path
  "The shortest visible execution path from any supplied root to `target-id`.
   Each step after the root names the incoming edge. nil means that the
   supplied roots have no visible structural path; callers decide whether
   dynamic selection or concealed source makes that result unknown."
  ([graph roots target-id]
   (shortest-path graph roots target-id (edges graph)))
  ([graph roots target-id links]
   (let [visible (into #{} (map :id) (:fns graph))
         roots (->> roots (filter visible) distinct (sort-by str) vec)
         adjacent (->> links
                       (filter execution-link?)
                       (filter #(contains? visible (:target-id %)))
                       (group-by :fn-id)
                       (reduce-kv (fn [index id links]
                                    (assoc index id
                                           (sort-by (juxt (comp str :target-id)
                                                          :kind :slot-name)
                                                    links)))
                                  {}))]
     (when (contains? visible target-id)
       (loop [queue (into clojure.lang.PersistentQueue/EMPTY roots)
              parents (into {} (map (fn [root] [root nil])) roots)]
         (when-let [current (peek queue)]
           (if (= current target-id)
             (loop [id current path ()]
               (if-let [{:keys [from kind slot-name]} (get parents id)]
                 (recur from
                        (conj path (cond-> {:fn-id id :kind kind}
                                     slot-name (assoc :slot-name slot-name))))
                 (vec (conj path {:fn-id id}))))
             (let [[queue parents]
                   (reduce (fn [[pending seen] {:keys [target-id kind slot-name]}]
                             (if (contains? seen target-id)
                               [pending seen]
                               [(conj pending target-id)
                                (assoc seen target-id
                                       {:from current :kind kind
                                        :slot-name slot-name})]))
                           [(pop queue) parents]
                           (get adjacent current))]
               (recur queue parents)))))))))
