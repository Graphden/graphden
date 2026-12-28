(ns ^:integration graphden.crud.form-secret-writer-test
  "PostgreSQL races on structured inputs and compensation across SQL and Vault."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.clients.vault :as vault]
    [graphden.crud.entities :as entities]
    [graphden.crud.secrets :as secrets]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-input-change :as change]
    [graphden.crud.structured-input-metadata :as metadata]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.authoring-principal :as principal]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.test-infra.golden-app :as ga]
    [graphden.versioning.storage.core :as versioned]
    [next.jdbc :as jdbc]))


;; Two concurrent writers and a third connection observing pg_locks.
(use-fixtures :once (ga/fixture (ns-name *ns*) ["core" "web" "app"] {:pool-size 3}))


(defn- with-storage
  [f]
  (let [{:keys [storage ctx]} ga/*bootstrap*
        token (str (random-uuid))
        context (assoc ctx :auth-provider (auth/single-token-provider token)
                       :vault {:address "http://unused-vault" :token "test"})]
    (principal/with-standalone-request context {:headers {"authorization" (str "Bearer " token)}}
                                       #(f storage context))))


(defn- slot-fixture
  [storage]
  (let [parent (ga/fn-id :str-upper)
        child (setup/create-composed-fn! storage (str "field-" (random-uuid)) parent)]
    [(:id child) (ids/slot-id parent :string)]))


(defn- wait-for-lock
  [storage]
  (let [deadline (+ (System/currentTimeMillis) 10000)]
    (loop []
      (let [waiting (-> (jdbc/execute-one!
                          (tx/datasource storage)
                          ["SELECT count(*) AS n FROM pg_locks l
                            JOIN pg_database d ON d.oid = l.database
                            WHERE l.locktype = 'advisory' AND NOT l.granted
                              AND d.datname = current_database()"])
                        vals first long)]
        (cond
          (pos? waiting) true
          (> (System/currentTimeMillis) deadline) false
          :else (do (Thread/sleep 10) (recur)))))))


(defn- after-competing-write
  [storage change! apply!]
  (let [entered (promise)
        release (promise)
        holding (future
                  (bind/with-input-write
                    storage
                    (fn [bound]
                      (change! bound)
                      (deliver entered true)
                      (deref release 15000 :timeout))))]
    (try
      (is (true? (deref entered 10000 :timeout)))
      (let [applying (future (apply!))]
        (try
          (is (true? (wait-for-lock storage)))
          (deliver release true)
          (deref applying 15000 :timeout)
          (finally
            (deliver release true)
            (future-cancel applying))))
      (finally
        (deliver release true)
        (deref holding 15000 :timeout)
        (future-cancel holding)))))


(defn- rejection
  [operation]
  (try (operation) nil
       (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))


(deftest creation-rechecks-the-field-after-waiting-for-the-writer
  (with-storage
    (fn [storage ctx]
      (let [[owner field] (slot-fixture storage)
            request {:fn-id owner :path ["string"] :value "stale"}
            proposed (merge request (select-keys (bind/preview ctx request) [:expected-state]))
            result (after-competing-write storage
                                          #(setup/bind-value! % owner field "winner")
                                          #(rejection (fn [] (bind/bind! ctx proposed))))]
        (is (contains? #{:input/leaf-unavailable :input/stale-preview} result))
        (is (= ["winner"] (map :value (sp/query-entities storage :input-binding {:fn-id owner}))))))))


(deftest edit-rechecks-the-current-binding-version-under-lock
  (with-storage
    (fn [storage ctx]
      (let [[owner field] (slot-fixture storage)
            row (setup/bind-value! storage owner field "before")
            id (:id row)
            request {:fn-id owner :binding-id id :value "stale"}
            proposed (merge request (select-keys (change/preview ctx :edit request) [:expected-state :expected-version]))
            result (after-competing-write
                     storage
                     (fn [bound]
                       (access/with-binding-write owner id
                                                  #(sp/update-entity bound :input-binding id {:value "winner"})))
                     #(rejection (fn [] (change/apply! ctx :edit proposed))))]
        (is (= :input/stale-version result))
        (is (= "winner" (:value (sp/read-entity storage :input-binding id))))
        (is (= 2 (count (sp/query-entities (versioned/unwrap storage) :input-binding-version {:input-binding-id id}))))))))


(deftest failed-rename-leaves-no-input-identity-or-version
  (with-storage
    (fn [storage ctx]
      (let [[owner _] (slot-fixture storage)
            request {:fn-id owner :path ["string"] :new-name "blocked"}
            proposed (merge request (select-keys (metadata/preview ctx :rename request) [:expected-state]))
            raw (versioned/unwrap storage)
            before (set (map :id (sp/query-entities raw :input-binding {})))]
        (jdbc/execute! (tx/datasource storage)
                       ["ALTER TABLE input_binding_version ADD CONSTRAINT fail_rename
                         CHECK (public_name IS DISTINCT FROM 'blocked') NOT VALID"])
        (try
          (is (thrown? Exception (metadata/apply! ctx :rename proposed)))
          (is (= before (set (map :id (sp/query-entities raw :input-binding {})))))
          (is (empty? (sp/query-entities raw :input-binding-version {:public-name "blocked"})))
          (finally
            (jdbc/execute! (tx/datasource storage)
                           ["ALTER TABLE input_binding_version DROP CONSTRAINT fail_rename"])))))))


(deftest secret-path-is-reserved-before-vault-and-vault-does-not-hold-writer
  (with-storage
    (fn [storage ctx]
      (let [parent (ga/fn-id :secret-leaf)
            other (setup/create-composed-fn! storage "secret-other" parent)
            row-entered (promise)
            row-release (promise)
            vault-entered (promise)
            vault-release (promise)
            calls (atom 0)
            parsed {:nm "guarded-secret" :path "guarded/path" :value "hidden"}]
        (binding [vault/*impl-override*
                  {:put-metadata (fn [& _] true)
                   :put-secret (fn [_ _ _]
                                 (swap! calls inc)
                                 (deliver vault-entered true)
                                 (deref vault-release 60000 :timeout))}]
          (let [first-write
                (future
                  (binding [entities/*create-entity-override*
                            (fn [et data bound-ctx]
                              (deliver row-entered true)
                              (deref row-release 15000 :timeout)
                              (binding [entities/*create-entity-override* nil]
                                (entities/create-entity et data bound-ctx)))]
                    (secrets/create-secret-facts! parsed parent (atom []) ctx)))]
            (try
              (is (true? (deref row-entered 10000 :timeout)))
              (let [second-write (future
                                   (try
                                     (secrets/create-inline-binding-facts!
                                       (assoc parsed :fn-id (:id other) :slot-id (authoring/secret-field ctx parent)) (atom []) ctx)
                                     :unexpected-success
                                     (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
                (try
                  ;; The first request has checked the path but has not written
                  ;; its binding yet. The competing claim must wait here.
                  (is (true? (wait-for-lock storage)))
                  (deliver row-release true)
                  (is (true? (deref vault-entered 60000 :timeout)))
                  (is (= :secrets/path-in-use (deref second-write 10000 :blocked)))
                  (let [unrelated (future (sp/create-entity storage :ns {:name "during-vault"}))]
                    (try
                      (is (= "during-vault" (:name (deref unrelated 10000 :blocked))))
                      (finally (future-cancel unrelated))))
                  (finally (future-cancel second-write))))
              (is (= 1 @calls))
              (deliver vault-release true)
              (is (uuid? (:id (deref first-write 10000 :timeout))))
              (is (empty? (sp/query-entities storage :input-binding {:fn-id (:id other)})))
              (finally
                (deliver row-release true)
                (deliver vault-release true)
                (future-cancel first-write)))))))))


(deftest failed-secret-sql-phase-clears-compensation-and-leaves-no-history
  (with-storage
    (fn [storage ctx]
      (let [parent (ga/fn-id :secret-leaf)
            journal (atom [])
            calls (atom 0)]
        (jdbc/execute! (tx/datasource storage)
                       ["ALTER TABLE input_binding_version ADD CONSTRAINT fail_resolver
                         CHECK (resolver_fn_id IS NULL) NOT VALID"])
        (try
          (binding [vault/*impl-override* {:put-secret (fn [& _] (swap! calls inc))}]
            (is (thrown? Exception
                  (secrets/create-secret-facts!
                    {:nm "must-roll-back" :path "failed/path" :value "hidden"}
                    parent journal ctx))))
          (finally
            (jdbc/execute! (tx/datasource storage)
                           ["ALTER TABLE input_binding_version DROP CONSTRAINT fail_resolver"])))
        (is (empty? @journal))
        (is (zero? @calls))
        (is (empty? (sp/query-entities (versioned/unwrap storage) :fn-version
                                       {:name "must-roll-back"})))))))


(deftest vault-failure-compensates-already-committed-sql-rows
  (with-storage
    (fn [storage ctx]
      (let [parent (ga/fn-id :secret-leaf)
            journal (atom [])
            error (binding [vault/*impl-override*
                            {:put-secret (fn [& _]
                                           (throw (ex-info "Vault unavailable" {:type :vault/write-failed})))}]
                    (try (secrets/create-secret-facts!
                           {:nm "committed-before-vault" :path "vault/failure" :value "hidden"}
                           parent journal ctx)
                         nil
                         (catch clojure.lang.ExceptionInfo e e)))]
        (is (= :vault/write-failed (:type (ex-data error))))
        (is (= [:storage-delete :input-delete] (mapv first @journal)))
        (let [fn-id (nth (first @journal) 2)]
          (is (= "committed-before-vault" (:name (sp/read-entity storage :fn fn-id))))
          (is (= 1 (count (sp/query-entities storage :input-binding {:fn-id fn-id}))))
          (is (= "Vault unavailable" (:error (secrets/rollback-secret-failure! journal error ctx))))
          (is (nil? (sp/read-entity storage :fn fn-id)))
          (is (empty? (sp/query-entities (versioned/unwrap storage) :input-binding-version
                                         {:input-binding-id (get-in @journal [1 1 :id])})))
          (is (empty? (sp/query-entities storage :input-binding {:fn-id fn-id}))))))))
