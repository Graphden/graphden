(ns graphden.input.offline-input-changes
  "Install new input fields, ordered memberships and scoped reader projections."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :refer [one prove!]]))


(def ^:private address (juxt :fn-id :scope-path :target-path))


(defn revise
  "Edit exactly one live copy of a row in the proposed additions."
  [rows key id change]
  (let [row (one (filter #(= id (key %)) rows))]
    (prove! (nil? (:deleted-at row)))
    (mapv #(if (= row %) (change %) %) rows)))


(defn- move-copies
  [rows key moves]
  (let [relevant (filter #(contains? moves (key %)) rows)]
    (prove! (= (count moves) (count relevant) (count (set (map key relevant)))))
    (mapv (fn [row]
            (if-let [[old position] (moves (key row))]
              (let [shape (juxt :fn-id :slot-id :position :input-default)]
                (prove! (and (nil? (:deleted-at row)) (= (shape row) (shape old))))
                (assoc row :position position))
              row)) rows)))


(defn- additions
  [index changes owners-in-order version-kind stamp]
  (let [owners (into {} (map #(vector (get-in index [:fns % :input-type-fn-id]) %)) owners-in-order)
        members (into [] (keep :member) changes)
        projections (vec (mapcat :rows changes))]
    {:slot (into [] (keep :slot) changes)
     :fn-slot members
     :fn-slot-version
     (mapv (fn [m]
             (let [birth (stamp (owners (:fn-id m)))]
               (prove! (uuid? (:id birth)))
               (merge (select-keys birth [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                      (dissoc m :org-id) {:fn-slot-id (:id m) :id (migration/derived-id version-kind (:id m) (:id birth))})))
           members)
     :input-binding projections
     :input-binding-version (mapv #(ordinary/projection-version (stamp (:fn-id %)) (dissoc % :org-id)) projections)}))


(defn install-at
  "Install a checked set of public inputs at the proven event of each owner."
  [source plan index changes owners-in-order version-kind stamp]
  (let [added (additions index changes owners-in-order version-kind stamp)
        ids (map :id (mapcat val added))
        used (set ids)
        moves (into {} (keep :move) changes)
        rows (:input-binding added)
        paths (set (map address rows))
        origins (get-in plan [:mapping :binding-origins])]
    (prove! (and (= (count ids) (count used)) (= (count rows) (count paths))
                 (not-any? (comp used :id) (mapcat #(concat (source %) (get-in plan [:additions %])) (keys added)))
                 (not-any? (comp paths address) (vals (:by-id index)))
                 (not-any? (fn [[owner via path]] (contains? origins [[owner via] path])) paths)))
    (-> plan
        (update-in [:additions :fn-slot] move-copies :id moves)
        (update-in [:additions :fn-slot-version] move-copies :fn-slot-id moves)
        (update :additions #(merge-with into % added))
        (update-in [:mapping :binding-origins] (fnil into {})
                   (map (fn [{:keys [fn-id scope-path target-path id]}] [[[fn-id scope-path] target-path] id])) rows))))


(defn install
  "Apply a collision-free proposal to both the current rows and their versions."
  [source plan index changes owners-in-order version-kind]
  (let [history (group-by :fn-id (:fn-version source))
        stamp (fn [id]
                (let [row (one (get history id))]
                  (prove! (and (nil? (:deleted-at row)) (uuid? (:change-id row))
                               (= (get-in source [:branch 0 :id]) (:branch-id row))))
                  row))]
    (install-at source plan index changes owners-in-order version-kind stamp)))


(defn install-labels
  "Labels coexist with writers at the same address. Preserve each writer's origin."
  [source candidate idx labels]
  (let [versions (mapv (fn [row]
                         (ordinary/projection-version
                           (one (filter #(= (:fn-id row) (:fn-id %)) (:fn-version source))) row)) labels)]
    (prove! (not-any? (comp (set (map :id labels)) :id) (vals (:by-id idx))))
    (-> candidate
        (update-in [:additions :input-binding] into labels)
        (update-in [:additions :input-binding-version] into versions))))
