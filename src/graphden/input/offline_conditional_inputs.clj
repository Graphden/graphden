(ns graphden.input.offline-conditional-inputs
  "Match inherited readers when the reference release added a condition.
   Only the comparison index changes. The installed clauses stay intact."
  (:require
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]))


(def ^:private conditional (ids/fn-id "core.logic" :cond))
(def ^:private clauses (ids/slot-id conditional :clauses))


(defn- alignment
  [current approved]
  (let [n (count current)
        shape #(mapv (fn [item] (dissoc item :id :position)) %)]
    (when (and (pos? n) (even? n) (= (+ n 2) (count approved))
               (= (range n) (map :position current)) (= (range (+ n 2)) (map :position approved)))
      (let [local (shape current)
            [at & more] (filter #(migration/same-edn? local (shape (concat (take % approved) (drop (+ % 2) approved))))
                                (range 0 (inc n) 2))]
        (when (and at (empty? more))
          (zipmap (map :id approved) (concat (map :id (take at current)) [nil nil] (map :id (drop at current)))))))))


(defn- constructor?
  [index builder edge items]
  (let [spec (get-in index [:fns builder :constraint])
        rows (get-in index [:bindings builder])]
    (and (receipt/append-only? spec) (= (str edge) (peek spec))
         (= (vec (repeat (count items) true)) (get spec 5))
         (= (count items) (count rows) (count (set (map :id items))))
         (every? (fn [{:keys [id position ref-fn-id value binding-id]}]
                   (let [row (get-in index [:by-id id])]
                     (and (= edge binding-id) (= id (ids/binding-list-item-id edge position))
                          (= builder (:fn-id row)) (= [] (:scope-path row))
                          (= (str "item-" position) (get-in index [:fields (first (:target-path row)) :name]))
                          (= ref-fn-id (:ref-fn-id row)) (migration/same-edn? value (:value row))
                          (= (if ref-fn-id "ref" "value") (:expression-kind row))))) items))))


(defn- match-parent
  [{:keys [installed original target stock root histories projected]} owner]
  (let [[parent _ _ [binding & extra] local :as frame] (installed owner)
        approved (original owner)
        edge (:id binding)
        items (sort-by :position local)
        reference (sort-by :position (get approved 4))]
    (when (and (= [conditional] (:parent-ids parent)) (= clauses (:slot-id binding))
               (empty? extra) (:list-append binding) (uuid? edge)
               (= (+ 2 (count items)) (count reference))
               (migration/same-edn? (take 4 frame) (take 4 approved)))
      (when-let [indices (alignment items reference)]
        (let [builder (get-in target [:by-id edge :ref-fn-id])
              local-spec (get-in target [:fns builder :constraint])
              spec (get-in stock [:fns builder :constraint])]
          (when (and (uuid? builder) (= builder (get-in stock [:by-id edge :ref-fn-id]))
                     (constructor? target builder edge items) (constructor? stock builder edge reference)
                     (= spec (assoc local-spec 5 (get spec 5)))
                     (every? (fn [{:keys [id]}]
                               (let [item (revisions/single-root-event root (get-in histories [:item id]))
                                     copy (revisions/single-root-event root (projected id))]
                                 (and item copy (= id (:item-id item) (:input-binding-id copy))
                                      (= (:created-at item) (:created-at copy))
                                      (= (:ref-fn-id item) (:ref-fn-id copy) (get-in target [:by-id id :ref-fn-id]))))) items))
            {:builder builder :edge edge :indices indices}))))))


(defn- comparison
  [{:keys [stock target histories projected]} owner {:keys [builder edge indices]}]
  (let [input (get-in target [:fns builder :input-type-fn-id])
        members (get-in target [:members input])
        rows (get-in stock [:bindings owner])
        touched (filter #(some #{edge} (:scope-path %)) rows)
        align (fn [{[first-edge item] :scope-path :as row}]
                (if (= first-edge edge)
                  (when-let [local (indices item)] (assoc-in row [:scope-path 1] local))
                  row))
        adjusted (vec (keep align rows))]
    (when (and (seq touched) (= input (get-in stock [:fns builder :input-type-fn-id]))
               (every? (fn [{:keys [id scope-path projection-scope-path expression-kind]}]
                         (and (= edge (first scope-path)) (contains? indices (second scope-path))
                              (= "projection" expression-kind) (= [] projection-scope-path)
                              (not (projected id)) (not (get-in histories [:binding id])) (not (get-in histories [:item id]))))
                       touched)
               (= (count adjusted) (count (set (map (juxt :scope-path :target-path) adjusted)))))
      (-> stock
          (assoc-in [:fns builder] (get-in target [:fns builder]))
          (assoc-in [:fns input] (get-in target [:fns input]))
          (assoc-in [:members input] members)
          (update :fields merge (select-keys (:fields target) (map :slot-id members)))
          (assoc-in [:bindings builder] (get-in target [:bindings builder]))
          (assoc-in [:bindings owner] adjusted)
          (update :by-id #(into (apply dissoc % (map :id (concat touched (get-in stock [:bindings builder]))))
                                (map (juxt :id identity)) (concat adjusted (get-in target [:bindings builder]))))))))


(defn inherited
  [{:keys [target] :as ctx} owner]
  (let [[parent & other] (get-in target [:fns owner :parent-ids])]
    (when (and parent (empty? other))
      (when-let [match (match-parent ctx parent)]
        (when-let [stock (comparison ctx owner match)]
          (assoc ctx :stock stock))))))
