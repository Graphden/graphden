(ns graphden.input.stored-route-scopes
  "Locate independently bounded occurrences in the stored route graph."
  (:require
    [graphden.input.callback-map :as callback-map]
    [graphden.input.context :as context]
    [graphden.input.list-constructor :as constructor]
    [graphden.input.package-identity :as package]
    [graphden.input.rows :as input-rows]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(def ^:private by-id (ids/fn-id "app.routes" :entity-by-id))
(def ^:private merged-methods (ids/fn-id "app.routes" :_entity-by-id-methods))
(def ^:private list-id (ids/fn-id "core.collections" :list))
(def ^:private merge-id (ids/fn-id "core.collections" :merge))


(def ^:private method-ids
  (mapv #(ids/fn-id "app.routes" %) [:entity-identity :entity-update :entity-delete]))


(defn- crud-partitions
  [ctx owner]
  (when (and (= by-id owner) (every? owned/owned-fn-id? (into [owner merged-methods] method-ids)))
    (try
      (context/call-with-types
        ctx
        (fn []
          (let [by-owner (group-by :fn-id (vals (:bindings ctx)))
                {route-binding :constructor-binding [path method-entries & more] :operands}
                (constructor/bound-operands ctx by-owner owner list-id (ids/slot-id list-id :items))
                {merge-binding :constructor-binding items :operands}
                (constructor/bound-operands ctx by-owner merged-methods merge-id (ids/slot-id merge-id :maps))]
            (when (and (empty? more) (= ["value" true "/:type/:id"]
                                        ((juxt :expression-kind :value-present :value) path))
                       (= ["ref" merged-methods] ((juxt :expression-kind :ref-fn-id) method-entries))
                       (= method-ids (mapv :ref-fn-id items))
                       (every? #(= "ref" (:expression-kind %)) items))
              (into #{} (map (fn [item] [route-binding (:id method-entries) merge-binding (:id item)])) items)))))
      (catch clojure.lang.ExceptionInfo error
        (when-not (contains? #{"input" "types"} (some-> error ex-data :type namespace))
          (throw error))))))


(def ^:private mcp-route (ids/fn-id "app.mcp" :mcp-route))
(def ^:private mcp-dispatch (ids/fn-id "app.mcp" :_mcp-dispatch))
(def ^:private mcp-here (ids/fn-id "app.mcp" :_mcp-dispatch-here))
(def ^:private mcp-tools (ids/fn-id "app.mcp" :_mcp-tools-call))
(def ^:private mcp-execute (ids/fn-id "app.mcp" :_mcp-tool-execute))
(def ^:private mcp-result (ids/fn-id "app.mcp" :_mcp-exec-result))
(def ^:private mcp-traced (ids/fn-id "app.mcp" :_mcp-exec-run-traced))
(def ^:private mcp-run (ids/fn-id "app.mcp" :_mcp-exec-run))
(def ^:private dissoc-id (ids/fn-id "core.collections" :dissoc))
(def ^:private traced-result-map #uuid "c079f3a9-7308-59bf-b1fd-b33964f70792")
(def ^:private cond-id (ids/fn-id "core.logic" :cond))
(def ^:private clauses (ids/slot-id cond-id :clauses))


(def ^:private tool-order
  (mapv (partial ids/fn-id "app.mcp")
        [:_mcp-tool-list-namespaces :_mcp-tool-search-fns :_mcp-tool-read-fn :_mcp-tool-describe-fn
         :_mcp-tool-execute :_mcp-tool-create-branch :_mcp-tool-upsert :_mcp-tool-configure-input
         :_mcp-tool-run-tests :_mcp-tool-list-branches :_mcp-tool-diff-branch :_mcp-tool-not-found]))


(def ^:private archived-tools
  (filterv #(not= % (ids/fn-id "app.mcp" :_mcp-tool-configure-input)) tool-order))


(defn- call-path
  [{:keys [fields fns]} by-owner known? owner steps]
  (let [reference (fn [from field {:keys [target parent]}]
                    (let [[row & others]
                          (filter (fn [{:keys [target-path]}]
                                    (and (= 1 (count target-path))
                                         (= field (get-in fields [(first target-path) :name]))))
                                  (map #(update % :target-path input-rows/uuid-path) (by-owner from)))
                          to (:ref-fn-id row)
                          slot (first (:target-path row))
                          ;; The archive retains the writer ID when its inherited field moves.
                          historical-slot (when (and (= mcp-traced from) (= dissoc-id parent)
                                                     (= traced-result-map slot))
                                            (ids/slot-id dissoc-id :map))]
                      (when (and row (empty? others) (known? to)
                                 (or (= (:id row) (ids/binding-id from slot))
                                     (and historical-slot (= (:id row) (ids/binding-id from historical-slot))))
                                 (= "ref" (:expression-kind row)) (false? (:value-present row))
                                 (not-any? some? (map row [:type-override-fn-id :resolver-fn-id :required :terminal]))
                                 (if target (= target to) (= [parent] (get-in fns [to :parent-ids]))))
                        row)))]
    (loop [from owner path [] [[field expected] & tail] steps]
      (if field
        (when-let [{:keys [id ref-fn-id]} (reference from field expected)]
          (recur ref-fn-id (conj path id) tail))
        path))))


(def ^:private entity-processes
  (into {} (for [action ["create" "update"]]
             [(ids/fn-id "web.crud" (keyword (str "process-" action "-entity")))
              (ids/fn-id "web.crud" (keyword (str "_" action "-validation")))])))


(def ^:private action-handlers
  (into {} (for [action ["create" "update"]]
             [(ids/fn-id "web.crud" (keyword (str action "-entity-handler")))
              (ids/fn-id "web.crud" (keyword (str "process-" action "-entity")))])))


(defn validation-partitions
  "Analyze a stored validation and the remaining request independently.
   Only the original direct validation edge may start a second walk."
  [ctx owner]
  (let [process (get action-handlers owner owner)]
    (when-let [validation (entity-processes process)]
      (when (package/known? owner)
        (let [local (filter #(and (or (= owner (:fn-id %)) (= process (:fn-id %)))
                                  (empty? (:scope-path %))) (vals (:bindings ctx)))
              steps (cond-> []
                      (not= owner process) (conj ["result" {:target process}])
                      true (conj ["validation" {:target validation}]))]
          (when-let [path (call-path ctx (group-by :fn-id local) package/known? owner steps)]
            #{path}))))))


(defn- run-partitions
  [ctx by-owner known? execute-scope]
  (let [head (call-path ctx by-owner known? mcp-execute
                        [["text" {:parent (ids/fn-id "core.system" :to-json-string)}]
                         ["data" {:target mcp-result}]])
        inline (call-path ctx by-owner known? mcp-result [["else" {:target mcp-run}]])
        traced (call-path ctx by-owner known? mcp-result [["then" {:target mcp-traced}]])
        result (call-path ctx by-owner known? mcp-traced
                          [["map" {:parent dissoc-id}]
                           ["map" {:target mcp-run}]])
        trace (call-path ctx by-owner known? mcp-traced
                         [["value" {:target (ids/fn-id "app.mcp" :_mcp-exec-trace-rows)}]
                          ["id" {:target (ids/fn-id "app.mcp" :_mcp-exec-execution-id)}]
                          ["string" {:parent (ids/fn-id "core.collections" :get)}]
                          ["coll" {:target mcp-run}]])]
    (when (every? some? [head inline traced result trace])
      (let [root (into execute-scope head)
            traced (into root traced)]
        [(into root inline) (into traced result) (into traced trace)]))))


(defn- handler-path
  [{:keys [scope-path id]}]
  ;; PostgreSQL JSON paths contain strings. Scope analysis uses UUID keys.
  (conj (input-rows/uuid-path scope-path) id))


(defn- mcp-paths
  [{:keys [bindings fns] :as ctx} known? direct?]
  (let [handler (ids/binding-id mcp-route (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler))
        row (bindings handler)
        [entry & others] (callback-map/entries (fns mcp-dispatch))]
    (when (and (every? known? (into [mcp-route mcp-dispatch mcp-here mcp-tools] archived-tools))
               (or direct? (= [handler mcp-route mcp-dispatch "ref"] (mapv row [:id :fn-id :ref-fn-id :expression-kind])))
               (empty? others) (= [handler mcp-route] (vec (take 2 entry))))
      (context/call-with-types
        ctx
        (fn []
          (let [by-owner (group-by :fn-id (filter #(empty? (:scope-path %)) (vals bindings)))
                stage #(constructor/bound-operands ctx by-owner % cond-id clauses)
                branch (fn [from to]
                         (let [{:keys [constructor-binding operands]} (stage from)
                               [edge & repeats] (filter #(= to (:ref-fn-id %)) operands)]
                           (when (and constructor-binding edge (empty? repeats) (= "ref" (:expression-kind edge)))
                             [constructor-binding (:id edge)])))
                here (branch mcp-dispatch mcp-here)
                tools (branch mcp-here mcp-tools)
                {builder :constructor-binding operands :operands} (stage mcp-tools)
                branches (mapv second (partition 2 operands))
                targets (mapv :ref-fn-id branches)]
            (when (and here tools builder (= (* 2 (count targets)) (count operands))
                       (or (= targets archived-tools) (and (not direct?) (= targets tool-order) (every? known? targets)))
                       (every? #(= "ref" (:expression-kind %)) branches))
              (let [here-path (if direct? (vec here) (into (handler-path row) here))
                    tools-path (into here-path tools)
                    tool-paths (into {} (map #(vector (:ref-fn-id %) (conj tools-path builder (:id %)))) branches)]
                (when-let [runs (run-partitions ctx by-owner known? (tool-paths mcp-execute))]
                  (into #{here-path tools-path} (concat (vals tool-paths) runs)))))))))))


(defn mcp-partitions
  "Match the exact MCP route and run branches against boot ownership or the archived source set."
  [ctx known?]
  (mcp-paths ctx known? false))


(def ^:private single-command (ids/fn-id "app.inheritance" :_inheritance-wire-single))


(def ^:private command-roots
  (into #{(ids/fn-id "app.editor" :_inheritance-intent-command)
          (ids/fn-id "app.editor" :_inheritance-intent-preview)
          (ids/fn-id "app.inheritance" :_inheritance-preview)}
        (concat (map #(ids/fn-id "app.routes" %) [:api-inheritance-preview :api-inheritance-apply])
                (map #(ids/fn-id "app.inheritance" %) [:parse-inheritance-command :_inheritance-command :_inheritance-apply
                                                       :_inheritance-preview-handler :_inheritance-apply-handler]))))


(defn command-partitions
  "The single-command parser occurs once directly and six times as the
   batch mapper. Preserve the normal bound for each occurrence and for
   the containing command. A changed graph cannot add more partitions."
  [{:keys [fns bindings]} owner]
  (when (and (command-roots owner)
             (= ["body"] (get-in fns [single-command :lambda-params])))
    (let [rows (group-by :fn-id (filter #(= "ref" (:expression-kind %)) (vals bindings)))
          budget (volatile! 4096)
          found (volatile! #{})]
      (letfn [(visit
                [id path seen]
                (when (and (not (seen id)) (<= (count path) 64) (<= (count @found) 7) (pos? (vswap! budget dec)))
                  (if (= single-command id)
                    (vswap! found conj path)
                    (let [seen (conj seen id)]
                      (doseq [parent (get-in fns [id :parent-ids])] (visit parent path seen))
                      (doseq [row (rows id)]
                        (visit (:ref-fn-id row) (conj (into path (input-rows/uuid-path (:scope-path row))) (:id row)) seen))))))]
        (visit owner [] #{})
        (when (and (pos? @budget) (= 7 (count @found))) @found)))))


(def ^:private secret (partial ids/fn-id "app.secrets"))
(def ^:private secret-data (secret :_delete-secret-data))
(def ^:private secret-handler (secret :delete-secret-handler))
(def ^:private secret-route (ids/fn-id "app.routes" :api-secret-delete))


(def ^:private usage-roots (set (map secret [:_find-fn-usages-rows :find-fn-usages :_delete-secret-usages])))


(defn- reference-index
  [{:keys [bindings fns]}]
  (let [refs (filter #(= "ref" (:expression-kind %)) (vals bindings))
        rows (group-by :fn-id refs)
        parents (reduce (fn [m {:keys [fn-id ref-fn-id]}] (update m ref-fn-id (fnil conj #{}) fn-id))
                        (reduce-kv (fn [m id f] (reduce #(update %1 %2 (fnil conj #{}) id) m (:parent-ids f))) {} fns)
                        refs)]
    {:rows rows :parents parents}))


(defn- indexed-partitions
  "Bound the reverse walk and require the complete expected occurrence counts."
  [{:keys [bindings fns]} {:keys [rows parents]} owner expected]
  (let [relevant (loop [todo (vec (keys expected)) seen #{}]
                   (if-let [id (peek todo)]
                     (recur (into (pop todo) (remove seen) (parents id)) (conj seen id))
                     seen))
        budget (volatile! 512)
        found (volatile! {})]
    (letfn [(visit
              [id path seen]
              (when (and (relevant id) (pos? (vswap! budget dec)))
                (if (or (seen id) (> (count path) 64))
                  (vreset! budget 0)
                  (let [seen (conj seen id)]
                    (when (expected id) (vswap! found assoc path id))
                    (doseq [parent (get-in fns [id :parent-ids])] (visit parent path seen))
                    (doseq [row (rows id)]
                      (visit (:ref-fn-id row) (conj (into path (input-rows/uuid-path (:scope-path row))) (:id row)) seen))))))]
      (visit owner [] #{})
      (when (and (pos? @budget) (= expected (frequencies (vals @found)))
                 (every? (fn [[path id]] (= id (get-in bindings [(peek path) :ref-fn-id]))) @found))
        (set (keys @found))))))


(defn- exact-partitions
  [ctx owner expected]
  (indexed-partitions ctx (reference-index ctx) owner expected))


(def ^:private view-save-roots
  (set (map #(ids/fn-id "app.views" %)
            [:parse-view-command :_view-save-command :_view-save-result :api-view-save-handler :api-view-save])))


(defn view-save-partitions
  "Keep the namespace check and the remaining command validations independently
   bounded. Require the same single occurrence through every stored caller."
  [ctx owner]
  (when (and (view-save-roots owner) (package/known? owner))
    (let [check (ids/fn-id "app.views" :_vc-command-namespace-id)]
      (when (package/known? check)
        (exact-partitions ctx owner {check 1})))))


(def ^:private delete-process (ids/fn-id "web.crud" :process-delete-entity))
(def ^:private reference-total (ids/fn-id "web.crud" :_delete-fn-refs-total))


(defn deletion-partitions
  "Direct calls have no HTTP callback envelope. Bound the five independent
   reference counts without changing the limit within any occurrence."
  [ctx owner]
  (when (and (#{delete-process (ids/fn-id "web.crud" :delete-entity-handler)} owner) (package/known? owner) (package/known? reference-total))
    (exact-partitions ctx owner {reference-total 5})))


(def ^:private cleanup-paths
  (let [lookup {(secret :_find-fn-usages-li-bindings) 4}
        cleanup (assoc lookup (secret :_delete-secret-apply) 1
                       (secret :_delete-secret-apply-do-storage-cleanup) 1)]
    (merge (zipmap usage-roots (repeat lookup))
           (zipmap [secret-data secret-handler secret-route] (repeat cleanup)))))


(defn cleanup-partitions
  "Bound each reverse list lookup and each cleanup phase independently.
   Only follow paths to these three declarations, including inherited uses."
  [ctx owner]
  (when-let [expected (cleanup-paths owner)]
    (exact-partitions ctx owner expected)))


(defn- owned-cleanup-partitions
  [ctx owner]
  (when (or (and (usage-roots owner) (every? package/known? [owner (secret :_find-fn-usages-li-bindings)]))
            (and (#{secret-data secret-handler secret-route} owner)
                 (every? owned/owned-fn-id? [owner secret-data (secret :_find-fn-usages-li-bindings)
                                             (secret :_delete-secret-apply) (secret :_delete-secret-apply-do-storage-cleanup)])))
    (cleanup-partitions ctx owner)))


(def ^:private filters
  (mapv #(ids/fn-id "app.marketplace" %) [:_mkf-by-tag :_mkf-by-category :_mkf-by-mine]))


(defn filter-partitions
  "Each optional filter takes the prior stage either directly or through
   the filtered arm. The search predicate has four occurrences and
   the tag predicate has two. Bound each occurrence independently. Missing or divergent edges cannot authorize extra walks."
  [{:keys [bindings fns]} owner]
  (let [choice (ids/fn-id "core.logic" :if)
        filter-id (ids/fn-id "core.hof" :filter)
        edge (fn [id parent field]
               (let [slot (ids/slot-id parent field)
                     key (ids/binding-id id slot)
                     row (bindings key)]
                 (when (and row (= [parent] (get-in fns [id :parent-ids]))
                            (= [id key "ref" [] [slot]]
                               (mapv row [:fn-id :id :expression-kind :scope-path :target-path]))
                            (uuid? (:ref-fn-id row)))
                   row)))
        start (edge owner filter-id :coll)
        stages (cond
                 (= (first filters) (:ref-fn-id start)) filters
                 (and (= (second filters) (:ref-fn-id start))
                      (= (ids/fn-id "app.marketplace" :_mkf-tag?) (:ref-fn-id (edge owner filter-id :pred))))
                 (subvec filters 1))]
    (when stages
      (reduce (fn [paths [stage prior]]
                (let [direct (edge stage choice :then)
                      arm (edge stage choice :else)
                      nested (when arm (edge (:ref-fn-id arm) filter-id :coll))]
                  (if (= prior (:ref-fn-id direct) (:ref-fn-id nested))
                    (into #{} (mapcat #(vector (conj % (:id direct)) (conj % (:id arm) (:id nested)))) paths)
                    (reduced nil))))
              #{[(:id start)]} (partition 2 1 stages)))))


(defn verified-filter-partitions
  "Only independently identified package stages may split a filter walk."
  [ctx owner]
  (when (and (= [(ids/fn-id "core.hof" :filter)] (get-in ctx [:fns owner :parent-ids]))
             (every? package/known? (cons owner filters)))
    (filter-partitions ctx owner)))


(def ^:private market (partial ids/fn-id "app.marketplace"))


(def ^:private market-paths
  (let [query (market :_mkf-by-q)
        public-query (market :_sf-by-q)
        item-rows {(market :_mki-rows) 29}
        item (assoc item-rows (market :marketplace-item-root) 1)]
    ;; A standalone view starts at the same subtree as its route.
    ;; Only count the item-root edge when the caller traverses it.
    (into {(market :api-marketplace-index) {query 4}
           (market :marketplace-listing) {query 4}
           (market :partial-marketplace) {query 8}
           (market :marketplace-root) {query 8}
           (market :marketplace-item-root) item-rows
           (market :marketplace-item-html) item
           (market :storefront-listing) {public-query 4}
           (market :storefront-body) {public-query 8}}
          (map #(vector (market %) item))
          [:partial-marketplace-item :api-marketplace-install :api-marketplace-apply
           :api-marketplace-review :api-marketplace-review-delete :api-marketplace-listing])))


(defn- fragment-paths
  [bindings paths]
  (for [[prefix suffixes]
        (group-by first (for [path paths n (range 1 (count path))]
                          [(subvec path 0 n) (subvec path n)]))
        :let [owner (get-in bindings [(peek prefix) :ref-fn-id])]
        :when owner]
    [owner (into {} (map (fn [[_ path]] [path (get-in bindings [(peek path) :ref-fn-id])])) suffixes)]))


(defn installed-fragments
  "Derive standalone bounds only from complete, verified installed routes.
   Every occurrence of a fragment must agree on every remaining edge."
  [{:keys [bindings] :as graph}]
  (when (seq graph)
    (let [index (reference-index graph)
          roots (cond-> (merge market-paths cleanup-paths)
                  (= ["body"] (get-in graph [:fns single-command :lambda-params]))
                  (into (zipmap command-roots (repeat {single-command 7}))))
          fragments (mapcat (fn [[root expected]]
                              (fragment-paths bindings (indexed-partitions graph index root expected))) roots)]
      (into {} (keep (fn [[owner entries]]
                       (let [paths (map second entries)]
                         (when (and (not (roots owner)) (apply = paths))
                           [owner (first paths)]))))
            (group-by first fragments)))))


(defn fragment-partitions
  "Check the live closure against the independently installed path set."
  [ctx owner installed]
  (when-let [expected (get installed owner)]
    (when (and (seq expected) (every? package/known? (cons owner (vals expected)))
               (every? (fn [[path target]] (= target (get-in ctx [:bindings (peek path) :ref-fn-id]))) expected))
      (let [paths (exact-partitions ctx owner (frequencies (vals expected)))]
        (when (= paths (set (keys expected))) paths)))))


(defn- market-partitions
  [ctx owner]
  (when-let [expected (market-paths owner)]
    (when (every? package/known? (cons owner (keys expected)))
      (exact-partitions ctx owner expected))))


(defn partitions
  "Keep the normal analysis bound for each authenticated method or tool occurrence."
  [ctx owner]
  (if (#{mcp-route mcp-dispatch} owner)
    (try
      (mcp-paths ctx package/known? (= owner mcp-dispatch))
      (catch clojure.lang.ExceptionInfo error
        (when-not (contains? #{"input" "types"} (some-> error ex-data :type namespace))
          (throw error))))
    (or (validation-partitions ctx owner)
        (crud-partitions ctx owner)
        (when (and (command-roots owner) (package/known? owner) (package/known? single-command))
          (command-partitions ctx owner))
        (view-save-partitions ctx owner)
        (deletion-partitions ctx owner)
        (owned-cleanup-partitions ctx owner)
        (verified-filter-partitions ctx owner)
        (market-partitions ctx owner))))
