(ns graphden.input.offline-recent-failures
  "Keep the row cap and the storage limit on one input in execution history."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-execution-inputs :as execution]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private page (ids/fn-id "app.execution" :_recent-failure-page))
(def ^:private recent (ids/fn-id "app.execution" :recent-failures))
(def ^:private handler (ids/fn-id "app.editor" :_partial-execute-history-handler))


(defn- reader-pair
  [idx graph uses original trusted]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen page idx) page trusted))
        links (into {} (map (juxt :from :source)) (:projections a))
        sites (fn [k]
                (set (map (partial paths/terminal links uses page)
                          (original #(:readers (routes/supplied-reader-ownership graph page k))))))
        limit (paths/slot idx page "limit")
        limits (sites :limit)
        [[owner via] target] (one (disj limits [[page []] [limit]]))
        [[other path] slots] (one (sites :days))]
    (prove! (and (= :checked (:status a)) (= 2 (count limits)) (= page owner other)
                 (= via path) (seq via)
                 (= ["limit" "days"] (mapv #(get-in idx [:fields (one %) :name]) [target slots]))))
    {:limit limit :days (one slots) :via via :target target}))


(defn- proposal
  [idx graph uses original trusted]
  (let [{:keys [limit days via target]} (reader-pair idx graph uses original trusted)
        input (get-in idx [:fns page :input-type-fn-id])
        projections (map #(dissoc % :author-id :author-label)
                         (filter #(= "projection" (:expression-kind %)) (get-in idx [:bindings recent])))
        binding (fn [path] (one (filter #(= path (:target-path %)) projections)))
        cap (binding [limit])
        nested (binding target)
        window (binding [days])
        prefix (:scope-path cap)
        scope (into prefix via)
        port (mounted/forwarded (paths/project page limit [via target]))
        [_ _ _ _ forwarding] (one (callback/entries (get-in idx [:fns handler])))
        selectors (for [[selection dest] forwarding :when (= dest (:id nested))] (get-in idx [:by-id selection]))]
    (prove! (and (= 3 (count projections)) (= page (get-in idx [:by-id (peek prefix) :ref-fn-id]))
                 (= scope (:scope-path nested) (:scope-path window))
                 (every? #(callback/exact-projection-fallback? [] [(paths/slot idx recent "limit")] %) [cap nested])
                 (callback/exact-projection-fallback? [] [(paths/slot idx recent "days")] window)
                 (= 2 (count selectors))
                 (every? (fn [row]
                           (and (= handler (:fn-id row)) (= callback/selector-id (:ref-fn-id row))
                                (= target (:target-path row)) (= scope (take-last (count scope) (:scope-path row)))))
                         selectors)))
    [{:changes [{:member {:fn-id input :slot-id days :id (ids/fn-slot-id input days) :position 2}
                 :rows [port
                        (paths/project page days [via [days]])]}]
      :drop [nested] :moves [{:move [window (assoc window :scope-path prefix)]}]
      :claims {handler (into {} (map #(vector (:id %) (:id port))) selectors)}
      :callers [recent handler]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {page true} :labels [:limit :days] :observe-at proposal
                   :version-kind :recent-failure-days}))


(defn- check-readers!
  [{:keys [graph list-paths timeline]} id a stamp]
  (let [links (into {} (map (juxt :from :source)) (:projections a))
        fields (get-in a [:public-input :root :fields])]
    (prove! (and (= :checked (:status a)) (= [[:limit true] [:days true]] (mapv (juxt :name :required-now?) fields))))
    (doseq [g [graph ((:graph @timeline) (:created-at stamp))]]
      (prove! (= [[:limit false] [:days false]] (mapv (juxt :ext-name :optional?) (surface/public-free-entries id g))))
      (doseq [[k n] [[:limit 2] [:days 1]]]
        (let [sites (:readers (routes/supplied-reader-ownership g id k))
              route (get-in a [:public-input :routes [k]])]
          (prove! (and (= n (count sites)) (= :int (:type route)) (:whole-bindable? route)
                       (= #{(:address route)} (set (map (partial paths/terminal links @list-paths id) sites))))))))))


(defn- installed-frame
  [{:keys [target stock installed original root projected origins] :as ctx} {:keys [closure candidate]} id]
  (let [nodes (closure id)
        stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
        frame (if (= id page)
                (candidate page)
                {:owner id :input (get-in target [:fns id :input-type-fn-id])
                 :routes (filterv #(= "projection" (:expression-kind %)) (get-in stock [:bindings id]))})
        rows (:routes frame)]
    (prove! (and frame (seq nodes) (revisions/single-root-event root [stamp])
                 (installed id) (migration/same-edn? (installed id) (original id))
                 (not-any? seq (map frame [:edits :slots :defaults]))
                 (not-any? frame [:constraint :retirement :request])
                 (= 2 (count rows))
                 (every? #(and (= id (:fn-id %)) (= "projection" (:expression-kind %))
                               (seq (:scope-path %)) (= [] (:projection-scope-path %))
                               (not (projected (:id %))) (not (origins [[id (:scope-path %)] (:target-path %)]))) rows)))
    (assoc frame :events [stamp] :adapter-stamps (zipmap (map :id rows) (repeat stamp)))))


(defn- install-readers
  [{:keys [target] :as ctx} plan {:keys [resolve-plan analyze install contract] :as ops}]
  (let [issues (filterv #(and (= :rename-projection-required (:code %)) (#{page recent} (:id %))) (:exceptions plan))]
    (or (when (= #{page recent} (set (map :id issues)))
          (try
            (when-let [counted (execution/installed-signed-count ctx plan page (paths/slot target page "limit"))]
              (let [current (resolve-plan counted)
                    frames (mapv (partial installed-frame current ((:operations ops) current)) [page recent])
                    result (install (:target current) counted frames issues)
                    after (:target (resolve-plan result))]
                (prove! (and after (migration/same-edn? (contract (:stock ctx) page) (contract after page))))
                (doseq [{:keys [owner events]} frames]
                  (check-readers! current owner (analyze after owner) (one events)))
                result))
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))


(defn- literal-reader?
  [analysis owner {:keys [id slot-id value value-present]} terminals]
  (let [address [[owner []] [slot-id]]
        binding (get-in analysis [:scopes [] :bindings address])]
    (and binding value-present (integer? value)
         (= #{address} (set terminals))
         (= [owner id {:kind :value :value value}] (mapv binding [:origin-fn-id :binding-id :expression])))))


(defn- closed-page?
  [{:keys [graph timeline target installed original list-paths root] :as ctx} {:keys [analyze closure]} owner]
  (when (and (= [recent] (get-in target [:fns owner :parent-ids]))
             (installed owner) (migration/same-edn? (installed owner) (original owner)))
    (when-let [nodes (not-empty (closure owner))]
      (let [stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
            a (analyze target owner)
            links (into {} (map (juxt :from :source)) (:projections a))]
        (when (and (revisions/single-root-event root [stamp]) (= :checked (:status a))
                   (empty? (get-in a [:public-input :root :fields])))
          (check-readers! ctx recent (analyze target recent) stamp)
          (doseq [g [graph ((:graph @timeline) (:created-at stamp))]
                  :let [rows (get-in g [:bindings-by-fn owner])]]
            (prove! (and (= [recent] (get-in g [:fn-map owner :parent-ids]))
                         (= 2 (count rows)) (empty? (surface/public-free-entries owner g))
                         (= #{"limit" "days"} (set (map #(get-in g [:slot-map (:slot-id %) :name]) rows)))))
            (doseq [row rows
                    :let [k (keyword (get-in g [:slot-map (:slot-id row) :name]))
                          sites (:readers (routes/supplied-reader-ownership g recent k))]]
              (prove! (literal-reader? a owner row (map (partial paths/terminal links @list-paths owner) sites)))))
          true)))))


(defn installed
  "Check inherited constant calls against the restored page and its storage readers."
  [ctx plan {:keys [resolve-plan operations] :as ops}]
  (let [result (install-readers ctx plan ops)
        current (if (identical? plan result) ctx (resolve-plan result))
        pending (set (map :id (:exceptions result)))]
    (if (or (not current) (pending recent) (pending page))
      result
      (let [checked (if (identical? ctx current) ops (operations current))
            proved? (fn [{:keys [id code]}]
                      (when (= :rename-projection-required code)
                        (try
                          (closed-page? current checked id)
                          (catch clojure.lang.ExceptionInfo error
                            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                              (throw error))))))]
        (update result :exceptions #(filterv (complement proved?) %))))))
