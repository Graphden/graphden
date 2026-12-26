(ns graphden.input.offline-execution-results
  "Restore execution and request inputs across the result pane and its inline view."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.offline-method-readers :as methods]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private body (ids/fn-id "app.execution" :_er-body))
(def ^:private pane (ids/fn-id "app.execution" :_er-repr-hiccup))
(def ^:private page (ids/fn-id "app.editor" :_partial-execute-result-body))
(def ^:private inline (ids/fn-id "app.editor" :_partial-execute-result-inline-fragment))
(def ^:private render (ids/fn-id "app.reprs" :render-value-repr))


(defn- readers
  [graph original owner k]
  (let [sites (original #(:readers (routes/supplied-reader-ownership graph owner k)))]
    (prove! (seq sites))
    sites))


(defn- verify-analysis
  [idx graph uses original owner analysis]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        names (cond (= body owner) [:exec :default]
                    (= pane owner) [:exec]
                    (#{page inline} owner) [:request :default])]
    (doseq [k names]
      (let [field (paths/slot idx owner (name k))
            sites (readers graph original owner k)]
        (prove! (= #{[[owner []] [field]]} (set (map (partial paths/terminal links uses owner) sites))))))
    ;; These nested overrides retain their original writer even when omitted.
    (doseq [[path {:keys [kind address]}] (get-in analysis [:public-input :routes])
            :when (and (= kind :input-field) (> (count path) 1))]
      (let [[[_ via] target] address
            node (descriptor/find-node (get-in analysis [:scopes via :configured-contract]) target)]
        (prove! (and (= :type-expr (:name node)) (:default-source node)))))))


(defn- verify-render
  [idx graph uses original]
  (let [fields (mapv :slot-id (aliases/aliases graph render))
        projections (filter #(= "projection" (:expression-kind %)) (get-in idx [:bindings render]))]
    (prove! (= ["value" "fn-id"] (mapv #(get-in idx [:fields % :name]) fields)))
    (doseq [field fields]
      (let [writer (paths/local-row idx pane field)
            sites (original #(paths/original-reads graph writer))
            addresses (set (map #(scoped/replay-address uses [(:uses %) [(:slot-id %)]]) sites))
            ports (filter #(callback/exact-projection-fallback? [] [field] %) projections)]
        (prove! (and (seq addresses) (= addresses (set (map (juxt :scope-path :target-path) ports)))))))))


(defn- callers
  [idx exec targets]
  (let [calls (for [row (get-in idx [:bindings body])
                    [n edge] (map-indexed vector (:scope-path row))
                    :when (= pane (get-in idx [:by-id edge :ref-fn-id]))]
                [(subvec (:scope-path row) 0 (inc n)) (dissoc row :author-id :author-label)])
        groups (group-by first calls)]
    (prove! (= 2 (count groups)))
    (mapv (fn [[prefix entries]]
            (let [[a b :as rows] (sort-by :id (map second entries))]
              (prove! (and (= 2 (count rows))
                           (every? #(callback/exact-projection-fallback? [] [exec] %) rows)
                           (= targets (set (for [item rows] [(subvec (:scope-path item) (count prefix)) (:target-path item)])))))
              {:move [a (assoc a :scope-path prefix :target-path [exec])] :drop [b]}))
          (sort-by key groups))))


(defn- member
  [idx owner field position rows]
  (let [input (get-in idx [:fns owner :input-type-fn-id])]
    {:member {:fn-id input :slot-id field :id (ids/fn-slot-id input field) :position position}
     :rows rows}))


(defn- proposal
  [idx graph uses original _]
  (verify-render idx graph uses original)
  (let [sites (fn [id k]
                (into (sorted-set)
                      (map #(paths/alias-source idx (scoped/replay-address uses [(:uses %) [(:slot-id %)]])))
                      (readers graph original id k)))
        defaults (sites body :default)
        fallback (one (set (map (comp one second) defaults)))
        exec (paths/slot idx body "exec")
        targets (sites pane :exec)
        edge (one (set (map ffirst (sites page :request))))
        request (paths/slot idx (get-in idx [:by-id edge :ref-fn-id]) "request")]
    (prove! (and (= 2 (count defaults) (count targets)) (= "default" (get-in idx [:fields fallback :name]))))
    [{:moves (callers idx exec targets)
      :changes [(member idx body fallback 1 (mapv (partial paths/project body fallback) defaults))
                (member idx page fallback 1 [])
                (member idx inline fallback 2 [])
                (member idx page request 2 [(paths/project page request [[edge] [request]])])
                (member idx pane exec 2 (mapv (partial paths/project pane exec) targets))]}]))


(defn replay
  [source plan history original trusted]
  (let [children (get-in (when-let [g (:graph history)] (g (:latest history))) [:children-by-fn render])
        others (remove #{pane} children)]
    (if (and (some #{pane} children) (= 2 (count others)))
      (let [labels (into {render [:body :value :fn-id] pane [:body :exec] body [:clauses :exec :default]
                          page [:clauses :default :request] inline [:clauses :default :request]}
                         (for [child others]
                           [child (if (some #(and (= child (:fn-id %)) (:value-present %)) (get-in plan [:additions :input-binding]))
                                    [:body] [:body :value])]))]
        (mounted/replay source plan history original trusted
                        {:operations labels :labels labels :observe-at proposal :verify-analysis verify-analysis
                         :version-kind :execution-result-input}))
      plan)))


(defn- local-exec
  [source destination]
  (prove! (and (= "exec" (:name source) (:name destination))
               (uuid? (:source-slot-id source)) (uuid? (:type-fn-id source))
               (= (select-keys source [:type-fn-id :source-slot-id])
                  (select-keys destination [:type-fn-id :source-slot-id]))
               (true? (:required source)) (false? (:required destination))))
  (:id destination))


(defn- body-frame
  [{:keys [stock target origins]}]
  (let [input (get-in target [:fns body :input-type-fn-id])
        exec (paths/slot target body "exec")
        local (local-exec (get-in target [:fields exec]) (get-in target [:fields (paths/slot target pane "exec")]))
        fallback (paths/slot stock body "default")
        current (get-in target [:members input])
        additional (one (remove (comp (set (map :id current)) :id) (get-in stock [:members input])))
        rows (get-in stock [:bindings body])
        prior (one (get-in target [:bindings body]))
        projections (remove #(= (:id prior) (:id %)) rows)
        routes (mapv (fn [{:keys [scope-path target-path] :as row}]
                       (if (= pane (get-in target [:by-id (peek scope-path) :ref-fn-id]))
                         (do (prove! (= [exec] target-path)) (assoc row :target-path [local]))
                         row))
                     projections)]
    (prove! (and (= fallback (:slot-id additional))
                 (= exec (paths/slot stock pane "exec"))
                 (= (select-keys prior [:fn-id :target-path :expression-kind :ref-fn-id])
                    (select-keys (get-in stock [:by-id (:id prior)]) [:fn-id :target-path :expression-kind :ref-fn-id]))
                 (= 2 (count (filter #(= [local] (:target-path %)) routes)))
                 (every? (fn [{:keys [id scope-path target-path projection-path] :as row}]
                           (and (seq scope-path) (not (get-in target [:by-id id]))
                                (not (origins [[body scope-path] target-path]))
                                (callback/exact-projection-fallback? [] projection-path row))) routes)))
    {:owner body :input input :members [additional] :routes routes}))


(defn- verify-installed
  [{:keys [target list-paths]} graph frame]
  (let [layout (into {} (for [{:keys [scope-path target-path projection-path]} (:routes frame)]
                          [[scope-path target-path] (keyword (get-in target [:fields (first projection-path) :name]))]))]
    (prove! (and (= (count layout) (count (:routes frame))) (= {:exec 43 :default 2} (frequencies (vals layout)))))
    (doseq [[owner labels] [[body [:exec :default]] [page [:default :request]] [inline [:default :request]]]]
      (prove! (= labels (mapv :ext-name (surface/public-free-entries owner graph)))))
    (doseq [label [:exec :default]]
      (let [sites (:readers (routes/supplied-reader-ownership graph body label))]
        (prove! (= (set (keep (fn [[address k]] (when (= label k) address)) layout))
                   (set (map (partial paths/reader-port @list-paths layout label) sites))))))))


(defn- installed-frames
  [{:keys [root graph timeline installed original target projected] :as ctx} closure children]
  (let [frame (body-frame ctx)
        events (group-by :created-at (revisions/closure-events ctx closure))
        cut (last (sort (keys events)))
        batch (events cut)
        stamp (first (sort-by :id batch))
        link (juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id)]
    ;; The representation dispatcher is itself a list of callbacks. Its
    ;; final item batch completes the renderer after the methods exist.
    (prove! (and (seq batch) (apply = (map (juxt :change-id :change-revision) batch))
                 (every? #(and (:binding-id %) (:ref-fn-id %) (revisions/single-root-event root [%])) batch)
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [body page inline])
                 (every? #(and (empty? (:edits %)) (empty? (:defaults %)) (not (:request %))
                               (not (:constraint %)) (not (:retirement %)) (= 1 (count (:routes %)))) children)))
    (doseq [id (set (mapcat :scope-path (:routes frame)))
            :let [versions (projected id)
                  latest (last (sort-by :created-at versions))]]
      (prove! (and (seq versions) (every? #(revisions/single-root-event root [%]) versions)
                   (not (pos? (compare (:created-at latest) cut)))
                   (= (link latest) (link (get-in target [:by-id id])) (link (get-in ctx [:stock :by-id id]))))))
    (verify-installed ctx graph frame)
    (verify-installed ctx ((:graph @timeline) cut) frame)
    (mapv #(assoc % :events [stamp] :births {} :steps {}) (cons frame children))))


(defn- mount-inline
  [{:keys [target] :as ctx} plan stamp {:keys [closure analyze add-frame install]}]
  (let [owner (ids/fn-id "app.routes" :partial-execute-result-inline)
        [issue & others] (filter #(and (= :cross-reference-input (:code %))
                                       (= owner (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (when (and issue (empty? others))
      (when-let [frame (methods/installed-default ctx owner (:id issue) inline stamp (closure owner)
                                                  #(analyze (add-frame target %) owner))]
        (install target plan [frame] [issue])))))


(defn replay-installed
  "Restore the renderer and both callers together at the complete dispatcher revision."
  [{:keys [target] :as ctx} plan {:keys [candidate install closure resolve-plan ordered?] :as operations}]
  (let [owners [body inline page]
        issues (filterv #(and (= :rename-projection-required (:code %)) ((set owners) (:id %))) (:exceptions plan))]
    (or (when (= (set owners) (set (map :id issues)))
          (let [closures (mapv closure owners)
                children (mapv candidate [inline page])]
            (when (and (every? seq closures) (every? some? children))
              (when-let [frames (try (installed-frames ctx (first closures) children)
                                     (catch clojure.lang.ExceptionInfo error
                                       (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error))))]
                (let [result (install target plan frames issues)]
                  (when-let [actual (resolve-plan result)]
                    (when (every? #(ordered? actual %) owners)
                      (or (mount-inline actual result (first (:events (first frames))) operations) result))))))))
        plan)))
