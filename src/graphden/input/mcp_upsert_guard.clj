(ns graphden.input.mcp-upsert-guard
  "Recognize the original branch rejection before a branch-scoped MCP write."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.migration :as migration]
    [graphden.input.package-identity :as package]
    [graphden.packages.records.ids :as ids]))


(def ^:private tool (ids/fn-id "app.mcp" :_mcp-tool-upsert))
(def ^:private route (ids/fn-id "app.mcp" :mcp-route))
(def ^:private dispatch (ids/fn-id "app.mcp" :_mcp-dispatch))
(def ^:private applied (ids/fn-id "app.mcp" :_mcp-upsert-applied))
(def ^:private branch (ids/fn-id "app.mcp" :_mcp-upsert-target-branch))


(def ^:private then-clauses
  (into #{} (map (partial ids/fn-id "app.mcp"))
        [:_mcp-upsert-rejected? :_mcp-err-sync-rejected :_mcp-tool-upsert-ok]))


(def ^:private cond-id (ids/fn-id "core.logic" :cond))
(def ^:private nil-id (ids/fn-id "core.logic" :nil?))
(def ^:private not-id (ids/fn-id "core.logic" :not))
(def ^:private is-a (ids/fn-id "core.logic" :is-a?))
(def ^:private parse-edn (ids/fn-id "core.system" :parse-edn))
(def ^:private get-id (ids/fn-id "core.collections" :get))
(def ^:private coalesce (ids/fn-id "core.logic" :coalesce))
(def ^:private sync-branch (ids/fn-id "storage.branches" :sync-fn-defs-branch!))
(def ^:private request [(migration/derived-id :json-request-field (ids/fn-id "web.crud" :parse-json-body))])
(def ^:private branch-row [:union :null {:id :uuid :name :text :base-branch-id [:union :null :uuid]}])


(defn- request-source
  [{:keys [fn-id scopes]} path root]
  (loop [address [[fn-id path] request] seen #{}]
    (let [[scope] address
          {:keys [expression reference] :as entry} (get-in scopes [(second scope) :bindings address])]
      (if (= address [[fn-id root] request])
        (when (or (nil? entry)
                  (and (= dispatch fn-id (:origin-fn-id entry))
                       (= (:binding-id entry) (migration/derived-id :public-reader dispatch root request))
                       (= :projection (:mode reference))
                       (= (:source reference) [(:scope expression) (:path expression)])
                       (not-any? reference [:nil-when-absent? :presence-source])))
          address)
        (when-let [[source-scope fields :as source] (:source reference)]
          (when (and (not (seen address)) (= :projection (:mode reference))
                     (= request (second address) fields) (= fn-id (first source-scope))
                     (= {:kind :projection :scope source-scope :path fields} expression)
                     (not-any? reference [:nil-when-absent? :presence-source]))
            (recur source (conj seen address))))))))


(defn- child
  [{:keys [fn-id dependencies scopes]} path {:keys [address binding-id expression reference]}]
  (when (and (uuid? binding-id) (= :ref (:kind expression)) (= :value (:mode reference)))
    (let [target (conj path binding-id)
          edge {:from address :to [fn-id target] :binding-id binding-id :target-fn-id (:fn-id expression) :mode :value}]
      (when (and (= (:fn-id expression) (get-in scopes [target :fn-id]))
                 (= [edge] (mapv #(select-keys % (keys edge)) (filter #(= address (:from %)) dependencies))))
        target))))


(defn- literal?
  [binding value]
  (= [{:kind :value :value value} :literal]
     [(:expression binding) (get-in binding [:reference :mode])]))


(defn- decoded-vector
  [{:keys [fn-id scopes] :as graph} {:keys [path root builder port native?]}]
  (let [not-test (child graph builder (port builder :item-2))
        predicate (child graph not-test (port not-test :value))
        bundle (port path :fn-defs)
        tested (port predicate :value)
        parsers [(child graph path bundle) (child graph predicate tested)]
        input [[fn-id root] request]
        source (ids/fn-id "app.mcp" :_mcp-upsert-edn)
        producer (ids/fn-id "app.mcp" :_mcp-upsert-parsed)]
    (when (and (= (ids/fn-id "app.mcp" :_mcp-upsert-not-a-vector?) (get-in scopes [not-test :fn-id]))
               (native? not-test not-id '{:value a} :bool #{})
               (native? predicate is-a {:value :any :type :keyword} :bool #{})
               (literal? (port predicate :type) :vector)
               (= [:list [:map :keyword :any]] (:expected-type bundle))
               (every? (fn [parser]
                         (and (= producer (get-in scopes [parser :fn-id]))
                              (native? parser parse-edn {:string [:union :null :text]} :any #{})
                              (= {:kind :ref :fn-id source} (:expression (port parser :string)))))
                       parsers))
      {:address (:address bundle) :anchor input :parsers (mapv #(vector fn-id %) parsers)})))


(defn- branch-read
  [{:keys [fn-id scopes] :as graph} path implementations]
  (let [id-of #(get-in scopes [% :fn-id])
        implementation #(implementations (id-of %))
        port (fn [p key] (get-in scopes [p :bindings [[fn-id p] (get-in (implementation p) [:argument-paths key])]]))
        native? (fn [p id args returned effects]
                  (and (= id (first (get-in scopes [p :declaration-order])))
                       (domain/native-source? (implementation p) id args returned effects)))
        root (first (filter #(= tool (id-of %)) (map #(subvec path 0 %) (range (count path)))))
        branch-id (port path :branch-id)]
    (when (and root (= [:uuid :value [:union :null :uuid]]
                       [(:expected-type branch-id) (get-in branch-id [:reference :mode]) (get-in branch-id [:reference :actual-type])])
               (native? path sync-branch {:branch-id :uuid :fn-defs [:list [:map :keyword :any]]} [:list :text] #{:db})
               (native? root cond-id {:clauses [:list :any]} :any #{})
               (= #{:clauses} (get-in (implementation root) [:root-entry :lazy-seq-args])))
      (let [clauses (port root :clauses)
            builder (child graph root clauses)
            generated (:generated-list (implementation builder))
            {:keys [builder-id tail-id]} (when builder
                                           (lists/origin tool (first (second (:address clauses))) (:binding-id clauses)))
            test (child graph builder (port builder :item-0))
            failure (child graph builder (port builder :item-1))
            selected (child graph builder
                            (some (fn [name]
                                    (let [binding (port builder name)]
                                      (when (= (:binding-id binding) (nth path (count builder) nil)) binding)))
                                  (drop 4 (:operands generated))))
            lookup (child graph path branch-id)
            guarded (child graph test (port test :value))
            used (child graph lookup (port lookup :coll))]
        (when (and builder (= builder-id (id-of builder) (:base-fn-id (implementation builder)))
                   (= tool (:owner-id generated)) (= [:item-0 :item-1] (take 2 (:operands generated)))
                   (= [tail-id] (get-in (implementation builder) [:argument-paths :tail]))
                   (literal? (port builder :tail) [])
                   (= (ids/fn-id "app.mcp" :_mcp-upsert-branch-missing?) (id-of test))
                   (= (ids/fn-id "app.mcp" :_mcp-err-branch-missing) (id-of failure))
                   (then-clauses (id-of selected))
                   (<= (count selected) (count path)) (= selected (subvec path 0 (count selected)))
                   (native? test nil-id '{:value a} :bool #{})
                   (native? lookup get-id '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any #{})
                   (literal? (port lookup :key) :id) (literal? (port lookup :default) nil)
                   (every? #(= branch (id-of %)) [used guarded])
                   (every? #(native? % coalesce '{:value [:union :null a] :default b} '[:union a b] #{}) [used guarded])
                   (= branch-row (get-in (port lookup :coll) [:reference :actual-type])
                      (get-in (port test :value) [:reference :actual-type]))
                   (= [[fn-id root] request] (request-source graph used root) (request-source graph guarded root)))
          {:address (:address branch-id) :reads [[fn-id guarded] [fn-id used]]
           :bundle (decoded-vector graph {:path path :root root :builder builder :port port :native? native?})})))))


(defn install
  "Keep a runtime UUID check for the branch selected after the native nil guard.
   The compiled invocation must also share the checked branch program."
  [{:keys [fn-id] :as graph} path implementations]
  (if-let [{:keys [address reads bundle]} (when (and (#{tool route dispatch} fn-id)
                                                     (= applied (get-in graph [:scopes path :fn-id]))
                                                     (every? package/known? [fn-id tool branch applied]))
                                            (branch-read graph path implementations))]
    (cond-> (-> graph
                (assoc-in [:scopes path :bindings address :guarded-read-type] :uuid)
                (assoc-in [::required address] reads))
      bundle (assoc-in [::decoded-vectors (:address bundle)] (dissoc bundle :address)))
    graph))


(defn decoded-vector-type
  "Keep the original EDN vector intact at the native bundle loader."
  [analysis address expected op]
  (when (and (= :invoke op) (= [:list [:map :keyword :any]] expected)
             (contains? (::decoded-vectors analysis) address))
    [:list :any]))


(defn definition-map-type
  "The package identity predicate reads namespace and name from the original definition."
  [analysis scopes [[_ path :as scope] field] expected]
  (when (and (= [:map :keyword :any] expected) (seq (::decoded-vectors analysis)))
    (let [base (ids/fn-id "core.system" :platform-owned-def?)
          names (ids/fn-id "app.mcp" :_mcp-upsert-owned-names)]
      (when (and (= [(ids/slot-id base :fn-def)] field)
                 (domain/native? analysis scopes scope base {:fn-def expected} :bool #{})
                 (some #(= names (get-in analysis [:scopes (subvec path 0 %) :fn-id])) (range (count path))))
        [:map :any :any]))))
