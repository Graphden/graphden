(ns ^:integration ^:serial graphden.packages.structured-bundle-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-input-metadata :as rename-input]
    [graphden.executor.browser-source :as browser-source]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.compile :as compile]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.read-view :as view]
    [graphden.packages.export :as export]
    [graphden.packages.loader :as loader]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-bundle :as structured]
    [graphden.packages.sync :as sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.lesson-profile :as lesson]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as resolution]))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry exec/with-isolated-rich-types)


(def ^:private profile
  {:name :ada :parent :lessons.structured-input/lesson-profile
   :bind {:profile {:name [:value "Ada"]}}})


(deftest authored-module-writes-only-structured-bindings
  (let [storage (setup/create-versioned-test-storage)
        packages (native-packages/lesson-packages ["lessons"] {:primitive-input lesson/admission})
        {:keys [base-fns]} (sync/register-base-fns-from-packages! storage packages)
        token (str (random-uuid))
        ctx (exec/create-context {:storage storage :base-fns base-fns :auth-provider (auth/single-token-provider token)})
        request {:headers {"authorization" (str "Bearer " token)}}
        source {:input-format 2 :namespace "people" :fns [profile]}
        install #(principal/with-standalone-request ctx request (fn [] (sync/sync-bundle! storage % ctx)))
        owner (ids/fn-id "people" :ada)
        slot (ids/slot-id lesson/root :profile)
        record (:type-fn-id (sp/read-entity storage :slot slot))
        path [slot (ids/slot-id record :name)]
        bindings #(sp/query-entities storage :input-binding {:fn-id owner})]
    (testing "anonymous imports cannot create a namespace or a function"
      (is (thrown? clojure.lang.ExceptionInfo (sync/sync-bundle! storage source ctx)))
      (is (empty? (sp/query-entities storage :ns {:name "people"}))))
    (testing "a bad second declaration rolls back the complete module"
      (let [bad (-> profile (assoc :name :bad) (assoc-in [:bind :profile :name] [:value 42]))]
        (is (thrown? clojure.lang.ExceptionInfo (install (update source :fns conj bad))))
        (is (empty? (sp/query-entities storage :ns {:name "people"})))
        (is (nil? (sp/read-entity storage :fn owner)))
        (is (empty? (bindings)))))
    (let [receipt (install source)
          [row :as rows] (bindings)
          versions #(resolution/resolve-version-ids (vs/unwrap storage) :input-binding [(:id row)] (vs/current-branch-id storage))
          before (versions)
          frozen (view/collect storage owner (tenancy/browser-source-policy storage))
          {:keys [invoke]} (compile/compile-boot-stored base-fns frozen owner)]
      (is (= [owner] receipt))
      (is (= ["people"] (mapv :name (:created-namespaces (meta receipt)))))
      (is (= [lesson/root] (:parent-ids (sp/read-entity storage :fn owner))))
      (is (= 1 (count rows)))
      (is (= [(mapv str path) "value" "Ada"] ((juxt :target-path :expression-kind :value) row)))
      (is (uuid? (get before (:id row))))
      (is (= {:id "1" :name "Ada" :email "a@example.org"}
             (invoke {:profile {:id "1" :email "a@example.org"}} ctx)))
      (is (= receipt (install source)))
      (testing "a different body cannot replace the original or downgrade it to V1"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot install structured bundle"
              (install (assoc-in source [:fns 0 :bind :profile :name] [:value "Bea"]))))
        (doseq [[definition code] [[{:parent :floor :args {:number 42}} :invalid-type-declaration]
                                   [{:type {:number :int}} :structured-owner]]]
          (is (= code
                 (try (sync/sync-bundle! storage [(assoc definition :namespace "people" :name :ada)])
                      (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))
        (is (= "Ada" (:value (first (bindings)))))
        (is (= [lesson/root] (:parent-ids (sp/read-entity storage :fn owner)))))
      (is (= before (versions)))
      (testing "a user-defined name prefix cannot exempt a declaration from snapshot reconciliation"
        (let [name :_anon-user-defined
              id (ids/fn-id "people" name)
              retained [(assoc profile :namespace "people")]]
          (install (assoc source :fns [(assoc profile :name name)]))
          (is (some? (sp/read-entity storage :fn id)))
          (is (= #{id} (:pruned-ids (sync/reconcile-bundle-scope! storage retained))))
          (is (nil? (sp/read-entity storage :fn id)))
          (is (some? (sp/read-entity storage :fn owner)))))
      (let [entities (set (vals (:entities (sp/schema-metadata storage))))]
        (is (contains? entities :input-binding))
        (is (not-any? entities [:binding :binding-list-item :binding-version :binding-list-item-version]))))))


(deftest mixed-graph-install-owns-one-commit-test
  (let [storage (setup/create-versioned-test-storage)
        packages (native-packages/lesson-packages ["lessons"] {:primitive-input lesson/admission})
        {:keys [base-fns]} (sync/register-base-fns-from-packages! storage packages)
        token (str (random-uuid))
        ctx (exec/create-context {:storage storage :base-fns base-fns :auth-provider (auth/single-token-provider token)})
        request {:headers {"authorization" (str "Bearer " token)}}
        graph [{:namespace "archive" :name :label :type {:label :text}}
               (assoc profile :namespace "people")
               (assoc profile :namespace "guests" :bind {})]
        [label bound free] (mapv #(ids/fn-id (:namespace %) (:name %)) graph)
        run #(principal/with-standalone-request ctx request %)
        preflight #(run (fn [] (sync/preflight-graph-bundle! storage % ctx)))
        install #(run (fn [] (sync/sync-graph-bundle! storage % ctx)))
        created #(sp/query-entities storage :ns {:name ["archive" "people" "guests"]})]
    (testing "read-only preflight accepts literal and free children and rejects unsupported forms"
      (let [invalid [{:namespace "archive" :name :wrong :parent :floor :args {:number 42}}]]
        (doseq [write [preflight install #(sync/sync-bundle! storage %)]]
          (is (thrown? clojure.lang.ExceptionInfo (write invalid))))
        (is (empty? (sp/query-entities storage :ns {:name "archive"}))))
      (is (= #{bound free} (preflight graph)))
      (is (thrown? clojure.lang.ExceptionInfo (preflight (assoc-in graph [2 :bind :profile :name] [:ref :ada]))))
      (is (thrown? clojure.lang.ExceptionInfo (install (assoc-in graph [2 :bind :profile :name] [:ref :people/ada]))))
      (is (thrown? clojure.lang.ExceptionInfo (preflight (assoc-in graph [0 :args :x] profile))))
      (is (thrown? clojure.lang.ExceptionInfo (preflight (assoc-in graph [0 :args :x] :ada))))
      (doseq [invalid [{:args {:x {:value :ada}}} {:parent :other} {:return-type :text}]]
        (let [conflict (update graph 0 merge invalid)]
          (is (thrown? clojure.lang.ExceptionInfo (preflight conflict)))
          (is (thrown? clojure.lang.ExceptionInfo (install conflict)))))
      (is (thrown? clojure.lang.ExceptionInfo (install (assoc-in graph [2 :bind :profile :name] [:value 42]))))
      (is (thrown? clojure.lang.ExceptionInfo (install (conj graph (assoc (first graph) :namespace "people" :name :ada)))))
      (is (empty? (created))))
    (testing "a denial after both children are visible rolls back the complete import"
      (let [denied? (atom false)
            deny-second (fn [{:keys [storage]} id]
                          (when (and (#{bound free} id) (= 2 (count (sp/read-entities storage :fn [bound free]))))
                            (reset! denied? true)
                            (throw (ex-info "Second owner denied" {:type :authz/forbidden}))))]
        (is (thrown? clojure.lang.ExceptionInfo
              (run #(sync/sync-graph-bundle! storage graph (assoc ctx :execute-guard deny-second)))))
        (is @denied?)
        (is (empty? (created)))
        (is (empty? (sp/read-entities storage :fn [label bound free])))
        (is (empty? (sp/query-entities storage :input-binding {:fn-id bound})))))
    (testing "one receipt covers both formats and a retry creates no namespaces"
      (let [receipt (install graph)
            retry (install graph)]
        (is (= [label bound free] receipt retry))
        (is (= #{"archive" "people" "guests"} (set (map :name (:created-namespaces (meta receipt))))))
        (is (empty? (:created-namespaces (meta retry))))
        (is (= ["Ada"] (mapv :value (sp/query-entities storage :input-binding {:fn-id bound}))))
        (is (empty? (sp/query-entities storage :input-binding {:fn-id free})))))
    (testing "only the matching graph body can restore a pruned owner on its branch"
      (let [before (sp/read-entity storage :fn bound)]
        (binding [vs/*tombstone-delete?* true]
          (sp/delete-entity storage :fn bound))
        (is (nil? (sp/read-entity storage :fn bound)))
        (is (thrown? clojure.lang.ExceptionInfo (install (assoc-in graph [1 :bind] {}))))
        (is (nil? (sp/read-entity storage :fn bound)))
        (is (= [label bound free] (install graph)))
        (is (= (:input-type-fn-id before) (:input-type-fn-id (sp/read-entity storage :fn bound))))))
    (testing "a graph update edits an existing binding without replacing its identity"
      (let [current #(first (sp/query-entities storage :input-binding {:fn-id bound}))
            before (current)
            edited (assoc-in graph [1 :bind :profile :name] [:value "Bea"])
            version #(resolution/resolve-version-ids (vs/unwrap storage) :input-binding [(:id before)] (vs/current-branch-id storage))]
        (is (= #{bound free} (preflight edited)))
        (is (= before (current)))
        (is (= [label bound free] (install edited)))
        (is (= [(:id before) "Bea"] ((juxt :id :value) (current))))
        (let [after (version)]
          (is (= [label bound free] (install edited)))
          (is (= after (version)))
          (is (thrown? clojure.lang.ExceptionInfo (install (assoc-in edited [1 :bind] {}))))
          (is (= after (version))))))
    (testing "a type name claimed after preflight cannot trigger adoption or a duplicate"
      (let [next-graph (assoc-in graph [0 :name] :other)
            fresh (ids/fn-id "archive" :other)]
        (is (= #{bound free} (preflight next-graph)))
        (let [existing (sp/create-entity storage :fn {:id (random-uuid) :name "other"
                                                      :namespace-id (:namespace-id (sp/read-entity storage :fn label))})]
          (is (thrown? clojure.lang.ExceptionInfo (preflight next-graph)))
          (is (thrown? clojure.lang.ExceptionInfo (install next-graph)))
          (is (nil? (sp/read-entity storage :fn fresh)))
          (is (= "other" (:name (sp/read-entity storage :fn (:id existing))))))))))


(deftest whole-graph-bundles-carry-checked-structured-references
  (let [storage (setup/create-versioned-test-storage)
        packages (native-packages/lesson-packages ["lessons"] {:primitive-input lesson/admission})
        {:keys [base-fns]} (sync/register-base-fns-from-packages! storage packages)
        token (str (random-uuid))
        ctx (exec/create-context {:storage storage :base-fns base-fns :auth-provider (auth/single-token-provider token)})
        request {:headers {"authorization" (str "Bearer " token)}}
        record {:id "1" :name "Ada" :email "a@example.org"}
        source (assoc profile :namespace "people" :bind {:profile [:value record]})
        consumer {:namespace "guests" :name :same-profile :parent :lessons.structured-input/lesson-profile
                  :bind {:profile [:ref :people/ada]}}
        graph [consumer source]
        source-id (ids/fn-id "people" :ada)
        consumer-id (ids/fn-id "guests" :same-profile)
        run #(principal/with-standalone-request ctx request %)
        import! #(run (fn [] (sync/sync-graph-bundle! storage % ctx)))]
    (testing "trusted lookup contracts reach the installed native signatures"
      (doseq [[label arg] [[:get :coll] [:get-in :map]]
              :let [id (ids/fn-id "core.collections" label)
                    entry (get (::owned/native-signatures (meta base-fns)) id)]]
        (is (= {:argument arg :path [(ids/slot-id id arg)]}
               (lookup/collection-argument entry 'a)))))
    (testing "a cycle refuses the graph before either owner is created"
      (is (thrown? clojure.lang.ExceptionInfo
            (import! [consumer (assoc source :bind {:profile [:ref :guests/same-profile]})])))
      (is (empty? (sp/read-entities storage :fn [source-id consumer-id]))))
    (testing "import orders definitions by their references and keeps input IDs on retry"
      (is (= [consumer-id source-id] (import! graph)))
      (let [[row] (sp/query-entities storage :input-binding {:fn-id consumer-id})
            frozen (view/collect storage consumer-id (tenancy/browser-source-policy storage))
            {:keys [invoke]} (compile/compile-boot-stored base-fns frozen consumer-id)]
        (is (= ["ref" source-id] ((juxt :expression-kind :ref-fn-id) row)))
        (is (= record (invoke {} ctx)))
        (is (= [consumer-id source-id] (import! graph)))
        (is (= [(:id row)] (mapv :id (sp/query-entities storage :input-binding {:fn-id consumer-id}))))))
    (testing "dependency discovery follows the stored structured reference"
      (is (contains? (set (:dependency-names (export/external-dep-facts storage "guests"))) :ada)))
    (testing "the exported reference uses its qualified source name"
      (let [definitions (run #(browser-source/with-read-snapshot storage
                                                                 (fn [snapshot]
                                                                   (export/export-graph snapshot identity
                                                                                        (partial structured/export-whole-definitions
                                                                                                 (assoc ctx :storage snapshot))))))
            authored (filterv #(contains? #{"people" "guests"} (:namespace %)) definitions)]
        (is (= (set graph) (set authored)))))))


(deftest graph-export-rebases-editor-references-and-retains-input-names
  (let [storage (setup/create-versioned-test-storage)
        packages (native-packages/lesson-packages ["lessons"] {:primitive-input lesson/admission})
        {:keys [base-fns]} (sync/register-base-fns-from-packages! storage packages)
        token (str (random-uuid))
        ctx (exec/create-context {:storage storage :base-fns base-fns :auth-provider (auth/single-token-provider token)})
        request {:headers {"authorization" (str "Bearer " token)}}
        run #(principal/with-standalone-request ctx request %)
        source-id (ids/fn-id "people" :ada)
        consumer-id (ids/fn-id "guests" :member)
        fields {:id [:value "1"] :name [:value "Ada"] :email [:value "ada@example.test"]}
        bind! (fn [command]
                (let [{:keys [expected-state]} (bind/preview ctx command)]
                  (bind/bind! ctx (assoc command :expected-state expected-state))))]
    (run
      (fn []
        (let [paths (loader/sync-namespaces! storage #{"people" "guests"})
              parent {:parent-ids [lesson/root]}
              source (:id (authoring/create! ctx storage (assoc parent :name "ada" :namespace-id (paths "people"))))
              consumer (:id (authoring/create! ctx storage (assoc parent :name "member" :namespace-id (paths "guests"))))]
          (is (uuid? source))
          (is (uuid? consumer))
          (is (not= source source-id))
          (is (not= consumer consumer-id))
          (doseq [[field [_ value]] fields]
            (is (:committed (bind! {:fn-id source :path [:profile field] :value value}))))
          (let [command {:fn-id source :path [:profile :name] :new-name "display-name"}
                {:keys [expected-state]} (rename-input/preview ctx :rename command)]
            (is (:committed (rename-input/apply! ctx :rename (assoc command :expected-state expected-state)))))
          (is (:committed (bind! {:fn-id consumer :path [:profile] :ref-fn-id source})))
          (let [definitions (browser-source/with-read-snapshot
                              storage
                              (fn [snapshot]
                                (export/export-graph snapshot identity
                                                     (partial structured/export-whole-definitions
                                                              (assoc ctx :storage snapshot)))))
                authored (filterv #(contains? #{"people" "guests"} (:namespace %)) definitions)]
            (is (= #{(assoc profile :namespace "people" :bind {:profile fields}
                            :configure {[:profile :name] {:public-name "display-name"}})
                     (assoc profile :namespace "guests" :name :member :bind {:profile [:ref :people/ada]})}
                   (set authored)))
            (is (= :owner-conflict
                   (try (sync/sync-graph-bundle! storage authored ctx)
                        (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
            (testing "a renamed field can move again when another field uses its original name"
              (doseq [[from to] [[:email "name"] [:display-name "email"]]
                      :let [command {:fn-id source :path [:profile from] :new-name to}
                            {:keys [expected-state]} (rename-input/preview ctx :rename command)]]
                (is (:committed (rename-input/apply! ctx :rename (assoc command :expected-state expected-state)))))
              (is (= #{"name" "email"}
                     (into #{} (keep :public-name) (sp/query-entities storage :input-binding {:fn-id source})))))
            (let [target (setup/create-versioned-test-storage)
                  target-base (:base-fns (sync/register-base-fns-from-packages! target packages))
                  import! #(sync/sync-graph-bundle! target authored (assoc ctx :storage target :base-fns target-base))]
              (is (= #{source-id consumer-id} (set (import!))))
              (let [read-names #(filterv :public-name (sp/query-entities target :input-binding {:fn-id source-id}))
                    [label :as names] (read-names)]
                (is (= ["display-name"] (mapv :public-name names)))
                (is (= #{source-id consumer-id} (set (import!))))
                (is (= names (read-names)))
                (is (= 2 (count (:target-path label)))))
              (is (= [source-id] (mapv :ref-fn-id (sp/query-entities target :input-binding {:fn-id consumer-id})))))))))))
