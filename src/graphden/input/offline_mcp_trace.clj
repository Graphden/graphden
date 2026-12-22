(ns graphden.input.offline-mcp-trace
  "Expose the trace query without changing the enclosing tool callback's lookup order."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.package-identity :as package]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-route-scopes :as scopes]
    [graphden.packages.records.ids :as ids]))


(def ^:private trace (ids/fn-id "app.mcp" :_mcp-exec-trace-rows))
(def ^:private dispatch (ids/fn-id "app.mcp" :_mcp-dispatch))
(def ^:private route (ids/fn-id "app.mcp" :mcp-route))


(defn- proposal
  [idx graph uses original trusted]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen trace idx) trace trusted))
        links (into {} (map (juxt :from :source)) (:projections a))
        sites (fn [k]
                (set (map (partial paths/terminal links uses trace)
                          (original #(:readers (routes/supplied-reader-ownership graph trace k))))))
        addresses (sites :storage-query)
        query (one (set (map (comp one second) addresses)))
        request (paths/slot idx trace "request")
        input (get-in idx [:fns trace :input-type-fn-id])
        decl (get-in idx [:fns dispatch])
        [_ owner _ locals prior] (one (callback/entries decl))
        ports (mapv (fn [[[id via] target]]
                      (prove! (= trace id))
                      (mounted/forwarded (paths/project trace query [via target]))) (sort addresses))
        by-address (into {} (map (juxt (juxt :scope-path :target-path) :id)) ports)
        claims (for [r (get-in idx [:bindings dispatch])
                     [n edge] (map-indexed vector (:scope-path r))
                     :when (= trace (get-in idx [:by-id edge :ref-fn-id]))
                     :let [scope (:scope-path r) target (:target-path r) id (:id r)
                           port (by-address [(subvec scope (inc n)) target])]
                     :when port]
                 (do (prove! (and (= callback/selector-id (:ref-fn-id r))
                                  (= id (migration/derived-id :callback-envelope-lookup dispatch scope target))
                                  (locals id) (not (contains? prior id))
                                  (= [(str id) ["keyword" "storage-query"] ["uuid" (str query)] nil]
                                     (one (filter #(= (str id) (first %)) (get-in decl [:constraint 2]))))))
                     [id port]))]
    (prove! (and (= :checked (:status a)) (= route owner) (callback/packed? decl)
                 (= #{[[trace []] [request]]} (sites :request))
                 (= "storage-query" (get-in idx [:fields query :name]))
                 (= 8 (count ports) (count claims) (count (set (map first claims))))
                 (= (set (vals by-address)) (set (map second claims)))))
    [{:changes [{:member {:fn-id input :slot-id query :position 4 :id (ids/fn-slot-id input query)}
                 :rows ports}]
      :claims {dispatch (into {} claims)}
      :callers [(ids/fn-id "app.mcp" :_mcp-exec-run-traced)]}]))


(defn replay
  [source plan history original trusted domains]
  (package/verify-with-packages
    domains
    #(mounted/replay source plan history original trusted
                     {:operations {trace true} :labels [:storage-query :request] :observe-at proposal
                      :partitions (fn [id context]
                                    (when (= route id)
                                      (let [parts (scopes/partitions context id)]
                                        (prove! (seq parts))
                                        parts)))
                      :version-kind :mcp-trace-query})))
