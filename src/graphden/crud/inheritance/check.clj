(ns graphden.crud.inheritance.check
  "Read and validate the same declaration and binding surfaces as the editor."
  (:require
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-run :as run]
    [graphden.input.context :as context]
    [graphden.input.inheritance :as inheritance]))


(defn checked!
  "Preserve a runnable owner's compiled contract. Open declarations without
   installed implementations still require a checked structured input."
  [ctx before after owner]
  (let [graph (if (and (:base-fns ctx) (run/compiled-analysis ctx before owner))
                (run/checked-analysis ctx after owner)
                (context/call-with-types after #(structured/analyze after owner)))]
    (when-not (and (= :checked (:status graph)) (get-in graph [:coverage :recursive-availability]))
      (throw (ex-info "The proposed input could not be verified" {:type :inheritance/invalid-input})))
    graph))


(defn- field-owners
  [{:keys [fns members]} order]
  (reduce (fn [owners id]
            (let [input (or (:input-type-fn-id (fns id)) id)]
              (reduce #(update %1 (:slot-id %2) (fnil conj []) id)
                      owners (members input))))
          {} order))


(defn effective-slots
  "Return only presentation facts, never values, projections or resolver arguments."
  [frozen owner]
  (let [{:keys [declaration-order contract bindings]} (inheritance/declared-view frozen owner)
        owners (field-owners frozen declaration-order)
        parents (get-in frozen [:fns owner :parent-ids])
        ancestry (into {} (map #(vector % (set (inheritance/declaration-order frozen %)))) parents)
        local (group-by (comp first :target-path) (filter #(empty? (:scope-path %)) bindings))
        ranks (zipmap declaration-order (range))]
    (->> (:fields contract)
         (map (fn [{:keys [id name]}]
                (let [ids (get owners id)
                      overlays (sort-by (comp ranks :origin-fn-id) (get local id))
                      label (last (keep #(when (= [id] (:target-path %)) (:public-name %)) overlays))]
                  {:slot-id id :name (if label (keyword label) name)
                   :declared-by-fn-ids ids
                   :declared-by-names (mapv #(or (get-in frozen [:fns % :name]) (str %)) ids)
                   :overlay-source-fn-ids (into [] (comp (map :origin-fn-id) (remove #{owner}) (distinct)) overlays)
                   :via-parent-ids (filterv #(some (ancestry %) ids) parents)})))
         (sort-by (juxt :name :slot-id))
         vec)))


(defn orphans
  "A root expression can lose its destination, projection source or reference
   occurrence. Include every own row scoped under a removed occurrence."
  [frozen target own]
  (let [{:keys [contract bindings]} (inheritance/declared-view frozen target)
        fields (set (map :id (:fields contract)))
        refs (into #{} (comp (filter #(and (= "ref" (:expression-kind %))
                                           (empty? (:scope-path %)))) (map :id)) bindings)
        lost? (fn [scope path]
                (if-let [occurrence (first scope)]
                  (not (contains? refs occurrence))
                  (and (seq path) (not (contains? fields (first path))))))
        missing? (fn [row]
                   (or (lost? (:scope-path row) (:target-path row))
                       (lost? (:projection-scope-path row) (:projection-path row))))
        lost-ids (into #{} (comp (filter missing?) (map :id)) own)]
    (filterv #(or (lost-ids (:id %)) (lost-ids (first (:scope-path %)))
                  (lost-ids (first (:projection-scope-path %)))) own)))
