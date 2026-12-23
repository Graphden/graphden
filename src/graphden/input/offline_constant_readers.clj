(ns graphden.input.offline-constant-readers
  "Share a reference across independent reads of the same forwarded argument."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-filtered-collections :as filtered]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as env]
    [graphden.packages.records.ids :as ids]))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- argument
  [{:keys [graph target histories root projected]} {:keys [fn-id ref-fn-id slot-id id]}]
  (let [field (get-in target [:fields slot-id])
        port (only (surface/public-free-entries ref-fn-id graph))
        link (only (get-in target [:bindings ref-fn-id]))
        stamp (revisions/single-root-event root (get-in histories [:binding id]))
        version (revisions/single-root-event root (projected id))]
    (when (and stamp version (pos-int? (:change-revision stamp))
               (= fn-id (:fn-id stamp)) (= ref-fn-id (:ref-fn-id stamp))
               (= id (:binding-id stamp)) (= slot-id (:slot-id stamp) (:slot-id port)) (false? (:optional? port))
               (= (:name field) (name (:ext-name port))) (= (:type-fn-id field) (:type-override-fn-id link))
               (= [(ids/fn-id "core.logic" :const)] (get-in graph [:fn-map ref-fn-id :parent-ids]))
               (= "projection" (:expression-kind link)) (= [slot-id] (:projection-path link))
               (= [] (:scope-path link) (:projection-scope-path link))
               (= [(:source-slot-id field)] (:target-path link))
               (migration/same-edn? (assoc (migration/path-binding {} stamp true) :target-path (get-in target [:by-id id :target-path])) version))
      {:stamp stamp :slot slot-id :name (:ext-name port) :type (:type-fn-id field)})))


(defn- paths
  [graph owner writer list-paths]
  (let [{:keys [reads complete?]} (env/reference-reader-index graph owner writer {})
        readers (map :reader reads)]
    (when (and complete? (seq reads)
               (every? #(= (:id writer) (get-in % [:origin :binding-id])) reads)
               (every? #(and (= (:slot-id writer) (:slot-id %)) (= (:ref-fn-id writer) (:fn-id %))
                             (empty? (:callbacks %)) (nil? (:item-id %)) (seq (:uses %))) readers))
      (mapv #(first (scoped/replay-address list-paths [(:uses %) [(:slot-id %)]])) readers))))


(defn- stable?
  [{:keys [timeline list-paths] :as ctx} closure writer steps start paths-now]
  (let [cuts (revisions/closure-cuts ctx closure)
        visible? (fn [cut path] (every? #(not (pos? (compare (:created-at (steps %)) cut))) path))]
    (and (cuts start)
         (every? (fn [cut]
                   (let [graph ((:graph @timeline) cut)
                         active (filter (partial visible? cut) paths-now)
                         sites (paths graph (:fn-id writer) writer @list-paths)]
                     (and (seq sites) (= (count active) (count sites)) (= (set active) (set sites)))))
                 (subseq cuts >= start)))))


(defn- layout
  "Reposition only the pair generated for a sibling reference. Physical
   source memberships and inherited parameter positions are immutable."
  [{:keys [target memberships member-events root]} input writer sibling slots]
  (let [existing (get-in target [:members input])
        position (inc (reduce max -1 (keep :position existing)))
        hidden (migration/derived-id :lexical-field (:id writer))
        previous (when sibling (migration/derived-id :lexical-field (:id sibling)))
        pair (when sibling (sort-by :position (filter #(contains? #{previous (:slot-id sibling)} (:slot-id %)) existing)))
        first? (and sibling (= (:slot-id writer) (first slots)))
        offset (if first? (- position 2) position)
        members [{:id (migration/derived-id :lexical-member (:id writer)) :fn-id input :slot-id hidden :position offset}
                 {:id (ids/fn-slot-id input (:slot-id writer)) :fn-id input :slot-id (:slot-id writer) :position (inc offset)}]]
    (when (and (not (get-in target [:fields hidden]))
               (not-any? (comp member-events :id) members)
               (not-any? #(contains? #{hidden (:slot-id writer)} (:slot-id %)) existing)
               (or (nil? sibling)
                   (and (= [previous (:slot-id sibling)] (mapv :slot-id pair))
                        (= [(- position 2) (dec position)] (mapv :position pair))
                        (every? #(and (not (memberships (:id %)))
                                      (revisions/single-root-event root (member-events (:id %)))) pair))))
      {:members members
       :defaults (when first? (into {} (map #(vector (:id %) {:position (+ 2 (:position %))})) pair))
       :slots {hidden {:id hidden :name (str "$lexical-" (:id writer))
                       :type-fn-id (ids/primitive-fn-id :any) :required false}}
       :edits {(:id writer) {:target-path [hidden]}}})))


(defn candidate
  [{:keys [target graph origins projected list-paths] :as ctx} id isolated step]
  (let [{owner :fn-id :keys [target-path ref-fn-id]} (get-in target [:by-id id])
        input (get-in target [:fns owner :input-type-fn-id])
        writer (get-in graph [:binding-by-fn-slot [owner (only target-path)]])
        writers (get-in graph [:bindings-by-fn owner])
        sibling (only (remove #(= id (:id %)) writers))]
    (when (and input (uuid? ref-fn-id) (= id (:id writer) (origins [[owner []] target-path]))
               (<= 1 (count writers) 2) (every? :ref-fn-id writers)
               (not (get-in target [:fns owner :org-id])) (nil? (:type-override-fn-id writer)) (empty? (get-in graph [:children-by-fn owner]))
               (empty? (get-in graph [:fn-slots-by-fn owner])))
      (when-let [{:keys [stamp slot type]} (argument ctx writer)]
        (let [other (when sibling (argument ctx sibling))
              order (:names (surface/surface-names owner graph))
              slots (mapv (into {} (map (fn [x] [(keyword (get-in target [:fields (:slot-id x) :name])) (:slot-id x)])) writers) order)
              hidden (migration/derived-id :lexical-field id)]
          (when (and (= (ids/primitive-fn-id :any) type)
                     (= (count slots) (count writers)) (= (set slots) (set (map :slot-id writers)))
                     (or (nil? sibling)
                         (and (= (:created-at stamp) (get-in other [:stamp :created-at]))
                              (= (:change-id stamp) (get-in other [:stamp :change-id]))
                              (= (:type other) (ids/primitive-fn-id :keyword))
                              (= [(:slot-id sibling)] (:projection-path (some #(when (= [(:id sibling)] (:scope-path %)) %)
                                                                              (get-in target [:bindings owner]))))
                              (= [(migration/derived-id :lexical-field (:id sibling))]
                                 (get-in target [:by-id (:id sibling) :target-path])))))
            (when-let [closure (isolated owner)]
              (when-let [frame (layout ctx input writer sibling slots)]
                (let [uses (paths graph owner writer @list-paths)
                      steps (into {} (map #(vector % (step %))) (conj (set (mapcat identity uses)) id))
                      routes (into [(filtered/projection owner [id] [slot] slot)]
                                   (map #(filtered/projection owner % [slot] hidden)) uses)
                      rows (cond-> routes
                             sibling (conj {:id (migration/derived-id :constant-argument owner (:slot other))
                                            :fn-id owner :scope-path [] :target-path [(:slot other)]
                                            :required true :value-present false}))
                      change (juxt :change-id :change-revision :branch-id)]
                  (when (and (seq uses) (= (count uses) (count (set uses)))
                             (every? #(and (= "ref" (:expression-kind %)) (= (change stamp) (change %))) (vals steps))
                             (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                                            (origins [[owner (:scope-path %)] (:target-path %)])) rows)
                             (stable? ctx closure writer steps (:created-at stamp) uses))
                    (assoc frame :owner owner :input input :routes rows :steps steps :events [stamp])))))))))))
