(ns graphden.input.offline-execution-items
  "Recover the archived argument-item capture and check each grouping key before use."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-types :as offline-types]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private execution (partial ids/fn-id "app.execution"))
(def ^:private group-id (execution :_execution-items-by-arg))
(def ^:private getter (execution :_execution-item-arg-id))
(def ^:private callback (execution :_execution-checked-key))
(def ^:private item (ids/slot-id getter :item))
(def ^:private group-by-id (ids/fn-id "core.hof" :group-by))
(def ^:private key-id (ids/binding-id group-id (ids/slot-id group-by-id :key-fn)))
(def ^:private get-id (ids/fn-id "core.collections" :get))
(def ^:private groups [:map :uuid [:list [:map :keyword :any]]])
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- only
  [[one & more]]
  (when-not more one))


(defn- original-readers
  [graph owner writer]
  (let [trace (routes/reference-reader-index graph owner writer {})]
    (when (:complete? trace)
      (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val))
            (:readers-by-origin trace)))))


(defn- grouping-stamp
  [source {:keys [fns bindings by-id]} writer]
  (let [rows (filter #(or (= (:id writer) (:id %)) (#{getter group-id} (:fn-id %))) (:binding source))
        stamps {:branch (:id (only (:branch source))) :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        stamp (ordinary/archived-writer-stamp stamps (only (filter #(= key-id (:id %)) rows)))
        at (fn [id root name] (by-id (ids/binding-id id (ids/slot-id root name))))
        literal? (fn [name v] (= ["value" true v] ((juxt :expression-kind :value-present :value) (at getter get-id name))))]
    (when (and stamp (= 6 (count rows))
               (= [key-id] (into [] (keep #(when (= getter (:ref-fn-id %)) (:id %))) (:binding source)))
               (= [group-by-id] (:parent-ids (fns group-id)))
               (= [get-id] (:parent-ids (fns getter)))
               (= ["item"] (:lambda-params (fns getter)))
               (= 2 (count (bindings group-id))) (= 3 (count (bindings getter)))
               (= getter (:ref-fn-id (by-id key-id)))
               (= (execution :_execution-item-rows) (:ref-fn-id (at group-id group-by-id :coll)))
               (= ["projection" [] [item]] ((juxt :expression-kind :projection-scope-path :projection-path)
                                            (at getter get-id :coll)))
               (literal? :key :execution-arg-id) (literal? :default nil)
               (every? (fn [{:keys [id fn-id slot-id ref-fn-id] :as row}]
                         (and (= (:change-id stamp) (:change-id (ordinary/archived-writer-stamp stamps row)))
                              (= [fn-id [] [slot-id] ref-fn-id] ((juxt :fn-id :scope-path :target-path :ref-fn-id) (by-id id)))))
                       rows))
      stamp)))


(defn- capture
  [index history]
  (let [{:keys [by-id bindings fns fields]} index
        owner (:ref-fn-id (by-id (ids/binding-id (execution :_execution-args)
                                                 (ids/slot-id (ids/fn-id "core.collections" :vec) :coll))))
        writer (only (filter #(= group-id (:ref-fn-id %)) (bindings owner)))
        [field :as path] (:target-path writer)
        old (only (filter #(and (= "projection" (:expression-kind %))
                                (= path (:target-path %) (:projection-path %)))
                          (bindings (execution :get-execution-handler))))
        prefix (:projection-scope-path old)
        uses (vec (drop (count prefix) (:scope-path old)))
        reader (:ref-fn-id (by-id (peek uses)))
        expected {:uses uses :name :items-by-arg :fn-id reader :slot-id field
                  :callbacks [[owner (ids/slot-id (ids/fn-id "core.hof" :map) :func) (execution :_execution-arg) (first uses)]]}]
    (when (and old reader (= [field] path) (= owner (:ref-fn-id (by-id (peek prefix))))
               (= (:scope-path old) (into prefix uses)) (= 3 (count uses))
               (= ["items-by-arg" (ids/primitive-fn-id :jsonb) (ids/slot-id get-id :coll)]
                  ((juxt :name :type-fn-id :source-slot-id) (fields field)))
               (not-any? #(= [uses path] ((juxt :scope-path :target-path) %)) (bindings owner))
               (= groups (:type (descriptor/find-node (descriptor/resolve-contract (view/collect-frozen reader index) reader) path)))
               (let [graph ((:graph history) (:latest history))
                     raw (get-in graph [:binding-by-fn-slot [owner field]])]
                 (and (= (:id writer) (:id raw))
                      (revisions/same-readers? history owner raw #{expected} original-readers))))
      {:old old :moved (assoc old :fn-id owner :scope-path uses :projection-scope-path [])
       :writer writer :field field :record (:input-type-fn-id (fns owner))})))


(defn- checked-key
  [index stamp]
  (let [record (migration/input-type-record {:id callback})
        base (ids/fn-id "core.logic" :ensure-type)
        declaration {:id callback :name "_execution-checked-key" :parent-ids [base] :input-type-fn-id (:id record)
                     :lambda-params ["item"] :namespace-id (get-in index [:fns getter :namespace-id])}
        v (ids/slot-id base :value) k (ids/slot-id base :type)
        fetch {:id (ids/binding-id callback v) :fn-id callback :scope-path [] :target-path [v]
               :expression-kind "ref" :ref-fn-id getter :value-present false}
        literal {:id (ids/binding-id callback k) :fn-id callback :scope-path [] :target-path [k]
                 :expression-kind "value" :value :uuid :value-present true}
        relay {:id (migration/derived-id :execution-key-argument callback item) :fn-id callback :scope-path [(:id fetch)]
               :target-path [item] :projection-path [item] :projection-scope-path [] :value-present false :expression-kind "projection"}
        membership {:id (ids/fn-slot-id (:id record) item) :fn-id (:id record) :slot-id item :position 0}
        version (fn [foreign row]
                  (assoc (merge (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                                (dissoc row :namespace-id :parent-ids :org-id))
                         foreign (:id row) :id (migration/derived-id :execution-key-version foreign (:id row) (:id stamp))))]
    {:fn [record declaration] :fn-version (mapv (partial version :fn-id) [record declaration])
     :fn-slot [membership] :fn-slot-version [(version :fn-slot-id membership)]
     :input-binding [fetch literal relay]
     :input-binding-version (mapv (partial ordinary/projection-version stamp) [fetch literal relay])}))


(defn- install
  [plan index stamp {:keys [old moved field record]}]
  (let [extra (checked-key index stamp)
        origins (get-in plan [:mapping :binding-origins])
        rows (conj (:input-binding extra) moved)
        change (fn [id row]
                 (cond (= key-id (id row)) (assoc row :ref-fn-id callback)
                       (= (:id old) (id row)) (merge row (select-keys moved [:fn-id :scope-path :projection-scope-path]))
                       :else row))
        changed #{key-id (:id old)}
        versions (filter #(changed (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))]
    (when (and record (= (:id old) (origins (address old)))
               (not-any? #(origins (address %)) rows)
               (not-any? #((:by-id index) (:id %)) (:input-binding extra))
               (not-any? #((:fns index) (:id %)) (:fn extra))
               (= (zipmap changed [1 1]) (frequencies (map :input-binding-id versions)))
               (every? (fn [version]
                         (let [row (dissoc (get-in index [:by-id (:input-binding-id version)]) :org-id :id)]
                           (and (= (:change-id stamp) (:change-id version))
                                (= row (select-keys version (keys row)))))) versions))
      (let [result (-> plan
                       (offline-types/attach-aliases {field {:type groups :physical (ids/primitive-fn-id :jsonb)
                                                             :declared-input? true}}
                                                     {:fields-only? true :field-member? #(= record (:fn-id %))})
                       (update-in [:additions :input-binding] #(mapv (partial change :id) %))
                       (update-in [:additions :input-binding-version] #(mapv (partial change :input-binding-id) %))
                       (update :additions #(merge-with into % extra))
                       (assoc-in [:mapping :input-types (:id (first (:fn extra)))] callback)
                       (assoc-in [:mapping :binding-origins] (into (dissoc origins (address old)) (map (juxt address :id)) rows)))
            changed-rows (conj rows (change :id (get-in index [:by-id key-id])))
            checked (assoc index :bindings (into (:by-id index) (map (juxt :id identity)) changed-rows)
                           :members (merge (:members index) (group-by :fn-id (:fn-slot extra)))
                           :fns (into (:fns index) (map (juxt :id identity)) (:fn extra)))]
        (doseq [row changed-rows]
          (inputs/validate-row! checked row))
        result))))


(defn replay
  [source plan history]
  (let [index (ordinary/index-target source plan)]
    (or (when (and (get-in index [:by-id key-id]) (not (get-in index [:fns callback])))
          (when-let [claim (capture index history)]
            (when-let [stamp (grouping-stamp source index (:writer claim))]
              (install plan index stamp claim))))
        plan)))
