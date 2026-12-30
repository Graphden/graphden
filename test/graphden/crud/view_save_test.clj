(ns ^:serial graphden.crud.view-save-test
  "Save view against real versioned PostgreSQL: identity round trips and
   rollback of partial graph writes, including their version rows. Serial
   because failure injection temporarily replaces the publication function."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.entities :as entities]
    [graphden.crud.entities.views :as read-views]
    [graphden.crud.type-check :as type-check]
    [graphden.crud.views :as views]
    [graphden.executor.context :as context]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.rows :as rows]
    [graphden.input.stored-implementations :as implementations]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.tx :as tx]
    [graphden.util.counters :as counters]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.input :as input-storage]
    [next.jdbc :as jdbc]))


(use-fixtures :once (setup/create-container-fixture) exec/with-isolated-rich-types)


(defn- install-view-base!
  [storage]
  (let [input (sp/create-entity storage :fn {:name "view-fields"})
        template-id (random-uuid)
        base (binding [access/*package-input-types* {template-id (:id input)}]
               (sp/create-entity storage :fn {:id template-id :name "filter-template" :return-type-fn-id (:jsonb setup/primitive-fn-ids) :input-type-fn-id (:id input)}))
        const-row (setup/create-base-fn! storage "const")
        value-slot (setup/create-slot! storage "value" :any)
        _ (setup/attach-slot! storage (:id const-row) (:id value-slot) 0)
        slots (into {} (map-indexed
                         (fn [position [arg type]]
                           (let [slot (setup/create-slot! storage (name arg) type)]
                             (setup/attach-slot! storage (:id input) (:id slot) position)
                             [arg (:id slot)]))
                         [[:name :text] [:uses :fn-ref] [:also :fn-ref]
                          [:uses-all :sequence] [:also-all :sequence]
                          [:effects :sequence] [:kinds :sequence] [:problems :sequence]
                          [:namespaces :sequence] [:exclude :sequence] [:unused :bool]]))]
    {:id (:id base) :slots slots}))


(defn- with-storage
  [f]
  (let [storage (setup/create-versioned-test-storage 6)]
    (try
      (let [root (install-view-base! storage)]
        (f storage (assoc (context/create-context {:storage storage}) :view-template-id (:id root)) root))
      (finally (sp/close storage)))))


(defn- save!
  [ctx body]
  ;; Transaction tests supply trusted command fixtures. Wire validation is
  ;; exercised through the shipped graph in view-save-graph-test.
  (views/save! ctx (update body :filters read-views/normalise-filters)))


(defn- counts
  [storage]
  (into {} (map (fn [entity]
                  [entity (count (sp/query-entities (vs/unwrap storage) entity {}))]))
        [:fn :fn-version :input-binding :input-binding-version]))


(defn- create-child!
  [storage name parent]
  (let [id (random-uuid)
        input (:input-type-fn-id (sp/read-entity storage :fn parent))]
    (binding [access/*package-input-types* {id input}]
      (sp/create-entity storage :fn {:id id :name name :input-type-fn-id input :parent-ids [parent]}))))


(defn- value!
  [storage owner field value]
  (setup/create-input! storage owner [field] {:expression-kind "value" :value-present true :value value}))


(defn- reference!
  [storage owner field target]
  (setup/create-input! storage owner [field] {:expression-kind "ref" :ref-fn-id target}))


(deftest save-replaces-canonical-source-binding-of-manually-authored-view
  (with-storage
    (fn [storage ctx {:keys [id slots]}]
      (let [source (setup/create-slot! storage "name" :text)
            _ (sp/update-entity storage :slot (:name slots) {:source-slot-id (:id source)})
            view (create-child! storage "manual-view" id)
            _ (setup/create-input! storage (:id view) [(:name slots)] {:expression-kind "value" :value "old" :value-present true})
            result (save! ctx {:id (:id view) :name "manual-view"
                               :filters {:name "new"}})
            own (sp/query-entities storage :input-binding {:fn-id (:id view)})]
        (is (true? (:committed result)) (pr-str result))
        (is (= "new" (get-in result [:view :filters :name])))
        (is (= #{(:name slots)} (set (map (comp first rows/uuid-path :target-path) own)))
            "the old source binding is gone and Save owns one public clause")))))


(deftest create-id-is-create-only-and-never-revives-an-existing-identity
  (with-storage
    (fn [storage ctx _]
      (let [proposed (random-uuid)
            body {:create-id proposed :name "proposed-view" :filters {:name "match"}}
            result (save! ctx body)]
        (is (true? (:committed result)))
        (is (= proposed (get-in result [:view :id])))
        (binding [vs/*tombstone-delete?* true]
          (sp/delete-entity storage :fn proposed))
        (let [before (counts storage)
              collision (save! ctx (assoc body :name "must-not-revive"))]
          (is (false? (:committed collision)))
          (is (= 409 (:http-status collision)))
          (is (= before (counts storage)))
          (is (nil? (sp/read-entity storage :fn proposed))))))))


(deftest denied-update-never-reads-or-diagnoses-the-existing-composition
  (with-storage
    (fn [storage ctx {:keys [id slots]}]
      (let [literal (create-child! storage "private-literal-view" id)
            computed (create-child! storage "private-computed-view" id)
            computation (setup/create-base-fn! storage "private-filter-computation")
            _ (value! storage (:id literal) (:name slots) "private-name")
            _ (reference! storage (:id computed) (:name slots) (:id computation))
            query sp/query-entities
            reads (atom [])
            before (counts storage)
            results (with-redefs [writer/assert-write-authorized!
                                  (fn [_ _ _ _]
                                    (throw (ex-info "The view update is not allowed"
                                                    {:type :authz/forbidden})))
                                  sp/query-entities
                                  (fn [active entity params]
                                    (when (#{:input-binding :fn-slot :slot} entity)
                                      (swap! reads conj entity))
                                    (query active entity params))]
                      (mapv #(save! ctx {:id % :name "attempted-update"
                                         :filters {:name "replacement"}})
                            [(:id literal) (:id computed) (random-uuid)]))]
        (is (every? #(= 403 (:http-status %)) results))
        (is (apply = (map #(select-keys % [:error :error-data :http-status]) results)))
        (is (every? #(false? (:committed %)) results))
        (is (empty? @reads) "Authorization precedes bindings, slots and computed-clause diagnostics")
        (is (= before (counts storage)))))))


(deftest saves-all-reference-clauses-and-problems-with-stable-identities
  (with-storage
    (fn [storage ctx {:keys [id slots]}]
      (let [a (setup/create-base-fn! storage "save-target-a")
            b (setup/create-base-fn! storage "save-target-b")
            view-a (create-child! storage "view-a" id)
            view-b (create-child! storage "view-b" id)
            _ (value! storage (:id view-a) (:name slots) "target")
            _ (value! storage (:id view-b) (:name slots) "save")
            filters {:uses [(:id a) (:id b)] :views [(:id view-a) (:id view-b)]
                     :problems ["type-errors" "failed"]}
            before-cold-save (counters/snapshot)
            batches (atom [])
            validate! input-storage/validate-candidates!
            result (with-redefs [input-storage/validate-candidates!
                                 (fn [base branch rows]
                                   (swap! batches conj (count rows))
                                   (validate! base branch rows))]
                     (save! ctx {:name "saved-view" :filters filters}))
            after-cold-save (counters/snapshot)
            saved-id (get-in result [:view :id])
            initial (sp/query-entities storage :input-binding {:fn-id saved-id})]
        (is (true? (:committed result)))
        ;; Publishing the view fills this new context's
        ;; graph cache once. Later writes must reuse and splice that snapshot.
        (is (= 1 (get (counters/delta-since before-cold-save) :registry/delta-read-graph 0)))
        (is (= 3 (count initial)))
        (is (= [3] @batches) "All three clauses share one structural validation")
        (is (= (read-views/normalise-filters filters)
               (read-views/normalise-filters (get-in result [:view :filters]))))
        (sp/update-entity storage :fn (:id a) {:name "renamed-target"})
        (let [changed (save! ctx {:id saved-id :name "renamed-view"
                                  :filters (assoc filters :name "save")})]
          (is (true? (:committed changed)))
          (is (every? (set (map :id (sp/query-entities storage :input-binding {:fn-id saved-id}))) (map :id initial))
              "Changing a different field preserves previous clause identities")
          (is (= (:filters (:view changed))
                 (:filters (some #(when (= saved-id (:id %)) %) (entities/list-explorer-views ctx)))))
          (is (= #{(:id a) (:id b)} (set (get-in changed [:view :filters :uses])))))
        (is (= [id] (:parent-ids (sp/read-entity storage :fn saved-id))))
        (let [legacy (create-child! storage "legacy-view" id)
              old-binding (reference! storage (:id legacy) (:uses slots) (:id a))
              upgraded (save! ctx {:id (:id legacy) :name "legacy-view"
                                   :filters {:uses [(:id a) (:id b)]}})]
          (is (true? (:committed upgraded)))
          (is (= #{(:id a) (:id b)} (set (get-in upgraded [:view :filters :uses]))))
          (is (nil? (sp/read-entity storage :input-binding (:id old-binding))))
          (is (= (:fn-ref setup/primitive-fn-ids)
                 (:type-fn-id (sp/read-entity storage :slot (:uses slots))))))
        (is (zero? (get (counters/delta-since after-cold-save) :registry/delta-read-graph 0))
            "Updating and upgrading views reuse the warm graph snapshot")))))


(deftest a-late-input-failure-rolls-back-the-whole-view-and-history
  (with-storage
    (fn [storage ctx _]
      (let [a (setup/create-base-fn! storage "rollback-a")
            b (setup/create-base-fn! storage "rollback-b")
            proposed (random-uuid)
            before (counts storage)
            published (atom [])]
        (jdbc/execute! (tx/datasource storage)
                       ["CREATE FUNCTION reject_second_view_item() RETURNS trigger AS $$
                           BEGIN
                             IF NEW.value_present THEN RAISE EXCEPTION 'injected late input failure'; END IF;
                             RETURN NEW;
                           END;
                         $$ LANGUAGE plpgsql"])
        (jdbc/execute! (tx/datasource storage)
                       ["CREATE TRIGGER reject_second_view_item BEFORE INSERT ON input_binding_version
                          FOR EACH ROW EXECUTE FUNCTION reject_second_view_item()"])
        (let [outcome (with-redefs [entities/publish-write! (fn [& args] (swap! published conj args))]
                        (try (save! ctx {:create-id proposed :name "rolled-back-view"
                                         :filters {:uses [(:id a) (:id b)]}})
                             (catch Exception _ :sql-failure)))]
          (is (not (true? (:committed outcome))))
          (is (= before (counts storage)))
          (is (empty? @published))
          (is (nil? (sp/read-entity (vs/unwrap storage) :fn proposed)))
          (is (empty? (sp/query-entities storage :fn {:name "rolled-back-view"}))))))))


(defn- wait-for-writer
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


(deftest waiting-create-rechecks-the-proposed-identity-before-any-write
  (with-storage
    (fn [storage ctx _]
      (let [proposed (random-uuid)
            entered (promise)
            release (promise)
            holder (future
                     (writer/call-with-write
                       storage :graph
                       (fn [bound]
                         (sp/create-entity bound :fn {:id proposed :name "winning-identity"})
                         (deliver entered (counts bound))
                         (deref release 15000 :timeout))))]
        (try
          (let [after-create (deref entered 10000 :timeout)
                saving (future (save! ctx {:create-id proposed :name "losing-view"
                                           :filters {:name "match"}}))]
            (try
              (is (map? after-create))
              (is (wait-for-writer storage))
              (deliver release true)
              (let [result (deref saving 15000 :timeout)]
                (is (false? (:committed result)))
                (is (= 409 (:http-status result)))
                (is (= after-create (counts storage)))
                (is (= "winning-identity" (:name (sp/read-entity storage :fn proposed)))))
              (finally (deliver release true) (future-cancel saving))))
          (finally
            (deliver release true)
            (deref holder 15000 :timeout)
            (future-cancel holder)))))))


(deftest waiting-save-rechecks-inherited-final-clauses-before-renaming
  (with-storage
    (fn [storage ctx {:keys [id slots]}]
      (let [parent (create-child! storage "final-parent" id)
            child (create-child! storage "final-child" (:id parent))
            entered (promise)
            release (promise)
            holder (future
                     (writer/call-with-write
                       storage :graph
                       (fn [bound]
                         (value! bound (:id parent) (:name slots) "fixed-filter")
                         (deliver entered (counts bound))
                         (deref release 15000 :timeout))))]
        (try
          (let [after-parent (deref entered 10000 :timeout)
                saving (future (save! ctx {:id (:id child) :name "must-not-rename" :filters {}}))]
            (try
              (is (map? after-parent))
              (is (wait-for-writer storage))
              (deliver release true)
              (let [result (deref saving 15000 :timeout)]
                (is (false? (:committed result)))
                (is (= 400 (:http-status result)))
                (is (= after-parent (counts storage)))
                (is (= "final-child" (:name (sp/read-entity storage :fn (:id child))))))
              (finally (deliver release true) (future-cancel saving))))
          (finally
            (deliver release true)
            (deref holder 15000 :timeout)
            (future-cancel holder)))))))


(deftest postcommit-publication-failure-does-not-report-a-rollback
  (with-storage
    (fn [storage ctx _]
      (let [result (with-redefs [entities/publish-write! (fn [& _] (throw (ex-info "publication failed" {})))]
                     (save! ctx {:name "committed-view" :filters {:name "member"}}))]
        (is (true? (:ok result)))
        (is (true? (:committed result)))
        (is (= 1 (count (:publication-warnings result))))
        (is (= "committed-view" (:name (sp/read-entity storage :fn (get-in result [:view :id])))))))))


(deftest saved-view-publishes-its-inherited-effect-signature
  (with-storage
    (fn [_storage ctx base]
      (let [id (:id base)
            signature {:fn-id id :name :filter-template :return :jsonb :effects #{:db}
                       :args {:name :text :uses :fn-ref :also :fn-ref :uses-all :sequence :also-all :sequence
                              :effects :sequence :kinds :sequence :problems :sequence :namespaces :sequence
                              :exclude :sequence :unused :bool}}]
        (with-redefs [implementations/boot-native-roots (fn [_ _] {id {:impl identity :signature signature}})]
          (let [created (save! ctx {:name "effect-view" :filters {:name "member" :kinds ["fn"]}})
                id (get-in created [:view :id])]
            (is (true? (:ok created)))
            (is (= #{:db} (:effects (registry/rich-type-of-id id))))
            (is (= :jsonb (:return (registry/rich-type-of-id id))))
            (let [edited (save! ctx {:id id :name "edited-effect-view" :filters {:name "changed" :kinds ["fn"]}})]
              (is (= id (get-in edited [:view :id])))
              (is (= #{:db} (:effects (registry/rich-type-of-id id))))
              (is (= "edited-effect-view" (get-in edited [:view :name]))))))))))


(deftest postcommit-type-refresh-failure-does-not-report-a-rollback
  (with-storage
    (fn [storage ctx _]
      (let [result (with-redefs [type-check/type-check-fn-and-dependents!
                                 (fn [& _] (throw (ex-info "type refresh failed" {})))]
                     (save! ctx {:name "committed-type-refresh-view" :filters {:name "member"}}))]
        (is (true? (:ok result)))
        (is (true? (:committed result)))
        (is (= 1 (count (:publication-warnings result))))
        (is (= "committed-type-refresh-view"
               (:name (sp/read-entity storage :fn (get-in result [:view :id])))))))))


(deftest protected-branch-rejects-save-without-any-graph-write
  (with-storage
    (fn [storage ctx _]
      (let [before (counts storage)]
        (sp/update-entity (vs/unwrap storage) :branch (vs/current-branch-id storage) {:require-merge? true})
        (binding [vs/*enforce-require-merge?* true]
          (let [result (save! ctx {:name "protected-view" :filters {:name "member"}})]
            (is (false? (:committed result)))
            (is (= 409 (:http-status result)))
            (is (= before (counts storage)))))))))


(deftest unregistered-composed-explorer-view-cannot-impersonate-the-installed-root
  ;; A same-named composition is not the installed app.views identity.
  ;; An arbitrary wrapper
  ;; cannot redirect listing or Save by claiming the public root's name.
  (let [storage (setup/create-versioned-test-storage 6)]
    (try
      (let [native (setup/create-base-fn! storage "_view-evaluator")
            name-slot (setup/create-slot! storage "name" :text)
            _ (setup/attach-slot! storage (:id native) (:id name-slot) 0)
            public (setup/create-composed-fn! storage "explorer-view" (:id native))
            saved (setup/create-composed-fn! storage "saved-view" (:id public))
            member (setup/create-base-fn! storage "member-probe")
            ctx (context/create-context {:storage storage})]
        (testing "ad-hoc evaluation works but saved-view discovery loses the identity"
          (is (= [(:id member)]
                 (mapv :id (:fns (entities/view-members ctx {:name "member-probe"})))))
          (is (= [] (entities/list-explorer-views ctx)))
          (let [answer (entities/view-members ctx {:name "member-probe" :views [(:id saved)]})]
            (is (= [] (:fns answer)))
            (is (= {:views [(:id saved)]} (:missing answer)))))
        (testing "Save rejects the composed public root without writing"
          (let [before (counts storage)
                result (save! ctx {:id (:id saved) :name "saved-view"
                                   :filters {:name "member-probe"}})]
            (is (= {:committed false :http-status 400
                    :message "The explorer-view function is not installed"}
                   (select-keys result [:committed :http-status :message])))
            (is (= before (counts storage))))))
      (finally (sp/close storage)))))
