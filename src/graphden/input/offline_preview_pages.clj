(ns graphden.input.offline-preview-pages
  "Keep standalone preview arguments separate from mounted callback selectors."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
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
