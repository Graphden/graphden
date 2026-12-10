(ns graphden.input.offline-public-bindings
  "Recover implicit public inputs from the original named reader routes."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn implicit-arguments
  [{:keys [graph fields domains]} declared owner routes]
  (let [accepted (:accepted (surface/surface-names owner graph))
        org (get-in graph [:fn-map owner :org-id])
        erased-any (ids/primitive-fn-id :any)]
    (into {}
          (keep (fn [[name routes]]
                  (let [slots (into #{} (map :slot-id) routes)
                        field (first (sort slots))
                        signatures (into #{} (map #(select-keys (get domains %) [:type :type-id :canonical?])) slots)
                        [{:keys [type type-id canonical?]} & others] signatures
                        rich (when canonical? (types/resolve-alias type))]
                    (when (and (accepted name) (seq slots) (not-any? declared slots)
                               (every? uuid? slots) canonical? (empty? others) (uuid? type-id)
                               (or (not= erased-any type-id) (= :any type)
                                   (and (= 1 (count slots)) (= type (get-in domains [field ::receipt :type]))))
                               (types/well-formed? rich)
                               (not (types/type-any? #(or (types/type-var? %) (types/fn-type? %)
                                                          (types/marker-type? %)) rich))
                               (every? (fn [id]
                                         (let [row (fields id)]
                                           (and (= (clojure.core/name name) (:name row))
                                                (= org (:org-id row))
                                                (false? (:required row))
                                                (= type-id (:type-fn-id row))))) slots))
                      [name field]))))
          (group-by :ext-name routes))))


(defn captured-fields
  "Borrow a field only if every supplied reader is in this writer's scope."
  [index writer fields captured]
  (let [used (select-keys fields captured)]
    (when (every? (fn [{:keys [origin reader]}]
                    (or (not (and (= :supplied (:kind origin)) (used (:value origin))))
                        (= writer (first (:uses reader)))))
                  (:reads index))
      used)))


(defn capture-address
  "Route through a nested writer's implicit field if it alone supplies the
   complete remaining UUID path to the same physical reader."
  [found [scope fields :as address]]
  (or (some (fn [position]
              (let [inner (found (scope position))
                    suffix [(subvec scope position) fields]
                    [field] fields
                    [capture & others] (filter #(= field (:source %)) (:public inner))]
                (when (and (= [field] fields) (contains? (:implicit inner) field)
                           capture (empty? others) (= suffix (:address capture)))
                  [(subvec scope 0 position) fields])))
            (range 1 (count scope)))
      address))
