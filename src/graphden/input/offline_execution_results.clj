(ns graphden.input.offline-execution-results
  "Restore execution and request inputs across the result pane and its inline view."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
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
