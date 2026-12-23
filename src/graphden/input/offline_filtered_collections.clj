(ns graphden.input.offline-filtered-collections
  "Keep a lexical reference outside a callback and supply all its filtered
   collection reads from the original argument list."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as env]
    [graphden.packages.records.ids :as ids]))


(def ^:private collections (set (map (partial ids/fn-id "core.hof") [:map :filter])))
(def ^:private any-id (ids/primitive-fn-id :any))


(defn- only
  [[one & more]]
  (when (empty? more) one))


(defn- writer
  [{:keys [graph target projected histories root origins]} id]
  (let [{:keys [fn-id target-path ref-fn-id] :as row} (get-in target [:by-id id])
        slot (only target-path)
        source (get-in graph [:binding-by-fn-slot [fn-id slot]])
        event (revisions/single-root-event root (get-in histories [:binding id]))
        version (revisions/single-root-event root (projected id))]
    (when (and event version slot (uuid? ref-fn-id) (= "ref" (:expression-kind row))
               (= [] (:scope-path row)) (= any-id (get-in target [:fields slot :type-fn-id]))
               (collections (only (get-in target [:fns fn-id :parent-ids])))
               (empty? (get-in graph [:children-by-fn fn-id]))
               (= id (:id source) (:binding-id event) (origins [[fn-id []] target-path]))
               (= ref-fn-id (:ref-fn-id source)) (nil? (:type-override-fn-id source))
               (migration/same-edn? (migration/path-binding {} event true) version))
      [source event])))


(defn- callback-path
  [{:keys [graph list-paths]} {:keys [fn-id id slot-id] :as source}]
  (let [trace (env/reference-reader-index graph fn-id source {})
        reader (:reader (only (filter #(= id (get-in % [:origin :binding-id])) (:reads trace))))
        [caller _ _ edge] (only (:callbacks reader))]
    (when (and (:complete? trace) (= fn-id caller) (= edge (first (:uses reader)))
               (= slot-id (:slot-id reader)) (nil? (:item-id reader)))
      (first (scoped/replay-address @list-paths [(:uses reader) [slot-id]])))))


(defn- projection
  [owner path target slot]
  {:id (migration/derived-id :collection-argument owner path target slot)
   :fn-id owner :scope-path path :target-path target :value-present false
   :expression-kind "projection" :projection-scope-path [] :projection-path [slot]})


(defn- member
  [input slot position]
  {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position position})


(defn- exposed
  [analysis]
  (for [[path {:keys [address kind whole-bindable?]}] (get-in analysis [:public-input :routes])
        :when (and (= kind :input-field) whole-bindable?)]
    [(peek path) address]))


(defn- sites
  [graph owner {:keys [ext-name captured?]}]
  (if captured?
    (env/captured-readers graph owner ext-name)
    (:readers (env/supplied-reader-ownership graph owner ext-name))))


(defn- member-rows
  [target input entries position]
  (mapv (fn [{:keys [slot-id]} index]
          (cond-> (member input slot-id index)
            (= any-id (get-in target [:fields slot-id :type-fn-id])) (assoc :input-default {:value nil})))
        entries (iterate inc position)))


(defn- frame
  [{:keys [target graph projected member-events origins list-paths]} source event path analyze step]
  (let [{owner :fn-id slot :slot-id} source
        input (get-in target [:fns owner :input-type-fn-id])
        members (get-in target [:members input])
        position (inc (reduce max -1 (keep :position members)))
        present (set (map :slot-id members))
        entries (surface/public-free-entries owner graph)
        ports (into {} (map (juxt :ext-name :slot-id)) entries)
        missing (remove (comp present :slot-id) entries)
        forward (projection owner path [slot] slot)
        base {:owner owner :input input :events [event] :routes [forward]
              :members [(member input slot (+ position (count missing)))]}]
    (when (and input (not (present slot)) (not-any? #{slot} (vals ports))
               (some :captured? entries) (= (count entries) (count ports) (count (set (vals ports))))
               (every? #(and (false? (:optional? %)) (not (present (:slot-id %)))
                             (= any-id (get-in target [:fields (:slot-id %) :type-fn-id])))
                       (filter :captured? entries)))
      (when-let [analysis (analyze base)]
        (let [leaves (exposed analysis)
              uses (mapv (fn [e] [e (sites graph owner e)]) entries)
              links (into {} (map (juxt :from :source)) (:projections analysis))
              addresses (set (for [[entry readers] uses site readers]
                               [(:ext-name entry) (aliases/terminal links @list-paths owner site)]))]
          (when (and (= :checked (:status analysis)) (every? (comp seq second) uses)
                     (= (set (keys ports)) (set (map first leaves)))
                     (= addresses (set leaves)) (= (count leaves) (count addresses))
                     (every? (fn [[label [[root via] field]]]
                               (and (= owner root) (= 1 (count field))
                                    (or (seq via) (= [(ports label)] field)))) leaves))
            (let [readers (for [[label [[_ via] field]] (sort-by second leaves) :when (seq via)]
                            (projection owner via field (ports label)))
                  labels (for [{:keys [slot-id captured?]} missing :when captured?]
                           {:id (migration/derived-id :collection-capture owner slot-id)
                            :fn-id owner :scope-path [] :target-path [slot-id] :required true :value-present false})
                  rows (into [forward] (concat readers labels))
                  steps (into {} (map #(vector % (step %))) (set (mapcat :scope-path rows)))
                  fields (into (member-rows target input missing position) (:members base))]
              (when (and (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                         (not-any? (comp member-events :id) fields)
                         (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                                        (origins [[owner (:scope-path %)] (:target-path %)])) rows))
                (assoc base :members fields :routes rows :steps steps :uses uses)))))))))


(defn- stable?
  [{:keys [timeline] :as ctx} closure {:keys [owner steps events uses]}]
  (let [active (last (sort (map :created-at (concat events (vals steps)))))
        cuts (revisions/closure-cuts ctx closure)]
    (and (contains? cuts active)
         (every? (fn [cut]
                   (let [snapshot ((:graph @timeline) cut)]
                     (every? (fn [[entry expected]] (= expected (sites snapshot owner entry))) uses)))
                 (subseq cuts >= active)))))


(defn candidate
  [{:keys [graph installed original] :as ctx} id isolated analyze step]
  (when-let [[source event] (writer ctx id)]
    (when-let [closure (isolated (:fn-id source))]
      (when (every? #(or (not (get-in graph [:fn-map %]))
                         (and (installed %) (migration/same-edn? (installed %) (original %)))) closure)
        (when-let [path (callback-path ctx source)]
          (when-let [result (frame ctx source event path analyze step)]
            (when (stable? ctx closure result) result)))))))
