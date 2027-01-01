(ns ^:integration ^#:clj-kondo{:config (quote {:lint-as #:graphden.input.storage-test{with-storage clojure.core/let}})} graphden.input.storage-test
  "Real PostgreSQL checks of offline v2 storage, using the normal decorators."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.byo :as byo]
    [graphden.crud.entities.list :as entity-list]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as bind-command]
    [graphden.crud.structured-input-change :as change]
    [graphden.crud.structured-input-http :as input-http]
    [graphden.crud.structured-run :as structured-run]
    [graphden.executor.context :as exec-context]
    [graphden.executor.runtime :as runtime]
    [graphden.input.access :as access]
    [graphden.input.compile :as input-compile]
    [graphden.input.read-view :as input-view]
    [graphden.input.references :as input-refs]
    [graphden.input.rows :as rows]
    [graphden.input.storage :as input-edit]
    [graphden.packages.export :as export]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as record-ids]
    [graphden.schema.graph.schema :as graph]
    [graphden.schema.malli.core :as malli]
    [graphden.schema.protocol.protocol :as schema]
    [graphden.schema.traits.schema :as traits]
    [graphden.schema.versioned.schema :as versioned]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.postgres.source-revision :as revision]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as th]
    [graphden.storage.remote.core :as remote]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.identity-repair :as identity-repair]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.input :as input-storage]
    [graphden.versioning.storage.resolution :as resolution]
    [next.jdbc :as jdbc]
    [org.httpkit.client :as http]
    [org.httpkit.server :as hk]))


(def ^:dynamic *container* nil)
(use-fixtures :once (th/create-container-fixture #'*container*))


(use-fixtures :each (th/create-clean-db-fixture #'*container*)
  (fn [f] (binding [access/*offline?* true] (f))))


(defn- storage-schema
  []
  (-> (malli/create-builder) graph/extend-builder versioned/extend-builder
      traits/extend-builder schema/build))


(defn- base-storage
  ([] (base-storage {}))
  ([options]
   (-> (pg/create-storage (merge (th/get-container-config *container*) options))
       (sp/initialize-with-cleanup! (storage-schema)))))


(defmacro ^:private with-storage
  [[sym init] & body]
  `(let [~sym ~init]
     (try (let [result# (do ~@body)] result#) (finally (sp/close ~sym)))))


(defn- seed!
  [storage]
  (let [text (sp/create-entity storage :fn {:id (:text (record-ids/primitive-fn-ids)) :name "text"})
        record (sp/create-entity storage :fn {:name "user"})
        root (sp/create-entity storage :fn {:name "input"})
        name-field (sp/create-entity storage :slot {:name "name" :type-fn-id (:id text)})
        email-field (sp/create-entity storage :slot {:name "email" :type-fn-id (:id text)})
        user-field (sp/create-entity storage :slot {:name "user" :type-fn-id (:id record)})
        owner (sp/create-entity storage :fn {:name "send" :input-type-fn-id (:id root)
                                             :return-type-fn-id (:id text)})]
    (sp/create-entities storage :fn-slot
                        [{:fn-id (:id record) :slot-id (:id name-field) :position 0}
                         {:fn-id (:id record) :slot-id (:id email-field) :position 1}
                         {:fn-id (:id root) :slot-id (:id user-field) :position 0}])
    {:owner (:id owner) :input (:id root) :user (:id user-field)
     :name (:id name-field) :email (:id email-field)}))


(defn- literal
  [{:keys [owner]} path value]
  {:id (random-uuid) :fn-id owner :scope-path [] :target-path path
   :expression-kind "value" :value-present true :value value})


(defn- attempt
  [f]
  (try (f) :ok (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))


(defn- trusted-native
  [id name args result impl]
  (owned/record-owned-impls! {id impl})
  (with-meta {name impl}
    {::owned/native-signatures
     {id {:fn-id id :name name :args args :return result
          :effects #{} :execution #{:jvm-server}}}}))


(defn- compile-from-storage
  [storage owner natives]
  (let [signatures (::owned/native-signatures (meta natives))
        trusted (into {} (map (fn [[id signature]] [id {:signature signature :impl (get natives (:name signature))}]))
                      signatures)
        frozen (input-view/collect storage owner (tenancy/browser-source-policy storage))]
    (:invoke (input-compile/compile-stored frozen owner trusted))))


(deftest viewer-graph-subtree-projects-only-remaining-inputs-test
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          {:keys [owner user name input] :as ids} (seed! storage)
          ctx (exec-context/create-context {:storage storage :base-fns {}})
          row (sp/create-entity storage :input-binding (literal ids [user name] "private literal"))
          secret-type (sp/create-entity storage :fn {:name "sensitive-text" :constraint [:secret :text]})
          secret (sp/create-entity storage :slot {:name "vault-token" :type-fn-id (:id secret-type)
                                                  :required true})
          _ (sp/create-entity storage :fn-slot {:fn-id input :slot-id (:id secret) :position 1})
          subtree (fn [root] (entity-list/graph-subtree ctx root))
          structured (fn [root]
                       (some #(when (= root (:id %)) (:structured-input %)) (:fns (subtree root))))
          stripped (entity-list/strip-impl-of (subtree owner) #{owner})]
      (binding [access/*offline?* false]
        (let [view (structured owner)]
          (is (= :available (:status view)))
          (is (= [:user] (mapv :name (:fields view))))
          (is (= [{:kind :input-field :name :email :type :text :required false :required-now? false}]
                 (get-in view [:fields 0 :fields])))
          (is (not (str/includes? (pr-str view) "private literal")))
          (is (not (str/includes? (pr-str view) (str (:id row)))))
          (is (nil? (structured input)))
          (is (not-any? :structured-input (:fns stripped)))))
      (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
        (tenancy/install-browser-source-policy!
          (constantly (fn [row]
                        (when (= (:id row) input)
                          (throw (ex-info "denied" {:type :authz/forbidden}))))))
        (is (nil? (structured owner)))
        (let [text-id (:text (record-ids/primitive-fn-ids))]
          (tenancy/install-browser-source-policy!
            (constantly (fn [row] (when (= (:id row) text-id) :bare-type))))
          (is (= :available (:status (structured owner))))
          (sp/update-entity storage :fn text-id {:constraint [:refine :text [:matches "private"]]})
          (is (= {:status :unavailable} (structured owner))))))))


(deftest restoring-fields-keeps-the-locked-input-and-bindings
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner input user name] :as ids} (seed! v)
          row (sp/create-entity v :input-binding (literal ids [user name] "saved"))
          original (sp/read-entity v :fn owner)]
      (binding [access/*offline?* false]
        (sp/update-entity v :fn owner {:description "second draft"})
        (sp/update-entity v :fn owner {:description "first draft" :constraint nil
                                       :expects-effects nil :return-type-fn-id (:return-type-fn-id original)})
        (is (= ["first draft" input] ((juxt :description :input-type-fn-id) (sp/read-entity v :fn owner))))
        (is (= "saved" (:value (sp/read-entity v :input-binding (:id row)))))
        (is (= :input/offline-only
               (attempt #(sp/update-entity v :fn owner {:description "changed" :input-type-fn-id (:return-type-fn-id original)}))))
        (is (= input (:input-type-fn-id (sp/read-entity v :fn owner))))))))


(deftest persisted-roundtrip-and-offline-admission-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner input user name] :as ids} (seed! v)
          row (literal ids [user name] nil)
          created (sp/create-entity v :input-binding row)
          loaded (rows/normalize (sp/read-entity v :input-binding (:id created)))]
      (is (= input (:input-type-fn-id (sp/read-entity v :fn owner))))
      (is (= (select-keys row [:id :fn-id :scope-path :target-path :expression-kind :value :value-present])
             (select-keys loaded [:id :fn-id :scope-path :target-path :expression-kind :value :value-present])))
      (is (= 1 (count (sp/query-entities base :input-binding-version {}))))
      (binding [access/*offline?* false]
        (is (= :input/offline-only
               (attempt #(sp/create-entity v :input-binding (literal ids [user] {})))))))))


(deftest structured-constraints-require-current-policy-and-authority
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          {:keys [owner]} (seed! storage)
          ctx (exec-context/create-context {:storage storage :base-fns {}})
          command {:action "configure" :fn-id owner :path ["user" "name"] :previous {} :policy {:terminal true}}
          submit (fn [phase body] (input-http/dispatch ctx phase {:body (json/generate-string body)}))
          preview (submit "preview" command)
          proposal (assoc command :expected-state (:expected-state preview))]
      (is (:ok preview) (pr-str preview))
      (is (empty? (sp/query-entities storage :input-binding {})))
      (is (= 400 (:http-status (submit "preview" (assoc-in command [:policy :value] "not metadata")))))
      (is (= 409 (:http-status (submit "apply" (assoc proposal :policy {:required true})))))
      (binding [access/*offline?* false]
        (is (= 403 (:http-status (submit "apply" proposal)))))
      (is (:committed (submit "apply" proposal)))
      (is (= 409 (:http-status (submit "apply" proposal))))
      (is (= 409 (:http-status (submit "preview" command))))
      (is (= [{:path [:user :name] :policy {:terminal true}}] (:policies (structured/read-input storage owner))))
      (is (nil? (:policies (structured/read-input storage owner false))))
      (let [reset (assoc command :previous (:policy command) :policy {})
            ready (submit "preview" reset)]
        (is (:committed (submit "apply" (assoc reset :expected-state (:expected-state ready)))))
        (is (empty? (sp/query-entities storage :input-binding {})))))))


(deftest preview-bind-is-branch-owned-and-rechecks-authorization-test
  (with-storage [base (base-storage)]
    (let [main (vs/wrap-with-versioning base)
          {:keys [owner input user name]} (seed! main)
          branch (vs/create-branch! main "structured-preview")
          storage (vs/switch-branch main (:id branch))
          natives (trusted-native owner :send {:user {:name :text :email :text}} :text
                                  (fn [args _]
                                    (let [user (runtime/resolve-arg args :user)]
                                      (str (:name user) " <" (:email user) ">"))))
          ctx (exec-context/create-context {:storage storage :base-fns natives})
          main-ctx (exec-context/create-context {:storage main :base-fns {}})
          protected (vs/create-branch! main "structured-protected" {:require-merge? true})
          protected-ctx (assoc ctx :storage (vs/switch-branch main (:id protected)))
          request {:fn-id owner :path ["user" "name"] :value "Alice"}
          preview (bind-command/preview ctx request)
          apply-request (assoc request :expected-state (:expected-state preview))]
      (is (:ok preview))
      (is (empty? (sp/query-entities storage :input-binding {})))
      (is (= :types/check-failed
             (attempt #(bind-command/preview ctx (assoc request :path ["user"])))))
      (is (= :types/check-failed
             (attempt #(bind-command/preview ctx (assoc request :value 42)))))
      (is (= :branch/merge-required (attempt #(bind-command/preview protected-ctx request))))
      (is (= :input/stale-preview (attempt #(bind-command/bind! main-ctx apply-request))))
      (is (= :input/stale-preview
             (attempt #(bind-command/bind! ctx (assoc apply-request :value "Different")))))
      (binding [access/*offline?* false]
        (is (= :authz/forbidden (attempt #(bind-command/preview ctx request))))
        (is (= :authz/forbidden (attempt #(bind-command/bind! ctx apply-request)))))
      (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
        (tenancy/install-browser-source-policy!
          (constantly (fn [row]
                        (when (= (:id row) input)
                          (throw (ex-info "denied" {:type :authz/forbidden}))))))
        (is (= :authz/forbidden (attempt #(bind-command/bind! ctx apply-request)))))
      (is (empty? (sp/query-entities storage :input-binding {})))
      (let [ready (promise)
            writes (mapv (fn [_]
                           (future @ready (attempt #(bind-command/bind! ctx apply-request)))) [1 2])]
        (deliver ready true)
        (is (= #{:ok :input/stale-preview} (set (map #(deref % 15000 :timeout) writes)))))
      (is (= :input/leaf-unavailable (attempt #(bind-command/preview ctx request))))
      (is (empty? (sp/query-entities main :input-binding {})))
      (let [[row :as rows] (sp/query-entities storage :input-binding {})]
        (is (= 1 (count rows)))
        (is (= [user name] (:target-path (rows/normalize row))))
        (is (= "Alice" (:value row))))
      (let [cold (exec-context/create-context {:storage storage :base-fns natives})
            args {:user {:email "alice@example.test"}}
            plan (structured-run/plan cold owner args)]
        (is (= "Alice <alice@example.test>" ((:invoke plan) args cold)))
        (is (= :input/compile-rejected
               (attempt #(structured-run/plan cold owner (assoc-in args [:user :name] "Alice")))))))))


(deftest structured-bind-keeps-explicit-nil-false-and-opaque-maps-test
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          {:keys [owner input]} (seed! storage)
          ctx (exec-context/create-context {:storage storage :base-fns {}})
          bool-type (sp/create-entity storage :fn {:id (:bool (record-ids/primitive-fn-ids)) :name "bool"})
          jsonb (sp/create-entity storage :fn {:id (:jsonb (record-ids/primitive-fn-ids)) :name "jsonb"})
          nullable (sp/create-entity storage :fn {:constraint [:union :null :text]})
          active (sp/create-entity storage :slot {:name "active" :type-fn-id (:id bool-type)})
          note (sp/create-entity storage :slot {:name "note" :type-fn-id (:id nullable)})
          metadata (sp/create-entity storage :slot {:name "metadata" :type-fn-id (:id jsonb)})]
      (sp/create-entities storage :fn-slot
                          [{:fn-id input :slot-id (:id active) :position 1}
                           {:fn-id input :slot-id (:id note) :position 2}
                           {:fn-id input :slot-id (:id metadata) :position 3}])
      (doseq [[path value] [[[:active] false] [[:note] nil] [[:metadata] {:value 42 :ref "opaque"}]]]
        (let [request {:fn-id owner :path path :value value}
              preview (bind-command/preview ctx request)
              result (bind-command/bind! ctx (assoc request :expected-state (:expected-state preview)))
              row (sp/read-entity storage :input-binding (:binding-id result))]
          (is (:committed result))
          (is (true? (:value-present row)))
          (is (= value (:value row))))))))


(deftest offline-identity-and-version-writes-each-invalidate-source
  (with-storage [base (base-storage {:source-revision? true})]
    (let [v (vs/wrap-with-versioning base)
          {:keys [user name] :as ids} (seed! v)
          row (sp/create-entity v :input-binding (literal ids [user name] "before"))
          pool (:pool base)]
      ;; Isolate each physical table. A versioned edit could bump other tracked tables too.
      (doseq [statement ["UPDATE input_binding SET description=? WHERE id=?"
                         "UPDATE input_binding_version SET description=? WHERE input_binding_id=?"]]
        (let [before (revision/current pool)
              query [statement "after" (:id row)]]
          (jdbc/with-transaction [tx pool {:rollback-only true}]
                                 (is (= 1 (:next.jdbc/update-count (jdbc/execute-one! tx query))))
                                 (is (= (update before :revision inc) (revision/current tx))))
          (is (= before (revision/current pool)))
          (is (= 1 (:next.jdbc/update-count (jdbc/execute-one! pool query))))
          (is (= (update before :revision inc) (revision/current pool))))))))


(deftest single-bulk-and-inherited-overlaps-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner input user name email] :as ids} (seed! v)
          first-row (literal ids [user name] "Alice")
          second-row (literal ids [user email] "a@example.test")]
      (sp/create-entities v :input-binding [first-row second-row])
      (is (= 2 (count (sp/query-entities v :input-binding {}))))
      (is (= :input/invalid-binding
             (attempt #(sp/create-entity v :input-binding (literal ids [user] {})))))
      (is (= :input/invalid-binding
             (attempt #(sp/update-entity v :input-binding (:id second-row) {:target-path [user]}))))
      (is (= 2 (count (sp/query-entities v :input-binding {}))))
      (let [child (sp/create-entity v :fn {:name "child" :parent-ids [owner]
                                           :input-type-fn-id input})]
        (is (= :input/invalid-binding
               (attempt #(sp/create-entity v :input-binding
                                           (assoc (literal ids [user name] "Alice") :fn-id (:id child)))))))
      (is (= :input/invalid-row
             (attempt #(sp/create-entity v :input-binding (literal ids [(random-uuid)] "bad"))))))))


(deftest branch-merge-prefix-conflicts-are-atomic-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [user name] :as ids} (seed! v)
          branch (vs/create-branch! v "nested")
          feature (vs/switch-branch v (:id branch))]
      (sp/create-entity feature :input-binding (literal ids [user name] "Alice"))
      (sp/create-entity v :input-binding (literal ids [user] {}))
      (is (= :input/invalid-binding (attempt #(vs/merge-branch! v (:id branch)))))
      (is (= [] (sp/query-entities base :branch-merge {})))
      (is (= 1 (count (sp/query-entities v :input-binding {})))))))


(deftest sibling-merge-tombstone-and-branch-reclamation-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [user name email] :as ids} (seed! v)
          branch (vs/create-branch! v "nested")
          feature (vs/switch-branch v (:id branch))
          own (sp/create-entity v :input-binding (literal ids [user name] "Alice"))
          other (sp/create-entity feature :input-binding (literal ids [user email] "a@example.test"))]
      (vs/merge-branch! v (:id branch))
      (is (= #{(:id own) (:id other)} (set (map :id (sp/query-entities v :input-binding {})))))
      (binding [vs/*tombstone-delete?* true]
        (sp/delete-entity v :input-binding (:id other)))
      (is (nil? (sp/read-entity v :input-binding (:id other))))
      (is (= (:id other) (:id (sp/read-entity feature :input-binding (:id other)))))
      (is (= 1 (count (:bindings (input-storage/read-view base (vs/current-branch-id v)))))))))


(deftest concurrent-prefix-binds-have-one-winner-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [user name] :as ids} (seed! v)
          start (promise)
          writes (mapv (fn [path]
                         (future @start (attempt #(sp/create-entity v :input-binding (literal ids path "x")))))
                       [[user] [user name]])]
      (deliver start true)
      (is (= #{:ok :input/invalid-binding} (set (map #(deref % 15000 :timeout) writes))))
      (is (= 1 (count (sp/query-entities v :input-binding {})))))))


(defn- binding-version
  [storage id]
  (:id (resolution/resolve-version (vs/unwrap storage) :input-binding id (vs/current-branch-id storage))))


(deftest edit-and-remove-require-the-current-version-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [user name] :as ids} (seed! v)
          row (sp/create-entity v :input-binding (literal ids [user name] "before"))
          old-version (binding-version v (:id row))]
      (input-edit/replace-binding! v (:id row) old-version {:value "after"})
      (is (= :input/stale-version
             (attempt #(input-edit/replace-binding! v (:id row) old-version {:value "lost"}))))
      (is (= "after" (:value (sp/read-entity v :input-binding (:id row)))))
      (is (= :input/stale-version (attempt #(input-edit/remove-binding! v (:id row) old-version))))
      (input-edit/remove-binding! v (:id row) (binding-version v (:id row)))
      (is (nil? (sp/read-entity v :input-binding (:id row)))))))


(deftest failed-versioned-edit-rolls-back-and-allows-replay-test
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          {:keys [user name] :as ids} (seed! storage)
          id (:id (sp/create-entity storage :input-binding (literal ids [user name] "before")))
          expected (binding-version storage id)
          abort-edit (fn [guarded current]
                       (is (= expected (:id current)))
                       (is (:owned? tx/*transaction-context*))
                       (is (identical? (tx/datasource guarded) (:connection tx/*transaction-context*)))
                       (sp/update-entity guarded :input-binding id {:value "rolled back"})
                       (throw (ex-info "rollback" {:type :test/rollback})))]
      (is (= :test/rollback (attempt #(input-edit/with-current-binding! storage id expected abort-edit))))
      (is (= expected (binding-version storage id)))
      (is (= "before" (:value (sp/read-entity storage :input-binding id))))
      (is (= 1 (count (sp/query-entities base :input-binding-version {:input-binding-id id}))))
      (is (= "after" (:value (input-edit/replace-binding! storage id expected {:value "after"})))))))


(deftest competing-replace-and-remove-share-one-current-version-test
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          {:keys [user name] :as ids} (seed! storage)
          id (:id (sp/create-entity storage :input-binding (literal ids [user name] "before")))
          expected (binding-version storage id)
          start (promise)
          replacement (future @start (attempt #(input-edit/replace-binding! storage id expected {:value "after"})))
          removal (future @start (attempt #(input-edit/remove-binding! storage id expected)))]
      (deliver start true)
      (is (= #{:ok :input/stale-version} (set [(deref replacement 15000 :timeout) (deref removal 15000 :timeout)])))
      (is (= 2 (count (sp/query-entities base :input-binding-version {:input-binding-id id}))))
      (is (contains? #{nil "after"} (:value (sp/read-entity storage :input-binding id)))))))


(deftest competing-branch-edits-use-their-own-winner-test
  (with-storage [base (base-storage)]
    (let [main (vs/wrap-with-versioning base)
          {:keys [user name] :as ids} (seed! main)
          id (:id (sp/create-entity main :input-binding (literal ids [user name] "before")))
          expected (binding-version main id)
          left (vs/switch-branch main (:id (vs/create-branch! main "left-edit")))
          right (vs/switch-branch main (:id (vs/create-branch! main "right-edit")))
          start (promise)
          writes (mapv (fn [[storage value]]
                         (future @start (attempt #(input-edit/replace-binding! storage id expected {:value value}))))
                       [[left "left"] [right "right"]])]
      (deliver start true)
      (is (= [:ok :ok] (mapv #(deref % 15000 :timeout) writes)))
      (is (= "before" (:value (sp/read-entity main :input-binding id))))
      (is (= "left" (:value (sp/read-entity left :input-binding id))))
      (is (= "right" (:value (sp/read-entity right :input-binding id))))
      (is (= :input/stale-version
             (attempt #(input-edit/remove-binding! right id (binding-version left id))))))))


(deftest child-edit-requires-the-live-parent-winner-test
  (with-storage [base (base-storage)]
    (let [main (vs/wrap-with-versioning base)
          {:keys [user name] :as ids} (seed! main)
          id (:id (sp/create-entity main :input-binding (literal ids [user name] "before")))
          child (vs/switch-branch main (:id (vs/create-branch! main "child-edit")))
          sibling (vs/switch-branch main (:id (vs/create-branch! main "sibling-edit")))
          inherited (binding-version child id)]
      (is (= :ok (attempt #(input-edit/replace-binding! main id inherited {:value "parent"}))))
      (let [parent-version (binding-version main id)]
        (is (not= inherited parent-version))
        (is (= parent-version (binding-version child id)))
        (is (= :input/stale-version
               (attempt #(input-edit/replace-binding! child id inherited {:value "stale"}))))
        (is (= :ok (attempt #(input-edit/replace-binding! sibling id parent-version {:value "sibling"}))))
        (is (= :input/stale-version
               (attempt #(input-edit/replace-binding! child id (binding-version sibling id) {:value "foreign"}))))
        (is (= :ok (attempt #(input-edit/replace-binding! child id parent-version {:value "child"}))))
        (is (= ["parent" "child" "sibling"]
               (mapv #(:value (sp/read-entity % :input-binding id)) [main child sibling])))))))


(deftest raw-update-and-versioned-edit-share-the-writer-order-test
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          {:keys [user name] :as ids} (seed! storage)
          id (:id (sp/create-entity storage :input-binding (literal ids [user name] "before")))
          expected (binding-version storage id)
          start (promise)
          raw (future @start (attempt #(sp/update-entity storage :input-binding id {:value "raw"})))
          checked (future @start (attempt #(input-edit/replace-binding! storage id expected {:value "checked"})))]
      (deliver start true)
      (is (= :ok (deref raw 15000 :timeout)))
      (let [verdict (deref checked 15000 :timeout)]
        (is (contains? #{:ok :input/stale-version} verdict))
        (is (= (if (= :ok verdict) 3 2)
               (count (sp/query-entities base :input-binding-version {:input-binding-id id}))))))))


(deftest historical-membership-tombstone-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          t (sp/create-entity v :fn {:name "text"})
          f (sp/create-entity v :fn {:name "record" :return-type-fn-id (:id t)})
          slot (sp/create-entity v :slot {:name "name" :type-fn-id (:id t)})
          member (sp/create-entity v :fn-slot {:fn-id (:id f) :slot-id (:id slot) :position 0})
          branch (vs/create-branch! v "deleted-member")
          feature (vs/switch-branch v (:id branch))]
      (binding [vs/*tombstone-delete?* true]
        (sp/delete-entity feature :fn-slot (:id member)))
      (is (= [(:id slot)] (mapv :slot-id (sp/query-entities v :fn-slot {:fn-id (:id f)}))))
      (is (= [] (sp/query-entities feature :fn-slot {:fn-id (:id f)}))))))


(deftest branch-only-binding-reclamation-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [input user name email] :as ids} (seed! v)
          target (:id (sp/create-entity v :fn {:name "shared-target" :input-type-fn-id input}))
          branch (vs/create-branch! v "temporary")
          feature (vs/switch-branch v (:id branch))
          row (sp/create-entity feature :input-binding (literal ids [user name] "temporary"))
          owner (:id (sp/create-entity feature :fn {:name "temporary-owner" :input-type-fn-id input}))
          edge (sp/create-entity feature :input-binding
                                 {:fn-id owner :scope-path [] :target-path [user email]
                                  :expression-kind "ref" :ref-fn-id target})
          scoped (sp/create-entity feature :input-binding
                                   (assoc (literal ids [user name] "scoped temporary")
                                          :fn-id owner :scope-path [(:id edge)]))]
      (is (nil? (sp/read-entity v :input-binding (:id row))))
      (binding [vs/*tombstone-delete?* true]
        (sp/delete-entity feature :input-binding (:id scoped)))
      (vs/delete-branch! v (:id branch))
      (doseq [id (map :id [row edge scoped])]
        (is (nil? (sp/read-entity base :input-binding id)))
        (is (= [] (sp/query-entities base :input-binding-version {:input-binding-id id}))))
      (is (nil? (sp/read-entity base :fn owner)))
      (is (some? (sp/read-entity base :fn target))))))


(deftest scoped-reference-origins-remain-shared-and-protected-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner input user name email] :as ids} (seed! v)
          target (sp/create-entity v :fn {:name "shared" :input-type-fn-id input})
          edges (mapv (fn [field]
                        (sp/create-entity v :input-binding
                                          {:fn-id owner :scope-path [] :target-path [user field]
                                           :expression-kind "ref" :ref-fn-id (:id target)}))
                      [name email])
          first-use (assoc (literal ids [user name] "one") :scope-path [(:id (first edges))])
          second-use (assoc (literal ids [user name] "two") :scope-path [(:id (second edges))])]
      (sp/create-entities v :input-binding [first-use second-use])
      (is (= 4 (count (sp/query-entities v :input-binding {}))))
      (is (= [(:id target) (:id target)] (mapv :ref-fn-id edges)))
      (is (= #{user name} (input-refs/retained-ids base :slot [user name])))
      (is (= #{(:id (first edges))} (input-refs/retained-ids base :input-binding [(:id (first edges))])))
      (is (seq (identity-repair/inbound-refs-many base #{owner (:id target)})))
      (let [nested-ref (sp/create-entity v :input-binding
                                         {:fn-id owner :scope-path [(:id (first edges))]
                                          :target-path [user email] :expression-kind "ref"
                                          :ref-fn-id (:id target)})
            nested-use (assoc (literal ids [user name] "nested")
                              :scope-path [(:id (first edges)) (:id nested-ref)])]
        (sp/create-entity v :input-binding nested-use)
        (is (= "nested" (:value (sp/read-entity v :input-binding (:id nested-use))))))
      (is (= :input/invalid-row
             (attempt #(sp/create-entity v :input-binding
                                         (assoc (literal ids [user email] "bad") :scope-path [(random-uuid)]))))))))


(deftest inherited-terminal-metadata-seals-descendant-paths-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner input user name] :as ids} (seed! v)
          child (sp/create-entity v :fn {:name "child" :parent-ids [owner] :input-type-fn-id input})]
      (sp/create-entity v :input-binding
                        {:fn-id owner :scope-path [] :target-path [user] :terminal true})
      (is (= :input/invalid-row
             (attempt #(sp/create-entity v :input-binding
                                         (assoc (literal ids [user name] "blocked") :fn-id (:id child)))))))))


(deftest inherited-leaf-seal-protects-whole-record-writes
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner input user name email] :as ids} (seed! v)
          child (sp/create-entity v :fn {:name "child" :parent-ids [owner] :input-type-fn-id input})
          write! (fn [path value]
                   (sp/create-entity v :input-binding (assoc (literal ids path value) :fn-id (:id child))))]
      (sp/create-entity v :input-binding {:fn-id owner :scope-path [] :target-path [user name] :terminal true})
      (is (= :input/invalid-row (attempt #(write! [user] {:name "blocked" :email "mail"}))))
      (is (= :ok (attempt #(write! [user email] "allowed")))))))


(deftest remote-executor-keeps-branch-input-after-http-export
  (with-storage [base (base-storage)]
    (let [main (vs/wrap-with-versioning base)
          {:keys [owner user name] :as ids} (seed! main)
          branch (vs/create-branch! main "remote-input")
          storage (vs/switch-branch main (:id branch))
          row (sp/create-entity storage :input-binding (literal ids [user name] "Alice"))
          natives (trusted-native owner :send {:user {:name :text :email :text}} :text
                                  (fn [args _] (:name (runtime/resolve-arg args :user))))
          hub (hk/run-server (fn [_]
                               {:status 200 :body (pr-str (entity-list/concealed-export-rows
                                                            (export/read-graph storage)))})
                             {:port 0})]
      (try
        (let [url (str "http://localhost:" (:local-port (meta hub)))
              replica (remote/create-remote-storage url "test" nil "acme")
              invoke (compile-from-storage replica owner natives)]
          (is (empty? (:input-bindings (export/read-graph main))))
          (is (= (:id row) (:id (first (sp/query-entities replica :input-binding {:fn-id owner})))))
          (is (= "Alice" (invoke {:user {:email "alice@example.test"}}
                                 (exec-context/create-context {:storage replica :base-fns natives})))))
        (finally (hub :timeout 100))))))


(deftest remote-handler-refreshes-structured-arguments
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          type! (fn [k] (:id (sp/create-entity storage :fn {:id (k (record-ids/primitive-fn-ids)) :name (name k)})))
          any-id (type! :any)
          text-id (type! :text)
          input (:id (sp/create-entity storage :fn {:name "handler-input"}))
          shape {:request-method :keyword :uri :text :query-string :any
                 :body :any :headers :any :async-channel :any}
          fields (assoc {:any any-id :text text-id} :keyword (type! :keyword))
          ring (:id (sp/create-entity storage :fn {:name "incoming-request"}))
          _ (doseq [[position [k kind]] (map-indexed vector shape)]
              (let [field (sp/create-entity storage :slot {:name (name k) :type-fn-id (fields kind)})]
                (sp/create-entity storage :fn-slot {:fn-id ring :slot-id (:id field) :position position})))
          request (:id (sp/create-entity storage :slot {:name "request" :type-fn-id ring}))
          body (:id (sp/create-entity storage :slot {:name "body" :type-fn-id text-id}))
          _ (sp/create-entities storage :fn-slot [{:fn-id input :slot-id request :position 0}
                                                  {:fn-id input :slot-id body :position 1}])
          owner (:id (sp/create-entity storage :fn {:name "byo-input-handler" :input-type-fn-id input
                                                    :return-type-fn-id any-id}))
          row (sp/create-entity storage :input-binding (literal {:owner owner} [body] "first"))
          natives (trusted-native owner :byo-input-handler {:request shape :body :text} :any
                                  (fn [args _]
                                    {:status 200 :body (str (:uri (runtime/resolve-arg args :request))
                                                            (runtime/resolve-arg args :body))}))
          concealed? (atom false)
          bundle (fn []
                   (let [graph (entity-list/concealed-export-rows (export/read-graph storage))]
                     (if @concealed?
                       (-> graph
                           (assoc :input-bindings [])
                           (update :fns #(mapv (fn [f] (cond-> f (= owner (:id f)) (assoc :concealed? true))) %)))
                       graph)))
          hub (hk/run-server (fn [_] {:status 200 :body (pr-str (bundle))}) {:port 0})]
      (try
        (let [handle (byo/start-byo! {:hub-url (str "http://localhost:" (:local-port (meta hub)))
                                      :port 0 :handler-fn (str owner) :packages [] :extra-base-fns natives
                                      :token "test" :org "acme"})
              get-body #(-> @(http/get (str "http://localhost:" (:local-port (meta (:server handle))) "/bound/")
                                       {:as :text :timeout 5000}) :body)]
          (try
            (is (= "/bound/first" (get-body)))
            (sp/update-entity storage :input-binding (:id row) {:value "second"})
            (is (= "/bound/first" (get-body)))
            (remote/refresh! (:storage handle))
            (is (= "/bound/second" (get-body)))
            (reset! concealed? true)
            (remote/refresh! (:storage handle))
            (is (= "Application error." (get-body)))
            (finally (byo/stop-byo! handle))))
        (finally (hub :timeout 100))))))


(deftest batched-revival-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [input owner user name] :as seed} (seed! v)
          other (:id (sp/create-entity v :fn {:name "other" :input-type-fn-id input}))
          ids [owner other]
          row (sp/create-entity v :input-binding (literal seed [user name] "Alice"))
          reads (atom 0)
          read! input-storage/read-view]
      (binding [vs/*tombstone-delete?* true]
        (doseq [id ids] (sp/delete-entity v :fn id)))
      (is (empty? (sp/read-entities v :fn ids)))
      (binding [access/*offline?* false]
        (with-redefs [input-storage/read-view (fn [s b] (swap! reads inc) (read! s b))]
          (vs/revive-inputs! v ids)))
      (is (= 1 @reads))
      (is (= [input input] (mapv :input-type-fn-id (vals (sp/read-entities v :fn ids)))))
      (is (= "Alice" (:value (sp/read-entity v :input-binding (:id row))))))))


(deftest failed-revival-rolls-back-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner input]} (seed! v)
          descriptor (:id (sp/create-entity v :fn {:name "retired-input"}))
          other (:id (sp/create-entity v :fn {:name "other" :input-type-fn-id descriptor}))
          ids [owner other]]
      (binding [vs/*tombstone-delete?* true]
        (doseq [id (conj ids descriptor)] (sp/delete-entity v :fn id)))
      (is (= :input/invalid-row (attempt #(vs/revive-inputs! v [owner (random-uuid)]))))
      (is (empty? (sp/read-entities v :fn ids)))
      (is (= :input/invalid-row (attempt #(vs/revive-inputs! v ids))))
      (is (empty? (sp/read-entities v :fn ids)))
      (is (true? (vs/revive-entity! v :fn owner)))
      (is (= input (:input-type-fn-id (sp/read-entity v :fn owner)))))))


(deftest revival-name-conflict-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner input]} (seed! v)
          other (:id (sp/create-entity v :fn {:name "other" :input-type-fn-id input}))
          ids [owner other]]
      (binding [vs/*tombstone-delete?* true]
        (doseq [id ids] (sp/delete-entity v :fn id)))
      (sp/create-entity v :fn {:name "other" :input-type-fn-id input})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already exists"
            (vs/revive-inputs! v ids)))
      (is (empty? (sp/read-entities v :fn ids))))))


(deftest ordered-list-edits-use-one-checked-expression
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          {:keys [owner input]} (seed! storage)
          ctx (exec-context/create-context {:storage storage :base-fns {}})
          text (:text (record-ids/primitive-fn-ids))
          list-type (sp/create-entity storage :fn {:element-fn-id text})
          field (sp/create-entity storage :slot {:name "labels" :type-fn-id (:id list-type)})
          _ (sp/create-entity storage :fn-slot {:fn-id input :slot-id (:id field) :position 1})
          request {:fn-id owner :path [:labels] :value ["a" "c"]}
          preview (bind-command/preview ctx request)
          result (bind-command/bind! ctx (assoc request :expected-state (:expected-state preview)))
          id (:binding-id result)
          target {:fn-id owner :binding-id id}
          read-value #(get (sp/read-entity storage :input-binding id) :value)
          command (fn [action data]
                    (merge data (select-keys (change/preview ctx action data) [:expected-version :expected-state])))]
      (is (= ["a" "c"] (read-value)))
      (is (= :input/unproven-bind (attempt #(change/preview ctx :edit (assoc target :value ["a" 1])))))
      (is (= ["a" "c"] (read-value)))
      (is (= (:version-id result) (binding-version storage id)))
      (let [stale (command :remove target)]
        (doseq [value [["a" "b" "c"] ["c" "a" "b"] ["c" "b"] []]]
          (let [updated (change/apply! ctx :edit (command :edit (assoc target :value value)))]
            (is (:committed updated))
            (is (= (:version-id updated) (binding-version storage id))))
          (is (= value (read-value))))
        (is (= :input/stale-version (attempt #(change/apply! ctx :remove stale))))
        (is (= [] (read-value))))
      (is (:committed (change/apply! ctx :remove (command :remove target))))
      (is (nil? (sp/read-entity storage :input-binding id))))))


(deftest vacancy-and-replacement-share-one-locked-read
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner user name input]} (seed! v)
          target (sp/create-entity v :fn {:name "shared" :input-type-fn-id input})
          edge (sp/create-entity v :input-binding
                                 {:fn-id owner :scope-path [] :target-path [user name]
                                  :expression-kind "ref" :ref-fn-id (:id target)})
          id (:id edge)
          branch (vs/current-branch-id v)
          vacant (assoc edge :expression-kind nil :ref-fn-id nil)
          reads (atom 0)
          read! input-storage/read-view]
      (with-redefs [input-storage/read-view (fn [storage b] (swap! reads inc) (read! storage b))]
        (input-edit/with-binding-transaction!
          v
          (fn [storage]
            (input-storage/with-edit-view
              storage branch id
              (fn []
                (input-storage/check-collisions! (vs/unwrap storage) branch :input-binding [vacant])
                (sp/update-entity storage :input-binding id
                                  {:expression-kind "value" :ref-fn-id nil :value-present true :value "after"})))))
        (is (= 1 @reads))
        (is (= "after" (:value (sp/read-entity v :input-binding id))))
        (input-edit/with-binding-transaction!
          v
          (fn [storage]
            (let [st (vs/unwrap storage)]
              (input-storage/with-edit-view
                storage branch id
                (fn []
                  (input-storage/check-collisions! st branch :input-binding [vacant])
                  (is (thrown? clojure.lang.ExceptionInfo
                        (input-storage/check-collisions! st branch :input-binding [(assoc edge :ref-fn-id (random-uuid))]))))))))
        (is (= 2 @reads))))))


(deftest new-bindings-check-an-isolated-batch-without-reading-the-whole-branch
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner user name email input] :as seed} (seed! v)
          branch (vs/current-branch-id v)
          reads (atom 0)
          read! input-storage/read-view
          check! (fn [candidates]
                   (with-redefs [input-storage/read-view (fn [storage b] (swap! reads inc) (read! storage b))]
                     (input-edit/with-binding-transaction!
                       v
                       (fn [storage]
                         (input-storage/with-creation-view
                           storage branch owner candidates
                           #(input-view/collect storage owner (tenancy/browser-source-policy storage))
                           #(input-storage/check-collisions! (vs/unwrap storage) branch :input-binding candidates))))))
          first-row (literal seed [user name] "name")
          second-row (literal seed [user email] "email")]
      (is (nil? (check! [first-row second-row])))
      (is (thrown? clojure.lang.ExceptionInfo (check! [first-row (literal seed [user] {})])))
      (is (zero? @reads))
      (sp/create-entity v :fn {:name "inheriting" :parent-ids [owner] :input-type-fn-id input})
      (is (nil? (check! [first-row second-row])))
      (is (= 1 @reads)))))


(deftest new-cohort-validates-all-owners-and-falls-back-on-incoming-links
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner user name input] :as seed} (seed! v)
          other (:id (sp/create-entity v :fn {:name "other" :input-type-fn-id input}))
          owners #{owner other}
          branch (vs/current-branch-id v)
          reads (atom 0)
          read! input-storage/read-view
          check! (fn [candidates]
                   (with-redefs [input-storage/read-view (fn [storage b] (swap! reads inc) (read! storage b))]
                     (input-edit/with-binding-transaction!
                       v
                       (fn [storage]
                         (input-storage/with-creation-view
                           storage branch owners candidates
                           #(input-view/collect-roots storage owners (tenancy/browser-source-policy storage))
                           #(input-storage/check-collisions! (vs/unwrap storage) branch :input-binding candidates))))))
          rows [(literal seed [user name] "name")
                (literal (assoc seed :owner other) [user name] "other")]]
      (is (nil? (check! rows)))
      (is (thrown? clojure.lang.ExceptionInfo (check! (conj rows (literal (assoc seed :owner other) [user] {})))))
      (is (zero? @reads))
      (let [caller (sp/create-entity v :fn {:name "caller" :input-type-fn-id input})]
        (sp/create-entity v :input-binding {:fn-id (:id caller) :scope-path [] :target-path [user name]
                                            :expression-kind "ref" :ref-fn-id other})
        (is (nil? (check! rows)))
        (is (= 1 @reads))))))


(deftest locked-command-reuses-only-an-isolated-owners-complete-closure
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner user name input] :as seed} (seed! v)
          row (sp/create-entity v :input-binding (literal seed [user name] "before"))
          id (:id row)
          branch (vs/current-branch-id v)
          reads (atom 0)
          read! input-storage/read-view
          check! (fn [change]
                   (with-redefs [input-storage/read-view (fn [storage b] (swap! reads inc) (read! storage b))]
                     (input-edit/with-binding-transaction!
                       v
                       (fn [storage]
                         (input-storage/with-edit-view
                           storage branch id
                           (fn []
                             (input-storage/offer-command-view!
                               storage branch id (input-view/collect storage owner (tenancy/browser-source-policy storage)))
                             (input-storage/check-collisions! (vs/unwrap storage) branch :input-binding [(merge row change)])))))))]
      (is (nil? (check! {:value "after"})))
      (is (zero? @reads))
      (is (thrown? clojure.lang.ExceptionInfo
            (check! {:expression-kind "ref" :value-present false :value nil :ref-fn-id (random-uuid)})))
      (is (zero? @reads))
      (let [caller (sp/create-entity v :fn {:name "caller" :input-type-fn-id input})
            edge (sp/create-entity v :input-binding {:fn-id (:id caller) :scope-path [] :target-path [user name]
                                                     :expression-kind "ref" :ref-fn-id owner})]
        (is (nil? (check! {:value "after"})))
        (is (= 1 @reads))
        (binding [vs/*tombstone-delete?* true] (sp/delete-entity v :input-binding (:id edge))))
      (sp/create-entity v :fn {:name "child" :parent-ids [owner] :input-type-fn-id input})
      (is (nil? (check! {:value "after"})))
      (is (= 2 @reads)))))


(deftest removing-a-reference-checks-the-remaining-closure-without-reading-the-detached-target
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          {:keys [owner user name input]} (seed! v)
          target (sp/create-entity v :fn {:name "detached" :input-type-fn-id input})
          edge (sp/create-entity v :input-binding
                                 {:fn-id owner :scope-path [] :target-path [user name]
                                  :expression-kind "ref" :ref-fn-id (:id target)})
          id (:id edge)
          branch (vs/current-branch-id v)
          vacant (assoc edge :expression-kind nil :ref-fn-id nil)]
      (with-redefs [input-storage/read-view (fn [& _] (throw (AssertionError. "Unexpected branch scan")))]
        (input-edit/with-binding-transaction!
          v
          (fn [storage]
            (let [ctx (input-view/collect-for-removal storage owner id (tenancy/browser-source-policy storage))]
              (is (not (contains? (:fns ctx) (:id target))))
              (is (= id (get-in ctx [:detached-binding :id])))
              (input-storage/with-edit-view
                storage branch id
                (fn []
                  (input-storage/offer-command-view! storage branch id (assoc-in ctx [:bindings id] (:detached-binding ctx)))
                  (is (nil? (input-storage/check-collisions! (vs/unwrap storage) branch :input-binding [vacant]))))))))))))
