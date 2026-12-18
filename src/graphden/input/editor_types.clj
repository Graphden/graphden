(ns graphden.input.editor-types
  "Non-executable declarations in personal editor templates. Their fields
   belong to the type itself. They never acquire an invocation descriptor."
  (:require
    [graphden.executor.source-contract :as contract]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(defn- reject!
  []
  (throw (ex-info "Invalid editor type declaration"
                  {:type :browser-plan/unsupported :reason :type-source-mismatch})))


(defn- data-domain?
  [{:keys [element-fn-id base-fn-id constraint]}]
  (cond
    element-fn-id (and (uuid? element-fn-id) (nil? base-fn-id) (nil? constraint))
    base-fn-id (and (= base-fn-id (ids/primitive-fn-id :text))
                    (vector? constraint) (= 2 (count constraint)) (= :in (first constraint))
                    (set? (second constraint)) (seq (second constraint)) (every? string? (second constraint)))
    constraint (and (vector? constraint) (= :union (first constraint))
                    (seq (rest constraint)) (every? simple-keyword? (rest constraint)))
    :else true))


(defn declaration?
  [installed {:keys [id namespace-id name parent-ids] :as row}]
  (and (uuid? id) (uuid? namespace-id) (string? name) (seq name) (empty? parent-ids)
       (not (contains? (:fns installed) id)) (not (owned/owned-fn-id? id))
       (data-domain? row)
       (contract/matches? {:fns [(select-keys row [:id :name :namespace-id :parent-ids :element-fn-id
                                                   :base-fn-id :constraint :branch-local?])]}
                          {:fns [row]} #{id})))


(defn verify!
  "Prove sole ownership and a complete ordered schema. The caller verifies
   owner metadata and excludes executable edges independently."
  [owners members fields]
  (let [slots (into {} (map (juxt :id identity)) fields)
        by-owner (group-by :fn-id members)]
    (when-not (and (= (count fields) (count slots) (count members))
                   (= (set (keys slots)) (set (map :slot-id members)))
                   (every? owners (keys by-owner)))
      (reject!))
    (doseq [[owner row] owners
            :let [links (by-owner owner)]]
      (when-not (and (or (seq links) (:constraint row))
                     (= (set (range (count links))) (set (map :position links))))
        (reject!))
      (doseq [{:keys [slot-id id input-default]} links
              :let [{:keys [name type-fn-id source-slot-id]} (slots slot-id)]]
        (when-not (and (string? name) (seq name) (uuid? type-fn-id) (nil? source-slot-id)
                       (nil? input-default) (= slot-id (ids/slot-id owner (keyword name)))
                       (= id (ids/fn-slot-id owner slot-id)))
          (reject!))))))


(defn split
  "Retain record fields verbatim while the callable projection is lowered."
  [installed groups]
  (let [types (into {} (for [row (:fn groups) :when (declaration? installed row)] [(:id row) row]))
        {members true links false} (group-by #(contains? types (:fn-id %)) (:fn-slot groups))
        ids (set (map :slot-id members))
        {fields true aliases false} (group-by #(contains? ids (:id %)) (:slot groups))]
    (verify! types members fields)
    [(assoc groups :fn (remove #(types (:id %)) (:fn groups)) :fn-slot links :slot aliases)
     (into (vec fields) members)]))
