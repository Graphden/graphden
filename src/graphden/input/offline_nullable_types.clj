(ns graphden.input.offline-nullable-types
  "Recover the nil arm of archived type-expression results before restoring callers."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]))


(def ^:private declared (ids/fn-id "core.refinements" :type-expression))
(def ^:private constant (ids/fn-id "core.logic" :const))
(def ^:private conditional (ids/fn-id "core.logic" :if))
(def ^:private nullable [:union :keyword :null :text [:list :any] [:map :keyword :any]])
(def ^:private stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label])


(defn claim
  "Only a direct identity of a stored conditional with an explicit nil
   alternative can justify changing both matching type annotations."
  [{:keys [target root histories projected]} owner approved?]
  (let [row (get-in target [:fns owner])
        [call & other] (get-in target [:bindings owner])
        branch (:ref-fn-id call)
        arms (get-in target [:bindings branch])
        versions (get-in histories [:fn owner])
        birth (revisions/historical-function root versions)
        writer (revisions/single-root-event root (get-in histories [:binding (:id call)]))
        event (revisions/single-root-event root (projected (:id call)))]
    (when (and birth writer event (empty? other)
               (= [constant] (:parent-ids row))
               (= declared (:return-type-fn-id row) (:return-type-fn-id birth)
                  (:type-override-fn-id call) (:type-override-fn-id writer) (:type-override-fn-id event))
               (= owner (:fn-id writer) (:fn-id event) (:fn-id birth) (:fn-id call))
               (= (:id call) (:binding-id writer) (:input-binding-id event))
               (= (:id writer) (:id event))
               (= "ref" (:expression-kind call) (:expression-kind event))
               (= [] (:scope-path call) (:scope-path event))
               (= [(ids/slot-id constant :value)] (:target-path call) (:target-path event) [(:slot-id writer)])
               (uuid? branch) (= branch (:ref-fn-id writer) (:ref-fn-id event))
               (= [conditional] (get-in target [:fns branch :parent-ids]))
               (= 3 (count arms))
               (= (set (map #(vector (ids/slot-id conditional %)) [:test :then :else]))
                  (set (map :target-path arms)))
               (every? #(= [] (:scope-path %)) arms)
               (some #(and (= "value" (:expression-kind %))
                           (true? (:value-present %)) (nil? (:value %))
                           (contains? #{[(ids/slot-id conditional :then)] [(ids/slot-id conditional :else)]}
                                      (:target-path %))) arms)
               (approved? owner) (approved? branch))
      {:owner owner :call (:id call) :event (:id event) :birth birth
       :versions (into {} (map (juxt :id :return-type-fn-id)) versions)})))


(defn- rewrite
  [rows key ids field type-id]
  (let [matches (filter #(ids (key %)) rows)]
    (when (and (= (zipmap ids (repeat 1)) (frequencies (map key matches)))
               (every? #(= declared (field %)) matches))
      (mapv #(cond-> % (ids (key %)) (assoc field type-id)) rows))))


(defn proposal
  "Preserve every original return FK and attach the structural descriptor
   to the first declaration. Refuse missing, conflicting or duplicate rows."
  [{:keys [target source]} plan {:keys [owner call event birth versions]}]
  (let [id (migration/derived-id :nullable-type-expression owner)
        version (migration/derived-id :nullable-type-expression-version id (:id birth))
        descriptor {:id id :parent-ids [] :constraint nullable}
        functions (rewrite (get-in plan [:changes :fn]) :id #{owner} :return-type-fn-id id)
        history (rewrite (get-in plan [:changes :fn-version]) :id (set (keys versions)) :return-type-fn-id id)
        calls (rewrite (get-in plan [:additions :input-binding]) :id #{call} :type-override-fn-id id)
        events (rewrite (get-in plan [:additions :input-binding-version]) :id #{event} :type-override-fn-id id)]
    (when (and functions history calls events (not (get-in plan [:mapping :return-type-origins owner]))
               (not (get-in target [:fns id]))
               (not-any? #(= id (:id %)) (concat (:fn source) (get-in plan [:additions :fn])))
               (not-any? #(or (= id (:fn-id %)) (= version (:id %)))
                         (concat (:fn-version source) (get-in plan [:additions :fn-version]))))
      (-> plan
          (assoc-in [:changes :fn] functions)
          (assoc-in [:changes :fn-version] history)
          (assoc-in [:additions :input-binding] calls)
          (assoc-in [:additions :input-binding-version] events)
          (assoc-in [:mapping :return-type-origins owner]
                    {:source-type-fn-id declared :target-type-fn-id id :source-versions versions})
          (update-in [:additions :fn] conj descriptor)
          (update-in [:additions :fn-version] conj
                     (assoc (select-keys birth stamps) :fn-id id :id version :constraint nullable))))))
