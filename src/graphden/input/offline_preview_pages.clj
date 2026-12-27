(ns graphden.input.offline-preview-pages
  "Keep standalone preview arguments separate from mounted callback selectors."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-public-inputs :as inputs]
    [graphden.input.offline-reader-paths :as paths :refer [prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private editor (partial ids/fn-id "app.editor"))
(def ^:private handler (editor :_pv-handler))
(def ^:private route (ids/fn-id "app.routes" :preview-page))
(def ^:private request (ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request))
(def ^:private fallback (ids/slot-id (ids/fn-id "core.collections" :get) :default))
(def ^:private query (migration/derived-id :query-request-field (ids/fn-id "app.lookups" :fn-id-param)))


(def ^:private pages
  {(editor :_anon-693b14efd17fb278) [query 6 8]
   (editor :_anon-847d1628b4f8a802) [request 6 10]
   (editor :_anon-24960ac77e7ca3c7) [request 4 8]})


(defn- page-sites
  [idx trusted callers id]
  (let [[field requests defaults] (pages id)
        input (get-in idx [:fns id :input-type-fn-id])
        result (compile/compile-stored (view/collect-frozen id idx) id trusted)
        fields (filter #(and (= :input-field (:kind %)) (#{:request :default} (:name %)))
                       (vals (get-in result [:analysis :public-input :routes])))
        sites (set (map (fn [{[[_ via] path] :address}] [via path]) fields))
        pairs (for [[row n] (callers id)
                    :let [via (subvec (:scope-path row) n)
                          target (:target-path row)
                          source (if (= target [fallback]) fallback field)]
                    :when (sites [via target])]
                [(dissoc row :author-id :author-label)
                 (mounted/forwarded (paths/project id source [via target]))
                 (subvec (:scope-path row) 0 n)])
        changes (fn [position slot]
                  {:member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position position}
                   :rows (vec (sort-by :id (filter #(= [slot] (:projection-path %)) (map second pairs))))})]
    (prove! (and (= [(editor :_pv-page-html)] (get-in idx [:fns id :parent-ids]))
                 (= #{["pv-title"] ["pv-body"]}
                    (set (map #(mapv (fn [slot] (get-in idx [:fields slot :name])) (:target-path %)) (get-in idx [:bindings id]))))
                 (= {:request requests :default defaults} (frequencies (map :name fields)))
                 (= (count fields) (count sites) (count pairs) (count (set (map (comp :id second) pairs))))
                 (= 1 (count (set (map last pairs))))
                 (every? #(= handler (:fn-id (first %))) pairs)
                 (= (if (= field request) 1 0) (count (filter #(= "projection" (:expression-kind (first %))) pairs)))))
    {:changes [(changes 3 field) (changes 4 fallback)]
     :pairs pairs}))


(defn- proposal
  [idx _ _ _ trusted]
  (let [callers (public/callers idx (set (keys pages)))
        edits (mapv (partial page-sites idx trusted callers) (sort (keys pages)))
        pairs (mapcat :pairs edits)
        moves (for [[row port prefix] pairs :when (= "projection" (:expression-kind row))]
                (do (prove! (= [[] [request] [request]] [(:projection-scope-path row) (:projection-path row) (:projection-path port)]))
                    {:move [row (assoc row :scope-path prefix :target-path [request])]}))
        claims (into {} (for [[row port] pairs :when (not= "projection" (:expression-kind row))]
                          (do (prove! (if (= [fallback] (:target-path row))
                                        (= ["ref" callback/selector-id] ((juxt :expression-kind :ref-fn-id) row))
                                        (= ["value" true nil] ((juxt :expression-kind :value-present :value) row))))
                              [(:id row) (:id port)])))]
    (prove! (= 40 (count claims)))
    [{:changes (vec (mapcat :changes edits)) :moves (vec (sort-by (comp :id first :move) moves))
      :claims {handler claims} :callers [handler route]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations (zipmap (keys pages) (repeat true)) :observe-at proposal
                   :labels [:request :default] :version-kind :preview-page}))


(defn- inherited-options?
  [{:keys [target projected root]} owner]
  (let [parent (editor :_pv-page-html)
        writers (get-in target [:bindings owner])
        ports (map #(first (:target-path %)) writers)]
    (and (= [parent] (get-in target [:fns owner :parent-ids]))
         (= 2 (count writers))
         (= (set ports) (set (map #(ids/slot-id parent %) [:pv-title :pv-body])))
         (every? (fn [{:keys [id target-path scope-path]}]
                   (let [[slot] target-path
                         source (get-in target [:fields slot :source-slot-id])
                         [link & more] (filter #(= target-path (:projection-path %)) (get-in target [:bindings parent]))
                         version (revisions/single-root-event root (projected (:id link)))]
                     (and (uuid? source) (= [] scope-path) (= [slot] target-path)
                          (revisions/single-root-event root (projected id))
                          version (empty? more)
                          (= [parent [] [(migration/derived-id :public-html-field source)] "projection" [] target-path]
                             (mapv link [:fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path])
                             (mapv version [:fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path])))))
                 writers))))


(defn- prefer-whole-request
  "Keep a complete Ring record as the source for its nullable readers.
   Place the independent default on the scripts operand after the body."
  [analysis]
  (let [ports (get-in analysis [:public-input :routes])
        select (fn [k pred]
                 (some (fn [[path port]]
                         (when (and (= k (peek path)) (= :input-field (:kind port)) (pred path port))
                           (:address port))) (sort-by key ports)))
        request-port (select :request (fn [_ port] (map? (:type port))))
        default-port (select :default (fn [path _] (= :scripts (first path))))]
    (if (and request-port default-port)
      (assoc analysis ::inputs/preferred-reader {:request request-port :default default-port})
      analysis)))


(defn- stable-labels
  [{:keys [root graph timeline list-paths] :as ctx} owner analysis family]
  (let [at (:graph @timeline)
        events (group-by :created-at (revisions/closure-events ctx family))
        cuts (into (sorted-set) (keys events))
        observe (fn [g]
                  (let [entries (surface/public-free-entries owner g)]
                    (when (= [[:request false] [:default true]] (mapv (juxt :ext-name :optional?) entries))
                      (inputs/supplied-labels owner entries analysis g @list-paths))))]
    (when-let [labels (seq (observe graph))]
      (let [start (last (take-while #(= labels (observe (at %))) (rseq (vec cuts))))
            prior (when start (first (rsubseq cuts < start)))
            batch (events start)
            stamp (first (sort-by :id batch))]
        (when (and prior stamp (pos-int? (:change-revision stamp))
                   (not= [:request :default] (mapv :ext-name (surface/public-free-entries owner (at prior))))
                   (apply = (map (juxt :change-id :change-revision :author-id :author-label) batch))
                   (every? #(revisions/single-root-event root [%]) batch))
          [(vec labels) stamp])))))


(defn- installed-frame
  [{:keys [target installed original origins projected] :as ctx} owner {:keys [analyze closure route-steps add-frame]}]
  (when (and (installed owner) (migration/same-edn? (installed owner) (original owner))
             (inherited-options? ctx owner))
    (when-let [family (closure owner)]
      (when-let [[labels stamp] (stable-labels ctx owner (prefer-whole-request (analyze target owner)) family)]
        (let [steps (route-steps labels [] true true)
              frame {:owner owner :routes labels :adapter-stamps (zipmap (map :id labels) (repeat stamp))}
              checked (analyze (add-frame target frame) owner)]
          (when (and (every? :public-root labels)
                     (not-any? #(or (origins [[owner (:scope-path %)] (:target-path %)])
                                    (projected (:id %)) (get-in target [:by-id (:id %)])) labels)
                     (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))
                                   (not (pos? (compare (:created-at %) (:created-at stamp))))) (vals steps))
                     (= :checked (:status checked))
                     (= [[:request true] [:default false]]
                        (mapv (juxt :name :required) (get-in checked [:public-input :root :fields]))))
            frame))))))


(defn installed
  "Expose only direct Run arguments. The mounted caller retains its own title and body bindings."
  [{:keys [target] :as ctx} plan {:keys [install] :as ops}]
  (let [pairs (for [{:keys [id code entity] :as issue} (:exceptions plan)
                    :when (and (= :fn entity) (= :rename-projection-required code) (pages id))
                    :let [frame (installed-frame ctx id ops)]
                    :when frame]
                [frame issue])]
    (or (when (seq pairs) (install target plan (mapv first pairs) (mapv second pairs))) plan)))
