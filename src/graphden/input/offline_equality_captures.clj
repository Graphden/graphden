(ns graphden.input.offline-equality-captures
  "Restore explicitly named comparison operands captured by collection callbacks."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as env]
    [graphden.packages.records.ids :as ids]))


(def ^:private equality (ids/fn-id "core.logic" :equal?))
(def ^:private operand (ids/slot-id equality :b))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- capture
  [{:keys [graph target list-paths]} owner {:keys [ext-name slot-id via optional?]}]
  (let [field (get-in target [:fields slot-id])
        site (only (seq (env/captured-readers graph owner ext-name)))
        [_ _ callback edge] (only (:callbacks site))]
    (when (and site (false? optional?) (uuid? edge) (= callback via)
               (= (name ext-name) (:name field)) (= slot-id (:slot-id site))
               (= operand (:source-slot-id field)) (false? (:required field))
               (= (ids/primitive-fn-id :any) (:type-fn-id field))
               (= field (get-in graph [:slot-map slot-id]))
               (= [equality] (get-in target [:fns (:fn-id site) :parent-ids])))
      (let [[scope path] (scoped/replay-address @list-paths [(:uses site) [slot-id]])]
        (when (and (some #{edge} scope) (= [slot-id] path)
                   (= (:fn-id site) (get-in target [:by-id (peek scope) :ref-fn-id])))
          {:site site :name ext-name :slot slot-id :scope scope})))))


(defn- annotation
  [{:keys [root histories projected origins target]} id]
  (let [stamp (revisions/single-root-event root (get-in histories [:binding id]))
        version (revisions/single-root-event root (projected id))
        {:keys [fn-id target-path] :as row} (get-in target [:by-id id])]
    (when (and stamp version (= id (:binding-id stamp) (origins [[fn-id []] target-path]))
               (= target-path [(:slot-id stamp)]) (= [] (:scope-path row)) (false? (:value-present row))
               (every? #(nil? (row %)) [:required :description :type-override-fn-id :expression-kind
                                        :value :ref-fn-id :terminal :resolver-fn-id :public-name :public-root])
               (migration/same-edn? (migration/path-binding {} stamp true) version))
      stamp)))


(defn- route
  [owner {:keys [slot scope]}]
  {:id (migration/derived-id :equality-capture owner scope slot)
   :fn-id owner :scope-path scope :target-path [slot] :value-present false
   :expression-kind "projection" :projection-scope-path [] :projection-path [slot]})


(defn- ordinary-name
  [{:keys [graph list-paths]} owner entries]
  (when-let [{:keys [ext-name slot-id]} (only (remove :captured? entries))]
    (when-let [reader (only (seq (:readers (env/supplied-reader-ownership graph owner ext-name))))]
      (when (and (empty? (:callbacks reader)) (= slot-id (:slot-id reader)))
        (let [[scope path] (scoped/replay-address @list-paths [(:uses reader) [slot-id]])]
          (if (seq scope)
            [{:id (migration/derived-id :collection-input owner scope path)
              :fn-id owner :scope-path scope :target-path path :value-present false
              :public-name (name ext-name) :public-root true}]
            []))))))


(defn- frame
  [{:keys [target projected member-events origins]} stamp captures names step]
  (let [{owner :fn-id id :binding-id declared :slot-id} stamp
        input (get-in target [:fns owner :input-type-fn-id])
        members (get-in target [:members input])
        position (inc (reduce max -1 (keep :position members)))
        slots (mapv :slot captures)
        extra (for [slot slots :when (not= slot declared)]
                {:id (migration/derived-id :comparison-argument owner slot)
                 :fn-id owner :scope-path [] :target-path [slot] :required true :value-present false})
        routes (into (mapv (partial route owner) captures) (concat names extra))
        steps (into {} (map #(vector % (step %))) (mapcat :scope-path routes))
        fields (mapv (fn [slot index]
                       {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position index
                        :input-default {:value nil}})
                     slots (iterate inc position))]
    (when (and input (some #{declared} slots) (= (count slots) (count (set slots)))
               (not-any? (set slots) (map :slot-id members))
               (not-any? (comp member-events :id) fields)
               (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                              (origins [[owner (:scope-path %)] (:target-path %)])) routes)
               (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps)))
      (let [activation (last (sort-by (juxt :created-at :id) (conj (vec (vals steps)) stamp)))
            delayed? (not= (:created-at stamp) (:created-at activation))
            edit {:required true}]
        (when (or (not delayed?) (= [declared] slots))
          (cond-> {:owner owner :input input :edits {id edit} :events [stamp] :members fields
                   :routes routes :adapter-stamps (zipmap (map :id routes) (repeat activation))}
            delayed? (assoc :transition (ordinary/projection-version
                                          activation (merge (dissoc (get-in target [:by-id id]) :author-id :author-label) edit)))))))))


(defn- stable?
  [{:keys [timeline] :as ctx} closure captures {:keys [owner adapter-stamps events]}]
  (let [start (:created-at (first events))
        active (:created-at (first (vals adapter-stamps)))
        cuts (revisions/closure-cuts ctx closure)]
    (and (contains? cuts active)
         (every? (fn [cut]
                   (let [snapshot ((:graph @timeline) cut)]
                     (every? (fn [{:keys [name site]}]
                               (let [sites (env/captured-readers snapshot owner name)]
                                 (if (neg? (compare cut active)) (empty? sites) (= #{site} (set sites)))))
                             captures)))
                 (subseq cuts >= start)))))


(defn candidate
  [{:keys [graph installed original] :as ctx} id isolated step]
  (when-let [{owner :fn-id :as stamp} (annotation ctx id)]
    (let [entries (surface/public-free-entries owner graph)
          ports (filter :captured? entries)]
      (when (and (seq ports) (some #(= (:slot-id stamp) (:slot-id %)) ports)
                 (empty? (get-in graph [:children-by-fn owner]))
                 (nil? (get-in graph [:fn-map owner :lambda-params])))
        (when-let [closure (isolated owner)]
          (when (every? #(or (not (get-in graph [:fn-map %]))
                             (and (installed %) (migration/same-edn? (installed %) (original %)))) closure)
            (let [captures (mapv (partial capture ctx owner) ports)
                  names (ordinary-name ctx owner entries)]
              (when (and names (every? some? captures))
                (when-let [result (frame ctx stamp captures names step)]
                  (when (stable? ctx closure captures result) result))))))))))
