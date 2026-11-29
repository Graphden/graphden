(ns graphden.input.source-composed-readers
  "Compose a list operand's certified public input with its original physical readers."
  (:require
    [clojure.set :as set]
    [graphden.input.source-forward :as forward]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.packages.records.ids :as ids]))


(defn operands
  [entry field name->id]
  (let [rows (get-in entry [:legacy :records])
        items (filterv #(= :binding-list-item (:kind %)) rows)]
    (when (and (= 2 (count items)) (every? (comp uuid? :ref-fn-id) items)
               (= #{0 1} (set (map :position items))) (apply = (map :binding-id items))
               (apply distinct? (map :ref-fn-id items))
               (every? #(= (:id %) (ids/binding-list-item-id (:binding-id %) (:position %))) items))
      (let [anchor (get-in (forward/linked-declaration entry field name->id) [:slot :source-slot-id])
            [primary] (filter #(= anchor (ids/slot-id (:ref-fn-id %) field)) items)]
        (when primary {:anchor anchor :primary primary :other (first (remove #{primary} items))})))))


(defn- certified-child
  [owner field anchor {:keys [binding-id id ref-fn-id]} entry]
  (let [installed (set (get-in entry [:v2 :bindings]))
        projections (filter #(= [field] (:source-names %)) (vals (get-in entry [:v2 :scoped-inputs])))
        prefix [binding-id id]]
    (when (and (= :authored-source-equivalent (:verification entry)) (= ref-fn-id (:identity entry))
               (seq projections) (= (count projections) (count (set (map (comp :target-path :row) projections))))
               (every? (fn [{:keys [address row]}]
                         (and (installed row) (= ref-fn-id (:fn-id row)) (= "projection" (:expression-kind row))
                              (= [] (:projection-scope-path row)) (= [anchor] (:projection-path row))
                              (= 1 (count (:target-path row)))
                              (= address [[ref-fn-id (:scope-path row)] (:target-path row)]))) projections))
      (into {} (map (fn [{:keys [row]}]
                      [[[owner (into prefix (:scope-path row))] (:target-path row)]
                       {:binding-id (:id row) :origin-fn-id ref-fn-id
                        :expression {:kind :projection :scope [owner prefix] :path [anchor]}}]))
            projections))))


(defn- operand-proof
  [graph anchor item child? {:keys [target-address target-field-id] :as proof}]
  (let [[[_ path]] target-address
        prefix [(:binding-id item) (:id item)]]
    (when (and (= prefix (vec (take 2 path))) (= (:ref-fn-id item) (get-in graph [:scopes prefix :fn-id]))
               (or (not child?) (and (= prefix path) (= anchor target-field-id))))
      (cond-> (assoc proof :inherited-reader-slot anchor
                     :list-operand (assoc (select-keys item [:binding-id :ref-fn-id :position]) :item-id (:id item)))
        child? (assoc :composed-reader? true)))))


(defn plan
  [prepared roots owner field graph {:keys [anchor primary other]} child candidates]
  (let [old #(readers/public-reader-ids prepared roots % field)
        child-readers (certified-child owner field anchor primary child)
        inherited (set (map (comp first second) (keys child-readers)))
        exposed (old (:ref-fn-id other))
        proofs (mapv (fn [proof]
                       (or (operand-proof graph anchor primary true proof)
                           (operand-proof graph anchor other false proof))) candidates)]
    (when (and (seq child-readers) (seq exposed) (= inherited (old (:ref-fn-id primary)))
               (empty? (set/intersection inherited exposed)) (= (old owner) (set/union inherited exposed))
               (= 1 (count (filter :composed-reader? proofs))) (every? some? proofs)
               (= (frequencies exposed) (frequencies (map :target-field-id (remove :composed-reader? proofs)))))
      {:proofs proofs :children child-readers})))


(defn preserved?
  [children graph address]
  (when-let [original (get children address)]
    (and (= original (select-keys (get-in graph [:public-input :bindings address]) (keys original)))
         (not-any? #(= address (:address %)) (vals (get-in graph [:public-input :routes]))))))
