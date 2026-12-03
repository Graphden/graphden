(ns graphden.input.source-reader-cells
  "Resolve an original read through existing checked V2 projection cells."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.source-read-checks :as reads]))


(defn- binding-facts
  [binding]
  (when binding
    (-> (select-keys binding [:address :binding-id :origin-fn-id :expression])
        (assoc :reference (select-keys (:reference binding) [:mode :source])))))


(defn- node-at
  [graph [[_ scope] fields]]
  (descriptor/find-node (get-in graph [:scopes scope :configured-contract]) fields))


(defn- stored-projection?
  [snapshot graph [[owner use-path] fields] binding source]
  (let [row (get-in snapshot [:bindings (:binding-id binding)])
        local (:scope-path row)
        size (- (count use-path) (count local))
        prefix (when (<= 0 size) (subvec use-path 0 size))
        origin (get-in graph [:scopes prefix])]
    (and (uuid? (:binding-id binding)) (= (:origin-fn-id binding) (:fn-id row))
         (= "projection" (:expression-kind row)) (false? (:value-present row))
         (nil? (:ref-fn-id row)) (nil? (:resolver-fn-id row))
         (vector? local) prefix (= use-path (into prefix local)) (= fields (:target-path row))
         (some #{(:fn-id row)} (:declaration-order origin))
         (= source [[owner (into prefix (:projection-scope-path row))] (:projection-path row)])
         (= {:kind :projection :scope (first source) :path (second source)} (:expression binding)))))


(defn trace
  "Return the unique canonical public cell reached from an exact original
   occurrence. Every hop is an already checked, stored projection with its
   original UUID and scope. Occupied non-projections, cycles and missing cells
   do not become a new source proof."
  [snapshot graph leaf]
  (when (= :checked (:status graph))
    (loop [address leaf seen #{} chain []]
      (when (and (< (count seen) 128) (not (seen address)) (node-at graph address))
        (let [routes (filter #(= address (:address (val %))) (get-in graph [:public-input :routes]))
              [route & more] routes
              binding (reads/binding-at graph address)]
          (if (and route (empty? more) (= :input-field (:kind (val route))) (nil? binding))
            {:address address :route route :chain chain :leaf leaf}
            (when (= :projection (get-in binding [:reference :mode]))
              (let [source (get-in binding [:reference :source])]
                (when (and source (stored-projection? snapshot graph address binding source))
                  (recur source (conj seen address)
                         (conj chain {:address address :node (node-at graph address)
                                      :binding (binding-facts binding)})))))))))))


(defn retained?
  "The new writer may bind the final cell. Every existing projection and its
   declared field contract along the original read must remain unchanged."
  [after chain]
  (every? (fn [{:keys [address node binding]}]
            (and (migration/same-edn? node (node-at after address))
                 (migration/same-edn? binding (binding-facts (reads/binding-at after address)))))
          chain))
