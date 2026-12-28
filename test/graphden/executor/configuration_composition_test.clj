(ns ^:integration ^:serial graphden.executor.configuration-composition-test
  "Stored graphs construct configured callables. Exercise the installed SQL
   operation with a diagnostic connection and with a real managed pool."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.clients.sql-pool :as sql-pool]
    [graphden.crud.type-check :as type-check]
    [graphden.executor.compile-eager :as ce]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.context :as context]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.precise-storage :as precise]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.packages.records :as records]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as record-types]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as pth]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.types.check :as check]
    [graphden.types.core :as types]
    [graphden.versioning.branch-local :as branch-local]
    [graphden.versioning.storage.core :as vs]
    [next.jdbc.protocols :as jdbc]))


(defn- isolated-graph
  [run]
  ((ga/fixture (symbol (str "configuration-" (random-uuid))) ["core" "web"]) run))


(def ^:dynamic *query-calls* nil)


(def ^:private diagnostic-pool (Object.))


(defn- with-diagnostic-connection
  [run]
  (let [borrow sql-pool/with-connection]
    (with-redefs [sql-pool/with-connection
                  (fn [pool scope url user password f]
                    (if-not (identical? diagnostic-pool pool)
                      (borrow pool scope url user password f)
                      (f (reify
                           jdbc/Executable
                           (-execute-all
                             [_ statement _]
                             (let [[sql & params] statement
                                   row {:url url :user user :sql sql :params (vec params)
                                        :authenticated (= password (str "fixture-" user "-secret"))}]
                               (swap! *query-calls* conj row)
                               [row]))))))]
      (run))))


(use-fixtures :each isolated-graph with-diagnostic-connection)


(def ^:private query-type
  [:fn {:request {:sql :text :params [:list :jsonb]}} [:secret [:list :jsonb]] #{:db :network} #{:jvm-server}])


(def ^:private period-path [:body :body :steps :item-0 :every-ms])
(def ^:private action-path [:body :body :steps :item-1 :fn])


(defn- service
  [label period run]
  {:name label :parent :interval
   :bind {period-path [:value period]
          action-path [:ref run]}})


(defn- application-definitions
  []
  [{:name :cfg-prod-secret :parent :secret-leaf
    :bind {:in [:value "fixture-prod-secret"]}}
   {:name :cfg-test-secret :parent :secret-leaf
    :bind {:in [:value "fixture-test-secret"]}}
   {:name :cfg-query-body :parent :web.sql/sql-query
    :bind {:sql [:ref :cfg-input-sql] :params [:ref :cfg-input-params]}
    :lambda-params [:request]}
   {:name :cfg-make-query :parent :cfg-query-constructor
    :bind {:value [:ref :cfg-query-body]}}
   {:name :cfg-prod-query :parent :cfg-make-query
    :bind {[:value :url] [:value "jdbc:postgresql:fixture-prod"] [:value :user] [:value "prod"]
           [:value :password] [:ref :cfg-prod-secret]}}
   {:name :cfg-test-query :parent :cfg-make-query
    :bind {[:value :url] [:value "jdbc:postgresql:fixture-test"] [:value :user] [:value "test"]
           [:value :password] [:ref :cfg-test-secret]}}
   {:name :cfg-prod-run :parent :cfg-application :bind {:query [:ref :cfg-prod-query]}}
   {:name :cfg-test-run :parent :cfg-application :bind {:query [:ref :cfg-test-query]}}
   ;; An interval returns a plain sequence of steps. Only expose the
   ;; explicitly public health column to it, never the secret query rows.
   {:name :cfg-health :parent :web.sql/sql-query-public
    :bind {:sql [:value "SELECT 1 AS healthy"] :public-columns [:value ["healthy"]]}}
   {:name :cfg-prod-health :parent :cfg-health
    :bind {:url [:value "jdbc:postgresql:fixture-prod"] :user [:value "prod"] :password [:ref :cfg-prod-secret]}}
   {:name :cfg-test-health :parent :cfg-health
    :bind {:url [:value "jdbc:postgresql:fixture-test"] :user [:value "test"] :password [:ref :cfg-test-secret]}}
   (service :cfg-prod-start 60000 :cfg-prod-health)
   (service :cfg-test-start 1000 :cfg-test-health)])


(defn- fn-id
  [fn-name]
  (records/fn-id nil fn-name))


(defn- branch-context
  [storage]
  (let [ctx (:ctx ga/*bootstrap*)]
    (assoc (context/create-context {:storage storage :base-fns (:base-fns ctx)})
           :stock-application-source (:stock-source ctx)
           :sql-pool-manager diagnostic-pool)))


(defn- declare-projection!
  [storage owner label target type-id]
  (let [id (fn-id owner)
        input (:input-type-fn-id (sp/read-entity storage :fn id))
        field (ids/slot-id id label)
        members (sp/query-entities storage :fn-slot {:fn-id input})]
    (sp/create-entity storage :slot {:id field :name (name label) :type-fn-id type-id
                                     :source-slot-id target :required false})
    (sp/create-entity storage :fn-slot {:id (ids/fn-slot-id input field) :fn-id input :slot-id field
                                        :position (inc (reduce max -1 (map :position members)))})
    (setup/create-input! storage id [target] {:expression-kind "projection" :value-present false
                                              :projection-scope-path [] :projection-path [field]
                                              :type-override-fn-id type-id})))


(defn- request-schema!
  [storage]
  (let [shape (get-in query-type [1 :request])
        names (ids/primitive-fn-ids)
        id (record-types/resolve-type-ref shape names)
        rows (parse/inline-record-rows-for-return-type shape names)
        schema (precise/record-declaration {:type shape} rows names id)]
    (doseq [kind [:fn :slot :fn-slot]
            row (filter #(= kind (:kind %)) (:declaration-records schema))]
      (sp/create-entity storage kind (dissoc row :kind)))
    id))


(defn- install!
  [{:keys [storage] :as ctx} definitions]
  ;; The callable carries both the secret marker and the SQL effect set.
  ;; Store its full declaration once and point both occurrences at that identity.
  (let [types (record-types/inline-fn-type-rows-from-form query-type)
        type-id (:id (first types))
        consumer? (some #(= :cfg-application (:parent %)) definitions)
        declarations (cond-> [{:name :cfg-query-constructor :parent :const :return-type query-type}
                              {:name :cfg-input-sql :parent :get :return-type :text
                               :bind {:key [:value :sql] :default [:value nil]}}
                              {:name :cfg-input-params :parent :get :return-type :cfg-parameters
                               :bind {:key [:value :params] :default [:value nil]}}]
                       consumer? (into [{:name :cfg-request :parent :const
                                         :bind {:value [:value {:sql "revision-one" :params [1]}]}}
                                        {:name :cfg-application :parent :call :lambda-params []
                                         :bind {:arg [:ref :cfg-request]}
                                         :return-type [:secret [:list :jsonb]]}]))]
    (writer/with-write [storage :graph]
                       (sp/create-entity storage :fn {:id (fn-id :cfg-parameters) :name "cfg-parameters"
                                                      :element-fn-id (ids/primitive-fn-id :jsonb)})
                       (doseq [row types]
                         (sp/create-entity storage :fn (dissoc row :kind)))
                       (setup/sync-and-invalidate! ctx storage declarations)
                       (setup/create-input! storage (fn-id :cfg-query-constructor)
                                            [(ids/slot-id (ids/fn-id "core.logic" :const) :value)]
                                            {:type-override-fn-id type-id :value-present false})
                       (let [schema (request-schema! storage)
                             coll (ids/slot-id (ids/fn-id "core.collections" :get) :coll)]
                         (doseq [owner [:cfg-input-sql :cfg-input-params]]
                           (declare-projection! storage owner :request coll schema)))
                       (when consumer?
                         (declare-projection! storage :cfg-application :query
                                              (ids/slot-id (ids/fn-id "core.system" :call) :func) type-id)))
    (setup/sync-and-invalidate! ctx storage definitions)
    (doseq [{:keys [name]} (concat declarations definitions)]
      (is (true? (type-check/record-input-signature! ctx (fn-id name) nil)) (str name)))))


(defn- execute
  [ctx id args]
  (exec/execute (installed/prepare-branch-local ctx id) id args))


(defn- prepared-graph
  [branch-name]
  (let [base (:storage ga/*bootstrap*)
        storage (vs/switch-branch base (:id (vs/create-branch! base branch-name)))
        ctx (branch-context storage)
        defs (application-definitions)]
    (install! ctx defs)
    {:storage storage :ctx ctx}))


(deftest constructor-returns-independent-typed-callables-without-running-query
  (binding [*query-calls* (atom [])]
    (let [{:keys [ctx]} (prepared-graph "configuration-callables")
          prod (execute ctx (fn-id :cfg-prod-query) {})
          test-query (execute ctx (fn-id :cfg-test-query) {})]
      (testing "construction returns callable values and performs no query"
        (is (fn? prod))
        (is (fn? test-query))
        (is (= [] @*query-calls*))
        (is (= (fn-id :cfg-query-body) (:graphden.executor/fn-id (meta prod)))))
      (testing "configuration is closed while SQL and parameters remain call-time inputs"
        (is (= [{:url "jdbc:postgresql:fixture-prod" :user "prod" :sql "first" :params [1]
                 :authenticated true}]
               (prod {:sql "first" :params [1]})))
        (is (= [{:url "jdbc:postgresql:fixture-test" :user "test" :sql "second" :params [2]
                 :authenticated true}]
               (test-query {:sql "second" :params [2]})))
        (is (= "prod" (:user (first (prod {:sql "third" :params [3]})))))
        (is (= ["first" "second" "third"] (mapv :sql @*query-calls*)))
        (is (= "jdbc:postgresql:fixture-prod"
               (:url (first (prod {:sql "extra-key" :params [] :url "must-not-reconfigure"}))))))
      (testing "the constructor and consumer retain structural types and effects"
        (is (= [:secret query-type] (:return (registry/rich-type-of :cfg-make-query))))
        (is (= query-type
               (types/callable-signature (:return (registry/rich-type-of :cfg-make-query)))))
        (is (= [:secret [:list :jsonb]] (:return (registry/rich-type-of :cfg-application))))
        (is (= {:value {:url :text :user :text :password [:secret :text]}}
               (:args (registry/rich-type-of :cfg-make-query))))
        (is (= #{:db :network} (:effects (registry/rich-type-of :cfg-prod-run))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?i)effect"
              (binding [cr/*allowed-effects* #{:db}]
                (test-query {:sql "forbidden" :params []})))))
      (testing "a binding cannot strip the secret marker from a query result"
        (let [owner (fn-id :cfg-make-query)
              value (ids/slot-id (ids/fn-id "core.logic" :const) :value)
              error (try
                      (check/check-input-binding
                        {:address [[owner []] [value]]
                         :expression {:kind :reference :fn-id (fn-id :cfg-query-body)}
                         :expected (assoc query-type 2 [:list :jsonb])
                         :actual (types/callable-signature (:return (registry/rich-type-of :cfg-make-query)))
                         :substitution {}})
                      nil
                      (catch clojure.lang.ExceptionInfo ex ex))]
          (is (= :types/check-failed (:type (ex-data error))))))
      (testing "real graph invocation retains secret trace redaction"
        (let [trace (ce/new-path-trace {:capture-values? true})]
          (binding [cr/*path-trace* trace ce/*traced-fn-ids* (atom ce/trace-all)]
            (is (true? (:authenticated (first (execute ctx (fn-id :cfg-prod-run) {}))))))
          (let [entries (:entries @trace)]
            (is (some #(= :secret (:hidden %)) entries))
            (is (not (str/includes? (pr-str entries) "fixture-prod-secret")))))))))


(defn- named-binding
  [storage owner path]
  (let [id (fn-id owner)
        graph (view/collect storage id (tenancy/browser-source-policy storage))
        by-id (update-vals (:bindings graph) rows/normalize)
        field-name (fn [row] (keyword (get-in graph [:fields (first (:target-path row)) :name])))
        address (fn [row] (conj (mapv (comp field-name by-id) (:scope-path row)) (field-name row)))
        [match & more] (filter #(and (= id (:fn-id %)) (= path (address %))) (vals by-id))]
    (is (and (some? match) (empty? more)) (str owner " " path))
    match))


(defn- edit-value!
  [storage {owner :fn-id :keys [id expression-kind]} value]
  (is (= "value" expression-kind))
  (access/with-binding-write owner id
                             #(sp/update-entity storage :input-binding id {:value value :value-present true})))


(defn- root-refs
  [storage]
  (into {} (for [owner [:cfg-prod-start :cfg-test-start :cfg-prod-run :cfg-test-run]
                 :let [path (if (#{:cfg-prod-start :cfg-test-start} owner) action-path [:query])]]
             [owner (:ref-fn-id (named-binding storage owner path))])))


(deftest repeated-shared-code-merge-preserves-prod-and-test-root-identities
  (binding [*query-calls* (atom [])]
    (let [{target :storage} (prepared-graph "configuration-production")
          source (vs/switch-branch target (:id (vs/create-branch! target "configuration-test")))
          original-refs (root-refs target)
          request-binding (named-binding source :cfg-request [:value])
          prod-period (named-binding source :cfg-prod-start period-path)]
      (is (= {:cfg-prod-start (fn-id :cfg-prod-health)
              :cfg-test-start (fn-id :cfg-test-health)
              :cfg-prod-run (fn-id :cfg-prod-query)
              :cfg-test-run (fn-id :cfg-test-query)} original-refs))
      (testing "runtime roots and secret leaves retain their seeded protection"
        (doseq [owner [:cfg-prod-start :cfg-test-start :cfg-prod-secret :cfg-test-secret]]
          (is (true? (branch-local/effective-branch-local? (vs/unwrap target) (fn-id owner))))))
      (edit-value! source prod-period 250)
      (doseq [revision ["revision-two" "revision-three"]]
        (edit-value! source request-binding {:sql revision :params [2]})
        (vs/merge-branch! target (vs/current-branch-id source))
        (let [ctx (branch-context target)
              prod (first (execute ctx (fn-id :cfg-prod-run) {}))
              test-query (first (execute ctx (fn-id :cfg-test-run) {}))]
          (is (= [revision revision] [(:sql prod) (:sql test-query)]))
          (is (= ["prod" "test"] [(:user prod) (:user test-query)]))
          (is (= original-refs (root-refs target)))
          (is (= 60000 (:value (named-binding target :cfg-prod-start period-path))))
          (is (= 250 (:value (named-binding source :cfg-prod-start period-path)))))))))


(deftest the-same-constructor-works-with-production-sql-query
  (let [base (:storage ga/*bootstrap*)
        storage (vs/switch-branch base (:id (vs/create-branch! base "configuration-real-sql")))
        manager (sql-pool/create-manager {:pool-size 1 :sweep-ms 60000})
        ctx (assoc (branch-context storage) :sql-pool-manager manager)
        defs [{:name :cfg-real-query-body :parent :sql-query
               :bind {:sql [:ref :cfg-input-sql] :params [:ref :cfg-input-params]}
               :lambda-params [:request]}
              {:name :cfg-real-make-query :parent :cfg-query-constructor
               :bind {:value [:ref :cfg-real-query-body]}}]
        {:keys [jdbc-url username password]} (pth/get-container-config ga/*container*)]
    (try
      (install! ctx defs)
      (testing "constructing a callable never attempts to open its JDBC URL"
        (is (fn? (execute ctx (fn-id :cfg-real-make-query)
                          {:value {:url "jdbc:not-a-driver" :user "unused" :password "unused"}})))
        (is (empty? (:entries @(:state manager)))))
      (testing "invocation uses the managed PostgreSQL pool"
        (let [query (execute ctx (fn-id :cfg-real-make-query)
                             {:value {:url jdbc-url :user username :password password}})]
          (is (= [{:label "parameter-one"}] (query {:sql "SELECT ?::text AS label" :params ["parameter-one"]})))
          (is (= [{:label "parameter-two"}] (query {:sql "SELECT ?::text AS label" :params ["parameter-two"]})))
          (is (= 1 (count (:entries @(:state manager)))))))
      (finally (sql-pool/close! manager)))))
