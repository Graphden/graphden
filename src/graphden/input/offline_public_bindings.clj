(ns graphden.input.offline-public-bindings
  "Recover implicit public inputs from the original named reader routes."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.packages.records.field-history :as history]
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
                        proof (get-in domains [field ::receipt])
                        revised-type (when (= (ids/primitive-fn-id :sequence) (:physical proof))
                                       (some-> (:type proof) history/resolve-token history/logical-body))
                        rich (when canonical? (types/resolve-alias (or revised-type type)))]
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


(defn- complete-reader?
  [{:keys [implicit public]} field suffix]
  (let [[capture & others] (filter #(= field (:source %)) public)]
    (and (contains? implicit field) capture (empty? others) (= suffix (:address capture)))))


(defn- emitted-reader?
  [{:keys [implicit public]} field suffix]
  (and (contains? implicit field)
       (some #(= [field suffix] [(:source %) (:address %)]) public)))


(defn capture-address
  "Route through a nested writer's implicit field when its emitted projection
   supplies the complete remaining UUID path to the physical reader."
  [found [scope fields :as address] & [captures-at-reference]]
  (or (when (= 1 (count fields))
        (let [field (first fields)]
          (some (fn [position]
                  (let [suffix [(subvec scope position) fields]
                        direct (found (scope position))
                        candidates (when captures-at-reference
                                     (filter (fn [{:keys [implicit]}] (contains? implicit field))
                                             (captures-at-reference (scope (dec position)))))
                        [nested & more] candidates]
                    (when (or (complete-reader? direct field suffix)
                              (and (empty? more) (emitted-reader? nested field suffix)))
                      [(subvec scope 0 position) fields])))
                (range 1 (count scope)))))
      address))
