(ns ^:integration graphden.e2e-test
  "Run installed core declarations and authenticated user graphs on versioned PostgreSQL."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.sync :as sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.versioning.storage.core :as vs]))


(def ^:dynamic *graph* nil)


(defn- with-core
  [test-fn]
  (let [token (str (random-uuid))
        graph (setup/bootstrap-crud-graph-from-golden!*
                "graphden.e2e-test" ["core"] {:auth-provider (auth/single-token-provider token)})]
    (try
      (binding [*graph* (assoc graph :request {:headers {"authorization" (str "Bearer " token)}})]
        (test-fn))
      (finally (setup/close-graph! graph)))))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry exec/with-isolated-rich-types with-core)


(defn- publish!
  [storage definitions]
  (let [ctx (assoc (:ctx *graph*) :storage storage)]
    (principal/with-standalone-request ctx (:request *graph*)
                                       #(sync/sync-graph-bundle! storage definitions ctx))))


(defn- text-step
  [label parent expression]
  {:namespace "project" :name label :parent parent :bind {:string expression}})


(defn- invoke
  [storage id]
  (installed/execute-branch-local (assoc (:ctx *graph*) :storage storage) id {}))


(deftest e2e-packages-to-execution-test
  (let [storage (:storage *graph*)]
    (publish! storage [(text-step :trim :core.strings/str-trim [:value "  Hello  "])
                       (text-step :upper :core.strings/str-upper [:ref :project/trim])
                       (text-step :lower :core.strings/str-lower [:ref :project/trim])])
    (is (= "HELLO" (invoke storage (ids/fn-id "project" :upper))))
    (is (= "hello" (invoke storage (ids/fn-id "project" :lower))))))


(deftest e2e-versioning-workflow-test
  (let [storage (:storage *graph*)
        branch (vs/create-branch! storage "feature")
        feature (vs/switch-branch storage (:id branch))
        id (ids/fn-id "project" :feature-only)]
    (is (= "feature" (:name branch)))
    (is (= (:id branch) (vs/current-branch-id feature)))
    (publish! feature [(text-step :feature-only :core.strings/str-upper [:value "branch"])])
    (is (nil? (sp/read-entity storage :fn id)))
    (is (= "BRANCH" (invoke feature id)))
    (is (= (:id branch) (:source-branch-id (vs/merge-branch! storage (:id branch)))))
    (is (= "BRANCH" (invoke storage id)))))


(deftest e2e-hof-workflow-test
  (is (= [2 3 4] (invoke (:storage *graph*) (ids/fn-id "core.tests" :map-applies-the-callable-to-every-item)))))


(deftest e2e-lazy-evaluation-test
  (is (= "then" (invoke (:storage *graph*) (ids/fn-id "core.tests" :if-takes-then-and-never-evaluates-else)))))


(deftest e2e-error-handling-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
        (invoke (:storage *graph*) (ids/fn-id "core.tests" :_ct-throw-boom)))))


(deftest e2e-conflict-detection-test
  (let [storage (:storage *graph*)
        id (ids/fn-id "project" :shared)]
    (publish! storage [(text-step :shared :core.strings/str-upper [:value "shared"])])
    (let [branch (vs/create-branch! storage "conflict")
          feature (vs/switch-branch storage (:id branch))]
      (sp/update-entity feature :fn id {:description "feature"})
      (sp/update-entity storage :fn id {:description "main"})
      (is (seq (:conflicts (vs/detect-conflicts storage (:id branch))))))))


(deftest e2e-execution-graph-test
  (let [storage (:storage *graph*)
        root (ids/fn-id "project" :result)]
    (publish! storage [(text-step :base :core.strings/str-trim [:value "  Graph  "])
                       (text-step :middle :core.strings/str-upper [:ref :project/base])
                       (text-step :result :core.strings/str-lower [:ref :project/middle])])
    (let [graph (view/collect storage root (tenancy/browser-source-policy storage))]
      (is (every? #(contains? (:fns graph) (ids/fn-id "project" %)) [:base :middle :result]))
      (is (seq (:bindings graph))))
    (is (= "graph" (invoke storage root)))))


(deftest sync-resolves-qualified-references-across-imports
  (let [storage (:storage *graph*)
        target (text-step :source :core.strings/str-trim [:value " hello "])
        caller (assoc (text-step :consumer :core.strings/str-upper [:ref :project/source]) :namespace "other")
        id (ids/fn-id "other" :consumer)]
    (publish! storage [target])
    (is (some #{id} (publish! storage [caller])))
    (is (= "HELLO" (invoke storage id)))
    (is (= (ids/fn-id "project" :source)
           (:ref-fn-id (first (sp/query-entities storage :input-binding {:fn-id id})))))))


(deftest sync-orders-dependencies-and-rejects-cycles
  (let [storage (:storage *graph*)
        text #(text-step %1 :core.strings/str-upper %2)
        source (text :first [:value "ordered"])
        consumer (text :second [:ref :project/first])]
    (publish! storage [consumer source])
    (is (= "ORDERED" (invoke storage (ids/fn-id "project" :second))))
    (is (thrown? clojure.lang.ExceptionInfo
          (publish! storage [(text :a [:ref :project/b]) (text :b [:ref :project/a])])))
    (doseq [label [:a :b]]
      (is (nil? (sp/read-entity storage :fn (ids/fn-id "project" label)))))))


(deftest sync-refuses-invalid-definitions-before-writing
  (let [storage (:storage *graph*)
        entry (text-step :invalid :core.strings/str-trim [:value "value"])]
    (doseq [definitions [[entry entry] [(dissoc entry :name)] [(assoc entry :name "invalid")]
                         [(assoc entry :bind [])] [(assoc entry :parent :project/missing)]]]
      (is (thrown? clojure.lang.ExceptionInfo (publish! storage definitions)))
      (is (nil? (sp/read-entity storage :fn (ids/fn-id "project" :invalid)))))))
