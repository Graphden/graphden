(ns ^:integration ^#:clj-kondo{:config (quote {:lint-as #:graphden.input.storage-test{with-storage clojure.core/let}})} graphden.input.storage-test
  "Real PostgreSQL checks of offline v2 storage, using the normal decorators."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.byo :as byo]
    [graphden.crud.entities.list :as entity-list]
    [graphden.crud.structured-input-bind :as bind-command]
    [graphden.crud.structured-run :as structured-run]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.bindings :as compile-bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.composition.core :as composition]
    [graphden.executor.context :as exec-context]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.access :as access]
    [graphden.input.compile :as input-compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as list-builder]
    [graphden.input.list-records :as list-records]
    [graphden.input.migration :as migration]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.offline :as offline]
    [graphden.input.read-view :as input-view]
    [graphden.input.references :as input-refs]
    [graphden.input.rows :as rows]
    [graphden.input.storage :as input-edit]
    [graphden.packages.export :as export]
    [graphden.packages.loader :as package-loader]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as record-ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as record-types]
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
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.core :as types]
    [graphden.types.nominal :as nominal]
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


(defn- native-registry
  [& groups]
  (with-meta (apply merge groups)
    {::owned/native-signatures (apply merge (map (comp ::owned/native-signatures meta) groups))}))


(defn- compile-from-storage
  [storage owner natives]
  (let [signatures (::owned/native-signatures (meta natives))
        trusted (into {} (map (fn [[id signature]] [id {:signature signature :impl (get natives (:name signature))}]))
                      signatures)
        frozen (input-view/collect storage owner (tenancy/browser-source-policy storage))]
    (:invoke (input-compile/compile-stored frozen owner trusted))))


(defn- install-original!
  ([storage module primitives declarations]
   (install-original! storage module primitives declarations identity))
  ([storage module primitives declarations transform]
   (let [legacy (->> declarations
                     (mapv #(assoc % :namespace module))
                     (#(parse/prepare-module % {} {}))
                     parse/parse-prepared-module
                     (group-by :kind)
                     transform)]
     (tx/in-transaction storage
                        (fn [st]
                          (let [ns-id (:id (sp/create-entity st :ns {:name module}))]
                            (doseq [type primitives]
                              (sp/create-entity st :fn {:id (record-ids/primitive-fn-id type) :name (name type)}))
                            (doseq [kind [:fn :slot :fn-slot :binding :binding-list-item]
                                    row (get legacy kind)]
                              (sp/create-entity st kind
                                                (cond-> (dissoc row :kind)
                                                  (and (= :fn kind) (:name row)) (assoc :namespace-id ns-id)))))))
     legacy)))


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


(deftest offline-artifact-preserves-history-and-restores-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          t (sp/create-entity v :fn {:id (record-ids/primitive-fn-id :text) :name "text"})
          f (sp/create-entity v :fn {:name "legacy" :return-type-fn-id (:id t)})
          slot (sp/create-entity v :slot {:name "name" :type-fn-id (:id t)})
          _ (sp/create-entity v :fn-slot {:fn-id (:id f) :slot-id (:id slot) :position 0})
          old (sp/create-entity v :binding {:fn-id (:id f) :slot-id (:id slot)
                                            :value-present true :value "before"})
          branch (vs/create-branch! v "history")
          feature (vs/switch-branch v (:id branch))
          _ (sp/update-entity feature :binding (:id old) {:value "after"})
          owner (:id f)
          natives (trusted-native owner :legacy {:name :text} :text
                                  (fn [args _] (runtime/resolve-arg args :name)))
          contexts (fn [] (mapv #(exec-context/create-context {:storage % :base-fns natives}) [v feature]))
          original-results (mapv #(exec/execute-with-named-args % owner {}) (contexts))
          source (offline/snapshot base)
          artifact (-> source offline/artifact offline/encode offline/decode)]
      (is (= [] (get-in artifact [:plan :exceptions])))
      (is (= (:id old) (migration/binding-origin (:plan artifact) [(:id f) []] [(:id slot)])))
      (is (= {:status :applied} (offline/apply! base artifact)))
      (is (= {:status :already-applied} (offline/apply! base artifact)))
      (is (= "before" (:value (sp/read-entity v :input-binding (:id old)))))
      (is (= "after" (:value (sp/read-entity feature :input-binding (:id old)))))
      (is (= ["before" "after"] original-results))
      (doseq [[ctx expected] (map vector (contexts) original-results)]
        (let [plan (structured-run/plan ctx owner {})]
          (is (uuid? (:fn-version-id plan)))
          (is (= expected ((:invoke plan) {} ctx))))
        (is (= :input/compile-rejected
               (attempt #(structured-run/plan ctx owner {:name "occupied"})))))
      (let [framework [:id :branch-id :created-at :deleted-at :change-id :change-revision :author-id :author-label]
            original (set (map #(select-keys % framework) (:binding-version source)))
            migrated (set (map #(select-keys % framework) (sp/query-entities base :input-binding-version {})))]
        (is (= original migrated)))
      (is (= {:status :restored} (offline/restore! base artifact)))
      (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))))


(defn- resolved-list
  "Lower a resolved list without reconstructing the source EDN."
  [legacy root field]
  (let [graph (lookups/build-lookups {:fns (:fn legacy) :slots (:slot legacy)
                                      :fn-slots (:fn-slot legacy) :bindings (:binding legacy)
                                      :list-items (:binding-list-item legacy)})
        bindings (into {} (map (juxt :id identity)) (:binding legacy))
        [port] (:bindings (eager/resolved-frame root graph))
        items (group-by :binding-id (:items port))
        fragments (mapv #(list-builder/resolved-fragment (bindings %) (get items % []))
                        (:list-binding-ids port))]
    (assert (= :seq (:kind port)))
    {:fragments fragments :records (list-records/materialize-chain fragments field {})}))


(defn- with-variation-list-identities
  [rows]
  (let [owners (into {} (map (juxt :id :fn-id)) (:binding rows))
        copied (fn [binding-id] (record-ids/uuid-v5 (owners binding-id) (str "binding/" binding-id)))]
    (-> rows
        (update :binding #(mapv (fn [row] (update row :id copied)) %))
        (update :binding-list-item
                #(mapv (fn [{:keys [binding-id id] :as item}]
                         (assoc item :id (record-ids/uuid-v5 (owners binding-id) (str "item/" id))
                                :binding-id (copied binding-id))) %)))))


(deftest resolved-list-uses-the-same-stored-run-as-authored-input-test
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.resolved-list"
          list-type [:list :text]
          list-id (record-types/resolve-type-ref list-type {})
          native (record-ids/fn-id module :collect)
          sealed (record-ids/fn-id module :sealed)
          roots (mapv (partial record-ids/fn-id module) [:prefix :empty-middle :add-middle :sealed])
          declarations [{:name :collect :args {:items list-type} :return-type list-type}
                        {:name :prefix :parent :collect :args {:items {:append ["one" "two"]}}}
                        {:name :empty-middle :parent :prefix :args {:items {:append []}}}
                        {:name :add-middle :parent :empty-middle :args {:items {:append ["three"]}}}
                        {:name :sealed :parent :add-middle :args {:items {:append ["four"] :closed true}}}]
          legacy (install-original! storage module [:text :sequence] declarations with-variation-list-identities)
          natives (trusted-native native :collect {:items list-type} list-type
                                  (fn [args _] (vec (runtime/resolve-arg args :items))))
          old (exec-context/create-context {:storage storage :base-fns natives})
          field {:id (record-ids/slot-id native :items) :type list-type :type-id list-id}
          {:keys [fragments records]} (resolved-list legacy sealed field)
          by-kind (group-by :kind records)
          binding-ids (into #{} (map :binding-id) fragments)
          versions (sp/query-entities base :binding-version {:binding-id (vec binding-ids)})
          source-item-versions (sp/query-entities base :binding-list-item-version {:binding-id (vec binding-ids)})
          binding-versions (concat (list-records/replay-binding-versions fragments records versions)
                                   (list-records/replay-item-versions fragments records source-item-versions))
          constructor-versions (group-by :kind (list-records/replay-constructor-versions fragments records versions))
          executable (filter #(or (seq (:parent-ids %)) (:return-type-fn-id %)) (:fn legacy))
          membership (dissoc (first (filter #(= native (:fn-id %)) (:fn-slot legacy))) :kind)
          expected (mapv #(exec/execute-with-named-args old % {}) roots)
          item-ids (into #{} (map :id) (:binding-list-item legacy))
          item-id (some #(when (= "one" (:value %)) (:id %)) (:binding-list-item legacy))
          branch-id (:id (vs/create-branch! storage "change-list-item"))
          branch (vs/switch-branch storage branch-id)]
      (is (= [["one" "two"] ["one" "two"] ["one" "two" "three"] ["one" "two" "three" "four"]] expected))
      (doseq [root roots]
        (is (= :execution-error/unknown-arg-name
               (attempt #(exec/execute-with-named-args old root {:items ["outside"]})))))
      ;; Capture the branch result while the source still owns these rows.
      ;; Once migrated, an archived edit must not execute until replayed.
      (sp/update-entity branch :binding-list-item item-id {:value "edited"})
      (let [historical (exec-context/create-context {:storage branch :base-fns natives})]
        (is (= ["edited" "two" "three" "four"] (exec/execute-with-named-args historical sealed {}))))
      (tx/in-transaction storage
                         (fn [st]
                           (doseq [owner executable
                                   :let [input (migration/input-type-record owner)]]
                             (sp/create-entity st :fn input)
                             (sp/update-entity st :fn (:id owner) {:input-type-fn-id (:id input)})
                             (sp/create-entity st :fn-slot (migration/input-membership-record owner membership)))
                           (let [raw (:base-storage st)]
                             (doseq [kind [:fn :slot :fn-slot :input-binding]
                                     row (get by-kind kind)]
                               (sp/create-entity raw kind (dissoc row :kind)))
                             (doseq [kind [:fn-version :fn-slot-version :input-binding-version]]
                               (sp/create-entities raw kind (mapv #(dissoc % :kind) (get constructor-versions kind))))
                             (sp/create-entities raw :input-binding-version binding-versions))))
      (let [owner (first roots)
            first-binding (some #(when (= owner (:fn-id %)) (:id %)) (:binding legacy))
            {:keys [builder-id tail-id]} (list-builder/origin owner (:id field) first-binding)]
        (sp/create-entity storage :input-binding {:fn-id builder-id :scope-path [] :target-path [tail-id]
                                                  :description "Continued by descendants"}))
      (let [cold (exec-context/create-context {:storage storage :base-fns natives})]
        (doseq [[root result] (map vector roots expected)]
          (doseq [args [nil {}]]
            (let [plan (structured-run/plan cold root args)]
              (is (= result ((:invoke plan) args cold)))))
          (is (= :input/compile-rejected
                 (attempt #(structured-run/plan cold root {:items ["outside"]})))))
        (is (= item-ids (set (keys (sp/read-entities storage :input-binding item-ids)))))
        (is (= binding-ids (set (keys (sp/read-entities storage :input-binding binding-ids)))))
        (let [stamp [:id :branch-id :created-at :change-id :change-revision]
              converted (sp/query-entities base :input-binding-version {:input-binding-id (vec binding-ids)})]
          (is (= (set (map #(select-keys % stamp) versions))
                 (set (map #(select-keys % stamp) converted))))))
      (let [[original] (sp/query-entities base :binding-list-item-version {:item-id item-id :branch-id branch-id})
            [converted] (list-records/replay-item-versions fragments records [original])
            run (fn [storage]
                  (let [ctx (exec-context/create-context {:storage storage :base-fns natives})
                        {:keys [invoke]} (structured-run/plan ctx sealed {})]
                    (invoke {} ctx)))]
        (is (= ["one" "two" "three" "four"] (run branch)))
        (is (= :list-item-structure-history-required
               (try (list-records/replay-item-versions fragments records [(update original :position inc)]) nil
                    (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
        (sp/create-entity base :input-binding-version converted)
        (let [stamp [:id :branch-id :created-at :change-id :change-revision :author-id :author-label]
              persisted (sp/read-entity base :input-binding-version (:id original))]
          (is (= (select-keys original stamp) (select-keys persisted stamp))))
        (is (= ["one" "two" "three" "four"] (run storage)))
        (is (= ["edited" "two" "three" "four"] (run branch)))))))


(deftest offline-artifact-applies-and-restores-published-list-chains
  ;; Plan, retry and restore all read the same historical core declarations.
  (with-redefs [package-loader/read-resource-edn-with-meta migration-fixture/original-module]
    (with-storage [base (base-storage)]
      (let [storage (vs/wrap-with-versioning base)
            module "core.arithmetic"
            native (record-ids/fn-id module :sub)
            root (record-ids/fn-id module :sample-subtract)
            nested-root (record-ids/fn-id module :nested-subtract)
            scoped-root (record-ids/fn-id module :scoped-subtract)
            pass (record-ids/fn-id module :pass-number)
            receive (record-ids/fn-id module :receive-number)
            operand (record-ids/fn-id module :number-from-input)
            declarations [{:name :sub :args {:nums {:type [:list :numeric]}} :return-type :numeric}
                          {:name :sample-prefix :parent :sub :args {:nums [20 3]}}
                          {:name :sample-subtract :parent :sample-prefix
                           :args {:nums {:append [2 4] :closed true}}}
                          {:name :pass-number :args {:number {:type :numeric}} :return-type :numeric}
                          {:name :receive-number :args {:payload {:type :numeric}} :return-type :numeric}
                          {:name :number-from-input :args {:operand {:type :numeric}} :return-type :numeric}
                          {:name :nested-subtract :parent :pass-number
                           :args {:number :receive-number :payload :sample-subtract}}
                          {:name :scoped-subtract :parent :sample-prefix
                           :args {:nums {:append [:number-from-input] :closed true} :operand 4}}]
            legacy (install-original! storage module [:numeric :sequence] declarations with-variation-list-identities)
            natives (native-registry
                      (trusted-native native :sub {:nums '[:list :numeric]} :numeric
                                      (get-in (native-packages/load-native ["core"]) [:base-fn-defs :sub :impl]))
                      (trusted-native pass :pass-number {:number :numeric} :numeric
                                      (fn [args _] (runtime/resolve-arg args :number)))
                      (trusted-native receive :receive-number {:payload :numeric} :numeric
                                      (fn [args _] (runtime/resolve-arg args :payload)))
                      (trusted-native operand :number-from-input {:operand :numeric} :numeric
                                      (fn [args _] (runtime/resolve-arg args :operand))))
            branch (vs/switch-branch storage (:id (vs/create-branch! storage "different-subtrahend")))
            edited (:id (some #(when (= 3 (:value %)) %) (:binding-list-item legacy)))
            _ (sp/update-entity branch :binding-list-item edited {:value 5})
            contexts #(mapv (fn [st] (exec-context/create-context {:storage st :base-fns natives})) [storage branch])
            original (mapv #(exec/execute-with-named-args % root {}) (contexts))
            original-nested (mapv #(exec/execute-with-named-args % nested-root {}) (contexts))
            original-scoped (mapv #(exec/execute-with-named-args % scoped-root {}) (contexts))
            source (offline/snapshot base)
            artifact (-> (offline/artifact source {:package-names ["core"]}) offline/encode offline/decode)]
        (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
        (is (= {:status :applied} (offline/apply! base artifact)))
        (is (= {:status :already-applied} (offline/apply! base artifact)))
        (let [old-ids (into #{} (map :id) (concat (:binding legacy) (:binding-list-item legacy)))
              run (fn [target cold]
                    (let [{:keys [invoke]} (structured-run/plan cold target {})]
                      (invoke {} cold)))]
          (is (= [11 9] original (mapv #(run root %) (contexts))))
          (is (= [11 9] original-nested (mapv #(run nested-root %) (contexts))))
          (is (= [13 11] original-scoped (mapv #(run scoped-root %) (contexts))))
          (let [item (some #(when (= operand (:ref-fn-id %)) %) (:binding-list-item legacy))
                local-literal (some #(when (and (= scoped-root (:fn-id %)) (= 4 (:value %))) %) (:binding legacy))
                migrated (rows/normalize (sp/read-entity storage :input-binding (:id local-literal)))]
            (is (= 3 (count (:scope-path migrated))))
            (is (= (:id item) (peek (:scope-path migrated)))))
          (is (= old-ids (set (keys (sp/read-entities storage :input-binding old-ids))))))
        (is (= {:status :restored} (offline/restore! base artifact)))
        (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base))))))))


(deftest resolved-callback-capture-survives-stored-run-test
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.resolved-callback"
          fn-id (partial record-ids/fn-id module)
          apply-id (fn-id :apply-transform)
          join-id (fn-id :join)
          owner (fn-id :transform)
          callback [:fn {:part :text} :text #{} #{:jvm-server}]
          apply-args {:transform callback :part :text :suffix :text :enabled :bool}
          join-args {:part :text :suffix :text}
          forms [{:name :apply-transform :args apply-args :return-type :text}
                 {:name :join :args join-args :return-type :text}
                 {:name :transform :parent :apply-transform :args {:transform :join}}]
          legacy (install-original! storage module [:text :bool :fn] forms)
          calls (atom [])
          apply-base (trusted-native apply-id :apply-transform apply-args :text
                                     (fn [args _]
                                       (if (runtime/resolve-arg args :enabled)
                                         (let [f (runtime/resolve-arg args :transform)
                                               part (runtime/resolve-arg args :part)]
                                           (str (f (str part "-1")) "|" (f (str part "-2"))))
                                         "skipped")))
          join-base (trusted-native join-id :join join-args :text
                                    (fn [args _]
                                      (let [pair (mapv #(runtime/resolve-arg args %) [:part :suffix])]
                                        (swap! calls conj pair)
                                        (str/join pair))))
          natives (native-registry apply-base join-base)
          callback-port (record-ids/slot-id apply-id :transform)
          suffix-port (record-ids/slot-id join-id :suffix)
          outer-suffix (record-ids/slot-id apply-id :suffix)
          graph (lookups/build-lookups {:fns (:fn legacy) :slots (:slot legacy)
                                        :fn-slots (:fn-slot legacy) :bindings (:binding legacy)})
          port (some #(when (= callback-port (:slot-id %)) %) (compile-bindings/collect-bindings owner graph))
          use-id (:id (some #(when (= [owner callback-port join-id] ((juxt :fn-id :slot-id :ref-fn-id) %)) %)
                            (:binding legacy)))
          cases [{:part "outer" :suffix "!" :enabled true}
                 {:part "" :suffix "-" :enabled true}
                 {:part "outer" :suffix "" :enabled true}
                 {:part "unused" :suffix "unused" :enabled false}]
          observe (fn [run args] (reset! calls []) [(run args) @calls])]
      (is (= [:ref join-id true] ((juxt :kind :ref-id :is-fn) port)))
      (is (= [:part] (renames/hof-lambda-params join-id callback-port port owner graph)))
      (let [old (exec-context/create-context {:storage storage :base-fns natives})
            v1 #(exec/execute-with-named-args old owner %)
            expected (mapv #(observe v1 %) cases)
            artifact (offline/artifact (offline/snapshot base))
            projection {:fn-id owner :scope-path [use-id] :target-path [suffix-port]
                        :expression-kind "projection" :value-present false
                        :projection-scope-path [] :projection-path [outer-suffix]}]
        (is (= ["outer-1!|outer-2!" [["outer-1" "!"] ["outer-2" "!"]]] (first expected)))
        (is (= ["skipped" []] (peek expected)))
        (is (= {:status :applied} (offline/apply! base artifact)))
        (sp/create-entity storage :input-binding projection)
        (let [cold (exec-context/create-context {:storage storage :base-fns natives})
              invoke (compile-from-storage storage owner natives)
              v2 #(invoke % cold)]
          (is (= expected (mapv #(observe v2 %) cases)))
          (is (= :execution-error/unknown-arg-name (attempt #(v1 (assoc (first cases) :transform "occupied")))))
          (is (= :input/compile-rejected (attempt #(v2 (assoc (first cases) :transform "occupied")))))
          (is (= :unsupported-run-signature
                 (try (structured-run/plan cold owner (first cases))
                      (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))))


(deftest migrated-sibling-references-preserve-shared-effect-demand-test
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.resolved-demand"
          fn-id (partial record-ids/fn-id module)
          source (fn-id :read)
          owner (fn-id :shared)
          consumer-args {:enabled :bool :left :text :right :text}
          forms [{:name :join-when :args consumer-args :return-type :text}
                 {:name :read :args {} :return-type :text}
                 {:name :shared :parent :join-when :args {:left :read :right :read}}]
          legacy (install-original! storage module [:bool :text] forms)
          reads (atom 0)
          reader (vary-meta (trusted-native source :read {} :text
                                            (fn [_ _] (str (swap! reads inc))))
                            assoc-in [::owned/native-signatures source :effects] #{:io})
          consumer (trusted-native (fn-id :join-when) :join-when consumer-args :text
                                   (fn [args _]
                                     (if (runtime/resolve-arg args :enabled)
                                       (str (runtime/resolve-arg args :left)
                                            (runtime/resolve-arg args :right))
                                       "skipped")))
          natives (native-registry consumer reader)
          old (exec-context/create-context {:storage storage :base-fns natives})
          observe (fn [run]
                    (mapv (fn [enabled]
                            (reset! reads 0)
                            [(run {:enabled enabled}) @reads])
                          [false true false true]))
          expected (observe #(exec/execute-with-named-args old owner %))
          artifact (offline/artifact (offline/snapshot base))]
      (is (= [["skipped" 0] ["11" 1] ["skipped" 0] ["11" 1]] expected))
      (is (= {:status :applied} (offline/apply! base artifact)))
      (let [cold (exec-context/create-context {:storage storage :base-fns natives})
            v2 (compile-from-storage storage owner natives)
            ids (set (map :id (:binding legacy)))]
        (is (= expected (observe #(v2 % cold))))
        (is (= ids (set (keys (sp/read-entities storage :input-binding ids)))))))))


(deftest migrated-native-map-callback-preserves-its-public-input-and-capture-test
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "core.hof"
          fn-id (partial record-ids/fn-id module)
          list-type [:list :text]
          callback [:fn {:item :text} :text #{} #{:jvm-server}]
          map-args {:func callback :coll list-type}
          feed-args {:items list-type :suffix :text}
          join-args {:item :text :suffix :text}
          owner (fn-id :map-with-capture)
          forms [{:name :map :args map-args :return-type list-type}
                 {:name :capture-feed :args feed-args :return-type list-type}
                 {:name :capture-join :args join-args :return-type :text}
                 {:name :map-with-capture :parent :map :args {:func :capture-join :coll :capture-feed}}]
          legacy (install-original! storage module [:text :sequence :fn] forms)
          map-impl (get-in (native-packages/load-native ["core"]) [:base-fn-defs :map :impl])
          natives (native-registry
                    (trusted-native (fn-id :map) :map map-args list-type map-impl)
                    (trusted-native (fn-id :capture-feed) :capture-feed feed-args list-type
                                    (fn [args _] (runtime/resolve-arg args :items)))
                    (trusted-native (fn-id :capture-join) :capture-join join-args :text
                                    (fn [args _]
                                      (str (runtime/resolve-arg args :item)
                                           (runtime/resolve-arg args :suffix)))))
          use-ids (into {} (map (juxt :slot-id :id)) (:binding legacy))
          use-feeder (use-ids (record-ids/slot-id (fn-id :map) :coll))
          use-join (use-ids (record-ids/slot-id (fn-id :map) :func))
          items (record-ids/slot-id (fn-id :capture-feed) :items)
          suffix (record-ids/slot-id (fn-id :capture-feed) :suffix)
          capture (record-ids/slot-id (fn-id :capture-join) :suffix)
          project (fn [usage target source]
                    {:fn-id owner :scope-path [usage] :target-path [target]
                     :expression-kind "projection" :value-present false
                     :projection-scope-path [] :projection-path [source]})
          cases [{:items ["A" "B"] :suffix "!"}
                 {:items [] :suffix "unused"}
                 {:items ["same" "same"] :suffix ""}]
          old (exec-context/create-context {:storage storage :base-fns natives})
          expected (mapv #(exec/execute-with-named-args old owner %) cases)]
      (is (= [["A!" "B!"] [] ["same" "same"]] expected))
      (is (= {:status :applied} (offline/apply! base (offline/artifact (offline/snapshot base)))))
      (let [input (migration/derived-id :input-type owner)]
        (sp/create-entities storage :fn-slot [{:fn-id input :slot-id items :position 2}
                                              {:fn-id input :slot-id suffix :position 3}])
        (sp/create-entities storage :input-binding [(project use-feeder items items)
                                                    (project use-feeder suffix suffix)
                                                    (project use-join capture suffix)]))
      (let [cold (exec-context/create-context {:storage storage :base-fns natives})
            run (fn [args] (let [plan (structured-run/plan cold owner args)] ((:invoke plan) args cold)))]
        (is (= expected (mapv run cases)))
        (is (= :input/compile-rejected (attempt #(run (assoc (first cases) :func "occupied")))))))))


(deftest migrated-value-writer-invokes-its-nested-callback
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.nested-producer"
          id (partial record-ids/fn-id module)
          callback [:fn {:part :text} :text #{} #{:jvm-server}]
          forms [{:name :pass :args {:body :text} :return-type :text}
                 {:name :consume :args {:value :text} :return-type :text}
                 {:name :invoke-inner :args {:nested callback} :return-type :text}
                 {:name :render :args {:part :text} :return-type :text}
                 {:name :inner :parent :render :lambda-params [:part]}
                 {:name :producer :parent :invoke-inner :args {:nested :inner}}
                 {:name :route :parent :pass :args {:body :consume :value :producer}}]
          _ (install-original! storage module [:text :fn] forms)
          calls (atom [])
          natives (native-registry
                    (trusted-native (id :pass) :pass {:body :text} :text (fn [args _] (runtime/resolve-arg args :body)))
                    (trusted-native (id :consume) :consume {:value :text} :text (fn [args _] (runtime/resolve-arg args :value)))
                    (trusted-native (id :invoke-inner) :invoke-inner {:nested callback} :text
                                    (fn [args _] ((runtime/resolve-arg args :nested) "part")))
                    (trusted-native (id :render) :render {:part :text} :text
                                    (fn [args _]
                                      (let [value (runtime/resolve-arg args :part)]
                                        (swap! calls conj value)
                                        (str value "!")))))
          ctx #(exec-context/create-context {:storage storage :base-fns natives})
          observe (fn [run] (reset! calls []) [(run) @calls])
          expected (observe #(exec/execute-with-named-args (ctx) (id :route) {}))
          artifact (offline/artifact (offline/snapshot base))]
      (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
      (is (= {:status :applied} (offline/apply! base artifact)))
      (let [cold (ctx)
            invoke (compile-from-storage storage (id :route) natives)]
        (is (= ["part!" ["part"]] expected (observe #(invoke {} cold))))))))


(deftest offline-artifact-retains-an-implicit-public-input-of-a-value-writer
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.implicit-public"
          id (partial record-ids/fn-id module)
          roots [[:pass :body] [:consume :value] [:producer :data]]
          native (fn [[f field]]
                   {:name f :namespace module :args {field {:type :any :required false}}
                    :return-type :any :impl (fn [args _] (runtime/resolve-arg args field))})
          definitions (mapv native roots)
          route {:name :route :namespace module :parent :pass :args {:body :consume :value :producer}}
          _ (install-original! storage module [:any] (conj (mapv #(dissoc % :impl) definitions) route))
          natives (apply native-registry
                         (map (fn [{:keys [name args impl]}]
                                (trusted-native (id name) name (update-vals args :type) :any impl)) definitions))
          packages {:fn-defs [route] :base-fn-defs (into {} (map (juxt :name identity)) definitions)}
          ctx #(exec-context/create-context {:storage storage :base-fns natives})
          calls [{} {:data nil} {:data false} {:data ["one"]}]
          expected (mapv #(exec/execute-with-named-args (ctx) (id :route) %) calls)
          source (offline/snapshot base)
          port (record-ids/slot-id (id :producer) :data)]
      (with-redefs [package-loader/load-packages (constantly packages)]
        (let [artifact (offline/artifact source {:package-names ["test"]})]
          (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
          (is (= {:status :applied} (offline/apply! base artifact)))
          (let [cold (ctx)
                invoke (compile-from-storage storage (id :route) natives)
                input-id (:input-type-fn-id (sp/read-entity storage :fn (id :route)))]
            (is (some #(= port (:slot-id %)) (sp/query-entities storage :fn-slot {:fn-id input-id})))
            (is (= [nil nil false ["one"]] expected (mapv #(invoke % cold) calls))))
          (is (= {:status :restored} (offline/restore! base artifact)))
          (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))))))


(deftest offline-artifact-replays-paired-scalar-rename-history
  (with-storage [base (base-storage)]
    (let [versioned (vs/wrap-with-versioning base)
          type-id (record-ids/primitive-fn-id :text)
          _ (sp/create-entity versioned :fn {:id type-id :name "text"})
          root (:id (sp/create-entity versioned :fn {:name "encode" :return-type-fn-id type-id}))
          owner (:id (sp/create-entity versioned :fn {:name "encode-body" :parent-ids [root]}))
          field (:id (sp/create-entity versioned :slot {:name "value" :type-fn-id type-id :required true}))
          alias-id (record-ids/slot-id owner :body)
          membership {:id (record-ids/fn-slot-id owner alias-id) :fn-id owner :slot-id alias-id :position 0}
          binding {:id (record-ids/binding-id owner field) :fn-id owner :slot-id field :value-present false
                   :type-override-fn-id type-id :description "Text body to encode"}
          _ (sp/create-entity versioned :fn-slot {:fn-id root :slot-id field :position 0})
          _ (sp/create-entity versioned :slot {:id alias-id :name "body" :type-fn-id type-id :required false
                                               :source-slot-id field})
          branch (:id (some #(when (= "main" (:name %)) %) (sp/query-entities base :branch {})))
          stamp {:branch-id branch :change-id (random-uuid) :created-at (java.time.Instant/now)}
          member-version (merge stamp membership {:id (random-uuid) :fn-slot-id (:id membership)})
          binding-version (merge stamp binding {:id (random-uuid) :binding-id (:id binding)})]
      (sp/create-entity base :fn-slot membership)
      (sp/create-entity base :binding binding)
      (sp/create-entity base :fn-slot-version member-version)
      (sp/create-entity base :binding-version binding-version)
      (let [source (offline/snapshot base)
            artifact (-> source offline/artifact offline/encode offline/decode)]
        (is (empty? (get-in artifact [:plan :exceptions])))
        (is (= {:status :applied} (offline/apply! base artifact)))
        (is (= {:status :already-applied} (offline/apply! base artifact)))
        (is (= {:expression-kind "projection" :projection-path [alias-id] :target-path [field]
                :description "Text body to encode"}
               (select-keys (rows/normalize (sp/read-entity versioned :input-binding (:id binding)))
                            [:expression-kind :projection-path :target-path :description])))
        (is (= [(:id binding) (:description binding)]
               ((juxt :input-binding-id :description)
                (sp/read-entity base :input-binding-version (:id binding-version)))))
        (is (= {:status :restored} (offline/restore! base artifact)))
        (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base))))))))


(deftest offline-artifact-replays-a-generic-scalar-rename
  (with-storage [base (base-storage)]
    (let [module "test.generic-rename"
          native (record-ids/fn-id module :pass)
          root (record-ids/fn-id module :renamed)
          narrowed (record-ids/fn-id module :narrowed)
          nominal (record-ids/fn-id module :nominal)
          mapped (record-ids/fn-id module :mapped)
          chained (record-ids/fn-id module :chained)
          storage (vs/wrap-with-versioning base)
          stored (install-original! storage module [:any :text :keyword]
                                    [{:name :local-label :refine {:base :text :constraint [:matches "^named-"]}}
                                     {:name :local-map :map {:key :keyword :value :text}}
                                     {:name :pass :args {:value {:type 'a :required false}} :return-type 'a}
                                     {:name :renamed :parent :pass :args {:value {:as :payload}}}
                                     {:name :narrowed :parent :pass
                                      :args {:value {:as :label :type :text}}}
                                     {:name :chained :parent :narrowed
                                      :args {:label {:as :caption :type :text}}}
                                     {:name :nominal :parent :pass
                                      :args {:value {:as :label :type :local-label}}}
                                     {:name :mapped :parent :pass
                                      :args {:value {:as :entries :type :local-map}}}])
          natives (trusted-native native :pass {:value 'a} 'a
                                  (fn [args _] (runtime/resolve-arg args :value)))
          context #(exec-context/create-context {:storage storage :base-fns natives})
          old (context)
          cases [{} {:payload nil} {:payload false} {:payload ["one" 2]} {:payload {:nested "text"}}]
          expected (mapv #(exec/execute-with-named-args old root %) cases)
          artifact (-> base offline/snapshot offline/artifact offline/encode offline/decode)]
      (is (empty? (get-in artifact [:plan :exceptions])))
      (is (= {:status :applied} (offline/apply! base artifact)))
      (let [cold (context)
            invoke (compile-from-storage storage root natives)
            row (first (:binding stored))]
        (is (= "projection" (:expression-kind (sp/read-entity storage :input-binding (:id row)))))
        (is (= [nil nil false ["one" 2] {:nested "text"}] expected))
        (doseq [[args result] (map vector cases expected)]
          (is (= result (invoke args cold))))
        (let [args {:label "published shape"}
              {:keys [invoke]} (structured-run/plan cold narrowed args)]
          (is (= "published shape" (exec/execute-with-named-args old narrowed args)
                 (invoke args cold)))
          (is (= :execution-error/type-mismatch (attempt #(invoke {:label 42} cold)))))
        (let [args {:label "named-value"}
              {:keys [invoke]} (structured-run/plan cold nominal args)]
          (is (= "named-value" (exec/execute-with-named-args old nominal args)
                 (invoke args cold)))
          (is (= :execution-error/type-mismatch (attempt #(invoke {:label "plain"} cold)))))
        (let [args {:entries {:hello "world"}}
              {:keys [invoke]} (structured-run/plan cold mapped args)]
          (is (= (:entries args) (exec/execute-with-named-args old mapped args)
                 (invoke args cold)))
          (is (= :execution-error/type-mismatch (attempt #(invoke {:entries {:hello 42}} cold)))))
        (let [args {:caption "second rename"}
              {:keys [invoke]} (structured-run/plan cold chained args)]
          (is (= "second rename" (exec/execute-with-named-args old chained args)
                 (invoke args cold))))))))


(deftest offline-artifact-canonicalizes-published-nominal-branches
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.published-nominal"
          id (partial record-ids/fn-id module)
          target (id :renamed)
          declarations [{:name :local-map :map {:key :keyword :value :text}}
                        {:name :optional-map :union [:null :local-map]}
                        {:name :value :args {:value {:type 'a :required false}} :return-type 'a}
                        {:name :renamed :parent :value :args {:value {:as :entries :type :optional-map}}}]
          _ (install-original! storage module [:null :any :text :keyword] declarations)
          source (offline/snapshot base)
          packages {:fn-defs (mapv #(assoc % :namespace module) declarations) :base-fn-defs {}}
          natives (trusted-native (id :value) :value {:value 'a} 'a
                                  (fn [args _] (runtime/resolve-arg args :value)))
          context #(exec-context/create-context {:storage storage :base-fns natives})
          cases [{:entries nil} {:entries {:hello "world"}}]
          expected (mapv #(exec/execute-with-named-args (context) target %) cases)]
      (with-redefs [package-loader/load-packages (constantly packages)]
        (let [artifact (-> (offline/artifact source {:package-names ["test"]}) offline/encode offline/decode)]
          (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
          (is (= {:status :applied} (offline/apply! base artifact)))
          (let [type-id (id :optional-map)
                branch (sp/read-entity storage :fn type-id)
                canonical (:constraint branch)
                cold (context)]
            (is (= [:union :null] (subvec canonical 0 2)))
            (is (= (str (id :local-map)) (second (last canonical))))
            (is (= expected
                   (mapv (fn [args] (let [{:keys [invoke]} (structured-run/plan cold target args)] (invoke args cold)))
                         cases)))
            (is (= :execution-error/type-mismatch
                   (attempt #(let [{:keys [invoke]} (structured-run/plan cold target {:entries {:hello 42}})]
                               (invoke {:entries {:hello 42}} cold))))))
          (is (= {:status :restored} (offline/restore! base artifact)))
          (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))))))


(deftest offline-artifact-canonicalizes-native-callable-nominals
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.callable-nominal"
          label {:name :local-label :refine {:base :text :constraint [:matches "^named-"]}}
          record {:name :local-request :type {:label [:union :null :local-label]}}
          body-type [:fn {:item :local-request} :local-label]
          native {:name :take-handler :namespace module :args {:handler body-type} :return-type :text}
          _ (install-original! storage module [:text :null :any] [label record native])
          owner (record-ids/fn-id module :take-handler)
          label-id (record-ids/fn-id module :local-label)
          request-id (record-ids/fn-id module :local-request)
          type-id (record-types/resolve-type-ref body-type {})
          source (offline/snapshot base)
          packages {:fn-defs (mapv #(assoc % :namespace module) [label record])
                    :base-fn-defs {:take-handler (assoc native :impl (fn [_ _] "named-value"))}}
          encoded [:graphden.input/nominal (str label-id)]]
      (with-redefs [package-loader/load-packages (constantly packages)]
        (let [options {:package-names ["test"]}
              altered-history (update source :fn-version
                                      #(mapv (fn [version]
                                               (cond-> version
                                                 (= type-id (:fn-id version))
                                                 (assoc :constraint [:fn {:item :text} :text]))) %))
              later-membership (update source :fn-slot-version
                                       #(mapv (fn [version]
                                                (cond-> version
                                                  (= request-id (:fn-id version))
                                                  (update :change-revision inc))) %))
              artifact (offline/artifact source options)]
          (is (empty? (get-in artifact [:plan :exceptions])))
          (is (not-any? #(= type-id (:id %))
                        (get-in (offline/artifact altered-history options) [:plan :changes :fn])))
          (is (not-any? #(= request-id (:id %))
                        (get-in (offline/artifact later-membership options) [:plan :changes :fn])))
          (is (= {:status :applied} (offline/apply! base artifact)))
          (is (= [:fn {:item [:graphden.input/nominal (str request-id)]} encoded]
                 (:constraint (sp/read-entity storage :fn type-id))))
          (let [original (some #(when (= type-id (:fn-id %)) %) (:fn-version source))
                migrated (sp/read-entity base :fn-version (:id original))
                view (input-view/collect storage owner (tenancy/browser-source-policy storage))
                rich [:refine :text [:matches "^named-"]]]
            (is (= (dissoc original :constraint) (dissoc migrated :constraint)))
            (is (= [:fn {:item {:label [:union :null rich]}} rich :any :unknown]
                   (:type (descriptor/resolve-descriptor view type-id)))))
          (is (= {:status :restored} (offline/restore! base artifact)))
          (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))))))


(deftest offline-artifact-keeps-same-name-native-replacement-identity
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.native-replacement"
          id (partial record-ids/fn-id module)
          source-type {:name :optional-text :union [:null :text]}
          native {:name :blank :args {:string {:type :optional-text :required false}} :return-type :bool}
          replacement {:name :replace :parent :blank :args {:string {:type :text :required true}}}
          _ (install-original! storage module [:text :null :bool] [source-type native replacement])
          port (record-ids/slot-id (id :blank) :string)
          field (record-ids/slot-id (id :replace) :string)
          impl (fn [args _] (str/blank? (runtime/resolve-arg args :string)))
          natives (trusted-native (id :blank) :blank {:string [:union :null :text]} :bool impl)
          ctx #(exec-context/create-context {:storage storage :base-fns natives})
          packages {:fn-defs (mapv #(assoc % :namespace module) [source-type replacement])
                    :base-fn-defs {:blank (assoc native :namespace module :impl impl)}}
          calls [{} {:string ""} {:string "filled"}]
          expected (mapv #(exec/execute-with-named-args (ctx) (id :replace) %) calls)
          source (offline/snapshot base)]
      (with-redefs [package-loader/load-packages (constantly packages)]
        (let [artifact (offline/artifact source {:package-names ["test"]})]
          (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
          (is (= {:status :applied} (offline/apply! base artifact)))
          (let [cold (ctx)
                invoke (compile-from-storage storage (id :replace) natives)
                input-id (:input-type-fn-id (sp/read-entity storage :fn (id :replace)))]
            (is (= [field] (mapv :slot-id (sp/query-entities storage :fn-slot {:fn-id input-id}))))
            (is (= port (:source-slot-id (sp/read-entity storage :slot field))))
            (is (= [true true false] expected (mapv #(invoke % cold) calls))))
          (is (= {:status :restored} (offline/restore! base artifact)))
          (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))))))


(deftest offline-artifact-retains-the-domain-of-a-native-inline-return
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.inline-return"
          owner (record-ids/fn-id module :return-rows)
          result-type {:rows [:list {:key :text}]}
          native {:name :return-rows :namespace module :args {} :return-type result-type}
          _ (install-original! storage module [:text :sequence] [native])
          output {:rows [{:key "example"}]}
          impl (fn [_ _] output)
          natives (trusted-native owner :return-rows {} result-type impl)
          packages {:fn-defs [] :base-fn-defs {:return-rows (assoc native :impl impl)}}
          ctx #(exec-context/create-context {:storage storage :base-fns natives})
          expected (exec/execute-with-named-args (ctx) owner {})
          source (offline/snapshot base)]
      (with-redefs [package-loader/load-packages (constantly packages)]
        (let [artifact (offline/artifact source {:package-names ["test"]})]
          (is (empty? (get-in artifact [:plan :exceptions])))
          (is (= {:status :applied} (offline/apply! base artifact)))
          (let [return-id (:return-type-fn-id (sp/read-entity storage :fn owner))
                view (input-view/collect storage owner (tenancy/browser-source-policy storage))]
            (is (= result-type (:type (descriptor/resolve-descriptor view return-id))))
            (is (= output expected ((compile-from-storage storage owner natives) {} (ctx)))))
          (is (= {:status :restored} (offline/restore! base artifact)))
          (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))))))


(deftest offline-artifact-retains-other-returns-in-the-same-write
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.batch-migration"
          producer {:name :producer :args {} :return-type [:list :uuid]}
          caller {:name :caller :parent :producer :return-type [:list :uuid]}
          plain {:name :plain :args {} :return-type :text}
          _ (install-original! storage module [:uuid :sequence :text] [producer caller plain])
          packages {:fn-defs [(assoc caller :namespace module)]
                    :base-fn-defs (into {} (map (juxt :name #(assoc % :namespace module))) [producer plain])}
          source (offline/snapshot base)
          plain-id (record-ids/fn-id module :plain)
          caller-id (record-ids/fn-id module :caller)
          text-id (record-ids/primitive-fn-id :text)]
      (with-redefs [package-loader/load-packages (constantly packages)]
        (let [artifact (offline/artifact source {:package-names ["test"]})]
          (is (contains? (get-in artifact [:plan :mapping :return-type-origins]) caller-id))
          (is (= {:status :applied} (offline/apply! base artifact)))
          (is (= text-id (:return-type-fn-id (sp/read-entity storage :fn plain-id))))
          (is (= {:status :restored} (offline/restore! base artifact)))
          (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))))))


(deftest offline-artifact-retains-a-published-native-field-revision
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "core.collections"
          owner (record-ids/fn-id module :contains?)
          slot (record-ids/slot-id owner :coll)
          before '[:union :null [:map a :any] [:list :any]]
          after '[:union :null [:map a :any] [:list :any] [:set :any]]
          native {:name :contains? :namespace module :return-type :bool
                  :args {:coll {:type before} :key {:type :any}}}
          _ (install-original! storage module [:any :bool :null] [native])
          packages {:fn-defs [] :base-fn-defs {:contains? (assoc-in native [:args :coll :type] after)}}
          impl (fn [args _] (contains? (runtime/resolve-arg args :coll) (runtime/resolve-arg args :key)))
          natives (trusted-native owner :contains? {:coll after :key :any} :bool impl)
          ctx #(exec-context/create-context {:storage storage :base-fns natives})
          source (offline/snapshot base)
          cases [{:coll {:a false} :key :a} {:coll #{:a} :key :a} {:coll nil :key :a}]]
      (with-redefs [package-loader/load-packages (constantly packages)]
        (let [artifact (-> (offline/artifact source {:package-names ["test"]}) offline/encode offline/decode)]
          (is (empty? (get-in artifact [:plan :exceptions])))
          (is (= {:status :applied} (offline/apply! base artifact)))
          (is (= (record-ids/primitive-fn-id :any) (:type-fn-id (sp/read-entity storage :slot slot))))
          (let [invoke (compile-from-storage storage owner natives)]
            (is (= [true true false] (mapv #(invoke % (ctx)) cases))))
          (is (= {:status :restored} (offline/restore! base artifact)))
          (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))))))


(deftest offline-artifact-keeps-erased-alias-types-in-their-original-slot
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.erased-alias"
          native (record-ids/fn-id module :pass)
          owner (record-ids/fn-id module :renamed)
          slot (record-ids/slot-id owner :payload)
          list-type [:list :text]
          declarations [{:name :pass :args {:value {:type list-type}} :return-type list-type}
                        {:name :renamed :parent :pass :args {:value {:as :payload :type list-type}}}]
          _ (install-original! storage module [:text :sequence] declarations)
          natives (trusted-native native :pass {:value list-type} list-type
                                  (fn [args _] (runtime/resolve-arg args :value)))
          source (offline/snapshot base)
          published {:fn-defs (mapv #(assoc % :namespace module) declarations) :base-fn-defs {}}]
      (with-redefs [package-loader/load-packages (constantly published)]
        (let [artifact (-> (offline/artifact source {:package-names ["test"]}) offline/encode offline/decode)]
          (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
          (is (= {:status :applied} (offline/apply! base artifact)))
          (is (= (record-ids/primitive-fn-id :sequence) (:type-fn-id (sp/read-entity storage :slot slot))))
          (let [cold (exec-context/create-context {:storage storage :base-fns natives})
                args {:payload ["typed value"]}
                {:keys [invoke]} (structured-run/plan cold owner args)]
            (is (= ["typed value"] (invoke args cold)))
            (is (= :execution-error/type-mismatch (attempt #(invoke {:payload [42]} cold)))))
          (is (= {:status :restored} (offline/restore! base artifact)))
          (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))))))


(deftest offline-artifact-retains-response-headers-and-optional-body
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          type {:namespace "core.refinements" :name :text-map :map {:key :text :value :text}}
          native {:namespace "core.collections" :name :assoc
                  :args {:map {:type :any} :key {:type :any} :value {:type :any}} :return-type :any}
          shape {:namespace "core.system" :name :ring-response-shape :type {:headers :text-map}}
          builder {:namespace "core.system" :name :_ring-response--w-headers :parent :assoc
                   :args {:map {} :key {:value :headers} :value {:as :headers :type :text-map}}}
          body {:namespace "core.system" :name :ring-response :parent :assoc
                :args {:map :_ring-response--w-headers :key {:value :body} :value {:as :body :type :text}}}
          closed {:namespace "core.system" :name :test-headers :parent :_ring-response--w-headers
                  :args {:headers {:value {"Content-Type" "application/json"}}}}
          forms [type native shape builder body closed]
          records (parse/parse-prepared-module (parse/prepare-module forms {} {}))
          domain [:union :null [:map [:union :keyword :text] :text]]
          packages {:fn-defs [type (assoc-in shape [:type :headers] domain)
                              (assoc-in builder [:args :value :type] domain)
                              (assoc-in body [:args :value :type] [:union :null :text]) closed]
                    :base-fn-defs {:assoc native}}
          assoc-id (record-ids/fn-id "core.collections" :assoc)
          response-id (record-ids/fn-id "core.system" :ring-response-shape)
          builder-id (record-ids/fn-id "core.system" :_ring-response--w-headers)
          body-id (record-ids/fn-id "core.system" :ring-response)
          result-id (record-ids/fn-id "core.system" :test-headers)
          slot (record-ids/slot-id builder-id :headers)
          natives (trusted-native assoc-id :assoc {:map :any :key :any :value :any} :any
                                  (fn [args _]
                                    (assoc (runtime/resolve-arg args :map)
                                           (runtime/resolve-arg args :key)
                                           (runtime/resolve-arg args :value))))
          context #(exec-context/create-context {:storage storage :base-fns natives})]
      (tx/in-transaction storage
                         (fn [st]
                           (doseq [kind [:any :jsonb :keyword :text :null]]
                             (sp/create-entity st :fn {:id (record-ids/primitive-fn-id kind) :name (name kind)}))
                           (composition/write-records! st records (package-loader/sync-namespaces! st (set (map :namespace forms))))))
      (let [source (offline/snapshot base)
            expected (exec/execute-with-named-args (context) result-id {})
            cases [[{} {}]
                   [{:headers nil :body nil} {:map {:headers nil} :body nil}]
                   [{:headers {:X-Test "x"} :body "text"}
                    {:map {:headers {:X-Test "x"}} :body "text"}]]
            legacy (mapv #(exec/execute-with-named-args (context) body-id (first %)) cases)]
        (with-redefs [package-loader/load-packages (constantly packages)]
          (let [artifact (-> (offline/artifact source {:package-names ["test"]}) offline/encode offline/decode)]
            (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
            (is (= {:status :applied} (offline/apply! base artifact)))
            (is (= (record-ids/fn-id "core.refinements" :text-map)
                   (:type-fn-id (sp/read-entity storage :slot slot))))
            (let [view (input-view/collect storage response-id (tenancy/browser-source-policy storage))]
              (is (= {:headers domain} (:type (descriptor/resolve-descriptor view response-id)))))
            (let [invoke (compile-from-storage storage builder-id natives)
                  respond (compile-from-storage storage body-id natives)
                  closed (compile-from-storage storage result-id natives)]
              (is (= {:headers {:Content-Type "application/json"}} expected (closed {} (context))))
              (doseq [headers [nil {"Content-Type" "text/plain"} {:Content-Type "text/plain"}]]
                (is (= {:headers headers} (invoke {:headers headers} (context)))))
              (is (= legacy (mapv #(respond (second %) (context)) cases)))
              (let [view (input-view/collect storage body-id (tenancy/browser-source-policy storage))
                    trusted {assoc-id {:impl (:assoc natives) :signature (get (::owned/native-signatures (meta natives)) assoc-id)}}
                    routes (get-in (input-compile/analyze-stored view body-id trusted) [:analysis :public-input :routes])]
                (is (= [false false] ((juxt :required :required-now?) (get routes [:body]))))
                (is (= [false false] ((juxt :required :required-now?) (get routes [:map :headers])))))
              (is (= :execution-error/type-mismatch (attempt #(respond {:body false} (context)))))
              (is (= :execution-error/type-mismatch (attempt #(invoke {:headers {:Content-Type 42}} (context))))))
            (is (= {:status :restored} (offline/restore! base artifact)))
            (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base))))))))))


(deftest offline-validator-resolves-a-named-type-from-its-stored-identity
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          native (assoc (get-in (native-packages/load-native ["core"]) [:base-fn-defs :ensure-type]) :name :ensure-type)
          type {:namespace "core.refinements" :name :keyword-map :map {:key :keyword :value :any}}
          checked {:namespace "test.validated-literal" :name :checked :parent :ensure-type
                   :args {:type {:value :keyword-map}}}
          forms [type (dissoc native :impl) checked]
          records (parse/parse-prepared-module (parse/prepare-module forms {} {}))
          packages {:fn-defs [type checked] :base-fn-defs {:ensure-type native}}
          native-id (record-ids/fn-id "core.logic" :ensure-type)
          owner (record-ids/fn-id "test.validated-literal" :checked)
          type-id (record-ids/fn-id "core.refinements" :keyword-map)
          signature (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
                      (registry/record-rich-types! native-id :ensure-type native)
                      (get-in @registry/*rich-types-override* [:by-id native-id]))
          natives (with-meta {:ensure-type (:impl native)} {::owned/native-signatures {native-id signature}})
          context #(exec-context/create-context {:storage storage :base-fns natives})]
      (tx/in-transaction storage
                         (fn [st]
                           (doseq [kind [:any :jsonb :keyword]]
                             (sp/create-entity st :fn {:id (record-ids/primitive-fn-id kind) :name (name kind)}))
                           (composition/write-records! st records (package-loader/sync-namespaces! st (set (map :namespace forms))))))
      (let [source (offline/snapshot base)
            local-literal (first (filter #(= owner (:fn-id %)) (:binding source)))
            run-old (fn [value] (exec/execute-with-named-args (context) owner {:value value}))
            valid {:a false}
            invalid {"a" false}
            expected (binding [types/*type-aliases-override* (atom {:keyword-map [:map :keyword :any]})]
                       [(run-old valid) (attempt #(run-old invalid))])]
        (with-redefs [package-loader/load-packages (constantly packages)]
          (let [artifact (-> (offline/artifact source {:package-names ["test"]}) offline/encode offline/decode)]
            (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
            (is (= {:status :applied} (offline/apply! base artifact)))
            (is (= :keyword-map (:value (sp/read-entity base :binding (:id local-literal)))))
            (is (= [nominal/tag (str type-id)] (:value (sp/read-entity storage :input-binding (:id local-literal)))))
            (let [invoke (compile-from-storage storage owner natives)
                  run #(invoke {:value %} (context))]
              (is (= [valid :execution-error/type-mismatch] expected [(run valid) (attempt #(run invalid))])))
            (is (= {:status :restored} (offline/restore! base artifact)))
            (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base))))))))))


(deftest offline-list-forwarding-preserves-an-optional-route-method
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          collection "core.collections"
          route-module "app.common"
          native-list {:namespace collection :name :list
                       :args {:items {:type [:list :any]}} :return-type [:list :any]}
          native-assoc {:namespace collection :name :assoc
                        :args {:map {:type :any} :key {:type :any :required false} :value {:type :any}}
                        :return-type :any}
          verb {:namespace "core.refinements" :name :keyword-or-text :union [:keyword :text]}
          method-map {:namespace route-module :name :method-map :parent :assoc
                      :args {:map {} :key {:as :method} :value {:value true}}}
          route {:namespace route-module :name :route :parent :list
                 :args {:items {:append [:method-map] :closed true} :method {:type :keyword-or-text}}}
          get-route {:namespace route-module :name :get-route :parent :route :args {:method {:value :get}}}
          original [verb native-list native-assoc method-map route get-route]
          records (parse/parse-prepared-module (parse/prepare-module original {} {}))
          current (assoc-in route [:args :method] {:type [:union :null :keyword :text] :required false})
          packages {:fn-defs [verb method-map current get-route]
                    :base-fn-defs {:list native-list :assoc native-assoc}}
          route-id (record-ids/fn-id route-module :route)
          get-id (record-ids/fn-id route-module :get-route)
          method-id (record-ids/slot-id route-id :method)
          natives (native-registry
                    (trusted-native (record-ids/fn-id collection :list) :list {:items [:list :any]} [:list :any]
                                    (fn [args _] (vec (runtime/resolve-arg args :items))))
                    (trusted-native (record-ids/fn-id collection :assoc) :assoc {:map :any :key :any :value :any} :any
                                    (fn [args _]
                                      (assoc (runtime/resolve-arg args :map)
                                             (runtime/resolve-arg args :key)
                                             (runtime/resolve-arg args :value)))))
          ctx #(exec-context/create-context {:storage storage :base-fns natives})
          cases [{} {:method nil} {:method "GET"} {:method :post}]]
      (tx/in-transaction storage
                         (fn [st]
                           (doseq [kind [:any :bool :jsonb :keyword :null :sequence :text]]
                             (sp/create-entity st :fn {:id (record-ids/primitive-fn-id kind) :name (name kind)}))
                           (composition/write-records! st records (package-loader/sync-namespaces! st (set (map :namespace original))))))
      (let [source (offline/snapshot base)
            method-row (sp/read-entity storage :slot method-id)
            expected (mapv #(exec/execute-with-named-args (ctx) route-id %) cases)
            expected-get (exec/execute-with-named-args (ctx) get-id {})]
        (with-redefs [package-loader/load-packages (constantly packages)]
          (let [artifact (-> (offline/artifact source {:package-names ["test"]}) offline/encode offline/decode)]
            (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
            (is (= {:status :applied} (offline/apply! base artifact)))
            (is (true? (:required method-row)))
            (is (= method-row (sp/read-entity storage :slot method-id)))
            (let [invoke (compile-from-storage storage route-id natives)
                  invoke-get (compile-from-storage storage get-id natives)]
              (is (= [[{nil true}] [{nil true}] [{"GET" true}] [{:post true}]]
                     expected (mapv #(invoke % (ctx)) cases)))
              (is (= [{:get true}] expected-get (invoke-get {} (ctx))))
              (is (= :execution-error/type-mismatch (attempt #(invoke {:method false} (ctx))))))
            (is (= {:status :restored} (offline/restore! base artifact)))
            (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base))))))))))


(deftest offline-artifact-preserves-a-native-sequence-binder-on-a-renamed-field
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.sequence-rename"
          native (record-ids/fn-id module :head)
          owner (record-ids/fn-id module :renamed-head)
          input-alias (record-ids/slot-id owner :items)
          sequence-type '[:list a]
          head {:name :head :namespace module :args {:coll {:type sequence-type}} :return-type 'a}
          renamed {:name :renamed-head :namespace module :parent :head :args {:coll {:as :items}}}
          _ (install-original! storage module [:any :sequence] [head renamed])
          packages {:fn-defs [renamed] :base-fn-defs {:head head}}
          natives (trusted-native native :head {:coll sequence-type} 'a
                                  (fn [args _] (first (runtime/resolve-arg args :coll))))
          context #(exec-context/create-context {:storage storage :base-fns natives})
          cases [{:items ["value"]} {:items [false]}]
          expected (mapv #(exec/execute-with-named-args (context) owner %) cases)]
      (with-redefs [package-loader/load-packages (constantly packages)]
        (let [artifact (offline/artifact (offline/snapshot base) {:package-names ["test"]})]
          (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
          (is (= {:status :applied} (offline/apply! base artifact)))
          (is (= (record-ids/primitive-fn-id :sequence) (:type-fn-id (sp/read-entity storage :slot input-alias))))
          (let [run (compile-from-storage storage owner natives)
                cold (context)]
            (is (= ["value" false] expected (mapv #(run % cold) cases)))
            (is (= :execution-error/type-mismatch (attempt #(run {:items {:n 1}} cold))))))))))


(deftest offline-forwarded-field-keeps-its-declaration-and-direct-use
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.direct-forward"
          fid (partial record-ids/fn-id module)
          owner (fid :forward)
          child (fid :inherit-forward)
          decls [{:name :pass :args {:value {:type :text}} :return-type :text}
                 {:name :read :args {:payload {:type :text}} :return-type :text}
                 {:name :forward :parent :pass :args {:value :read :payload {:type :text}}}
                 {:name :inherit-forward :parent :forward}]
          earlier (:id (sp/create-entity storage :fn {:name "before-forward"}))
          _ (install-original! storage module [:text] decls)
          natives (native-registry (trusted-native (fid :pass) :pass {:value :text} :text
                                                   (fn [args _] (runtime/resolve-arg args :value)))
                                   (trusted-native (fid :read) :read {:payload :text} :text
                                                   (fn [args _] (runtime/resolve-arg args :payload))))
          snapshot (offline/snapshot base)
          input-alias (record-ids/slot-id owner :payload)
          target (record-ids/slot-id (fid :read) :payload)
          usage (:id (first (filter #(= owner (:fn-id %)) (:binding snapshot))))
          member (first (filter #(= input-alias (:slot-id %)) (:fn-slot snapshot)))
          artifact (offline/artifact snapshot)
          projection (first (filter #(= [usage] (:scope-path %)) (get-in artifact [:plan :additions :input-binding])))
          stamped (first (filter #(= (:id projection) (:input-binding-id %))
                                 (get-in artifact [:plan :additions :input-binding-version])))
          version (first (filter #(= (:id member) (:fn-slot-id %)) (:fn-slot-version snapshot)))
          stamps [:branch-id :change-id :change-revision :created-at :author-id :author-label]
          args {:payload "from caller"}
          cold #(exec-context/create-context {:storage storage :base-fns natives})
          old (mapv #(exec/execute-with-named-args (cold) % args) [owner child])]
      (is (= ["from caller" "from caller"] old))
      (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
      (is (= [owner [usage] [target] [] [input-alias]] ((juxt :fn-id :scope-path :target-path :projection-scope-path :projection-path) projection)))
      (is (= (:id projection) (migration/binding-origin (:plan artifact) [owner [usage]] [target])))
      (is (= (select-keys version stamps) (select-keys stamped stamps)))
      (is (= {:status :applied} (offline/apply! base artifact)))
      (let [revision (:change-revision version)
            at (fn [rev]
                 (get-in (resolution/winning-candidates-at base :input-binding [(:id projection)]
                                                           (:branch-id version) rev)
                         [(:id projection) :version]))]
        (is (= earlier (:fn-id (first (filter #(= (dec revision) (:change-revision %)) (:fn-version snapshot))))))
        (is (nil? (at (dec revision))))
        (is (= (:id stamped) (:id (at revision)))))
      (is (= old (mapv (fn [id]
                         (let [ctx (cold) {:keys [invoke]} (structured-run/plan ctx id args)]
                           (invoke args ctx))) [owner child])))
      (is (= {:status :restored} (offline/restore! base artifact)))
      (is (= (migration/fingerprint snapshot) (migration/fingerprint (offline/snapshot base))))
      (sp/create-entity storage :binding {:fn-id child :slot-id input-alias :value-present true :value "local"})
      (is (= "local" (exec/execute-with-named-args (cold) child {})))
      (let [blocked (offline/artifact (offline/snapshot base))]
        (is (some #(= [:rename-projection-required owner] ((juxt :code :id) %)) (get-in blocked [:plan :exceptions])))
        (is (not-any? #(= (:id projection) (:id %)) (get-in blocked [:plan :additions :input-binding])))))))


(deftest offline-forwarded-field-keeps-each-nested-reference-occurrence
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.nested-forward"
          fid (partial record-ids/fn-id module)
          owner (fid :forward)
          decls [{:name :constant :return-type :text}
                 {:name :join :args {:left {:type :text} :right {:type :text}} :return-type :text}
                 {:name :pass :args {:value {:type :text}} :return-type :text}
                 {:name :read :args {:payload {:type :text}} :return-type :text}
                 {:name :relay :parent :pass :args {:value :read}}
                 {:name :forward :parent :join :args {:left :relay :right :relay :payload {:type :text}}}
                 {:name :pinned :parent :forward :args {:payload "local"}}]
          _ (install-original! storage module [:text] decls)
          calls (atom [])
          natives (native-registry (trusted-native (fid :pass) :pass {:value :text} :text
                                                   (fn [args _] (runtime/resolve-arg args :value)))
                                   (trusted-native (fid :read) :read {:payload :text} :text
                                                   (fn [args _] (let [v (runtime/resolve-arg args :payload)] (swap! calls conj v) v)))
                                   (trusted-native (fid :join) :join {:left :text :right :text} :text
                                                   (fn [args _] (str (runtime/resolve-arg args :left) "|" (runtime/resolve-arg args :right)))))
          cold #(exec-context/create-context {:storage storage :base-fns natives})
          run (fn [invoke]
                (reset! calls [])
                [(mapv (fn [[id args]] (invoke (cold) id args)) [[owner {:payload "caller"}] [(fid :pinned) {}]]) @calls])
          old (run exec/execute-with-named-args)
          source (offline/snapshot base)
          artifact (offline/artifact source)
          input-alias (record-ids/slot-id owner :payload)
          native (record-ids/slot-id (fid :read) :payload)
          relay (:id (first (filter #(= (fid :relay) (:fn-id %)) (:binding source))))
          edges (filter #(= owner (:fn-id %)) (:binding source))
          projected (filter #(= [input-alias] (:projection-path %)) (get-in artifact [:plan :additions :input-binding]))
          member (:id (first (filter #(= input-alias (:slot-id %)) (:fn-slot source))))
          stamps [:branch-id :change-id :change-revision]
          born (mapv #(select-keys % stamps) (filter #(= member (:fn-slot-id %)) (:fn-slot-version source)))]
      (is (= ["caller|caller" "local|local"] (first old)))
      (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
      (is (= 2 (count (set (map :id projected)))))
      (is (= (set (for [item edges] [(:id item) relay])) (set (map :scope-path projected))))
      (doseq [r projected]
        (is (= [native] (:target-path r)))
        (is (= born (mapv #(select-keys % stamps)
                          (filter #(= (:id r) (:input-binding-id %)) (get-in artifact [:plan :additions :input-binding-version]))))))
      (when (empty? (get-in artifact [:plan :exceptions]))
        (is (= {:status :applied} (offline/apply! base artifact)))
        (is (= old (run (fn [ctx id args] ((:invoke (structured-run/plan ctx id args)) args ctx)))))
        (is (= {:status :restored} (offline/restore! base artifact))))
      (let [pin (:id (first (filter #(= (fid :pinned) (:fn-id %)) (:binding source))))
            computed (fn [id-key rows]
                       (mapv #(if (= pin (id-key %)) (assoc % :ref-fn-id (fid :constant) :value nil :value-present false) %) rows))
            rebound (-> source (update :binding (partial computed :id)) (update :binding-version (partial computed :binding-id)))
            blocked (offline/artifact rebound)]
        (is (some #(= [:rename-projection-required owner] ((juxt :code :id) %)) (get-in blocked [:plan :exceptions])))
        (is (not-any? #(= [input-alias] (:projection-path %)) (get-in blocked [:plan :additions :input-binding]))))
      (let [version (first (filter #(= relay (:binding-id %)) (:binding-version source)))
            changed (update source :binding-version conj (assoc version :id (random-uuid) :ref-fn-id (fid :join)))
            blocked (offline/artifact changed)]
        (is (some #(= [:rename-projection-required owner] ((juxt :code :id) %)) (get-in blocked [:plan :exceptions])))
        (is (not-any? #(= [input-alias] (:projection-path %)) (get-in blocked [:plan :additions :input-binding])))))))


(deftest offline-artifact-finds-scoped-values-at-cloned-reference-addresses
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "test.scoped-literal"
          fn-id (partial record-ids/fn-id module)
          owner (fn-id :outer)
          computed (fn-id :computed)
          shared (fn-id :shared)
          captured (fn-id :captured)
          renamed (fn-id :through-rename)
          caller-captured (fn-id :caller-captured)
          nested-captured (fn-id :nested-captured)
          target (record-ids/slot-id (fn-id :receive) :payload)
          declarations [{:name :pass :args {:value {:type :text}} :return-type :text}
                        {:name :pass-with-seed :args {:value {:type :text} :seed {:type :text}} :return-type :text}
                        {:name :receive :args {:payload {:type :text}} :return-type :text}
                        {:name :receive-named :parent :receive :args {:payload {:as :label :type :text}}}
                        {:name :produce :return-type :text}
                        {:name :produce-from-seed :args {:seed {:type :text}} :return-type :text}
                        {:name :pair :args {:left {:type :text} :right {:type :text}} :return-type [:list :text]}
                        {:name :outer :parent :pass :args {:value :receive :payload "before"}}
                        {:name :computed :parent :pass :args {:value :receive :payload :produce}}
                        {:name :shared :parent :pair :args {:left :receive :right :receive :payload :produce}}
                        {:name :captured :parent :pass
                         :args {:value :receive :payload :produce-from-seed :seed "from declaration"}}
                        {:name :caller-captured :parent :pass-with-seed
                         :args {:value :receive :payload :produce-from-seed}}
                        {:name :nested-produce :parent :pass
                         :args {:value :produce-from-seed :seed "nested declaration"}}
                        {:name :nested-captured :parent :pass
                         :args {:value :receive :payload :nested-produce}}
                        {:name :through-rename :parent :pass :args {:value :receive-named :label "through alias"}}]
          legacy (install-original! storage module [:text :sequence] declarations with-variation-list-identities)
          writer (some #(when (= [owner target] ((juxt :fn-id :slot-id) %)) %) (:binding legacy))
          shared-writer (some #(when (= [shared target] ((juxt :fn-id :slot-id) %)) %) (:binding legacy))
          edge (some #(when (= [owner (fn-id :receive)] ((juxt :fn-id :ref-fn-id) %)) %) (:binding legacy))
          branch (vs/switch-branch storage (:id (vs/create-branch! storage "scoped-value")))
          _ (sp/update-entity branch :binding (:id writer) {:value "after"})
          calls (atom 0)
          natives (native-registry
                    (trusted-native (fn-id :pass) :pass {:value :text} :text
                                    (fn [args _] (runtime/resolve-arg args :value)))
                    (trusted-native (fn-id :pass-with-seed) :pass-with-seed {:value :text :seed :text} :text
                                    (fn [args _] (runtime/resolve-arg args :value)))
                    (trusted-native (fn-id :receive) :receive {:payload :text} :text
                                    (fn [args _] (runtime/resolve-arg args :payload)))
                    (trusted-native (fn-id :produce) :produce {} :text
                                    (fn [_ _] (swap! calls inc) "computed"))
                    (trusted-native (fn-id :produce-from-seed) :produce-from-seed {:seed :text} :text
                                    (fn [args _] (runtime/resolve-arg args :seed)))
                    (trusted-native (fn-id :pair) :pair {:left :text :right :text} [:list :text]
                                    (fn [args _] (mapv #(runtime/resolve-arg args %) [:left :right]))))
          context (fn [st] (exec-context/create-context {:storage st :base-fns natives}))
          original (mapv #(exec/execute-with-named-args (context %) owner {}) [storage branch])
          produced (exec/execute-with-named-args (context storage) computed {})
          original-shared (exec/execute-with-named-args (context storage) shared {})
          original-captured (exec/execute-with-named-args (context storage) captured {})
          original-renamed (exec/execute-with-named-args (context storage) renamed {})
          seeds [{:seed "first call"} {:seed "second call"}]
          original-caller (mapv #(exec/execute-with-named-args (context storage) caller-captured %) seeds)
          original-nested (exec/execute-with-named-args (context storage) nested-captured {})
          artifact (-> base offline/snapshot offline/artifact offline/encode offline/decode)]
      (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
      (is (= (:id writer) (migration/binding-origin (:plan artifact) [owner [(:id edge)]] [target])))
      (is (= {:status :applied} (offline/apply! base artifact)))
      (let [actual (mapv (fn [st]
                           (let [cold (context st)
                                 {:keys [invoke]} (structured-run/plan cold owner {})]
                             (is (= [(:id edge)]
                                    (:scope-path (rows/normalize (sp/read-entity st :input-binding (:id writer))))))
                             (invoke {} cold)))
                         [storage branch])]
        (is (= ["before" "after"] original actual)))
      (is (= 2 @calls))
      (let [cold (context storage)
            {:keys [invoke]} (structured-run/plan cold computed {})
            invoke-shared (:invoke (structured-run/plan cold shared {}))
            invoke-captured (:invoke (structured-run/plan cold captured {}))
            invoke-renamed (:invoke (structured-run/plan cold renamed {}))
            invoke-nested (:invoke (structured-run/plan cold nested-captured {}))
            stored-writer (rows/normalize (sp/read-entity storage :input-binding (:id shared-writer)))
            projected (filter #(= "projection" (:expression-kind %))
                              (sp/query-entities storage :input-binding {:fn-id shared}))]
        (is (= "computed" produced (invoke {} cold)))
        (is (= ["computed" "computed"] original-shared (invoke-shared {} cold)))
        (is (= "from declaration" original-captured (invoke-captured {} cold)))
        (is (= "through alias" original-renamed (invoke-renamed {} cold)))
        (is (= "nested declaration" original-nested (invoke-nested {} cold)))
        (is (= ["first call" "second call"] original-caller
               (mapv (fn [args]
                       (let [{:keys [invoke]} (structured-run/plan cold caller-captured args)]
                         (invoke args cold)))
                     seeds)))
        (is (= [] (:scope-path stored-writer)))
        (is (= 2 (count projected)))
        (is (= #{(:target-path stored-writer)}
               (set (map (comp :projection-path rows/normalize) projected))))
        (is (= 4 @calls))))))


(deftest offline-artifact-replays-a-shared-lexical-callback
  (with-storage [base (base-storage)]
    (let [storage (vs/wrap-with-versioning base)
          module "core.hof"
          id (partial record-ids/fn-id module)
          callback [:fn {:item :text} :text #{} #{:jvm-server}]
          list-type [:list :text]
          pair-type [:list list-type]
          map-args {:func callback :coll list-type}
          pair-args {:left list-type :right list-type}
          join-args {:item :text}
          owner (id :root)
          declarations [{:name :join :args join-args :return-type :text}
                        {:name :cb :parent :join :lambda-params [:item]}
                        {:name :map :args map-args :return-type list-type}
                        {:name :left-call :parent :map :args {:coll {:value ["left"]}}}
                        {:name :right-call :parent :map :args {:coll {:value ["right"]}}}
                        {:name :pair :args pair-args :return-type pair-type}
                        {:name :root :parent :pair
                         :args {:left :left-call :right :right-call :func {:ref :cb :type callback}}}]
          source (install-original! storage module [:text :sequence :fn] declarations)
          callable (some #(when (= (id :cb) (:ref-fn-id %)) %) (:binding source))
          observed (atom [])
          map-impl (get-in (native-packages/load-native ["core"]) [:base-fn-defs :map :impl])
          natives (native-registry
                    (trusted-native (id :join) :join join-args :text
                                    (fn [args _] (runtime/resolve-arg args :item)))
                    (trusted-native (id :map) :map map-args list-type
                                    (fn [args ctx]
                                      (swap! observed conj (runtime/resolve-arg args :func))
                                      (map-impl args ctx)))
                    (trusted-native (id :pair) :pair pair-args pair-type
                                    (fn [args _] (mapv #(runtime/resolve-arg args %) [:left :right]))))
          context #(exec-context/create-context {:storage storage :base-fns natives})
          original (exec/execute-with-named-args (context) owner {})
          artifact (-> base offline/snapshot offline/artifact offline/encode offline/decode)]
      (is (= [["left"] ["right"]] original))
      (is (and (= 2 (count @observed)) (apply identical? @observed)))
      (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
      (when (empty? (get-in artifact [:plan :exceptions]))
        (is (= {:status :applied} (offline/apply! base artifact)))
        (reset! observed [])
        (let [cold (context)
              {:keys [invoke]} (structured-run/plan cold owner {})
              writer (rows/normalize (sp/read-entity storage :input-binding (:id callable)))]
          (is (= [] (:scope-path writer)))
          (is (= original (invoke {} cold)))
          (is (and (= 2 (count @observed)) (apply identical? @observed))))))))


(defn- install-retry-pause!
  [storage]
  (let [module (migration-fixture/original-module "packages/core/concurrency/fns.edn")
        defs (into [] (comp (filter #(contains? #{:sleep :_retry-pause} (:name %)))
                            (map #(assoc % :namespace (:namespace module)))) (:fns module))
        records (parse/parse-prepared-module (parse/prepare-module defs {} {}))]
    (tx/in-transaction
      storage
      (fn [st]
        (let [ns-id (:id (sp/create-entity st :ns {:name (:namespace module)}))]
          (doseq [type [:null :int]]
            (sp/create-entity st :fn {:id (record-ids/primitive-fn-id type) :name (name type)}))
          (doseq [{:keys [kind] :as record} records]
            (sp/create-entity st kind (cond-> (dissoc record :kind)
                                        (= :fn kind) (assoc :namespace-id ns-id)))))))))


(deftest separate-write-instants-and-fork-position-edits-preserve-rename-history
  (with-storage [base (base-storage)]
    (let [main (vs/wrap-with-versioning base)
          _ (binding [tenancy/*current-principal* {:authenticated? true :user-id "package-author"
                                                   :user {:display-name "Package author"}}]
              (install-retry-pause! main))
          owner (record-ids/fn-id "core.concurrency" :_retry-pause)
          field (record-ids/slot-id (record-ids/fn-id "core.concurrency" :sleep) :ms)
          alias-id (record-ids/slot-id owner :delay-ms)
          binding-id (record-ids/binding-id owner field)
          member-id (record-ids/fn-slot-id owner alias-id)
          copied (migration/derived-id :membership owner member-id)
          fork (vs/switch-branch main (:id (vs/create-branch! main "reorder")))
          _ (binding [tenancy/*current-principal* {:authenticated? true :user-id "fork-editor"
                                                   :user {:display-name "Fork editor"}}]
              (sp/update-entity fork :fn-slot member-id {:position 1}))
          source (offline/snapshot base)
          [binding-version] (filter #(= binding-id (:binding-id %)) (:binding-version source))
          [birth edit] (sort-by :change-revision (filter #(= member-id (:fn-slot-id %)) (:fn-slot-version source)))
          at (fn [storage entity id revision]
               (get-in (resolution/winning-candidates-at base entity [id] (vs/current-branch-id storage) revision)
                       [id :version]))
          history-fields [:change-id :change-revision :branch-id :created-at :deleted-at :author-id :author-label]
          artifact (-> source offline/artifact offline/encode offline/decode)]
      (is (= (select-keys birth [:change-id :change-revision]) (select-keys binding-version [:change-id :change-revision])))
      (is (not= (:created-at birth) (:created-at binding-version)))
      (is (= [["package-author" "Package author"] ["fork-editor" "Fork editor"]]
             (mapv (juxt :author-id :author-label) [birth edit])))
      (is (empty? (get-in artifact [:plan :exceptions])) (pr-str (get-in artifact [:plan :exceptions])))
      (is (= {:status :applied} (offline/apply! base artifact)))
      (is (= {:status :already-applied} (offline/apply! base artifact)))
      (doseq [[view rev pos] [[main (:change-revision birth) 0] [fork (:change-revision birth) 0]
                              [main (:change-revision edit) 0] [fork (:change-revision edit) 1]]]
        (let [before (at view :fn-slot member-id rev)
              after (at view :fn-slot copied rev)
              binding (rows/normalize (at view :input-binding binding-id rev))]
          (is (= pos (:position before) (:position after)))
          (is (= (migration/derived-id :membership-version owner (:id before)) (:id after)))
          (is (= (select-keys before history-fields) (select-keys after history-fields)))
          (is (= (select-keys binding-version history-fields) (select-keys binding history-fields)))
          (is (= [(:id binding-version) "projection" [field] [alias-id]]
                 ((juxt :id :expression-kind :target-path :projection-path) binding)))))
      (is (= [(:id binding-version)] (mapv :id (sp/query-entities base :input-binding-version {:input-binding-id binding-id}))))
      (is (= {:status :restored} (offline/restore! base artifact)))
      (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base))))
      (sp/update-entity fork :binding binding-id {:value-present true :value 17})
      (let [changed (offline/snapshot base)
            refused (offline/artifact changed)]
        (is (some #(= :rename-binding-history-changed (:code %)) (get-in refused [:plan :exceptions])))
        (is (= :input/migration-incomplete (attempt #(offline/apply! base refused))))
        (is (= (migration/fingerprint changed) (migration/fingerprint (offline/snapshot base))))))))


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
          f (sp/create-entity v :fn {:name "legacy" :return-type-fn-id (:id t)})
          slot (sp/create-entity v :slot {:name "name" :type-fn-id (:id t)})
          member (sp/create-entity v :fn-slot {:fn-id (:id f) :slot-id (:id slot) :position 0})
          branch (vs/create-branch! v "deleted-member")
          feature (vs/switch-branch v (:id branch))]
      (binding [vs/*tombstone-delete?* true]
        (sp/delete-entity feature :fn-slot (:id member)))
      (let [artifact (offline/artifact (offline/snapshot base))
            descriptor (migration/derived-id :input-type (:id f))]
        (offline/apply! base artifact)
        (is (= [(:id slot)] (mapv :slot-id (sp/query-entities v :fn-slot {:fn-id descriptor}))))
        (is (= [] (sp/query-entities feature :fn-slot {:fn-id descriptor})))
        (offline/restore! base artifact))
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


(deftest artifact-refuses-stale-source-and-stale-restore-test
  (with-storage [base (base-storage)]
    (let [v (vs/wrap-with-versioning base)
          artifact (offline/artifact (offline/snapshot base))]
      (sp/create-entity v :fn {:name "changed"})
      (is (= :input/stale-snapshot (attempt #(offline/apply! base artifact))))
      (is (= [] (sp/query-entities base :input-binding {})))
      (let [fresh (offline/artifact (offline/snapshot base))]
        (offline/apply! base fresh)
        (sp/create-entity v :fn {:name "changed-again"})
        (is (= :input/stale-snapshot (attempt #(offline/restore! base fresh))))))))


(deftest additive-schema-upgrade-is-idempotent-and-preserves-v1-test
  (let [full (storage-schema)
        old (-> full
                (update :entities-map dissoc :input-binding :input-binding-version)
                (update :entity-uuids-map dissoc :input-binding :input-binding-version)
                (update :constraints-map dissoc :input-binding :input-binding-version)
                (update-in [:entities-map :fn] dissoc :input-type-fn-id)
                (update-in [:entities-map :fn-version] dissoc :input-type-fn-id))
        base (pg/create-storage (th/get-container-config *container*))]
    (try
      (sp/initialize-with-cleanup! base old)
      (let [v (vs/wrap-with-versioning base)
            original (sp/create-entity v :fn {:name "retained"})]
        (sp/initialize base full)
        (sp/initialize base full)
        (is (= "retained" (:name (sp/read-entity v :fn (:id original)))))
        (is (nil? (:input-type-fn-id (sp/read-entity v :fn (:id original)))))
        (is (= [] (sp/query-entities base :input-binding {}))))
      (finally (sp/close base)))))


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
