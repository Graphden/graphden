(ns ^:integration ^:serial graphden.packages.registry-structured-bundle-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-input-change :as change]
    [graphden.crud.structured-run :as run]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.compile :as compile]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.registry-shared :as shared]
    [graphden.packages.sync :as sync]
    [graphden.storage.postgres.test-setup :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.impls :as impls]
    [graphden.test-infra.lesson-profile :as lesson]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as resolution]))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry exec/with-isolated-rich-types
  (impls/impls-fixture "registry" "registry"))


(def ^:private definitions
  [{:namespace "people.records" :name :ada :parent :lessons.structured-input/lesson-profile
    :bind {:profile {:name [:value "Ada"]}}}
   {:namespace "people.records" :name :grace :parent :lessons.structured-input/lesson-profile
    :bind {:profile {:name [:value "Grace"]}}}])


(defn- call
  [ctx operation arguments]
  ((impls/impl-of operation) (into {} (for [[field value] arguments] [field (delay value)])) ctx))


(defn- published
  [storage]
  (let [bundle {:namespace "people" :fns definitions :dependencies [] :package-dependencies []}
        row (shared/version-row "people" "1.0.0" bundle false nil)
        created (shared/insert-or-exists! storage row)]
    (select-keys (sp/read-entity storage :package-version (:id created)) [:ns-root :version :fns])))


(defn- check-profile
  [{:keys [storage base-fns] :as ctx} id]
  (let [frozen (view/collect storage id (tenancy/browser-source-policy storage))
        {:keys [invoke]} (compile/compile-boot-stored base-fns frozen id)]
    (is (= [lesson/root] (:parent-ids (sp/read-entity storage :fn id))))
    (is (= {:id "1" :name "Ada" :email "a@example.org"}
           (invoke {:profile {:id "1" :email "a@example.org"}} ctx)))
    (is (empty? (sp/query-entities storage :binding {:fn-id id})))))


(deftest registry-persisted-structured-bundle
  (let [storage (setup/create-versioned-test-storage)
        packages (native-packages/lesson-packages ["lessons"] {:primitive-input lesson/admission})
        {:keys [base-fns]} (sync/register-base-fns-from-packages! storage packages)
        token (str (random-uuid))
        ctx (exec/create-context {:storage storage :base-fns base-fns :auth-provider (auth/single-token-provider token)})
        request {:headers {"authorization" (str "Bearer " token)}}
        source (published storage)
        run (fn [op args] (principal/with-standalone-request ctx request #(call ctx op args)))
        facts #(run :_package-materialization-facts %)
        materialize #(run :materialize-package-receipt %)
        owner (ids/fn-id "people@1-0-0.records" :ada)
        forked (ids/fn-id "people.records" :ada)]
    (is (= definitions (:fns source)) "The registry JSONB codec must preserve the authored module")
    (doseq [operation [:materialize-package-receipt :_package-materialization-facts :fork-package-fns]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Authentication required" (call ctx operation source))))
    (is (= {:expected 2 :present 0 :body-required true :body-present false} (facts source)))
    (testing "mixed syntax cannot silently lose a binding or install a sibling namespace"
      (let [mixed (assoc-in source [:fns 1] {:namespace "people.records" :name :old :parent :const :args {:value 7}})]
        (is (thrown? clojure.lang.ExceptionInfo (materialize mixed)))
        (is (thrown? clojure.lang.ExceptionInfo (facts mixed)))
        (is (thrown? clojure.lang.ExceptionInfo (run :fork-package-fns mixed)))
        (is (thrown? clojure.lang.ExceptionInfo (materialize (assoc-in source [:fns 1 :parent] :people.records/ada))))
        (is (thrown? clojure.lang.ExceptionInfo (materialize (assoc-in source [:fns 0 :namespace] "people.other"))))
        (is (thrown? clojure.lang.ExceptionInfo (materialize (assoc source :ns-root "peo"))))
        (is (nil? (sp/read-entity storage :fn owner)))
        (is (nil? (sp/read-entity storage :fn forked)))))
    (testing "legacy declarations still follow the V1 writer and completeness check"
      (let [legacy {:ns-root "ordinary" :version "1.0.0"
                    :fns [{:namespace "ordinary" :name :round :parent :floor :args {:number 42}}]}
            id (ids/fn-id "ordinary@1-0-0" :round)]
        (is (= 1 (:materialized (materialize legacy))))
        (is (= {:expected 1 :present 1 :body-required true :body-present true} (facts legacy)))
        (is (= [42] (mapv :value (sp/query-entities storage :binding {:fn-id id}))))
        (is (empty? (sp/query-entities storage :input-binding {:fn-id id})))))
    (let [receipt (materialize source)
          [row] (sp/query-entities storage :input-binding {:fn-id owner})
          version #(resolution/resolve-version-ids (vs/unwrap storage) :input-binding [(:id row)] (vs/current-branch-id storage))
          before (version)]
      (is (= 2 (:materialized receipt)))
      (is (= ["people@1-0-0" "records"] (mapv :name (:created-namespaces receipt))))
      (is (= {:expected 2 :present 2 :body-required true :body-present true} (facts source)))
      (is (uuid? (get before (:id row))))
      (check-profile ctx owner)
      (is (= {:materialized 2 :created-namespaces []} (materialize source)))
      (is (= before (version)))
      (is (= 2 (run :fork-package-fns {:fns (:fns source)})))
      (check-profile ctx forked)
      (testing "export reconstructs the nested authored bindings from the stored graph"
        (let [unbound (mapv #(dissoc % :bind) definitions)
              args {:fn-defs unbound}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Authentication required"
                (call ctx :_structured-export-fn-defs args)))
          (is (= definitions (run :_structured-export-fn-defs args)))))
      (testing "a matching sibling cannot hide an incomplete or changed first body"
        (let [changed (assoc-in source [:fns 0 :bind :profile :name] [:value "Changed"])]
          (is (false? (:body-present (facts changed))))
          (is (thrown? clojure.lang.ExceptionInfo (materialize changed)))
          (is (= before (version))))
        (principal/with-standalone-request ctx request
                                           (fn []
                                             (let [command {:fn-id owner :binding-id (:id row)}
                                                   receipt (change/preview ctx :remove command)
                                                   removal (merge command (select-keys receipt [:expected-version :expected-state]))]
                                               (is (:committed (change/apply! ctx :remove removal))))))
        (is (= {:expected 2 :present 2 :body-required true :body-present false} (facts source)))
        (is (thrown? clojure.lang.ExceptionInfo (materialize source)))
        (is (empty? (sp/query-entities storage :input-binding {:fn-id owner})))))))


(def ^:private uppercase
  {:module ["reftext" "upper"] :fn-id (ids/fn-id "reftext.upper" :reference-uppercase)
   :abi-fn-id (ids/fn-id "core.strings" :str-upper)
   :sha256 "eb3f5b79f609345850b5888e3a4d6d064c7eea6ef4b5fb9f1beb514a8ff9b93f"})


(defn- edition
  [version word]
  {:ns-root "names" :version version
   :fns [{:namespace "names" :name :label :parent :reftext.upper/reference-uppercase
          :bind (if word {:string [:value word]} {})}]})


(defn- add-reference!
  [ctx owner target]
  (let [command {:fn-id owner :path [:profile :name] :ref-fn-id target}
        proposal (bind/preview ctx command)
        result (bind/bind! ctx (assoc command :expected-state (:expected-state proposal)))]
    (:binding-id result)))


(defn- invoke-profile
  [ctx id]
  (let [args {:profile {:id "1" :email "a@example.org"}}
        {:keys [invoke]} (run/plan ctx id args)]
    (:name (invoke args ctx))))


(defn- consumer!
  [ctx path]
  (call ctx :fork-package-fns {:fns [{:namespace path :name :consumer
                                      :parent :lessons.structured-input/lesson-profile :bind {}}]})
  (ids/fn-id path :consumer))


(defn- exercise-rewrite!
  [{:keys [storage] :as ctx}]
  (let [old (edition "1.0.0" "old")
        new (edition "2.0.0" "new")
        changed (edition "3.0.0" nil)
        rewrite (fn [ctx target]
                  (call ctx :rewrite-refs-to-version
                        (assoc target :old-version (:version old) :new-version (:version target))))
        old-id (ids/fn-id "names@1-0-0" :label)
        new-id (ids/fn-id "names@2-0-0" :label)
        _ (doseq [source [old new changed]] (call ctx :materialize-package-receipt source))
        internal (consumer! ctx "names@1-0-0.private")
        [owner second-owner] (sort-by str [(consumer! ctx "project") (consumer! ctx "other")])
        internal-ref (add-reference! ctx internal old-id)
        edge (add-reference! ctx owner old-id)
        second-edge (add-reference! ctx second-owner old-id)
        main storage
        branch (:id (vs/create-branch! main "rewrite"))
        storage (vs/switch-branch main branch)
        ctx (assoc ctx :storage storage)
        winner #(resolution/resolve-version (vs/unwrap storage) :input-binding % branch)
        history #(sp/query-entities (vs/unwrap storage) :input-binding-version {:input-binding-id edge})
        before (winner edge)]
    (is (= "OLD" (invoke-profile ctx owner)))
    (testing "owner-scoped reads cannot establish reverse reference completeness"
      (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
        (tenancy/install-org-cap-fn! (constantly true))
        (is (zero? (rewrite ctx old)))
        (is (= :authz/forbidden (try (rewrite ctx new)
                                     (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))
      (is (= before (winner edge))))
    (testing "a different residual contract cannot be substituted"
      (is (thrown? clojure.lang.ExceptionInfo (rewrite ctx changed)))
      (is (= before (winner edge))))
    (testing "denying one consumer aborts the complete reference rewrite"
      (let [observed (atom nil)
            guard (fn [{:keys [storage]} id]
                    (when (= id second-owner)
                      (reset! observed (:ref-fn-id (sp/read-entity storage :input-binding edge)))
                      (throw (ex-info "Denied" {:type :authz/forbidden}))))]
        (is (thrown? clojure.lang.ExceptionInfo (rewrite (assoc ctx :execute-guard guard) new)))
        (is (= before (winner edge)))
        (is (= new-id @observed))
        (is (= old-id (:ref-fn-id (winner second-edge))))
        (is (= 1 (count (history))))))
    (let [args {:profile {:id "1" :email "a@example.org"}}
          queued (run/plan ctx owner args)]
      (is (= 2 (rewrite ctx new)))
      (is (= :stored-input-changed
             (try ((:invoke queued) args ctx)
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))
    (is (= "NEW" (invoke-profile ctx owner)))
    (is (= "OLD" (invoke-profile (assoc ctx :storage main) owner)))
    (is (= "OLD" (invoke-profile ctx internal)))
    (is (= old-id (:ref-fn-id (winner internal-ref))))
    (is (= new-id (:ref-fn-id (winner second-edge))))
    (let [after (winner edge)]
      (is (= [branch edge new-id] ((juxt :branch-id :input-binding-id :ref-fn-id) after)))
      (is (not= (:id before) (:id after)))
      (is (= #{[(:id before) old-id] [(:id after) new-id]} (set (map (juxt :id :ref-fn-id) (history)))))
      (is (zero? (rewrite ctx new)))
      (is (= after (winner edge)))
      (is (= 2 (count (history)))))
    (testing "a legacy list edge cannot disappear from a structured update"
      (let [legacy (sp/create-entity storage :fn {:name "legacy-list-consumer"})
            slot (pg/create-slot! storage "items" :any)
            binding (pg/create-binding! storage (:id legacy) (:id slot))
            item (pg/create-list-item! storage (:id binding) 0 :ref-fn-id old-id)]
        (is (= :unsupported-legacy-reference
               (try (rewrite ctx new)
                    (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
        (is (= old-id (:ref-fn-id (sp/read-entity storage :binding-list-item (:id item)))))))))


(deftest registry-version-rewrites-structured-project-references
  (let [storage (setup/create-versioned-test-storage)
        packages (native-packages/lesson-packages ["lessons" "reftext"] {:primitive-inputs [lesson/admission uppercase]})
        {:keys [base-fns]} (sync/register-base-fns-from-packages! storage packages)
        token (str (random-uuid))
        ctx (exec/create-context {:storage storage :base-fns base-fns :auth-provider (auth/single-token-provider token)})
        request {:headers {"authorization" (str "Bearer " token)}}]
    (principal/with-standalone-request ctx request #(exercise-rewrite! ctx))))


(deftest legacy-registry-rewrite-keeps-list-items
  (let [storage (setup/create-versioned-test-storage)
        ctx (exec/create-context {:storage storage})
        target (fn [path]
                 (:id (sp/create-entity storage :fn {:id (ids/fn-id path :legacy)
                                                     :name "legacy"
                                                     :namespace-id (:id (sp/create-entity storage :ns {:name path}))})))
        old (target "text@1-0-0")
        new (target "text@2-0-0")
        owner (:id (sp/create-entity storage :fn {:name "legacy-user"}))
        slot (:id (pg/create-slot! storage "items" :any))
        row (pg/create-binding! storage owner slot)
        item (pg/create-list-item! storage (:id row) 0 :ref-fn-id old)
        arguments {:ns-root "text" :old-version "1.0.0" :new-version "2.0.0"
                   :fns [{:namespace "text" :name :legacy :parent :const :args {:value "hi"}}]}]
    (is (= 1 (call ctx :rewrite-refs-to-version arguments)))
    (is (= new (:ref-fn-id (sp/read-entity storage :binding-list-item (:id item)))))
    (is (zero? (call ctx :rewrite-refs-to-version arguments)))))
