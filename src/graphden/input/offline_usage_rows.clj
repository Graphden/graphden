(ns graphden.input.offline-usage-rows
  "Recover the two public identifiers and the callback item of the usage table."
  (:require
    [clojure.set :as set]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-reader-paths :refer [one project prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private secret (partial ids/fn-id "app.secrets"))
(def owner (secret :_find-fn-usages-rows))
(def ^:private row (secret :_find-fn-usages-row))
(def ^:private parent-query (secret :_find-fn-usages-parent-owners))
(def ^:private filters {(secret :_find-fn-usages-as-binding) 4 (secret :_find-fn-usages-as-list-item) 8})
(def ^:private target-port (ids/slot-id (ids/fn-id "web.crud" :_ref-owner-eq?) :target-fn-id))


(defn- observed
  [graph]
  (let [readers #(routes/usage-readers graph owner %)
        direct (readers [:fn-id :target-fn-id])
        target (readers [:target-fn-id])]
    (prove! (and (= [:target-fn-id :fn-id] (:names (surface/surface-names owner graph)))
                 (= 4 (count direct)) (= 240 (count target))
                 (every? #(and (= parent-query (:fn-id %)) (= :fn-id (:name %))) direct)
                 (= target (readers [:target-fn-id :fn-id]))
                 (= (set/union direct target) (readers [:fn-id]))))
    [direct target (:readers (routes/supplied-reader-ownership graph row :item))]))


(defn- address
  [uses reader]
  (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]]))


(defn- filter-paths
  [{:keys [graph list-paths target]} readers]
  (let [location (partial address @list-paths)
        sites (set (map location readers))
        callee #(get-in target [:by-id (peek %) :ref-fn-id])
        paths (set (for [[via _] sites
                         n (range 1 (count via))
                         :let [prefix (subvec via 0 n)]
                         :when (filters (callee prefix))]
                     prefix))
        local (into {} (for [id (keys filters)]
                         [id (mapv location (:readers (routes/supplied-reader-ownership graph id :target-fn-id)))]))
        expanded (for [path paths [suffix port] (local (callee path))] [(into path suffix) port])]
    (prove! (and (= filters (frequencies (map callee paths)))
                 (= (count readers) (count expanded) (count sites)) (= sites (set expanded))))
    paths))


(defn- member
  [input slot position]
  {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position position})


(defn- additions
  [{:keys [list-paths target stock] :as ctx} {:keys [input] :as base} stamp [direct readers items]]
  (let [location (partial address @list-paths)
        field (one (set (map :slot-id direct)))
        callback-input (get-in target [:fns row :input-type-fn-id])
        item (:slot-id (one (filter #(empty? (:uses %)) items)))
        links (filterv #(and (= "projection" (:expression-kind %)) (not (get-in target [:by-id (:id %)])))
                       (get-in stock [:bindings row]))
        members [(member input target-port 4) (member input field 5)]
        fallback {:id (migration/derived-id :usage-target-default owner target-port) :fn-id owner
                  :scope-path [] :target-path [target-port] :value-present false
                  :projection-path [field] :projection-scope-path []}
        routes (into [fallback] (concat (map #(project owner field (location %)) (sort-by :uses direct))
                                        (map #(project owner target-port [% [target-port]]) (sort (filter-paths ctx readers)))))]
    (prove! (and (= 2 (count links)) (= 3 (count items))
                 (every? #(= [item] (:projection-path %)) links)
                 (= (set (map location (filter #(seq (:uses %)) items))) (set (map (juxt :scope-path :target-path) links)))))
    [{:input callback-input :owner row :routes links :events [stamp] :adapter-stamps (zipmap (map :id links) (repeat stamp))}
     (-> base
         (update :members into members)
         (update :routes into routes)
         (update :births merge {field stamp target-port stamp})
         (update :adapter-stamps merge (zipmap (map :id routes) (repeat stamp))))]))


(defn frames
  "The row was stored before its parent existed. Activate its new reads
   only at that parent's actual birth, after verifying every later cut."
  [{:keys [root graph target timeline histories installed original projected member-events origins] :as ctx} base closure]
  (when (and base closure (closure row)
             (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [owner row]))
    (try
      (let [parent (one (get-in graph [:fn-map row :parent-ids]))
            stamp (revisions/single-root-event root (get-in histories [:fn parent]))
            _ (prove! (and (closure parent) stamp))
            cuts (subseq (revisions/closure-cuts ctx closure) >= (:created-at stamp))
            samples (observed graph)
            _ (prove! (and (= (:created-at stamp) (first cuts))
                           (every? #(= samples (observed ((:graph @timeline) %))) cuts)))
            result (additions ctx base stamp samples)]
        (when (and (not-any? #(member-events (:id %)) (mapcat :members result))
                   (every? (fn [{:keys [fn-id scope-path target-path id]}]
                             (not (or (projected id) (get-in target [:by-id id]) (origins [[fn-id scope-path] target-path]))))
                           (mapcat :routes result)))
          result))
      (catch clojure.lang.ExceptionInfo error
        (when-not (#{:graphden.input.offline-reader-paths/unsupported ::routes/unsupported} (:type (ex-data error)))
          (throw error))))))
