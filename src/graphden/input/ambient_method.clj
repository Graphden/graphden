(ns graphden.input.ambient-method
  "Versioned ownership of request reads captured by a nullary stored route."
  (:require
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]))


(def ^:private tag "graphden.input/ambient-ring-method/1")
(def method-port (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler))


(def ^:private application-methods
  {(ids/fn-id "app.routes" :layout-api)
   [(ids/fn-id "app.layout" :_layout-api-handler)
    (ids/fn-id "app.layout" :_layout-read-json-body)]})


(def request-keys #{:request-method :uri :query-string :headers :body :async-channel})
(def ^:private primitive-rows (into {} (map (juxt :id identity)) (ids/boot-primitive-records)))


(defn constraint
  [allocation scope handler decoder port paths factory-hash]
  [tag (str allocation) (mapv str scope) (str handler) (str decoder) (str port)
   (mapv #(mapv str %) (sort paths)) factory-hash])


(defn- canonical-id
  [s]
  (when (string? s)
    (let [id (parse-uuid s)]
      (when (= s (str id)) id))))


(defn- path
  [s]
  (when (and (vector? s) (seq s))
    (let [ids (mapv canonical-id s)]
      (when (every? uuid? ids) ids))))


(defn receipt
  [{owner :id data :constraint}]
  (when (and (vector? data) (= 8 (count data)) (= tag (first data)))
    (let [[_ allocation scope handler decoder field paths factory-hash] data
          id (canonical-id allocation) handler (canonical-id handler)
          decoder (canonical-id decoder) field (canonical-id field)
          scope (path scope) reads (when (vector? paths) (mapv path paths))]
      (when (and (uuid? owner) (= id (ids/binding-id owner method-port))
                 (= [handler decoder] (get application-methods owner)) field (= field (ids/slot-id decoder :request))
                 (string? factory-hash) (re-matches #"[0-9a-f]{64}" factory-hash) scope (seq reads) (every? some? reads) (= (count reads) (count (set reads))))
        {:owner owner :allocation id :scope scope :handler handler :decoder decoder :field field :reads (set reads) :factory-hash factory-hash}))))


(defn factory-hash
  "Pin the authorized detached method and its middleware's executable data.
   An authorized primitive identity denotes the shipped primitive row."
  [{:keys [fns fields members bindings]} owner]
  (let [columns (fn [field-keys rows] (map #(select-keys % field-keys) rows))
        canonical-fn (fn [{:keys [id] :as row}]
                       (if (= {:id id} row) (get primitive-rows id row) row))]
    (migration/fingerprint
      {:fn (columns [:id :name :namespace-id :parent-ids :input-type-fn-id :base-fn-id :return-type-fn-id
                     :element-fn-id :expects-effects :constraint :lambda-params :org-id]
                    (map canonical-fn (vals (update fns owner dissoc :constraint))))
       :slot (columns [:id :name :type-fn-id :required :source-slot-id :org-id] (vals fields))
       :fn-slot (columns [:id :fn-id :slot-id :position :input-default :org-id] (mapcat val members))
       :input-binding (columns [:id :fn-id :scope-path :target-path :expression-kind :value :value-present :ref-fn-id
                                :projection-path :projection-scope-path :resolver-fn-id :type-override-fn-id
                                :required :terminal :public-name :public-root :org-id] (vals bindings))})))


(defn public-labels
  "Index nested public names added by the final package admission pass."
  [bindings]
  (group-by :fn-id (filter #(and (:public-root %) (:public-name %) (nil? (:expression-kind %))) bindings)))


(defn stored-factory-hash
  "Bind the complete stored middleware including its own public labels.
   Distinguish this proof from a package seal made before label admission."
  [view owner]
  (migration/fingerprint {:stored-factory [{:id owner :value (factory-hash view owner)}]}))


(defn matches-factory?
  "Check nested root labels against the installed package independently of
   the earlier executable seal. A label on the method itself, a projection
   or any other executable change still participates in the method seal."
  [{:keys [fns bindings] :as view} owner seal installed]
  (let [expected (mapcat #(get installed %) (remove #{owner} (keys fns)))
        actual (mapcat val (dissoc (public-labels (vals bindings)) owner))
        digest #(migration/fingerprint {:input-binding %})]
    (or (and (= (count actual) (count expected))
             (= (digest actual) (digest expected))
             (= seal (factory-hash (update view :bindings #(reduce dissoc % (map :id actual))) owner)))
        (try
          (= seal (stored-factory-hash view owner))
          (catch clojure.lang.ExceptionInfo error
            (if (= :input/invalid-row (:type (ex-data error))) false (throw error)))))))


(defn request-paths
  "Resolve every certified native decoder read to its whole public Ring input.
   Explicit overrides and changes to the set of physical reads fail closed."
  [analysis {:keys [handler decoder field reads]}]
  (let [routes (get-in analysis [:public-input :routes])
        whole (into {} (keep (fn [[local-path r]]
                               (when (and (= :input-field (:kind r)) (:whole-bindable? r)
                                          (= field (:origin-field-id r)) (= [field] (second (:address r)))
                                          (map? (:type r)) (= request-keys (set (keys (:type r)))))
                                 [(:address r) local-path]))) routes)
        nodes (get analysis :scopes)
        uses (into #{} (keep (fn [[scope node]]
                               (when (= decoder (get-in node [:signature-source :base-fn-id])
                                        (get-in node [:signature-source :root-entry :fn-id])) scope))) nodes)
        terminal (fn [scope]
                   (loop [address [[handler scope] [field]] seen #{}]
                     (when-not (seen address)
                       (if (contains? whole address) address
                           (let [bound (get-in nodes [(second (first address)) :bindings address])
                                 source (get-in bound [:reference :source])]
                             (when (and (= :projection (get-in bound [:reference :mode]))
                                        (= handler (ffirst source)) (= [field] (second source))
                                        (= {:kind :projection :scope (first source) :path [field]} (:expression bound)))
                               (recur source (conj seen address))))))))]
    (when (and (= handler (:fn-id analysis)) (= uses reads)
               (= (count whole) (count reads))
               (= (set (keys whole)) (set (map terminal reads))))
      (mapv whole (sort (keys whole))))))
