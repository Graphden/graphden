(ns graphden.input.offline-mcp-upsert
  "Restore the shared request of the guarded branch write and both responses."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.mcp-upsert-guard :as guard]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private tool (ids/fn-id "app.mcp" :_mcp-tool-upsert))
(def ^:private responses (mapv (partial ids/fn-id "app.mcp") [:_mcp-err-sync-rejected :_mcp-tool-upsert-ok]))


(defn- current-ref
  [{:keys [root projected target]} id]
  (let [events (projected id)
        last-row (last (sort-by :created-at events))
        fields [:fn-id :scope-path :target-path :ref-fn-id]]
    (paths/prove! (and (= (count events) (count (set (map :created-at events))))
                       (every? #(revisions/single-root-event root [%]) events)
                       (= "ref" (:expression-kind last-row))
                       (= (mapv last-row fields) (mapv (get-in target [:by-id id]) fields))))
    last-row))


(defn- response
  [{:keys [target origins histories projected root] :as ctx} issues owner]
  (let [issue (paths/one (filter #(= owner (get-in target [:by-id (:id %) :fn-id])) issues))
        id (:id issue)
        writer (get-in target [:by-id id])
        parent (paths/one (get-in target [:fns owner :parent-ids]))
        port (:target-path writer)
        label (paths/one (filter #(and (= port (:target-path %)) (:public-root %)) (get-in target [:bindings parent])))
        via (:scope-path label)
        history (sort-by :created-at (get-in histories [:binding id]))]
    (paths/prove! (and (= :cross-reference-input (:code issue)) (= [] (:scope-path writer))
                       (= id (origins [[owner []] port])) (not (origins [[owner via] port]))
                       (seq via) (nil? (:expression-kind label))
                       (revisions/single-root-event root (projected (:id label)))
                       (seq history) (every? #(and (= [owner id] [(:fn-id %) (:binding-id %)])
                                                   (revisions/historical-event root [%])) history)
                       (migration/same-edn? (mapv #(migration/path-binding {} % true) history)
                                            (vec (sort-by :created-at (projected id))))))
    {:issue issue :writer writer :via via :current (current-ref ctx id)
     :label (first (projected (:id label)))}))


(defn- moved-response
  [stamp {:keys [writer via current]}]
  (paths/prove! (pos? (compare (:created-at stamp) (:created-at current))))
  {:owner (:fn-id writer) :edits {(:id writer) {:scope-path via}}
   :transition (ordinary/projection-version stamp (assoc (dissoc writer :author-id :author-label) :scope-path via))})


(defn- request-port
  "Choose the first declared request on this path. Compilation must prove
   the complete chain from the physical reader to the tool argument."
  [target [via _]]
  (some (fn [n]
          (let [callee (get-in target [:by-id (nth via (dec n)) :ref-fn-id])
                input (get-in target [:fns callee :input-type-fn-id])
                ports (filter #(= "request" (get-in target [:fields (:slot-id %) :name]))
                              (get-in target [:members input]))]
            (when (seq ports) [(subvec via 0 n) [(:slot-id (paths/one ports))]])))
        (range 1 (inc (count via)))))


(defn- tool-frame
  [{:keys [target origins projected]} stamp sites addresses]
  (let [input (get-in target [:fns tool :input-type-fn-id])
        request (migration/derived-id :json-request-field (ids/fn-id "web.crud" :parse-json-body))
        default (paths/one (distinct (keep #(when (= :default (:name %)) (:slot-id %)) sites)))
        fields [request default]
        members (get-in target [:members input])
        ports (mapv (fn [site address]
                      (if (= :request (:name site))
                        [request (request-port target address)]
                        [default address])) sites addresses)]
    (paths/prove! (and input (= ["request" "default"] (mapv #(get-in target [:fields % :name]) fields))
                       (= [0] (mapv :position members)) (not-any? (set fields) (map :slot-id members))
                       (every? (fn [[_ [via port]]] (and (seq via) (not (origins [[tool via] port])))) ports)))
    (let [rows (mapv (fn [[field port]] (paths/project tool field port)) (sort (distinct ports)))]
      (paths/prove! (not-any? #(projected (:id %)) rows))
      {:owner tool :input input :events [stamp] :routes rows
       :adapter-stamps (zipmap (map :id rows) (repeat stamp))
       :members (mapv (fn [k pos] {:id (ids/fn-slot-id input k) :fn-id input :slot-id k :position pos}) fields [1 2])})))


(defn- verify!
  [analysis lists sites]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        fields (get-in analysis [:public-input :root :fields])]
    (paths/prove! (and (= :checked (:status analysis))
                       (= [:request :default] (mapv :name fields))
                       (not (:required (second fields)))
                       (= 3 (count (::guard/required analysis)))
                       (= (set (map first (keys (::guard/required analysis))))
                          (set (map first (keys (::guard/decoded-vectors analysis)))))
                       (every? #(= (paths/terminal links lists tool %)
                                   (get-in analysis [:public-input :routes [(:name %)] :address])) sites)))))


(defn- resolver-events
  "The branch reader inherits both lookup paths. Earlier snapshots can
   have the response writers but no UUID-producing resolver yet."
  [{:keys [target projected root]}]
  (let [branch (ids/fn-id "app.mcp" :_mcp-upsert-target-branch)
        resolver (ids/fn-id "app.branches" :resolve-branch-ref)
        bindings (get-in target [:bindings resolver])
        events (mapv #(revisions/single-root-event root (projected (:id %))) bindings)]
    (paths/prove! (and (= [resolver] (get-in target [:fns branch :parent-ids]))
                       (every? some? events)
                       (= #{"value" "default"}
                          (into #{} (keep #(when (= "ref" (:expression-kind %))
                                             (get-in target [:fields (first (:target-path %)) :name]))) events))))
    events))


(defn- proposal
  [{:keys [graph target timeline list-paths] :as ctx} issues {:keys [add-frame analyze]}]
  (let [arms (mapv #(response ctx issues %) responses)
        protected (ids/fn-id "app.mcp" :_mcp-err-platform-protected)
        message (paths/one (filter #(= "ref" (:expression-kind %)) (get-in target [:bindings protected])))
        via (into {(:id message) (:scope-path message)} (map #(vector (get-in % [:writer :id]) (:via %))) arms)
        lists (apply dissoc @list-paths (mapcat val via))
        expand (fn [uses] (mapcat #(conj (get via % []) %) uses))
        sites (mapv #(update % :uses expand) (concat (:readers (routes/supplied-reader-ownership graph tool :request))
                                                     (routes/captured-readers graph tool :default)))
        addresses (mapv (fn [s] (let [[[_ path] port] (paths/terminal {} lists tool s)] [path port])) sites)
        edges (set (mapcat first addresses))]
    (paths/prove! (and (every? (:reader-isolated? @timeline) (conj responses tool protected))
                       (= [:request :default] (mapv :ext-name (surface/public-free-entries tool graph)))
                       (seq (:scope-path message)) (every? edges (keys via))))
    (let [events (concat (resolver-events ctx) (map :label arms) (map #(current-ref ctx %) edges))
          stamp (last (sort-by (juxt :created-at :id) events))
          frames (conj (mapv #(moved-response stamp %) arms) (tool-frame ctx stamp sites addresses))]
      (verify! (analyze (reduce add-frame target frames) tool) lists sites)
      [frames (mapv :issue arms)])))


(defn installed
  "Check the write in the original guarded tool, where the branch is tested."
  [{:keys [target] :as ctx} plan {:keys [install] :as ops}]
  (if-let [[frames lifted] (try (proposal ctx (:exceptions plan) ops)
                                (catch clojure.lang.ExceptionInfo e
                                  (when-not (= ::paths/unsupported (:type (ex-data e))) (throw e))))]
    (install target plan frames lifted)
    plan))
