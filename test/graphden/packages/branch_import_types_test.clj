(ns ^:integration graphden.packages.branch-import-types-test
  "Bundle imports publish checked types before any imported function runs."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.packages.records :as records]
    [graphden.storage.postgres.graph-epoch :as epoch]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as br]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.impls :as impls]
    [graphden.types.diagnostics :as diag]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once
  (ga/fixture (ns-name *ns*))
  (impls/impls-fixture "storage" "branches")
  (fn [run]
    (let [token (str (random-uuid))]
      (principal/with-standalone-request {:auth-provider (auth/single-token-provider token)}
                                         {:headers {"authorization" (str "Bearer " token)}} run))))


(defn- import!
  [ctx branch-id ns-path]
  ((impls/impl-of :sync-fn-defs-branch!)
   {:branch-id branch-id
    :fn-defs (mapv #(assoc % :namespace ns-path)
                   [{:name :child :parent :core.strings/str-upper
                     :bind {:string [:ref (keyword ns-path "wrapper")]}}
                    {:name :wrapper :parent :core.strings/str-trim
                     :bind {:string [:value " hello "]}}
                    {:name :leaf :parent :core.strings/str-trim :bind {}
                     :configure {[:string] {:public-name "event"}}}])}
   ctx))


(defn- check-invalid-import!
  [ctx branch-id path]
  (let [id (records/fn-id path :invalid)
        target (vs/switch-branch (:storage ctx) branch-id)]
    (is (thrown? clojure.lang.ExceptionInfo
          ((impls/impl-of :sync-fn-defs-branch!)
           {:branch-id branch-id
            :fn-defs [{:namespace path :name :invalid :parent :core.strings/str-trim
                       :bind {:string [:value 42]}}]}
           ctx)))
    (is (nil? (sp/read-entity target :fn id)))))


(defn- checked-signatures
  [ctx ns-path]
  (let [by-id (:by-id @(:rich-types-atom ctx))]
    (into {} (for [n [:leaf :wrapper :child]]
               [n (select-keys (get by-id (records/fn-id ns-path n))
                               [:args :return])]))))


(def ^:private expected-signatures
  {:leaf {:args {:event :text} :return :text}
   :wrapper {:args {} :return :text}
   :child {:args {} :return :text}})


(defn- request-context
  []
  (assoc (:ctx ga/*bootstrap*)
         :rich-types-atom (registry/fork-rich-types-atom (registry/active-rich-types-atom))
         :per-org-rich-atom (registry/fork-per-org-rich-atom (registry/active-per-org-rich-atom))))


(deftest routed-import-records-the-target-slice-before-returning
  (binding [br/*active-router-override* (atom nil)
            recheck/*ctx-build-async-recheck?* false
            diag/*diagnostics-override* (atom {})]
    (let [ctx (request-context)
          storage (:storage ctx)
          branch (vs/create-branch! storage "import-types-routed")
          branch-id (:id branch)
          router (setup/application-router ctx)
          target-ctx (br/ctx-for router branch-id)
          before @(:rich-types-atom ctx)
          ns-path "import.routed"]
      (br/set-active-router! router)
      (is (= 3 (count (import! ctx branch-id ns-path))))
      (testing "input and return types are available before execution"
        (is (= expected-signatures (checked-signatures target-ctx ns-path))))
      (testing "invalid inputs are rejected before publishing the function or its type"
        (check-invalid-import! ctx branch-id ns-path)
        (is (nil? (get-in @(:rich-types-atom target-ctx)
                          [:by-id (records/fn-id ns-path :invalid)]))))
      (is (= before @(:rich-types-atom ctx)) "the request's branch has not gained target types"))))


(deftest standalone-import-into-the-current-branch-updates-its-context
  (binding [br/*active-router-override* (atom nil)
            diag/*diagnostics-override* (atom {})]
    (let [ctx (request-context)
          branch-id (vs/current-branch-id (:storage ctx))
          ns-path "import.same"]
      (import! ctx branch-id ns-path)
      (is (= expected-signatures (checked-signatures ctx ns-path)))
      (check-invalid-import! ctx branch-id ns-path))))


(deftest standalone-import-into-another-branch-does-not-change-request-types
  (binding [br/*active-router-override* (atom nil)
            diag/*diagnostics-override* (atom {})]
    (let [ctx (request-context)
          storage (:storage ctx)
          branch-id (:id (vs/create-branch! storage "import-types-standalone"))
          before-rich @(:rich-types-atom ctx)
          before-org @(:per-org-rich-atom ctx)
          ns-path "import.other"]
      (is (= 3 (count (import! ctx branch-id ns-path))))
      (is (= before-rich @(:rich-types-atom ctx)))
      (is (= before-org @(:per-org-rich-atom ctx)))
      (is (nil? (sp/read-entity storage :fn (records/fn-id ns-path :child))))
      (is (some? (sp/read-entity (vs/switch-branch storage branch-id)
                                 :fn (records/fn-id ns-path :child))))
      (is (empty? (diag/errors-for-fn branch-id (records/fn-id ns-path :child))))
      (check-invalid-import! ctx branch-id ns-path))))


(deftest direct-branch-sync-notes-only-successfully-published-bumps
  (binding [br/*active-router-override* (atom nil)
            diag/*diagnostics-override* (atom {})]
    (let [ctx (request-context)
          storage (:storage ctx)
          base (epoch/epoch-handle storage)
          branch-id (vs/current-branch-id storage)
          before (epoch/current base)]
      (import! ctx branch-id "import.epochs")
      (is (= #{:applied} (epoch/classify-range storage before (epoch/current base) 45000)))
      (testing "a failed type publication must not certify the committed graph writes"
        (let [before-failure (epoch/current base)]
          (with-redefs [recheck/record-imported-fn-types!
                        (fn [& _] (throw (ex-info "type publication failed" {})))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"type publication failed"
                  (import! ctx branch-id "import.failed"))))
          (is (> (epoch/current base) before-failure))
          (is (contains? (epoch/classify-range storage before-failure (epoch/current base) 45000)
                         :pending)))))))
