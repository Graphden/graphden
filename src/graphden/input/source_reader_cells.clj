(ns graphden.input.source-reader-cells
  "Resolve an original read through existing checked V2 projection cells."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.source-public-routes :as public-routes]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.source-use-paths :as paths]))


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


(defn original-traces
  "Match the original physical read and callback stack before following any
   existing V2 projection. Multiple use sites remain distinct."
  [snapshot graph prefix outer-callbacks reader]
  (let [callbacks (:callbacks reader)
        n (count outer-callbacks)]
    (when (and (<= n (count callbacks)) (= (vec outer-callbacks) (subvec callbacks 0 n)))
      (let [local (subvec callbacks n)]
        (keep (fn [[use-path node]]
                (when (= (:fn-id reader) (:fn-id node))
                  (let [scope [(:fn-id graph) use-path]
                        context (paths/original-reader-context snapshot graph scope local)]
                    (when (and context (= (:uses reader) (into prefix (:uses context))))
                      (trace snapshot graph (or (public-routes/list-reader-address snapshot graph scope reader)
                                                [scope [(:slot-id reader)]]))))))
              (:scopes graph))))))


(defn unserved-writer-read?
  "A reference placed at just one route must not leave a second traced
   original read public. Only a verified caller override with a required
   default at that same address can also serve the original writer."
  [snapshot graph binding selected defaults]
  (when (and (uuid? (:ref-fn-id binding)) (= (:fn-id graph) (:fn-id binding)) (:source-origin-cells snapshot))
    (let [owner (:fn-id graph)
          free (into #{} (comp (map val) (filter #(= :input-field (:kind %))) (map :address))
                     (get-in graph [:public-input :routes]))]
      (when (and (contains? free selected) (next free))
        (let [index @(:source-origin-cells snapshot)]
          (when (and (:complete? index) (= owner (:owner index))
                     (= binding (get-in index [:graph :binding-by-fn-slot [owner (:slot-id binding)]])))
            (some (fn [[origin readers]]
                    (when (and (= :writer (:kind origin)) (= :ref (:writer-kind origin))
                               (= [] (:uses origin) (:callbacks origin))
                               (= owner (:fn-id origin)) (= (:id binding) (:binding-id origin)) (next readers))
                      (some (fn [reader]
                              (let [[one & more] (original-traces snapshot graph [] [] reader)]
                                (and one (empty? more) (contains? free (:address one))
                                     (not= selected (:address one)) (not (contains? defaults (:address one))))))
                            readers)))
                  (:readers-by-origin index))))))))


(defn retained?
  "The new writer may bind the final cell. Every existing projection and its
   declared field contract along the original read must remain unchanged."
  [after chain]
  (every? (fn [{:keys [address node binding]}]
            (and (migration/same-edn? node (node-at after address))
                 (migration/same-edn? binding (binding-facts (reads/binding-at after address)))))
          chain))


(def ^:private occurrence-fields [:original-reader :retained-projection-chain])


(defn- occurrence
  [{:keys [address original-reader retained-projection-chain] :as proof}]
  (let [head (first retained-projection-chain)
        leaf (or (:address head) address)
        position? (and (uuid? (:item-id original-reader)) (= (:item-id original-reader) (get-in head [:binding :binding-id])))
        origin-leaf (if position? (get-in head [:binding :reference :source]) leaf)]
    (when (and (map? original-reader) (uuid? (:fn-id original-reader))
               (or (nil? (:item-id original-reader)) position?)
               (= [(:slot-id original-reader)] (second origin-leaf))
               (vector? retained-projection-chain)
               (= (mapv #(get-in % [:binding :reference :source]) retained-projection-chain)
                  (mapv :address (rest (conj retained-projection-chain {:address address})))))
      (assoc (select-keys proof occurrence-fields) :leaf leaf :reader-scope (first origin-leaf)))))


(defn- shared-projection
  [[one & more :as proofs]]
  (if (empty? more)
    one
    (let [common #(apply dissoc % occurrence-fields)
          evidence (mapv occurrence proofs)
          {:keys [row address] :as projection} (common one)
          writer (::reads/owner-writer projection)]
      (when (and (every? some? evidence)
                 (= (count proofs) (count (set (map :original-reader evidence))) (count (set (map :leaf evidence))))
                 (uuid? (:id writer)) (= (:fn-id writer) (:fn-id row))
                 (= [] (:scope-path writer) (:projection-scope-path row)) (= "projection" (:expression-kind row))
                 (= (:target-path writer) (:projection-path row))
                 (= address [[(:fn-id row) (:scope-path row)] (:target-path row)])
                 (every? #(migration/same-edn? projection (common %)) more))
        (assoc projection ::occurrences evidence)))))


(defn projections
  "Emit one physical row per address. Sharing requires one independently
   traced route from each distinct original reader to the same writer."
  [readers]
  (when (every? some? readers)
    (let [grouped (group-by :address readers)
          result (mapv #(shared-projection (grouped %)) (distinct (map :address readers)))]
      (when (every? some? result) result))))


(defn retained-readers?
  [after {:keys [retained-projection-chain] :as projection}]
  (if (contains? projection ::occurrences)
    (let [occurrences (::occurrences projection)]
      (and (next occurrences)
           (every? (fn [{:keys [reader-scope retained-projection-chain original-reader]}]
                     (and (= (:fn-id original-reader) (get-in after [:scopes (second reader-scope) :fn-id]))
                          (retained? after retained-projection-chain))) occurrences)))
    (retained? after retained-projection-chain)))
