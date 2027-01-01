(ns graphden.storage.postgres.crud-test
  "Tests for PostgreSQL storage CRUD operations.

   Parallel-safe: the 2 SQL-error injection tests `binding` the
   thread-local `util/*jdbc-override*` seam (pass-through stubs that
   delegate to the real `jdbc/execute!`) instead of `with-redefs`-ing
   the next.jdbc root Var, which is process-global and forced a
   `^:serial` pin (serial-reduction cluster A).

   Covers:
   - StorageCRUD protocol (create, read, update, delete, query)
   - StorageBatchCRUD protocol (batch create, read, update, upsert, delete)
   - Required field validation
   - Where-clause processing (IS NULL, IN clause, equality)
   - Batch edge cases (only-id updates, unique violations, count mismatches)
   - Arg descendant validation on update/delete"
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.test-setup :as inputs]
    [graphden.input.access :as access]
    [graphden.input.rows :as rows]
    [graphden.storage.postgres.read-plan :as read-plan]
    [graphden.storage.postgres.test-setup :as setup]
    [graphden.storage.postgres.util :as util]
    [graphden.storage.protocol.config :as sp-config]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.test-helpers :as th]
    [graphden.storage.tx :as tx]
    [honey.sql :as sql]
    [next.jdbc :as jdbc]))


(use-fixtures :once (setup/container-fixture))
(use-fixtures :each (setup/clean-db-fixture))


;; === StorageCRUD tests ===

(deftest batch-slot-mutations-evict-warmed-identity-rows
  (let [storage (setup/create-test-storage)]
    (try
      (sp/initialize storage (setup/make-graph-schema))
      (setup/seed-primitives! storage)
      (let [slot (setup/create-slot! storage "cached-slot" :int)
            id (:id slot)
            physical #(first (sp/query-entities storage :slot {:id id}))]
        (is (= slot (sp/read-entity storage :slot id)))
        (sp/update-entities storage :slot [{:id id :description "batch update"}])
        (is (= "batch update" (:description (sp/read-entity storage :slot id))))
        (is (= (physical) (sp/read-entity storage :slot id)))
        (sp/upsert-entities storage :slot [(assoc slot :description "batch upsert")])
        (is (= "batch upsert" (:description (sp/read-entity storage :slot id))))
        (is (= (physical) (sp/read-entity storage :slot id)))
        (is (= 1 (sp/delete-entities storage :slot [id])))
        (is (nil? (physical)) "The identity was physically reclaimed")
        (is (nil? (sp/read-entity storage :slot id)) "No cached row survives the batch delete")
        (sp/create-entities storage :slot [(assoc slot :name "recreated-slot")])
        (is (= "recreated-slot" (:name (sp/read-entity storage :slot id))))
        (is (= (physical) (sp/read-entity storage :slot id))))
      (finally (sp/close storage)))))


(deftest late-slot-read-cannot-repopulate-a-reclaimed-identity
  (let [storage (setup/create-test-storage)
        read-done (promise)
        release (promise)
        reader (atom nil)]
    (try
      (sp/initialize storage (setup/make-graph-schema))
      (setup/seed-primitives! storage)
      (let [slot (setup/create-slot! storage "late-slot" :int)
            id (:id slot)]
        ;; Pause AFTER the real SQL read returned, before cache admission.
        (reset! reader
                (future
                  (binding [util/*jdbc-override*
                            {:execute-one!
                             (fn [ds sql opts]
                               (let [row (jdbc/execute-one! ds sql opts)]
                                 (when (str/includes? (first sql) "FROM \"slot\"")
                                   (deliver read-done true)
                                   (when-not (true? (deref release 10000 false))
                                     (throw (ex-info "Slot read barrier timed out" {}))))
                                 row))}]
                    (sp/read-entity storage :slot id))))
        (is (true? (deref read-done 10000 false)))
        (is (= 1 (sp/delete-entities storage :slot [id])))
        (deliver release true)
        (is (= id (:id (deref @reader 10000 nil))) "The first reader saw the pre-delete snapshot")
        (is (empty? (sp/query-entities storage :slot {:id id})))
        (is (nil? (sp/read-entity storage :slot id)) "Its late result cannot leave a cached ghost"))
      (finally
        (deliver release true)
        (when @reader (future-cancel @reader))
        (sp/close storage)))))


(deftest slot-cache-misses-during-an-outer-write-do-not-survive-commit
  (let [storage (setup/create-test-storage)
        deleted (promise)
        release (promise)
        writer (atom nil)]
    (try
      (sp/initialize storage (setup/make-graph-schema))
      (setup/seed-primitives! storage)
      (let [slot (setup/create-slot! storage "pending-delete-slot" :int)
            id (:id slot)]
        (reset! writer
                (future
                  (tx/in-transaction
                    storage
                    (fn [st]
                      (sp/delete-entities st :slot [id])
                      (is (nil? (sp/read-entity st :slot id)) "Transaction reads bypass the shared cache")
                      (deliver deleted true)
                      (when-not (true? (deref release 10000 false))
                        (throw (ex-info "Slot write barrier timed out" {})))))))
        (is (true? (deref deleted 10000 false)))
        (is (= id (:id (sp/read-entity storage :slot id))) "Another connection still sees the committed row")
        (deliver release true)
        (is (nil? (deref @writer 10000 :timeout)))
        (is (empty? (sp/query-entities storage :slot {:id id})))
        (is (nil? (sp/read-entity storage :slot id)) "The pre-commit miss was never cached"))
      (finally
        (deliver release true)
        (when @writer (future-cancel @writer))
        (sp/close storage)))))


(deftest crud-create-entity-test
  (testing "create-entity with provided id"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id #uuid "11111111-1111-1111-1111-111111111111"
          result (sp/create-entity storage :user {:id id :name "Alice"})]
      (try
        (is (= id (:id result)))
        (is (= "Alice" (:name result)))
        (finally
          (sp/close storage)))))

  (testing "create-entity generates id if not provided"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          result (sp/create-entity storage :user {:name "Bob"})]
      (try
        (is (uuid? (:id result)))
        (is (= "Bob" (:name result)))
        (finally
          (sp/close storage))))))


(deftest crud-read-entity-test
  (testing "read-entity returns entity by id"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id #uuid "11111111-1111-1111-1111-111111111111"
          _ (sp/create-entity storage :user {:id id :name "Alice"})
          result (sp/read-entity storage :user id)]
      (try
        (is (= id (:id result)))
        (is (= "Alice" (:name result)))
        (finally
          (sp/close storage)))))

  (testing "read-entity returns nil for non-existent id"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          result (sp/read-entity storage :user #uuid "11111111-1111-1111-1111-111111111111")]
      (try
        (is (nil? result))
        (finally
          (sp/close storage))))))


(deftest crud-update-entity-test
  (testing "update-entity updates existing entity"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id #uuid "11111111-1111-1111-1111-111111111111"
          _ (sp/create-entity storage :user {:id id :name "Alice"})
          result (sp/update-entity storage :user id {:name "Alice Updated"})]
      (try
        (is (= id (:id result)))
        (is (= "Alice Updated" (:name result)))
        ;; Verify persistence
        (is (= "Alice Updated" (:name (sp/read-entity storage :user id))))
        (finally
          (sp/close storage)))))

  (testing "update-entity throws for non-existent entity"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Entity not found"
              (sp/update-entity storage :user
                                #uuid "11111111-1111-1111-1111-111111111111"
                                {:name "Test"})))
        (finally
          (sp/close storage)))))

  (testing "a value update preserves the expression kind, address and presence flag"
    (let [storage (setup/create-test-storage)]
      (try
        (sp/initialize storage (setup/make-graph-schema))
        (setup/seed-primitives! storage)
        (let [owner (inputs/create-base-fn! storage "ec-base")
              field (inputs/create-slot! storage "x" :int)
              _ (inputs/attach-slot! storage (:id owner) (:id field) 0)
              row (inputs/bind-value! storage (:id owner) (:id field) 1)
              id (:id row)]
          (access/with-binding-write (:id owner) id #(sp/update-entity storage :input-binding id {:value 99}))
          (let [saved (rows/normalize (sp/read-entity storage :input-binding id))]
            (is (= {:id id :fn-id (:id owner) :scope-path [] :target-path [(:id field)]
                    :expression-kind "value" :value-present true :value 99}
                   (select-keys saved [:id :fn-id :scope-path :target-path :expression-kind :value-present :value])))))
        (finally (sp/close storage))))))


(deftest updating-a-row-reencodes-an-unchanged-enum
  (let [storage (setup/create-test-storage)
        schema (th/make-schema :entity-name :job
                               :enum-name :job-state :enum-uuid (random-uuid)
                               :enum-values [{:uuid (random-uuid) :value :active}
                                             {:uuid (random-uuid) :value :inactive}]
                               :fields {:state {:uuid (random-uuid) :type :enum :enum-name :job-state}
                                        :name {:uuid (random-uuid) :type :text}})]
    (try
      (sp/initialize storage schema)
      (let [row (sp/create-entity storage :job {:state :active :name "before"})]
        (sp/update-entity storage :job (:id row) {:name "after"})
        (is (= {:state :active :name "after"}
               (select-keys (sp/read-entity storage :job (:id row)) [:state :name]))))
      (finally (sp/close storage)))))


(deftest crud-delete-entity-test
  (testing "delete-entity returns true for existing entity"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id #uuid "11111111-1111-1111-1111-111111111111"
          _ (sp/create-entity storage :user {:id id :name "Alice"})
          result (sp/delete-entity storage :user id)]
      (try
        (is (true? result))
        (is (nil? (sp/read-entity storage :user id)))
        (finally
          (sp/close storage)))))

  (testing "delete-entity returns false for non-existent entity"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          result (sp/delete-entity storage :user #uuid "11111111-1111-1111-1111-111111111111")]
      (try
        (is (false? result))
        (finally
          (sp/close storage))))))


(deftest crud-query-entities-test
  (testing "query-entities with empty where returns all"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:id #uuid "11111111-1111-1111-1111-111111111111" :name "Alice"})
          _ (sp/create-entity storage :user {:id #uuid "22222222-2222-2222-2222-222222222222" :name "Bob"})
          result (sp/query-entities storage :user {})]
      (try
        (is (= 2 (count result)))
        (is (= #{"Alice" "Bob"} (set (map :name result))))
        (finally
          (sp/close storage)))))

  (testing "query-entities with where filters results"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:id #uuid "11111111-1111-1111-1111-111111111111" :name "Alice"})
          _ (sp/create-entity storage :user {:id #uuid "22222222-2222-2222-2222-222222222222" :name "Bob"})
          result (sp/query-entities storage :user {:name "Alice"})]
      (try
        (is (= 1 (count result)))
        (is (= "Alice" (:name (first result))))
        (finally
          (sp/close storage)))))

  (testing "query-entities with nil value uses IS NULL (not = NULL)"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text
                                                 :nullable? true}})
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:id #uuid "11111111-1111-1111-1111-111111111111" :name "Alice"})
          _ (sp/create-entity storage :user {:id #uuid "22222222-2222-2222-2222-222222222222" :name nil})
          result-with-nil (sp/query-entities storage :user {:name nil})
          result-with-value (sp/query-entities storage :user {:name "Alice"})]
      (try
        ;; This test verifies that WHERE name IS NULL works (SQL = NULL always returns false)
        (is (= 1 (count result-with-nil)) "Should find record with NULL name using IS NULL")
        (is (nil? (:name (first result-with-nil))))
        (is (= 1 (count result-with-value)))
        (is (= "Alice" (:name (first result-with-value))))
        (finally
          (sp/close storage))))))


(deftest crud-query-latest-per-group-test
  (testing "returns one row per group, picking the latest by :created-at"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema
                   :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                   :type :text}
                            :group-key {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                        :type :text}
                            :created-at {:uuid #uuid "00000000-0000-0000-0000-000000000004"
                                         :type :timestamptz}})
          _ (sp/initialize storage schema)
          base #inst "2026-06-20T00:00:00Z"
          older (java.time.OffsetDateTime/ofInstant
                  (java.util.Date/.toInstant base) java.time.ZoneOffset/UTC)
          newer (java.time.OffsetDateTime/.plusSeconds older 60)
          solo (java.time.OffsetDateTime/.plusSeconds older 30)
          _ (sp/create-entity storage :user {:id #uuid "11111111-1111-1111-1111-111111111111"
                                             :name "a-old" :group-key "A" :created-at older})
          _ (sp/create-entity storage :user {:id #uuid "22222222-2222-2222-2222-222222222222"
                                             :name "a-new" :group-key "A" :created-at newer})
          _ (sp/create-entity storage :user {:id #uuid "33333333-3333-3333-3333-333333333333"
                                             :name "b-only" :group-key "B" :created-at solo})
          result (sp/query-latest-per-group storage :user {} [:group-key])]
      (try
        (let [ids (conj (vec (repeatedly 65535 random-uuid))
                        #uuid "11111111-1111-1111-1111-111111111111"
                        #uuid "22222222-2222-2222-2222-222222222222")]
          (let [[_ param :as query] (sql/format (read-plan/latest :user {:id ids} [:group-key] nil))]
            (is (= 2 (count query)) "One array parameter even past the JDBC bind limit")
            (is (= "uuid[]" (:kind (jdbc/execute-one! (:pool storage)
                                                      ["SELECT pg_typeof(?)::text AS kind" param])))))
          (is (= ["a-new"] (mapv :name (sp/query-latest-per-group storage :user {:id ids} [:group-key]))))
          (is (= #{"a-old" "a-new"} (set (map :name (sp/query-entities storage :user {:id ids}))))))
        (is (= 2 (count result))
            "DISTINCT ON group-key collapses A's two rows to one")
        (is (= #{"a-new" "b-only"} (set (map :name result)))
            "latest-by-created-at picks a-new (60s) over a-old (0s); b-only is the only B row")
        (finally
          (sp/close storage)))))

  (testing "where-clause filters BEFORE the dedup"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema
                   :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                   :type :text}
                            :group-key {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                        :type :text}
                            :created-at {:uuid #uuid "00000000-0000-0000-0000-000000000004"
                                         :type :timestamptz}})
          _ (sp/initialize storage schema)
          base #inst "2026-06-20T00:00:00Z"
          t0 (java.time.OffsetDateTime/ofInstant
               (java.util.Date/.toInstant base) java.time.ZoneOffset/UTC)
          t1 (java.time.OffsetDateTime/.plusSeconds t0 30)
          _ (sp/create-entity storage :user {:id #uuid "11111111-1111-1111-1111-111111111111"
                                             :name "a" :group-key "A" :created-at t0})
          _ (sp/create-entity storage :user {:id #uuid "22222222-2222-2222-2222-222222222222"
                                             :name "b" :group-key "B" :created-at t1})
          result (sp/query-latest-per-group storage :user {:group-key "A"} [:group-key])]
      (try
        (is (= 1 (count result)))
        (is (= "a" (:name (first result))))
        (finally
          (sp/close storage)))))

  (testing "empty group-cols throws :invalid-group-cols"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema)
          _ (sp/initialize storage schema)]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"non-empty keyword group-cols"
              (sp/query-latest-per-group storage :user {} [])))
        (finally
          (sp/close storage))))))


;; === StorageBatchCRUD tests ===

(deftest batch-create-entities-test
  (testing "create-entities creates multiple entities in single operation"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          data [{:name "Alice"}
                {:name "Bob"}
                {:name "Charlie"}]
          results (sp/create-entities storage :user data)]
      (try
        (is (= 3 (count results)))
        (is (= #{"Alice" "Bob" "Charlie"} (set (map :name results))))
        (is (every? uuid? (map :id results)))
        ;; Verify persistence
        (is (= 3 (count (sp/query-entities storage :user {}))))
        (finally
          (sp/close storage)))))

  (testing "create-entities with provided ids"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          data [{:id id1 :name "Alice"}
                {:id id2 :name "Bob"}]
          results (sp/create-entities storage :user data)]
      (try
        (is (= #{id1 id2} (set (map :id results))))
        (finally
          (sp/close storage)))))

  (testing "create-entities with empty sequence returns empty"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          results (sp/create-entities storage :user [])]
      (try
        (is (empty? results))
        (finally
          (sp/close storage))))))


(deftest batch-read-entities-test
  (testing "read-entities returns map of found entities"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          id3 #uuid "33333333-3333-3333-3333-333333333333"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          _ (sp/create-entity storage :user {:id id2 :name "Bob"})
          _ (sp/create-entity storage :user {:id id3 :name "Carol"})
          results (binding [util/*max-statement-params* 2]
                    (sp/read-entities storage :user [id1 id2 id3]))]
      (try
        (is (= 3 (count results)))
        (is (= "Alice" (:name (get results id1))))
        (is (= "Bob" (:name (get results id2))))
        (is (= "Carol" (:name (get results id3))))
        (finally
          (sp/close storage)))))

  (testing "read-entities excludes non-existent ids"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id-nonexistent #uuid "99999999-9999-9999-9999-999999999999"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          results (sp/read-entities storage :user [id1 id-nonexistent])]
      (try
        (is (= 1 (count results)))
        (is (= "Alice" (:name (get results id1))))
        (is (nil? (get results id-nonexistent)))
        (finally
          (sp/close storage)))))

  (testing "read-entities with empty ids returns empty map"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          results (sp/read-entities storage :user [])]
      (try
        (is (= {} results))
        (finally
          (sp/close storage))))))


(deftest batch-delete-entities-test
  (testing "delete-entities deletes multiple entities and returns count"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          id3 #uuid "33333333-3333-3333-3333-333333333333"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          _ (sp/create-entity storage :user {:id id2 :name "Bob"})
          _ (sp/create-entity storage :user {:id id3 :name "Charlie"})
          deleted-count (binding [util/*max-statement-params* 2]
                          (sp/delete-entities storage :user [id1 id2 id3]))]
      (try
        (is (= 3 deleted-count))
        ;; Verify entities are gone
        (is (nil? (sp/read-entity storage :user id1)))
        (is (nil? (sp/read-entity storage :user id2)))
        (is (nil? (sp/read-entity storage :user id3)))
        (finally
          (sp/close storage)))))

  (testing "delete-entities with non-existent ids returns count of actually deleted"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id-nonexistent #uuid "99999999-9999-9999-9999-999999999999"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          deleted-count (sp/delete-entities storage :user [id1 id-nonexistent])]
      (try
        (is (= 1 deleted-count))
        (finally
          (sp/close storage)))))

  (testing "delete-entities with empty ids returns 0"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          deleted-count (sp/delete-entities storage :user [])]
      (try
        (is (zero? deleted-count))
        (finally
          (sp/close storage))))))


;; === Required field validation tests ===

;; === update-entities batch tests ===

(deftest batch-update-entities-test
  (testing "update-entities updates multiple entities"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          _ (sp/create-entity storage :user {:id id2 :name "Bob"})
          results (sp/update-entities storage :user
                                      [{:id id1 :name "Alice Updated"}
                                       {:id id2 :name "Bob Updated"}])]
      (try
        (is (= 2 (count results)))
        (is (= "Alice Updated" (:name (sp/read-entity storage :user id1))))
        (is (= "Bob Updated" (:name (sp/read-entity storage :user id2))))
        (finally
          (sp/close storage)))))

  (testing "update-entities with empty sequence returns empty"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          results (sp/update-entities storage :user [])]
      (try
        (is (empty? results))
        (finally
          (sp/close storage)))))

  (testing "update-entities throws for record without :id"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Each record must have :id"
              (sp/update-entities storage :user [{:name "No ID"}])))
        (finally
          (sp/close storage)))))

  (testing "update-entities throws for non-existent entity"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Entity not found"
              (sp/update-entities storage :user [{:id #uuid "11111111-1111-1111-1111-111111111111" :name "Test"}])))
        (finally
          (sp/close storage))))))


(deftest batch-update-clears-non-text-column-for-all-rows-test
  ;; A batch UPDATE that clears a NON-text column (here `:int`) to nil for
  ;; EVERY row in the batch has no non-nil sample to infer the VALUES cast
  ;; from. Pre-fix the NULL params typed as `text` → PG raised "column is
  ;; of type bigint but expression is of type text". The declared-type
  ;; fallback in `column-type-cast` supplies the right cast.
  (testing "clearing a kebab-case :int column to nil across a whole batch succeeds"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema
                   :fields {:name  {:uuid #uuid "00000000-0000-0000-0000-000000000002" :type :text}
                            :highest-score {:uuid #uuid "00000000-0000-0000-0000-000000000003" :type :int :nullable? true}})
          _ (sp/initialize storage schema)
          id1 #uuid "aaaaaaaa-0000-0000-0000-000000000001"
          id2 #uuid "aaaaaaaa-0000-0000-0000-000000000002"
          _ (sp/create-entity storage :user {:id id1 :name "A" :highest-score 10})
          _ (sp/create-entity storage :user {:id id2 :name "B" :highest-score 20})]
      (try
        (sp/update-entities storage :user [{:id id1 :highest-score nil}
                                           {:id id2 :highest-score nil}])
        (is (nil? (:highest-score (sp/read-entity storage :user id1))))
        (is (nil? (:highest-score (sp/read-entity storage :user id2))))
        (finally
          (sp/close storage))))))


;; === upsert-entities batch tests ===

(deftest batch-upsert-entities-test
  (testing "upsert-entities inserts new entities"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          results (sp/upsert-entities storage :user
                                      [{:id id1 :name "Alice"}
                                       {:id id2 :name "Bob"}])]
      (try
        (is (= 2 (count results)))
        (is (= "Alice" (:name (sp/read-entity storage :user id1))))
        (is (= "Bob" (:name (sp/read-entity storage :user id2))))
        (finally
          (sp/close storage)))))

  (testing "upsert-entities updates existing entities"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          results (sp/upsert-entities storage :user [{:id id1 :name "Alice Updated"}])]
      (try
        (is (= 1 (count results)))
        (is (= "Alice Updated" (:name (sp/read-entity storage :user id1))))
        (finally
          (sp/close storage)))))

  (testing "upsert-entities handles mix of inserts and updates"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          results (sp/upsert-entities storage :user
                                      [{:id id1 :name "Alice Updated"}
                                       {:id id2 :name "Bob New"}])]
      (try
        (is (= 2 (count results)))
        (is (= "Alice Updated" (:name (sp/read-entity storage :user id1))))
        (is (= "Bob New" (:name (sp/read-entity storage :user id2))))
        (finally
          (sp/close storage)))))

  (testing "upsert-entities with empty sequence returns empty"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          results (sp/upsert-entities storage :user [])]
      (try
        (is (empty? results))
        (finally
          (sp/close storage)))))

  (testing "upsert-entities throws for record without :id"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Each record must have :id"
              (sp/upsert-entities storage :user [{:name "No ID"}])))
        (finally
          (sp/close storage)))))

  (testing "upsert-entities throws for duplicate ids"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          dup-id #uuid "11111111-1111-1111-1111-111111111111"]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate IDs"
              (sp/upsert-entities storage :user [{:id dup-id :name "First"}
                                                 {:id dup-id :name "Second"}])))
        (finally
          (sp/close storage))))))


;; === batch size validation tests ===

(deftest batch-size-validation-test
  (testing "create-entities throws for duplicate ids"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          dup-id #uuid "11111111-1111-1111-1111-111111111111"]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate IDs"
              (sp/create-entities storage :user [{:id dup-id :name "First"}
                                                 {:id dup-id :name "Second"}])))
        (finally
          (sp/close storage)))))

  (testing "update-entities throws for duplicate ids"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          dup-id #uuid "11111111-1111-1111-1111-111111111111"
          _ (sp/create-entity storage :user {:id dup-id :name "Test"})]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate IDs"
              (sp/update-entities storage :user [{:id dup-id :name "First"}
                                                 {:id dup-id :name "Second"}])))
        (finally
          (sp/close storage))))))


;; === Required field validation tests ===

(deftest crud-required-field-validation-test
  (testing "create-entity throws when required field is missing"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}
                                          :email {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                                  :type :text}})]
      (sp/initialize storage schema)
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Required field 'email' is missing or nil"
              (sp/create-entity storage :user {:name "Alice"})))
        (finally
          (sp/close storage)))))

  (testing "create-entity throws when required field is nil"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})]
      (sp/initialize storage schema)
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Required field 'name' is missing or nil"
              (sp/create-entity storage :user {:name nil})))
        (finally
          (sp/close storage)))))

  (testing "create-entity allows nil for nullable field"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}
                                          :bio {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                                :type :text :nullable? true}})]
      (sp/initialize storage schema)
      (try
        (let [user (sp/create-entity storage :user {:name "Alice" :bio nil})]
          (is (= "Alice" (:name user)))
          (is (nil? (:bio user))))
        (finally
          (sp/close storage)))))

  (testing "create-entity allows missing nullable field"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}
                                          :bio {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                                :type :text :nullable? true}})]
      (sp/initialize storage schema)
      (try
        ;; :bio is not provided at all
        (let [user (sp/create-entity storage :user {:name "Alice"})]
          (is (= "Alice" (:name user))))
        (finally
          (sp/close storage)))))

  (testing "update-entity throws when setting required field to nil"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})]
      (sp/initialize storage schema)
      (try
        (let [user (sp/create-entity storage :user {:name "Alice"})]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Required field 'name' is missing or nil"
                (sp/update-entity storage :user (:id user) {:name nil}))))
        (finally
          (sp/close storage)))))

  (testing "update-entity allows setting nullable field to nil"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}
                                          :bio {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                                :type :text :nullable? true}})]
      (sp/initialize storage schema)
      (try
        (let [user (sp/create-entity storage :user {:name "Alice" :bio "Hello"})
              updated (sp/update-entity storage :user (:id user) {:bio nil})]
          (is (= "Alice" (:name updated)))
          (is (nil? (:bio updated))))
        (finally
          (sp/close storage))))))


;; === Query where-clause IN clause tests ===

(deftest query-entities-in-clause-test
  (testing "query-entities with vector value generates IN clause"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:id #uuid "11111111-1111-1111-1111-111111111111" :name "Alice"})
          _ (sp/create-entity storage :user {:id #uuid "22222222-2222-2222-2222-222222222222" :name "Bob"})
          _ (sp/create-entity storage :user {:id #uuid "33333333-3333-3333-3333-333333333333" :name "Charlie"})
          result (sp/query-entities storage :user {:name ["Alice" "Charlie"]})]
      (try
        (is (= 2 (count result)))
        (is (= #{"Alice" "Charlie"} (set (map :name result))))
        (finally
          (sp/close storage)))))

  (testing "query-entities with set value generates IN clause"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:id #uuid "11111111-1111-1111-1111-111111111111" :name "Alice"})
          _ (sp/create-entity storage :user {:id #uuid "22222222-2222-2222-2222-222222222222" :name "Bob"})
          result (sp/query-entities storage :user {:name #{"Alice" "Bob"}})]
      (try
        (is (= 2 (count result)))
        (is (= #{"Alice" "Bob"} (set (map :name result))))
        (finally
          (sp/close storage)))))

  (testing "query-entities with single-element vector IN clause"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:id #uuid "11111111-1111-1111-1111-111111111111" :name "Alice"})
          _ (sp/create-entity storage :user {:id #uuid "22222222-2222-2222-2222-222222222222" :name "Bob"})
          result (sp/query-entities storage :user {:name ["Alice"]})]
      (try
        (is (= 1 (count result)))
        (is (= "Alice" (:name (first result))))
        (finally
          (sp/close storage)))))

  (testing "query-entities with IN clause matching no records returns empty"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:id #uuid "11111111-1111-1111-1111-111111111111" :name "Alice"})
          result (sp/query-entities storage :user {:name ["Nonexistent" "Missing"]})]
      (try
        (is (empty? result))
        (finally
          (sp/close storage)))))

  (testing "query-entities with IN clause on UUID field"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          id3 #uuid "33333333-3333-3333-3333-333333333333"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          _ (sp/create-entity storage :user {:id id2 :name "Bob"})
          _ (sp/create-entity storage :user {:id id3 :name "Charlie"})
          result (sp/query-entities storage :user {:id [id1 id3]})]
      (try
        (is (= 2 (count result)))
        (is (= #{"Alice" "Charlie"} (set (map :name result))))
        (finally
          (sp/close storage))))))


;; === Query with nil where returns all ===

(deftest query-entities-nil-where-test
  (testing "query-entities with nil where returns all entities"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:id #uuid "11111111-1111-1111-1111-111111111111" :name "Alice"})
          _ (sp/create-entity storage :user {:id #uuid "22222222-2222-2222-2222-222222222222" :name "Bob"})
          result (sp/query-entities storage :user nil)]
      (try
        (is (= 2 (count result)))
        (is (= #{"Alice" "Bob"} (set (map :name result))))
        (finally
          (sp/close storage))))))


;; === Update-entities: only-id records (no update columns) ===

(deftest batch-update-entities-only-id-test
  (testing "update-entities with only :id verifies existence and returns current records"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          _ (sp/create-entity storage :user {:id id2 :name "Bob"})
          results (sp/update-entities storage :user [{:id id1} {:id id2}])]
      (try
        (is (= 2 (count results)))
        ;; Records should be returned unchanged
        (is (= "Alice" (:name (first (filter #(= id1 (:id %)) results)))))
        (is (= "Bob" (:name (first (filter #(= id2 (:id %)) results)))))
        (finally
          (sp/close storage)))))

  (testing "update-entities with only :id throws for non-existent entity"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          missing-id #uuid "99999999-9999-9999-9999-999999999999"]
      (try
        (let [ex (try
                   (sp/update-entities storage :user [{:id id1} {:id missing-id}])
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= :not-found (:type (ex-data ex))))
          (is (= [missing-id] (:missing-ids (ex-data ex)))))
        (finally
          (sp/close storage))))))


;; === Update-entities with boolean field (type inference) ===

(deftest batch-update-entities-boolean-field-test
  (testing "update-entities correctly handles boolean fields"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}
                                          :active {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                                   :type :bool}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          _ (sp/create-entity storage :user {:id id1 :name "Alice" :active true})
          _ (sp/create-entity storage :user {:id id2 :name "Bob" :active true})
          results (sp/update-entities storage :user
                                      [{:id id1 :active false}
                                       {:id id2 :active false}])]
      (try
        (is (= 2 (count results)))
        (is (false? (:active (sp/read-entity storage :user id1))))
        (is (false? (:active (sp/read-entity storage :user id2))))
        (finally
          (sp/close storage))))))


;; === Create-entities unique violation wrapping ===

(deftest batch-create-entities-unique-violation-test
  (testing "create-entities wraps unique violation with batch context"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}}
                                 :constraints [{:type :unique :fields [:name]}])
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:name "Alice"})]
      (try
        (let [ex (try
                   (sp/create-entities storage :user
                                       [{:name "Bob"}
                                        {:name "Alice"}])  ; duplicate
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= :unique-violation (:type (ex-data ex))))
          ;; Should have batch context
          (is (contains? (ex-data ex) :batch-size)))
        (finally
          (sp/close storage))))))


;; === Update-entities unique violation wrapping ===

(deftest batch-update-entities-unique-violation-test
  (testing "update-entities wraps unique violation with batch context"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}}
                                 :constraints [{:type :unique :fields [:name]}])
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          _ (sp/create-entity storage :user {:id id2 :name "Bob"})]
      (try
        (let [ex (try
                   (sp/update-entities storage :user
                                       [{:id id2 :name "Alice"}])  ; conflicts with id1
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= :unique-violation (:type (ex-data ex))))
          (is (contains? (ex-data ex) :batch-size)))
        (finally
          (sp/close storage))))))


;; === Upsert-entities count mismatch ===

(deftest batch-upsert-count-mismatch-test
  (testing "throws batch-upsert-mismatch when returned rows don't match input count"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)]
      (try
        (binding [util/*jdbc-override*
                  {:execute! (fn [ds query opts]
                               (let [result (jdbc/execute! ds query opts)]
                                 ;; If this is an INSERT ON CONFLICT (upsert), drop one row
                                 (if (and (vector? query)
                                          (string? (first query))
                                          (str/includes? (first query) "ON CONFLICT"))
                                   (drop-last result)
                                   result)))}]
          (let [ex (try
                     (sp/upsert-entities storage :user
                                         [{:id #uuid "11111111-1111-1111-1111-111111111111" :name "Alice"}
                                          {:id #uuid "22222222-2222-2222-2222-222222222222" :name "Bob"}
                                          {:id #uuid "33333333-3333-3333-3333-333333333333" :name "Charlie"}])
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex))
            (is (= :batch-upsert-mismatch (:type (ex-data ex))))
            (is (= 3 (:expected-count (ex-data ex))))
            (is (= 2 (:actual-count (ex-data ex))))))
        (finally
          (sp/close storage))))))


;; === Upsert-entities unique violation wrapping ===

(deftest batch-upsert-entities-sql-error-wrapping-test
  (testing "upsert-entities wraps SQL errors with batch context"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})]
      (try
        (sp/initialize storage schema)
        ;; Force a SQL error by injecting a throw through the jdbc seam
        (binding [util/*jdbc-override*
                  {:execute! (fn [ds query opts]
                               (if (and (vector? query)
                                        (string? (first query))
                                        (str/includes? (first query) "ON CONFLICT"))
                                 (throw (java.sql.SQLException. "simulated error" "23505"))
                                 (jdbc/execute! ds query opts)))}]
          (let [ex (try
                     (sp/upsert-entities storage :user
                                         [{:id #uuid "11111111-1111-1111-1111-111111111111" :name "Alice"}])
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex))
            (is (contains? (ex-data ex) :batch-size))))
        (finally
          (sp/close storage))))))


;; Slots are immutable post-create, so there is no "block update/delete
;; with descendants" constraint to test.


;; === Create-entities with heterogeneous fields (different records have different fields) ===

^:integration
(deftest batch-create-entities-heterogeneous-fields-test
  (testing "create-entities handles records with different field sets"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}
                                          :bio {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                                :type :text :nullable? true}})
          _ (sp/initialize storage schema)]
      (try
        ;; One record has bio, the other doesn't
        (let [results (sp/create-entities storage :user
                                          [{:name "Alice" :bio "Hello"}
                                           {:name "Bob"}])]
          (is (= 2 (count results)))
          (let [alice (first (filter #(= "Alice" (:name %)) results))
                bob (first (filter #(= "Bob" (:name %)) results))]
            (is (= "Hello" (:bio alice)))
            (is (nil? (:bio bob)))))
        (finally
          (sp/close storage))))))


;; === Update-entities with heterogeneous fields ===

(deftest batch-update-entities-heterogeneous-fields-test
  (testing "update-entities handles records updating same nullable field"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}
                                          :bio {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                                :type :text :nullable? true}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          _ (sp/create-entity storage :user {:id id1 :name "Alice" :bio "old1"})
          _ (sp/create-entity storage :user {:id id2 :name "Bob" :bio "old2"})]
      (try
        ;; Both update bio field
        (let [results (sp/update-entities storage :user
                                          [{:id id1 :bio "new1"}
                                           {:id id2 :bio "new2"}])]
          (is (= 2 (count results)))
          (is (= "new1" (:bio (sp/read-entity storage :user id1))))
          (is (= "new2" (:bio (sp/read-entity storage :user id2)))))
        (finally
          (sp/close storage))))))


;; === Query with multiple where conditions ===

(deftest query-entities-multiple-conditions-test
  (testing "query-entities with multiple where conditions uses AND"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}
                                          :bio {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                                :type :text :nullable? true}})
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:name "Alice" :bio "dev"})
          _ (sp/create-entity storage :user {:name "Bob" :bio "dev"})
          _ (sp/create-entity storage :user {:name "Alice" :bio "mgr"})]
      (try
        ;; Both conditions must match
        (let [result (sp/query-entities storage :user {:name "Alice" :bio "dev"})]
          (is (= 1 (count result)))
          (is (= "Alice" (:name (first result))))
          (is (= "dev" (:bio (first result)))))
        (finally
          (sp/close storage)))))

  (testing "query-entities with equality and nil conditions combined"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}
                                          :bio {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                                :type :text :nullable? true}})
          _ (sp/initialize storage schema)
          _ (sp/create-entity storage :user {:name "Alice" :bio nil})
          _ (sp/create-entity storage :user {:name "Bob" :bio "dev"})
          _ (sp/create-entity storage :user {:name "Charlie" :bio nil})]
      (try
        (let [result (sp/query-entities storage :user {:name "Alice" :bio nil})]
          (is (= 1 (count result)))
          (is (= "Alice" (:name (first result)))))
        (finally
          (sp/close storage))))))


;; ============================================================================
;; query-entities 4-arg (opts) — :order-by / :limit / :offset
;;
;; The protocol's 4-arg variant lets callers push ORDER BY / LIMIT /
;; OFFSET into the SQL query instead of fetching everything and
;; paging in Clojure. Used by `resolve-fn-version-id` to grab the
;; latest version in O(1).
;; ============================================================================

(defn- seed-users
  [storage names-and-bios]
  (let [schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                               :type :text}
                                        :bio {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                              :type :text
                                              :nullable? true}})]
    (sp/initialize storage schema)
    (doseq [[n bio] names-and-bios]
      (sp/create-entity storage :user {:name n :bio bio}))))


(deftest query-entities-opts-order-by-asc-test
  (let [storage (setup/create-test-storage)]
    (try
      (seed-users storage [["Charlie" "c"] ["Alice" "a"] ["Bob" "b"]])
      (let [result (sp/query-entities storage :user {}
                                      {:order-by [[:name :asc]]})]
        (testing ":order-by [[:name :asc]] sorts alphabetically"
          (is (= ["Alice" "Bob" "Charlie"] (mapv :name result)))))
      (finally (sp/close storage)))))


(deftest query-entities-opts-order-by-desc-test
  (let [storage (setup/create-test-storage)]
    (try
      (seed-users storage [["Alice" "a"] ["Bob" "b"] ["Charlie" "c"]])
      (let [result (sp/query-entities storage :user {}
                                      {:order-by [[:name :desc]]})]
        (testing ":order-by [[:name :desc]] sorts reverse-alphabetically"
          (is (= ["Charlie" "Bob" "Alice"] (mapv :name result)))))
      (finally (sp/close storage)))))


(deftest query-entities-opts-limit-test
  (let [storage (setup/create-test-storage)]
    (try
      (seed-users storage [["Alice" "a"] ["Bob" "b"] ["Charlie" "c"]])
      (let [result (sp/query-entities storage :user {}
                                      {:order-by [[:name :asc]] :limit 2})]
        (testing ":limit caps row count"
          (is (= 2 (count result)))
          (is (= ["Alice" "Bob"] (mapv :name result)))))
      (finally (sp/close storage)))))


(deftest query-entities-opts-offset-test
  (let [storage (setup/create-test-storage)]
    (try
      (seed-users storage [["Alice" "a"] ["Bob" "b"] ["Charlie" "c"]])
      (let [result (sp/query-entities storage :user {}
                                      {:order-by [[:name :asc]] :offset 1})]
        (testing ":offset skips the first N rows"
          (is (= ["Bob" "Charlie"] (mapv :name result)))))
      (finally (sp/close storage)))))


(deftest query-entities-opts-pagination-test
  (let [storage (setup/create-test-storage)]
    (try
      (seed-users storage [["a1" "x"] ["a2" "x"] ["a3" "x"] ["a4" "x"] ["a5" "x"]])
      (testing "page 1 of 2 (limit=2, offset=0)"
        (is (= ["a1" "a2"]
               (mapv :name
                     (sp/query-entities storage :user {}
                                        {:order-by [[:name :asc]]
                                         :limit 2 :offset 0})))))
      (testing "page 2 (limit=2, offset=2)"
        (is (= ["a3" "a4"]
               (mapv :name
                     (sp/query-entities storage :user {}
                                        {:order-by [[:name :asc]]
                                         :limit 2 :offset 2})))))
      (testing "page 3 (limit=2, offset=4) — partial"
        (is (= ["a5"]
               (mapv :name
                     (sp/query-entities storage :user {}
                                        {:order-by [[:name :asc]]
                                         :limit 2 :offset 4})))))
      (finally (sp/close storage)))))


(deftest query-entities-opts-combined-with-where-test
  (let [storage (setup/create-test-storage)]
    (try
      (seed-users storage [["Alice" "x"] ["Bob" "y"] ["Charlie" "x"]])
      (let [result (sp/query-entities storage :user {:bio "x"}
                                      {:order-by [[:name :asc]]})]
        (testing "opts compose with the where filter"
          (is (= ["Alice" "Charlie"] (mapv :name result)))))
      (finally (sp/close storage)))))


(deftest query-entities-opts-nil-passes-through-test
  (let [storage (setup/create-test-storage)]
    (try
      (seed-users storage [["A" "a"] ["B" "b"]])
      (testing "nil opts behaves like the 3-arg form"
        (is (= 2 (count (sp/query-entities storage :user {} nil)))))
      (testing "empty-map opts behaves like the 3-arg form"
        (is (= 2 (count (sp/query-entities storage :user {} {})))))
      (finally (sp/close storage)))))


(deftest query-entities-opts-validation-rejects-bad-shape-test
  (let [storage (setup/create-test-storage)]
    (try
      (seed-users storage [["A" "a"]])
      (testing "unknown key rejected"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown :opts key"
              (sp/query-entities storage :user {} {:bogus 1}))))
      (testing ":limit must be non-negative integer"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #":limit must be"
              (sp/query-entities storage :user {} {:limit -1})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #":limit must be"
              (sp/query-entities storage :user {} {:limit "10"}))))
      (testing ":offset must be non-negative integer"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #":offset must be"
              (sp/query-entities storage :user {} {:offset -5}))))
      (testing ":order-by must be vec of [col :asc/:desc] pairs"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #":order-by must be"
              (sp/query-entities storage :user {} {:order-by [[:name :sideways]]})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #":order-by must be"
              (sp/query-entities storage :user {} {:order-by [["name" :asc]]}))))
      (testing "opts must be a map"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #":opts must be a map"
              (sp/query-entities storage :user {} [:not :a :map]))))
      (finally (sp/close storage)))))


;; === build-batch-update-sql — per-cell PG type cast sentinels ===

(deftest batch-update-entities-timestamptz-field-test
  (testing "update-entities — :timestamptz column triggers per-cell CAST AS TIMESTAMPTZ"
    ;; Sentinel for the `instance? java.time.Instant` branch of
    ;; `column-type-cast`. boolean is already covered above; uuid
    ;; + bigint exercised indirectly via :id and integer fields,
    ;; but timestamptz had no direct test before the HoneySQL
    ;; migration — without the cast, JDBC would bind `Instant` as
    ;; the wrong PG type and a future-`org.postgresql.util.PSQLException`
    ;; "could not infer column type" would slip through.
    (let [storage (setup/create-test-storage)
          schema (th/make-schema
                   :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                   :type :text}
                            :last-seen {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                        :type :timestamptz :nullable? true}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          t1 (java.time.Instant/parse "2026-01-01T00:00:00Z")
          t2 (java.time.Instant/parse "2026-06-19T12:00:00Z")
          _ (sp/create-entity storage :user {:id id1 :name "Alice"})
          _ (sp/create-entity storage :user {:id id2 :name "Bob"})
          results (sp/update-entities storage :user
                                      [{:id id1 :last-seen t1}
                                       {:id id2 :last-seen t2}])]
      (try
        (is (= 2 (count results)))
        ;; Read-back may surface as Instant or Timestamp depending on
        ;; codec decode; what we're actually testing is that the
        ;; batch UPDATE survived (no "expression is of type text"
        ;; error from PG inferring the wrong parameter type) AND
        ;; round-tripped the EPOCH value.
        (let [r1 (:last-seen (sp/read-entity storage :user id1))
              r2 (:last-seen (sp/read-entity storage :user id2))
              ->epoch (fn [v]
                        (cond
                          (instance? java.time.Instant v) (java.time.Instant/.toEpochMilli v)
                          (instance? java.sql.Timestamp v) (java.sql.Timestamp/.getTime v)))]
          (is (= (java.time.Instant/.toEpochMilli t1) (->epoch r1))
              "row 1 :last-seen round-trips to the same epoch ms")
          (is (= (java.time.Instant/.toEpochMilli t2) (->epoch r2))
              "row 2 :last-seen round-trips to the same epoch ms"))
        (finally
          (sp/close storage))))))


(deftest batch-update-entities-partial-column-coverage-test
  (testing "update-entities — heterogeneous batch (row A updates :name, row B updates :bio)"
    ;; Exercises `collect-batch-columns` + per-cell nil handling.
    ;; Each row provides a different column; the resulting VALUES
    ;; clause must NULL-fill the column the row doesn't supply, AND
    ;; `column-type-cast`'s "first non-nil sample" must look past
    ;; the missing row to find the type. Without the migration's
    ;; correctness this either errors on missing key or pins the
    ;; wrong PG cast.
    (let [storage (setup/create-test-storage)
          schema (th/make-schema
                   :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                   :type :text :nullable? true}
                            :bio {:uuid #uuid "00000000-0000-0000-0000-000000000003"
                                  :type :text :nullable? true}})
          _ (sp/initialize storage schema)
          id1 #uuid "11111111-1111-1111-1111-111111111111"
          id2 #uuid "22222222-2222-2222-2222-222222222222"
          _ (sp/create-entity storage :user {:id id1 :name "Alice" :bio "dev"})
          _ (sp/create-entity storage :user {:id id2 :name "Bob"   :bio "ops"})
          ;; Row 1 updates :name only; Row 2 updates :bio only.
          results (sp/update-entities storage :user
                                      [{:id id1 :name "Alice2"}
                                       {:id id2 :bio "ops2"}])]
      (try
        (is (= 2 (count results)))
        ;; Each row's untouched field is overwritten to nil by the
        ;; batch UPDATE (current semantics — the entire row gets
        ;; rewritten from the merged column set, not delta-patched).
        (let [r1 (sp/read-entity storage :user id1)
              r2 (sp/read-entity storage :user id2)]
          (is (= "Alice2" (:name r1)) "row 1 :name updated")
          (is (nil? (:bio r1)) "row 1 :bio NULL'd (no supplied value)")
          (is (nil? (:name r2)) "row 2 :name NULL'd (no supplied value)")
          (is (= "ops2" (:bio r2)) "row 2 :bio updated"))
        (finally
          (sp/close storage))))))


(deftest query-entities-empty-collection-where-returns-empty
  (testing "an empty-collection where-value yields [] (not an invalid `IN ()`)"
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:name {:uuid #uuid "00000000-0000-0000-0000-000000000002"
                                                 :type :text}})
          _ (sp/initialize storage schema)]
      (try
        (sp/create-entity storage :user {:id (random-uuid) :name "Alice"})
        (is (= [] (sp/query-entities storage :user {:id []}))
            "empty vector → [] (matches nothing)")
        (is (= [] (sp/query-entities storage :user {:name #{}}))
            "empty set → [] (matches nothing)")
        (finally
          (sp/close storage))))))


;; Fresh-boot killer: JDBC PreparedStatements cap at 65,535
;; bind params, and params scale rows × columns — a row-count cap can't
;; guard it. The batch ops chunk by parameter budget; this drives each op
;; past the budget (12k rows × 6 cols = 72k params) and asserts the full
;; result comes back. `*max-batch-size*` is bound up like the trusted
;; bootstrap path does — the row cap is a USER-write guard, not a
;; statement-shape law.
(deftest batch-ops-chunk-past-the-statement-param-limit
  (binding [sp-config/*max-batch-size* 100000]
    (let [storage (setup/create-test-storage)
          schema (th/make-schema :fields {:f1 {:uuid #uuid "00000000-0000-0000-0000-000000000011" :type :text}
                                          :f2 {:uuid #uuid "00000000-0000-0000-0000-000000000012" :type :text}
                                          :f3 {:uuid #uuid "00000000-0000-0000-0000-000000000013" :type :text}
                                          :f4 {:uuid #uuid "00000000-0000-0000-0000-000000000014" :type :text}
                                          :f5 {:uuid #uuid "00000000-0000-0000-0000-000000000015" :type :text}})
          _ (sp/initialize storage schema)
          n 12000
          rows (mapv (fn [i]
                       {:id (random-uuid)
                        :f1 (str "a" i) :f2 (str "b" i) :f3 (str "c" i)
                        :f4 (str "d" i) :f5 (str "e" i)})
                     (range n))]
      (testing "create-entities chunks the INSERT and returns every row"
        (let [created (sp/create-entities storage :user rows)]
          (is (= n (count created)))))
      (testing "upsert-entities chunks the INSERT..ON CONFLICT and updates every row"
        (let [upserted (sp/upsert-entities storage :user (mapv #(assoc % :f1 "upd") rows))]
          (is (= n (count upserted)))
          (is (every? #(= "upd" (:f1 %)) upserted))))
      (testing "update-entities chunks UPDATE..FROM VALUES and updates every row"
        (let [updated (sp/update-entities storage :user (mapv #(assoc % :f2 "upd2") rows))]
          (is (= n (count updated)))
          (is (every? #(= "upd2" (:f2 %)) updated)))))))
