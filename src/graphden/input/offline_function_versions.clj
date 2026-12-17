(ns graphden.input.offline-function-versions
  "Share version-list arguments without bypassing the handler's callback choices."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private versions (ids/fn-id "app.branches" :list-fn-versions))
(def ^:private panel (ids/fn-id "app.editor" :_partial-fn-versions-data))
(def ^:private labels {versions [:fn-id :storage-query] panel [:storage-query :request]})
(def ^:private handlers {versions (ids/fn-id "app.branches" :list-fn-versions-handler)
                         panel (ids/fn-id "app.editor" :_partial-fn-versions-handler)})


(defn- sites
  [idx graph uses original trusted id]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))
        links (into {} (map (juxt :from :source)) (:projections a))]
    (prove! (and (= :checked (:status a))
                 (= (labels id) (original #(:names (surface/surface-names id graph))))))
    (original
      (fn []
        (into {} (for [k (labels id)]
                   [k (set (for [reader (:readers (routes/supplied-reader-ownership graph id k))
                                 :let [[[owner via] target] (paths/terminal links uses id reader)]]
                             (do (prove! (= owner id)) [via target])))]))))))


(defn- selector!
  [idx owner prefix row port query]
  (let [{:keys [fn-id id scope-path target-path]} row
        decl (get-in idx [:fns fn-id])
        [_ _ _ locals prior] (one (callback/entries decl))
        entry (one (filter #(= (str id) (first %)) (get-in decl [:constraint 2])))
        slot (one target-path)
        expected (if (= [query] (:projection-path port))
                   [["keyword" "storage-query"] ["uuid" (str query)] nil]
                   (let [n (if (= owner panel) (count prefix) 1)
                         holder (get-in idx [:by-id (nth prefix (dec n)) :ref-fn-id])
                         field (paths/slot idx holder "fn-id")]
                     (prove! (= "ref" (:expression-kind (paths/local-row idx holder field))))
                     [["uuid" (str slot)] nil [n (str field)]]))]
    (prove! (and (= callback/selector-id (:ref-fn-id row))
                 (= id (migration/derived-id :callback-envelope-lookup fn-id scope-path target-path))
                 (callback/packed? decl) (locals id) (not (contains? prior id)) (= expected (rest entry))))))


(defn- version-argument
  "Each callback selector retains its own lookup priority. Route the shared
   required argument to the same lazy fallback as those selectors so building
   the route does not require the caller to supply a request field."
  [idx handler prefix field]
  (let [source-scope [(first prefix)]
        holder (get-in idx [:by-id (first prefix) :ref-fn-id])
        source (paths/slot idx holder "fn-id")]
    (prove! (and (< 1 (count prefix)) (= "ref" (:expression-kind (paths/local-row idx holder source)))))
    (assoc (paths/project handler source [prefix [field]]) :projection-scope-path source-scope)))


(defn- edit
  [idx ports query owner prefix row]
  (let [address [(subvec (:scope-path row) (count prefix)) (:target-path row)]
        port (ports address)]
    (when port
      (prove! (= (handlers owner) (:fn-id row)))
      (cond
        (= panel (:fn-id port))
        (do (prove! (= ["value" true nil] (mapv row [:expression-kind :value-present :value])))
            [:move {:move [row (assoc row :scope-path prefix :target-path (:projection-path port))]}])

        (= "projection" (:expression-kind row))
        (do (prove! (and (= owner panel) (= (:projection-path port) [(paths/slot idx panel "fn-id")])
                         (callback/exact-projection-fallback? prefix (:projection-path port) row)))
            [:drop row])

        :else
        (do (selector! idx owner prefix row port query)
            [:claim [(:fn-id row) (:id row) (:id port)
                     (when (and (= owner versions) (not= [query] (:projection-path port)))
                       (version-argument idx (:fn-id row) prefix (one (:projection-path port))))]])))))


(defn- proposal
  [idx graph uses original trusted]
  (let [base (sites idx graph uses original trusted versions)
        child (sites idx graph uses original trusted panel)
        request (one (:request child))
        field (paths/slot idx versions "fn-id")
        query (one (set (map (comp one second) (:storage-query base))))
        parameter (one (second request))
        project (fn [id slot call-sites] (mapv #(mounted/forwarded (paths/project id slot %)) (sort call-sites)))
        rows (into (project versions field (:fn-id base)) (project versions query (:storage-query base)))
        request-row (paths/project panel parameter request)
        ports (into {} (map (juxt (juxt :scope-path :target-path) identity)) (conj rows request-row))
        edits (for [r (vals (:by-id idx))
                    [n edge] (map-indexed vector (:scope-path r))
                    :let [owner (get-in idx [:by-id edge :ref-fn-id])]
                    :when (labels owner)
                    :let [action (edit idx ports query owner (subvec (:scope-path r) 0 (inc n))
                                       (dissoc r :author-id :author-label))]
                    :when action] action)
        {:keys [move claim] removals :drop} (reduce (fn [m [k v]] (update m k (fnil conj []) v)) {} edits)
        argument (one (set (keep #(nth % 3) claim)))
        claims (reduce (fn [m [id selection port]] (assoc-in m [id selection] port)) {} claim)
        member (fn [id slot pos]
                 (let [input (get-in idx [:fns id :input-type-fn-id])]
                   {:fn-id input :slot-id slot :id (ids/fn-slot-id input slot) :position pos}))]
    (prove! (and (= [versions] (get-in idx [:fns panel :parent-ids]))
                 (= #{panel} (get-in graph [:children-by-fn versions]))
                 (= (:storage-query base) (:storage-query child))
                 (= ["storage-query" "request"] (mapv #(get-in idx [:fields % :name]) [query parameter]))
                 (= [25 8 34 3 3 129] (mapv count [(:fn-id base) (:storage-query base) ports move removals claim]))
                 (= [33 96] (mapv #(count (claims (handlers %))) [versions panel]))))
    [{:changes [{:member (member versions query 2) :rows (conj rows argument)}
                {:member (member panel query 2)}
                {:member (member panel parameter 3) :rows [request-row]}]
      :moves (sort-by (comp :id first :move) move) :drop (sort-by :id removals)
      :callers (set (vals handlers)) :claims claims}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations labels :labels labels :observe-at proposal :version-kind :function-versions-input}))
