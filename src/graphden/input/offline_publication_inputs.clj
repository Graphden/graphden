(ns graphden.input.offline-publication-inputs
  "Recover form and JSON publication arguments at their original call sites."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def parent (registry :publish-package))
(def ^:private panel (registry :_pkg-publish-result))
(def ^:private arguments [:bundle :pkg-name :pkg-version :pkg-public :listing])


(defn- ports
  [analysis]
  (into {} (for [[path {:keys [kind address]}] (get-in analysis [:public-input :routes])
                 :when (and (= :input-field kind) (= 1 (count (second address))))]
             [[(second (first address)) (second address)] (last path)])))


(defn- reader-port
  "A reader inside a checked helper may have several ancestors with the same
   argument. Only the innermost exposed port supplies this occurrence."
  [lists layout label {:keys [uses slot-id]}]
  (let [[via path] (scoped/replay-address lists [uses [slot-id]])]
    (some (fn [n]
            (let [prefix (subvec via 0 n)
                  matches (for [[[scope field :as address] k] layout
                                :when (and (= k label) (= prefix scope)
                                           (or (< n (count via)) (= path field)))]
                            address)]
              (when (= 1 (count matches)) (first matches))))
          (range (count via) 0 -1))))


(defn- observations
  [graph owner lists layout writers]
  (let [markers (select-keys {:request (Object.) :limit (Object.)} (:accepted (surface/surface-names owner graph)))
        supplied (surface/translate-arguments (surface/surface-entries owner graph) markers)
        trace (routes/forwarding-origin-index graph owner supplied)
        label (fn [{:keys [kind value binding-id]}]
                (if (= kind :supplied)
                  (some (fn [[k v]] (when (identical? value v) k)) markers)
                  (writers binding-id)))]
    (if (:complete? trace)
      (let [seen (into #{} (for [[origin readers] (:readers-by-origin trace)
                                 :let [k (label origin)] :when k reader readers]
                             (reader-port lists layout k reader)))]
        (when-not (contains? seen nil) seen))
      ;; The original compiler rejects a callback between its declaration
      ;; and its body installation. No new routes can start at that cut.
      (let [error (ex-data (some :error (vals (:answers trace))))]
        (when (or (and (= :owner (:reason error)) (= owner panel)
                       (some #(and (:ref-fn-id %) (not (get-in graph [:fn-map (:ref-fn-id %)])))
                             (get-in graph [:bindings-by-fn owner])))
                  (and (= :compile/invalid-lambda-params (:type error))
                       (= (:unknown error) ({(registry :_pub-envelope) [:row]
                                             (registry :_compat-key-sort-text) [:item]
                                             (registry :_export-stripped-entry) [:entry]} (:fn-id error)))))
          :unavailable)))))


(defn- stamp
  [root events]
  (when (and (seq events) (every? #(revisions/single-root-event root [%]) events)
             (apply = (map (juxt :change-id :change-revision :author-id :author-label) events)))
    (first (sort-by :id events))))


(defn- dated
  [{:keys [root list-paths timeline] :as ctx} owner closure layout writers start]
  (let [at (:graph @timeline)
        cuts (group-by :created-at (revisions/closure-events ctx closure))]
    (loop [[cut & more] (sort (filter #(not (neg? (compare % start))) (keys cuts))) prior {}]
      (if cut
        (when-let [seen (observations (at cut) owner @list-paths layout writers)]
          (if (= :unavailable seen)
            (when (seq more) (recur more prior))
            (when (every? seen (keys prior))
              (let [added (remove prior seen)
                    event (when (seq added) (stamp root (cuts cut)))]
                (when (or (empty? added) event)
                  (recur more (into prior (map #(vector % event)) added)))))))
        (when (= (set (keys layout)) (set (keys prior))) prior)))))


(defn- frame
  [owner input fields layout]
  (let [keys* (filterv fields (concat arguments [:limit :request]))]
    {:owner owner :input input
     :members (mapv (fn [slot pos] {:fn-id input :slot-id slot :id (ids/fn-slot-id input slot) :position pos})
                    (map fields keys*) (range 3 10))
     :routes (mapv (fn [[[via path] k]]
                     {:id (migration/derived-id :publication-reader owner via path)
                      :fn-id owner :scope-path via :target-path path :expression-kind "projection"
                      :value-present false :projection-scope-path [] :projection-path [(fields k)]})
                   (sort-by key layout))}))


(defn- installed-writers
  [{:keys [target projected root origins]} owner issues]
  (let [rows (get-in target [:bindings owner])
        labels (into {} (for [{:keys [id target-path]} rows]
                          [id (keyword (get-in target [:fields (first target-path) :name]))]))
        valid? (fn [{:keys [id target-path]}]
                 (let [events (projected id)]
                   (and (= 1 (count target-path)) (= id (origins [[owner []] target-path]))
                        (seq events)
                        (every? #(and (revisions/single-root-event root [%])
                                      (= owner (:fn-id %)) (= target-path (:target-path %))
                                      (empty? (:scope-path %))) events))))]
    (when (and (= [parent] (get-in target [:fns owner :parent-ids]))
               (= 5 (count rows) (count issues))
               (= (set (keys labels)) (set (map :id issues)))
               (= (set arguments) (set (vals labels)))
               (every? valid? rows))
      {:writers labels
       :fields (into {} (map (fn [r] [(labels (:id r)) (first (:target-path r))])) rows)
       :events (mapv #(first (sort-by :created-at (projected (:id %)))) rows)})))


(defn- available?
  [{:keys [projected root]} stamps births {:keys [id scope-path projection-path]}]
  (let [cut (:created-at (stamps id))
        visible? #(not (pos? (compare (:created-at %) cut)))
        active? (fn [step]
                  (let [events (filter visible? (projected step))
                        date (last (sort (map :created-at events)))
                        latest (revisions/single-root-event root (filter #(= date (:created-at %)) events))]
                    (= "ref" (:expression-kind latest))))]
    (and cut (visible? (births (first projection-path))) (every? active? scope-path))))


(defn- finish
  [{:keys [target member-events projected origins] :as ctx} owner input closure
   {:keys [writers fields events]} layout public]
  (let [names (set (vals public))
        aliases (into {} (for [k names] [k (ids/slot-id owner k)]))
        slots (into {} (for [[[_ [slot]] k] (sort-by key public)
                             :let [id (aliases k)]]
                         [id (assoc (select-keys (get-in target [:fields slot]) [:type-fn-id :name :required]) :id id)]))
        {:keys [members routes] :as result} (frame owner input (merge fields aliases) layout)
        free? (fn [{:keys [id scope-path target-path]}]
                (not (or (projected id) (get-in target [:by-id id]) (origins [[owner scope-path] target-path]))))]
    (when (and (= (if (= owner panel) {:request 9} {:request 5 :limit 1}) (frequencies (vals public)))
               (= 3 (count (get-in target [:members input])))
               (not-any? (:fields target) (keys slots))
               (not-any? (comp member-events :id) members) (every? free? routes)
               (every? (fn [[[via path] k]]
                         (and (seq via) (= 1 (count path)) (= (name k) (get-in target [:fields (first path) :name]))))
                       layout))
      (when-let [dates (dated ctx owner closure layout writers (first (sort (map :created-at events))))]
        (let [stamps (into {} (for [{:keys [id scope-path target-path]} routes] [id (dates [scope-path target-path])]))
              births (into {} (for [[k id] aliases]
                                [id (first (sort-by :created-at (keep #(when (= k (public %)) (dates %)) (keys public))))]))
              sources (into births (map (juxt (comp first :target-path) identity)) events)]
          (when (every? (partial available? ctx stamps sources) routes)
            (assoc result :events events :slots slots :births sources :adapter-stamps stamps)))))))


(defn installed
  "Keep the five bound values local. Adding them on the common parent would
   change which arguments a caller of publish-package must supply."
  [{:keys [target] :as ctx} owner issues closure analyze add-frame]
  (when (seq closure)
    (when-let [{:keys [fields] :as writers} (installed-writers ctx owner issues)]
      (let [input (get-in target [:fns owner :input-type-fn-id])
            layout (ports (analyze target parent))]
        (when (= {:pkg-name 13 :pkg-version 14 :bundle 9 :listing 1 :pkg-public 1} (frequencies (vals layout)))
          (let [trial (add-frame target (frame owner input fields layout))
                public (ports (analyze trial owner))]
            (finish ctx owner input closure writers (merge layout public) public)))))))
