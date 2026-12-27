(ns ^:integration graphden.storage.remote.core-test
  "RemoteStorage — the read-only in-memory storage a BYO executor bootstraps
   from `GET /api/export/graph-rows`.

   The load-bearing test is `remote-storage-backs-compile-and-execute`: build a
   real graph in Postgres, export the raw rows, wrap them in a RemoteStorage
   (NO Postgres, NO HTTP), and prove the executor compiles + runs a fn through
   it. That proves the minimal read surface (query-entities / read-entity(s) +
   the ExecutionGraph satisfy-gate) is sufficient."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.context :as ectx]
    [graphden.executor.interface :as exec]
    [graphden.executor.runtime :as runtime]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.compile :as compiled]
    [graphden.input.read-view :as view]
    [graphden.packages.export :as export]
    [graphden.packages.records :as records]
    [graphden.packages.records.ids :as ids]
    [graphden.schema.graph.schema :as gds]
    [graphden.schema.malli.core :as mds]
    [graphden.schema.protocol.protocol :as ds]
    [graphden.schema.traits.schema :as vts]
    [graphden.schema.versioned.schema :as vds]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as pth]
    [graphden.storage.remote.core :as remote]
    [graphden.versioning.storage.core :as vs]
    [org.httpkit.server :as http-kit]))


(use-fixtures :once (setup/create-container-fixture) exec/with-clean-registry)


(defn- versioned-storage!
  []
  (pth/clean-database-fast! @(resolve 'graphden.executor.test-setup/*container*))
  (let [container @(resolve 'graphden.executor.test-setup/*container*)
        raw (pg/create-storage (pth/get-container-config container))]
    (sp/initialize raw (-> (mds/create-builder) (gds/extend-builder)
                           (vts/extend-builder) (vds/extend-builder) (ds/build)))
    (let [storage (vs/wrap-with-versioning raw "main")]
      (sp/upsert-entities storage :fn (mapv #(dissoc % :kind) (records/boot-primitive-records)))
      storage)))


;; =============================================================================
;; Pure query matching
;; =============================================================================

(deftest query-matching-covers-executor-where-shapes
  (let [id1 (random-uuid) id2 (random-uuid) id3 (random-uuid)
        binding-id (random-uuid)
        rs (remote/from-bundle
             {:fn [{:id id1 :name "a" :fn-id nil}
                   {:id id2 :name "b" :fn-id id1}
                   {:id id3 :name "c" :fn-id id1}]
              :input-binding [{:id binding-id :fn-id id1}]})]
    (testing "empty where → all rows"
      (is (= 3 (count (sp/query-entities rs :fn {})))))
    (testing "scalar equality {:name v}"
      (is (= [id2] (map :id (sp/query-entities rs :fn {:name "b"})))))
    (testing "vector value {:id [ids]} is a membership test"
      (is (= #{id1 id3} (set (map :id (sp/query-entities rs :fn {:id [id1 id3]}))))))
    (testing "{:fn-id [ids]} membership"
      (is (= #{id2 id3} (set (map :id (sp/query-entities rs :fn {:fn-id [id1]}))))))
    (testing "bounded owner queries compile vector membership too"
      (is (= [binding-id]
             (mapv :id (sp/query-identity-candidates rs :input-binding {:fn-id [id1]} nil 2))))
      (is (= [binding-id]
             (mapv :id (sp/query-bounded-entities rs :input-binding {:fn-id [id1]} 2)))))
    (testing "read-entity by id, read-entities by ids"
      (is (= "b" (:name (sp/read-entity rs :fn id2))))
      (is (nil? (sp/read-entity rs :fn (random-uuid))))
      (testing "read-entities returns {id → record} (postgres-crud contract)"
        (let [found (sp/read-entities rs :fn [id1 id3])]
          (is (map? found))
          (is (= #{id1 id3} (set (keys found))))
          (is (= #{"a" "c"} (set (map :name (vals found)))))))
      (testing "read-entities with all-missing ids → {}"
        (is (= {} (sp/read-entities rs :fn [(random-uuid)]))))
      (testing "read-entities with empty ids → {}"
        (is (= {} (sp/read-entities rs :fn [])))))
    (testing ":limit opt truncates"
      (is (= 2 (count (sp/query-entities rs :fn {} {:limit 2})))))))


(deftest token-is-redacted-when-printed
  (testing "the bearer token never appears in a printed RemoteStorage (B4)"
    (let [rs (remote/from-bundle {:fn []} "https://acme.graphden.app" "super-secret-bearer-token")]
      ;; No rendering — `pr` (the leak vector the default record printer
      ;; exposes), `str`, or `print-dup` — may contain the token.
      (doseq [rendered [(pr-str rs) (str rs) (binding [*print-dup* true] (pr-str rs))]]
        (is (not (str/includes? rendered "super-secret-bearer-token")) rendered))
      ;; The pr-based renderings go through our print-method and show the marker.
      (doseq [rendered [(pr-str rs) (binding [*print-dup* true] (pr-str rs))]]
        (is (str/includes? rendered "[REDACTED]") rendered))
      (testing "non-secret fields still visible"
        (is (str/includes? (pr-str rs) "acme.graphden.app"))))))


(deftest writes-throw-read-only
  (let [rs (remote/from-bundle {:fn []})]
    (doseq [op [#(sp/create-entity rs :fn {})
                #(sp/update-entity rs :fn (random-uuid) {})
                #(sp/delete-entity rs :fn (random-uuid))
                #(sp/upsert-entities rs :fn [{}])]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"read-only" (op))))))


;; =============================================================================
;; The real thing: compile + execute through RemoteStorage
;; =============================================================================

(deftest remote-storage-backs-compile-and-execute
  (let [storage (versioned-storage!)
        [base owner input field edge] (repeatedly 5 random-uuid)
        integer (ids/primitive-fn-id :int)
        impl (fn [args _] (runtime/resolve-arg args :x))
        trusted {base {:signature {:name :echo-x :fn-id base :args {:x :int} :return :int :effects #{}}
                       :impl impl}}]
    (try
      (sp/create-entity storage :fn {:id input :name "echo-input"})
      (sp/create-entity storage :slot {:id field :name "x" :type-fn-id integer :required true})
      (sp/create-entity storage :fn-slot {:fn-id input :slot-id field :position 0})
      (binding [access/*package-input-types* {base input owner input}]
        (sp/create-entity storage :fn {:id base :name "echo-x" :input-type-fn-id input :return-type-fn-id integer})
        (sp/create-entity storage :fn {:id owner :name "echo-42" :parent-ids [base] :input-type-fn-id input}))
      (access/with-binding-write
        owner edge
        #(sp/create-entity storage :input-binding {:id edge :fn-id owner :scope-path [] :target-path [field]
                                                   :expression-kind "value" :value-present true :value 42}))
      (let [bundle (export/read-graph storage)
            rs (remote/from-bundle bundle)
            ctx (ectx/create-context {:storage rs :base-fns {:echo-x impl}})
            frozen (view/collect rs owner (constantly nil))
            program (compiled/compile-stored frozen owner trusted)]
        (is (= #{:fns :slots :fn-slots :input-bindings} (set (keys bundle))))
        (is (= [edge] (mapv :id (:input-bindings bundle))))
        (is (= :checked (get-in program [:analysis :status])))
        (is (= 42 ((:invoke program) {} ctx))))
      (finally (sp/close storage)))))


;; =============================================================================
;; HTTP bootstrap — create-remote-storage against a live stub server
;; =============================================================================

(deftest create-remote-storage-fetches-over-http
  (let [id (random-uuid)
        bundle {:fns [{:id id :name "over-http"}]
                :slots [] :fn-slots [] :input-bindings []}
        seen-auth (atom nil)
        seen-branch (atom :unset)
        seen-cookie (atom :unset)
        handler (fn [req]
                  (reset! seen-auth (get-in req [:headers "authorization"]))
                  (reset! seen-branch (get-in req [:headers "x-graphden-branch"]))
                  (reset! seen-cookie (get-in req [:headers "cookie"]))
                  (if (= "/api/export/graph-rows" (:uri req))
                    {:status 200
                     :headers {"Content-Type" "application/edn"}
                     :body (pr-str bundle)}
                    {:status 404 :body "no"}))
        stop (http-kit/run-server handler {:port 0})
        port (:local-port (meta stop))]
    (try
      (let [rs (remote/create-remote-storage (str "http://localhost:" port) "tok-123")]
        (testing "bootstrap pulled the rows over HTTP"
          (is (= "over-http" (:name (sp/read-entity rs :fn id)))))
        (testing "the bearer token was sent"
          (is (= "Bearer tok-123" @seen-auth)))
        (testing "no branch pin → no branch header"
          (is (nil? @seen-branch)))
        (testing "refresh! re-fetches"
          (is (true? (remote/refresh! rs)))))
      (testing "a branch pin sends X-Graphden-Branch on bootstrap AND refresh"
        (let [rs (remote/create-remote-storage (str "http://localhost:" port) "tok" "dev")]
          (is (= "dev" @seen-branch) "bootstrap carried the branch")
          (reset! seen-branch :unset)
          (remote/refresh! rs)
          (is (= "dev" @seen-branch) "refresh! re-fetches the same branch")))
      (testing "an org pin sends the hub's org selector on bootstrap AND refresh —
                a token's account belongs to several orgs (its personal one at
                least), and without it the hub served the sorted-first one"
        (is (nil? @seen-cookie) "no org → no selector")
        (let [rs (remote/create-remote-storage (str "http://localhost:" port) "tok" nil "acme")]
          (is (= "gd_org=acme" @seen-cookie))
          (reset! seen-cookie :unset)
          (remote/refresh! rs)
          (is (= "gd_org=acme" @seen-cookie))))
      (finally (stop)))))


(deftest refresh-keeps-the-last-snapshot-when-the-hub-is-unreachable
  ;; refresh! is best-effort: a failed refetch (non-200, hub down) must return
  ;; false and KEEP serving the previous snapshot, never blank the graph.
  (let [id (random-uuid)
        bundle {:fns [{:id id :name "sticky"}]
                :slots [] :fn-slots [] :input-bindings []}
        mode (atom :ok)
        handler (fn [_]
                  (case @mode
                    :ok {:status 200
                         :headers {"Content-Type" "application/edn"}
                         :body (pr-str bundle)}
                    :fail {:status 503 :body "down"}))
        stop (http-kit/run-server handler {:port 0})
        port (:local-port (meta stop))
        stopped (atom false)
        stop! (fn [] (when (compare-and-set! stopped false true) (stop)))]
    (try
      (let [rs (remote/create-remote-storage (str "http://localhost:" port) "tok")]
        (is (= "sticky" (:name (sp/read-entity rs :fn id))))
        (testing "a 503 refresh returns false and keeps the old rows"
          (reset! mode :fail)
          (is (false? (remote/refresh! rs)))
          (is (= "sticky" (:name (sp/read-entity rs :fn id)))))
        (testing "the hub going away entirely (connection refused) is the same"
          (stop!)
          (is (false? (remote/refresh! rs)))
          (is (= "sticky" (:name (sp/read-entity rs :fn id))))))
      (finally (stop!)))))


(deftest create-remote-storage-throws-on-non-200
  (let [handler (fn [_] {:status 403 :body "nope"})
        stop (http-kit/run-server handler {:port 0})
        port (:local-port (meta stop))]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"returned 403"
            (remote/create-remote-storage (str "http://localhost:" port) "tok")))
      (finally (stop)))))
