(ns graphden.input.offline-marketplace-items
  "Replay installed catalog items whose package lookup crosses a filter callback."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.migration :as migration]
    [graphden.input.offline-conditional-requests :as requests]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-alias-shadow :as aliases]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-route-scopes :as scopes]
    [graphden.packages.records.ids :as ids]))


(def ^:private predicate (ids/fn-id "app.marketplace" :_mki-row-named?))
(def ^:private attrs (ids/slot-id (ids/fn-id "web.html" :hiccup) :attrs))
(def ^:private chronological (juxt :created-at :id))


(defn- destination
  [{:keys [root target member-events]} {:keys [scope-path target-path]}]
  (let [child (get-in target [:by-id (peek scope-path) :ref-fn-id])
        field (one target-path)
        events (for [id (inheritance/declaration-order target child)
                     :let [input (get-in target [:fns id :input-type-fn-id])
                           matches (filter #(= field (:slot-id %)) (get-in target [:members input]))]
                     :when (seq matches)
                     :let [member (one matches)
                           event (revisions/single-root-event root (member-events (:id member)))]]
                 (do
                   (prove! (= [input field (:id member)] ((juxt :fn-id :slot-id :fn-slot-id) event)))
                   event))]
    (prove! (seq events))
    (last (sort-by chronological events))))


(defn- stamped
  [ctx row via]
  (let [events (cons (destination ctx row) (map (partial requests/step ctx) via))]
    [row (last (sort-by chronological events))]))


(defn- local-reader
  "The installed filter supplies its capture at the parent of the predicate.
   Keep the predicate edge in the evidence for the date of the projection."
  [{:keys [target] :as ctx} {:keys [fn-id scope-path target-path projection-path] :as row}]
  (let [edge (get-in target [:by-id (peek scope-path)])
        parent (pop scope-path)]
    (if (= predicate (:ref-fn-id edge))
      (do
        (prove! (and (= [(ids/slot-id predicate :pkg-name)] target-path)
                     (= [(ids/slot-id (ids/fn-id "core.hof" :filter) :pred)] (:target-path edge))
                     (= [] (:scope-path edge))
                     (= (:fn-id edge) (get-in target [:by-id (peek parent) :ref-fn-id]))))
        (stamped ctx (paths/project fn-id (one projection-path) [parent target-path]) scope-path))
      (stamped ctx row scope-path))))


(defn- fragments
  [index]
  (scopes/installed-fragments (assoc index :bindings (:by-id index))))


(defn- analyze
  [index owner installed trusted compiler]
  (let [frozen (view/collect-frozen owner index)
        partitions (scopes/fragment-partitions frozen owner installed)]
    (prove! (seq partitions))
    (let [analysis (:analysis (compiler (assoc frozen ::scopes/partitions partitions) owner trusted))]
      (prove! (= :checked (:status analysis)))
      analysis)))


(defn- addresses
  [{:keys [graph target] :as ctx} owner links {:keys [slot-id captured? optional? ext-name]}]
  (prove! (= (name ext-name) (get-in target [:fields slot-id :name])))
  (if captured?
    (let [sites (routes/captured-readers graph owner ext-name)
          uses (requests/item-paths ctx sites)]
      (prove! (and (= :attrs ext-name) optional? (= slot-id attrs) (seq sites)
                   (every? #(= #{attrs} (routes/native-reader-slots graph %)) sites)))
      (set (for [site sites
                 :let [[[_ via] path] (paths/terminal {} uses owner site)]]
             (paths/alias-source target [via path]))))
    (let [sites (:readers (routes/supplied-reader-ownership graph owner ext-name))
          uses (requests/item-paths ctx sites)]
      (prove! (and (#{:request :limit :outcome} ext-name) (seq sites)))
      (set (for [site sites
                 :let [[[id via] path] (paths/terminal links uses owner site)]]
             (do (prove! (and (= id owner) (= 1 (count path)))) [via path]))))))


(defn- input-readers
  [ctx owner analysis entries relay]
  (let [links (into {} (map (juxt :from :source)) (concat (:projections analysis) (:input-routes analysis)))
        groups (into {} (for [entry entries] [(:slot-id entry) (addresses ctx owner links entry)]))
        leaves (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))
        ordinary (mapcat val (dissoc groups attrs))]
    (prove! (and (= (count entries) (count groups)) (seq (groups attrs))
                 (every? :whole-bindable? leaves)
                 (= (count ordinary) (count leaves))
                 (= (set (map :address leaves)) (set (for [[via path] ordinary] [[owner via] path])))))
    (for [[slot sites] (sort-by key groups)
          [via path :as site] (sort sites)
          :let [field (if (= slot attrs) relay slot)]]
      (do
        (prove! (and (seq path) (get-in analysis [:scopes via])))
        (stamped ctx (paths/project owner field site) via)))))


(defn- optional-attrs
  "Read cell attributes lazily so an omitted capture stays optional and
   the public fields keep their original order."
  [owner relay]
  (let [row (fn [scope path expression]
              (merge {:id (migration/derived-id :cell-attrs owner scope path)
                      :fn-id owner :scope-path scope :target-path path :value-present false}
                     expression))]
    (aliases/optional-value-rows row [] [relay] attrs)))


(defn- expose
  [{:keys [target projected] :as ctx} {:keys [owner input members births] :as frame} entries analysis local]
  (let [relay (ids/slot-id owner :$cell-attrs)
        slot {:id relay :name "$cell-attrs" :type-fn-id (ids/primitive-fn-id :any) :required false}
        readers (input-readers ctx owner analysis entries relay)
        groups (group-by (comp one :projection-path first) readers)
        times (merge births (update-vals groups #(first (sort-by chronological (map second %)))))
        exposed (assoc times attrs (times relay))
        rows (concat local readers)
        defaults (optional-attrs owner relay)
        stamps (into (zipmap (map :id defaults) (repeat (times relay)))
                     (for [[row event] rows
                           :let [birth (exposed (one (:projection-path row)))]]
                       (do (prove! birth) [(:id row) (last (sort-by chronological [event birth]))])))
        fields (concat (map :slot-id entries) (map :slot-id members) [relay])
        start (inc (apply max -1 (keep :position (get-in target [:members input]))))
        new-members (mapv (fn [field position]
                            {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position position})
                          fields (iterate inc start))
        routes (into (mapv first rows) defaults)]
    (prove! (and (not (get-in target [:fields relay]))
                 (= (count fields) (count (set fields))) (every? exposed fields)
                 (= (count stamps) (count routes))
                 (not-any? #(or (get-in target [:by-id %]) (seq (projected %))) (keys stamps))))
    (-> frame
        (assoc :members new-members :births exposed :routes routes :adapter-stamps stamps)
        (assoc-in [:slots relay] slot))))


(defn- prepare
  [{:keys [graph] :as ctx} {:keys [add-frame trusted candidate]} index installed owner]
  (let [frame (candidate owner)]
    (prove! frame)
    (let [local (mapv (partial local-reader ctx) (:routes frame))
          trial (add-frame index (assoc frame :routes (mapv first local)))
          entries (surface/public-free-entries owner graph)
          analysis (analyze trial owner installed trusted compile/analyze-stored)]
      (expose ctx frame entries analysis local))))


(defn- item-groups
  [{:keys [graph target]} plan]
  (let [namespace-id (get-in graph [:fn-map predicate :namespace-id])
        groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))]
    (for [[id issues] (sort-by (comp str key) groups)
          :when (and namespace-id (= namespace-id (get-in graph [:fn-map id :namespace-id]))
                     (= 2 (count issues))
                     (= #{"pkg-name" "notice"}
                        (set (for [issue issues
                                   :let [row (get-in target [:by-id (:id issue)])]]
                               (get-in target [:fields (first (:target-path row)) :name])))))]
      [id issues])))


(defn- restore
  [{:keys [graph target stock] :as ctx} plan
   {:keys [install add-frame trusted resolve-plan closure empty-children] :as ops}]
  (let [groups (item-groups ctx plan)]
    (if (seq groups)
      (let [owners (mapv first groups)
            installed (fragments stock)
            helpers (into [] (keep empty-children) (sort (set (mapcat closure owners))))
            index (reduce add-frame target helpers)
            frames (mapv (partial prepare ctx ops index installed) owners)
            all (into helpers frames)
            result (install target plan all (mapcat second groups))
            after (:target (resolve-plan result))]
        (prove! after)
        (let [actual (fragments after)]
          (doseq [{:keys [routes]} all
                  row routes]
            (prove! (= row (select-keys (get-in after [:by-id (:id row)]) (keys row)))))
          (doseq [owner owners]
            (prove! (= (actual owner) (installed owner)))
            (let [analysis (analyze after owner installed trusted compile/compile-stored)
                  entries (surface/public-free-entries owner graph)
                  fields (get-in analysis [:public-input :root :fields])]
              (prove! (and (= (mapv :ext-name entries) (mapv :name fields))
                           (= (mapv (comp not :optional?) entries) (mapv :required fields)))))))
        result)
      plan)))


(defn replay
  [ctx plan ops]
  (try
    (restore ctx plan ops)
    (catch clojure.lang.ExceptionInfo e
      (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e)))))
