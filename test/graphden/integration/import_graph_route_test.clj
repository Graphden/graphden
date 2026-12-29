(ns ^:integration ^:serial ^{:cost :heavy} graphden.integration.import-graph-route-test
  "End-to-end coverage for `POST /api/import/graph` — the write half of the
   export/import pair (PACKAGE_DISTRIBUTION § runtime bundle import): apply
   an exported EDN bundle to a NAMED branch, with create/prune/skip-owned
   semantics. Driven through `br/dispatch` with the registry served the
   production way (`:optional-handler-fn-names`), like
   `graph_rows_route_test`."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.clients.egress :as egress]
    [graphden.editor.components :as components]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry-core]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records :as records]
    [graphden.packages.records.wire :as wire]
    [graphden.packages.registry-fixture :as registry]
    [graphden.storage.postgres.graph-epoch :as epoch]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as br]
    [graphden.system.branch-router.epoch :as br-epoch]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.test-infra.shared-bootstrap :as sb]
    [graphden.versioning.storage.core :as vs]
    [org.httpkit.server :as hk]))


(def ^:dynamic *router* nil)
(def ^:dynamic *storage* nil)
(def ^:dynamic *ctx* nil)
(def ^:dynamic *claims* nil)


(def ^:private test-auth-token "import-graph-test-token-xyz")
(def ^:private auth-headers {"authorization" (str "Bearer " test-auth-token)})


(defn- stock-claims
  [router]
  (let [response (br/dispatch router {:request-method :get :uri "/api/export/graph" :headers auth-headers})
        export (edn/read-string {:readers wire/wire-readers} (str (:body response)))
        claims (filterv :installed (:fns export))]
    (is (= 200 (:status response)))
    (is (seq claims))
    claims))


(use-fixtures :once
  (setup/create-container-fixture)
  exec/with-clean-registry
  exec/with-isolated-rich-types
  (fn [t]
    (let [pkgs ["core" "web" "app" "registry" "mcp"]
          _ (reset! registry-core/*rich-types-override*
                    (sb/ensure-swept-rich-types! pkgs))
          {:keys [ctx storage] :as bootstrap}
          (setup/bootstrap-crud-graph-from-golden!* "graphden.integration.import-graph-route-test" pkgs
                                                    {:pool-size 4 :auth-provider (auth/single-token-provider test-auth-token)})
          router (setup/application-router ctx
                                           {:optional-handler-fn-names ["_registry-ring-response"]})]
      (try
        (binding [br/*active-router-override* (atom router)
                  registry/*bootstrap* bootstrap
                  *router* router
                  *storage* storage
                  *ctx* ctx
                  *claims* (delay (stock-claims router))]
          (t))
        (finally (sp/close storage))))))


(defn- text-definition
  [path label value]
  {:namespace path :name label :parent :core.strings/str-trim :bind {:string [:value value]}})


(defn- import!
  "POST an EDN body to /api/import/graph. Returns {:status :json}."
  ([query body] (import! query body auth-headers))
  ([query body headers]
   (let [resp (br/dispatch *router*
                           {:request-method :post
                            :uri "/api/import/graph"
                            :headers (merge {"content-type" "application/edn"} headers)
                            :query-string query
                            :body body})]
     {:status (:status resp)
      :json (try (json/parse-string (str (:body resp)) true)
                 (catch Exception _ nil))})))


(defn- branch-fn-names
  "Named fns visible on `branch-name`'s resolved view."
  [branch-name]
  (let [branch (first (sp/query-entities (:base-storage *storage*)
                                         :branch {:name branch-name}))
        on-branch (vs/switch-branch *storage* (:id branch))]
    (into #{} (keep :name) (sp/query-entities on-branch :fn {}))))


(deftest import-fails-closed
  (testing "no bearer → 401"
    (is (= 401 (:status (import! "target=x" "[]" {})))))
  (testing "no branch param → 400 (imports never touch the request's branch)"
    (let [{:keys [status json]} (import! nil "[]")]
      (is (= 400 status))
      (is (= "branch-param-required" (:reason json)))))
  (testing "unknown branch without ?create=true → 404 with the create hint"
    (let [{:keys [status json]} (import! "target=imp/ghost" "[{:name :a :parent :add}]")]
      (is (= 404 status))
      (is (= "branch-not-found" (:reason json)))))
  (testing "malformed EDN → 400, not a 500"
    (let [{:keys [status json]} (import! "target=imp/ghost&create=true" "{not edn")]
      (is (= 400 status))
      (is (= "body-not-a-bundle" (:reason json)))))
  (testing "a fn-def without :name → 400"
    (let [{:keys [status json]} (import! "target=imp/ghost&create=true" "[{:parent :add}]")]
      (is (= 400 status))
      (is (= "fn-def-without-name" (:reason json))))))


(deftest import-creates-the-branch-and-applies-the-bundle
  (let [branch (str "imp/apply-" (subs (str (random-uuid)) 0 8))
        bundle "[{:name :imp-a :namespace \"imp.demo\" :parent :core.strings/str-trim :bind {:string [:value \"40 2\"]}}]"
        {:keys [status json]} (import! (str "target=" branch "&create=true") bundle)]
    (testing "the import creates the branch and lands the fn on it"
      (is (= 200 status) (pr-str json))
      (is (true? (:ok json)))
      (is (= branch (:branch json)))
      (is (= 1 (count (:fn-ids json))))
      (is (contains? (branch-fn-names branch) "imp-a")))
    (testing "main never sees it"
      (is (not-any? #(= "imp-a" (:name %))
                    (sp/query-entities *storage* :fn {:name "imp-a"}))))
    (testing "re-importing the same bundle is idempotent (deterministic ids)"
      (let [{again :json} (import! (str "target=" branch) bundle)]
        (is (= (:fn-ids json) (:fn-ids again)))))))


(deftest import-skips-platform-owned-defs
  (let [branch (str "imp/owned-" (subs (str (random-uuid)) 0 8))
        bundle (pr-str (conj @*claims* (text-definition "imp.demo" :imp-own "3")))
        {:keys [status json]} (import! (str "target=" branch "&create=true") bundle)]
    (is (= 200 status) (pr-str json))
    (is (= (count @*claims*) (count (:skipped-owned json))))
    (is (= 1 (count (:fn-ids json))) "the user's own def still lands")))


(deftest import-keeps-a-user-def-sharing-a-bare-name-with-a-platform-fn
  ;; The owned-def filter compared BARE names against the names of the
  ;; bundle's platform-owned defs, so in a whole-graph bundle (platform defs
  ;; ride along) a user's `imp.user/port` (lesson 08 teaches `port` / `row`)
  ;; was skipped with the platform's `:port` — and, with prune, tombstoned.
  ;; Ownership is the deterministic (namespace, name) id.
  (let [branch (str "imp/bare-" (subs (str (random-uuid)) 0 8))
        bundle (pr-str (conj @*claims*
                             (text-definition "imp.user" :port "8080")
                             (text-definition "imp.user" :imp-other "1")))
        {:keys [status json]} (import! (str "target=" branch "&create=true") bundle)
        live-on-branch? (fn [id]
                          (let [b (first (sp/query-entities (:base-storage *storage*)
                                                            :branch {:name branch}))]
                            (some? (sp/read-entity (vs/switch-branch *storage* (:id b))
                                                   :fn (parse-uuid (str id))))))]
    (is (= 200 status) (pr-str json))
    (is (= (count @*claims*) (count (:skipped-owned json))))
    (is (= 2 (count (:fn-ids json))))
    (testing "a pruning re-import keeps it"
      (let [{again :json} (import! (str "target=" branch "&prune=true") bundle)]
        (is (empty? (get-in again [:pruned :pruned])) (pr-str again))
        (is (every? live-on-branch? (:fn-ids json)))))))


(deftest import-prune-gives-snapshot-semantics
  (let [branch (str "imp/prune-" (subs (str (random-uuid)) 0 8))
        both (str "[{:name :imp-keep :namespace \"imp.snap\" :parent :core.strings/str-trim :bind {:string [:value \"1\"]}}"
                  " {:name :imp-drop :namespace \"imp.snap\" :parent :core.strings/str-trim :bind {:string [:value \"2\"]}}]")
        only-keep "[{:name :imp-keep :namespace \"imp.snap\" :parent :core.strings/str-trim :bind {:string [:value \"1\"]}}]"]
    (import! (str "target=" branch "&create=true") both)
    (is (= #{"imp-keep" "imp-drop"}
           (into #{} (filter #{"imp-keep" "imp-drop"}) (branch-fn-names branch))))
    (testing "re-importing a smaller snapshot with ?prune=true tombstones the rest"
      (let [{:keys [json]} (import! (str "target=" branch "&prune=true") only-keep)]
        (is (= ["imp-drop"] (get-in json [:pruned :pruned])) (pr-str json))
        (is (not (contains? (branch-fn-names branch) "imp-drop")))
        (is (contains? (branch-fn-names branch) "imp-keep"))))
    (testing "without ?prune the import stays additive"
      (import! (str "target=" branch) both)
      (let [{:keys [json]} (import! (str "target=" branch) only-keep)]
        (is (nil? (:pruned json)))
        (is (contains? (branch-fn-names branch) "imp-drop"))))))


(deftest import-prune-tombstones-a-fn-inherited-from-the-base-branch
  ;; The push/pull case: a deletion made on main must PROPAGATE. A bare
  ;; hard-delete is a no-op for an fn INHERITED from the base branch (no
  ;; branch-local version row to remove), so prune has to TOMBSTONE. Import
  ;; onto main, fork a child, then import a smaller snapshot with prune onto
  ;; the child — the fn that lives only on the parent must vanish on the child.
  (let [_ (import! "target=main"
                   (str "[{:name :inh-keep :namespace \"imp.inh\" :parent :core.strings/str-trim :bind {:string [:value \"1\"]}}"
                        " {:name :inh-gone :namespace \"imp.inh\" :parent :core.strings/str-trim :bind {:string [:value \"2\"]}}]"))
        child (str "imp/inh-" (subs (str (random-uuid)) 0 8))]
    (import! (str "target=" child "&create=true") "[]")   ; fork child off main, add nothing
    (is (contains? (branch-fn-names child) "inh-gone")
        "the child inherits both fns from main")
    (testing "prune on the child tombstones the inherited fn absent from the snapshot"
      (let [{:keys [json]} (import! (str "target=" child "&prune=true")
                                    "[{:name :inh-keep :namespace \"imp.inh\" :parent :core.strings/str-trim :bind {:string [:value \"1\"]}}]")]
        (is (= ["inh-gone"] (get-in json [:pruned :pruned])) (pr-str json))
        (is (not (contains? (branch-fn-names child) "inh-gone"))
            "the inherited fn is hidden on the child (tombstone), not a silent no-op")
        (is (contains? (branch-fn-names child) "inh-keep"))
        (testing "main still has it — the tombstone is branch-scoped"
          (is (some #(= "inh-gone" (:name %))
                    (sp/query-entities *storage* :fn {:name "inh-gone"}))))))))


(deftest import-prune-keeps-referenced-fns-loud
  (let [branch (str "imp/ref-" (subs (str (random-uuid)) 0 8))
        both (str "[{:name :imp-leaf :namespace \"imp.refs\" :parent :core.strings/str-trim :bind {:string [:value \"1\"]}}"
                  " {:name :imp-user :namespace \"imp.refs\" :parent :core.strings/str-upper :bind {:string [:ref :imp.refs/imp-leaf]}}]")
        only-user "[{:name :imp-user :namespace \"imp.refs\" :parent :core.strings/str-upper :bind {:string [:ref :imp.refs/imp-leaf]}}]"]
    (import! (str "target=" branch "&create=true") both)
    (testing "a snapshot that drops a still-referenced fn KEEPS it and reports"
      (let [{:keys [json]} (import! (str "target=" branch "&prune=true") only-user)]
        (is (= ["imp-leaf"] (get-in json [:pruned :kept-referenced])) (pr-str json))
        (is (contains? (branch-fn-names branch) "imp-leaf"))))))


(deftest import-adopts-editor-born-identities
  ;; The pull-after-push dedup: an fn born in the editor carries a RANDOM
  ;; id; the hub's sync of a pushed bundle minted the deterministic
  ;; uuid-v5(ns,name). Importing that bundle back must ADOPT the local
  ;; random-id row onto the deterministic id — not land a same-name twin.
  (let [branch (str "imp/adopt-" (subs (str (random-uuid)) 0 8))
        seed "[{:name :adopt-seed :namespace \"imp.adopt\" :parent :core.strings/str-trim :bind {:string [:value \"1\"]}}]"
        _ (import! (str "target=" branch "&create=true") seed)
        branch-row (first (sp/query-entities (:base-storage *storage*)
                                             :branch {:name branch}))
        on-branch (vs/switch-branch *storage* (:id branch-row))
        ns-id (:namespace-id (first (sp/query-entities on-branch :fn {:name "adopt-seed"})))
        editor-row (sp/create-entity on-branch :fn {:id (random-uuid)
                                                    :name "adoptee"
                                                    :namespace-id ns-id})
        bundle "[{:name :adoptee :namespace \"imp.adopt\" :type {:label :text}}]"
        {:keys [json]} (import! (str "target=" branch) bundle)]
    (is (= ["adoptee"] (:adopted json)) (pr-str json))
    (let [rows (sp/query-entities on-branch :fn {:name "adoptee"})]
      (is (= 1 (count rows)) "no same-name twin")
      (is (not= (:id editor-row) (:id (first rows)))
          "the surviving row carries the deterministic id, not the random one"))))


(deftest export-import-round-trips-the-whole-graph
  ;; The migration story: GET /api/export/graph → POST /api/import/graph on
  ;; a branch. Platform defs come back skipped-owned (the boot sync owns
  ;; them); the import itself must succeed without touching them.
  (let [export (br/dispatch *router*
                            {:request-method :get
                             :uri "/api/export/graph"
                             :headers auth-headers
                             :query-string nil
                             :body nil})
        _ (is (= 200 (:status export)))
        branch (str "imp/round-" (subs (str (random-uuid)) 0 8))
        {:keys [status json]} (import! (str "target=" branch "&create=true")
                                       (str (:body export)))]
    (is (= 200 status) (pr-str (select-keys json [:reason :error])))
    (is (true? (:ok json)))
    (is (seq (:skipped-owned json))
        "the whole-graph bundle's platform defs are skipped, not rewritten")))


(deftest remote-install-mirrors-and-installs
  ;; Cross-install package pull (PACKAGE_DISTRIBUTION § 13): POST
  ;; /api/packages/install with a :source mirrors the version from the
  ;; remote registry's EDN face, then the normal install worklist
  ;; materializes + pins it locally.
  (let [row {:name "acme.rp" :version "1.0.0" :ns-root "acme.rp"
             :fns [{:name :rp-hello :namespace "acme.rp"
                    :parent :core.strings/str-trim :bind {:string [:value "hi"]}}]
             :dependencies [] :package-dependencies []
             :secrets [] :content-hash "rp-hash"}
        seen (atom [])
        stub (hk/run-server
               (fn [req]
                 (swap! seen conj (:uri req))
                 (if (= "/api/packages/acme.rp/1.0.0" (:uri req))
                   {:status 200 :headers {"Content-Type" "application/edn"}
                    :body (pr-str row)}
                   {:status 404 :body "nope"}))
               {:port 0})
        source (str "http://localhost:" (:local-port (meta stub)))]
    (try
      (let [resp (br/dispatch *router*
                              {:request-method :post
                               :uri "/api/packages/install"
                               :headers (merge auth-headers
                                               {"content-type" "application/json"})
                               :query-string nil
                               :body (json/generate-string
                                       {:name "acme.rp" :version "1.0.0"
                                        :source source})})
            json (json/parse-string (str (:body resp)) true)]
        (is (= 200 (:status resp)) (pr-str json))
        (is (true? (:ok json)) (pr-str json))
        ;; Two dials, each once: the version's EDN face, and the origin's
        ;; marketplace card for the read-only `:origin` snapshot
        ;; (docs/MARKETPLACE.md § 7) — which this remote answers 404 to, as
        ;; an older graphden would.
        (is (= {"/api/packages/acme.rp/1.0.0" 1 "/api/marketplace" 1} (frequencies @seen))
            "the version and the origin card are each fetched exactly once (idempotent mirror)")
        (testing "the mirrored row exists locally, never public"
          (let [local (first (sp/query-entities *storage* :package-version
                                                {:name "acme.rp" :version "1.0.0"}))]
            (is (some? local))
            (is (false? (:public? local)))
            (is (= "rp-hash" (:content-hash local)))
            (is (= (:fns row) (:fns local))
                "fn-def keywords survive the EDN wire")
            (is (= source (get-in local [:origin :url]))
                "the mirror remembers its origin even when the remote has no marketplace")
            (is (nil? (get-in local [:origin :rating])))))
        (testing "the version is materialized under its version-qualified ns"
          (is (seq (sp/query-entities *storage* :fn {:name "rp-hello"})))))
      (finally (stub)))))


(deftest remote-install-resolves-latest-against-the-remote-list
  ;; A non-concrete spec (latest / range) is resolved against the remote's
  ;; version list first (resolve-remote-version), then the concrete version
  ;; is mirrored + installed.
  (let [mk-row (fn [v]
                 {:name "acme.rp3" :version v :ns-root "acme.rp3"
                  :fns [{:name (keyword (str "rp3-" (str/replace v "." "-")))
                         :namespace "acme.rp3" :parent :core.strings/str-trim :bind {:string [:value v]}}]
                  :dependencies [] :package-dependencies []
                  :secrets [] :content-hash (str "h-" v)})
        seen (atom [])
        stub (hk/run-server
               (fn [req]
                 (swap! seen conj (:uri req))
                 (condp = (:uri req)
                   "/api/packages"
                   {:status 200 :headers {"Content-Type" "application/json"}
                    :body (json/generate-string
                            {:packages [{:name "acme.rp3" :version "1.0.0"}
                                        {:name "acme.rp3" :version "2.1.0"}
                                        {:name "other" :version "9.0.0"}]})}
                   "/api/packages/acme.rp3/2.1.0"
                   {:status 200 :headers {"Content-Type" "application/edn"}
                    :body (pr-str (mk-row "2.1.0"))}
                   {:status 404 :body "nope"}))
               {:port 0})
        source (str "http://localhost:" (:local-port (meta stub)))]
    (try
      (let [resp (br/dispatch *router*
                              {:request-method :post
                               :uri "/api/packages/install"
                               :headers (merge auth-headers {"content-type" "application/json"})
                               :query-string nil
                               :body (json/generate-string
                                       {:name "acme.rp3" :version "latest" :source source})})
            json (json/parse-string (str (:body resp)) true)]
        (is (= 200 (:status resp)) (pr-str json))
        (is (true? (:ok json)) (pr-str json))
        (is (some #{"/api/packages"} @seen) "the version list was consulted")
        (is (some #{"/api/packages/acme.rp3/2.1.0"} @seen) "the highest version was fetched")
        (is (some? (first (sp/query-entities *storage* :package-version
                                             {:name "acme.rp3" :version "2.1.0"})))
            "latest resolved to 2.1.0 and was mirrored")
        (is (seq (sp/query-entities *storage* :fn {:name "rp3-2-1-0"}))))
      (finally (stub)))))


(defn- run-remote
  "Execute a registry fn-def by name (the remote dials are graph
   compositions over `:http-request` now)."
  [fn-name args]
  (registry/run-named fn-name args))


(deftest remote-fetch-ssrf-guarded-in-restricted-ctx
  ;; A RESTRICTED (tenant/cloud) execution — `*allowed-effects*` bound —
  ;; must refuse a caller-supplied `source` pointing at an internal /
  ;; link-local target BEFORE dialing (SSRF + registry-token exfiltration).
  ;; The dials are `:http-request` calls, so the guard is the primitive's
  ;; own. The unrestricted platform / self-host ctx is NOT gated, so an
  ;; offline localhost hub still resolves (the whole point of push/pull).
  (testing "restricted ctx blocks a link-local source (cloud-metadata probe)"
    (binding [cr/*allowed-effects* #{:network :env}]
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #"(?i)egress"
            (run-remote "resolve-remote-version"
                        {:source "http://169.254.169.254" :pkg-name "acme.x" :spec "latest"}))
          "link-local source → :egress/blocked before any dial")))
  (testing "unrestricted ctx does NOT egress-block (self-host localhost hub)"
    (is (nil? (run-remote "resolve-remote-version"
                          {:source "http://127.0.0.1:1" :pkg-name "acme.x" :spec "latest"}))
        "loopback allowed in the unrestricted path (returns nil, not blocked)"))
  (testing "the CONCRETE-spec mirror path is guarded too"
    ;; A concrete spec passes resolve without a dial, so the mirror's own
    ;; fetch is the only dial on that path — it must still be refused.
    (binding [cr/*allowed-effects* #{:network :db :env}]
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #"(?i)egress"
            (run-remote "mirror-remote-package!"
                        {:source "http://169.254.169.254" :pkg-name "acme.x" :version "1.0.0"}))
          "concrete-spec mirror → :egress/blocked before the pinned dial")))
  (testing "unrestricted ctx does NOT block the concrete mirror path either"
    (let [r (run-remote "mirror-remote-package!"
                        {:source "http://127.0.0.1:1" :pkg-name "acme.x" :version "1.0.0"})]
      (is (= "remote-unreachable" (:error r))
          "loopback allowed unrestricted → reaches the dial, fails as data not :egress")))
  (testing "a redirect from a public remote to an internal address is refused"
    ;; The first hop resolves public (so the up-front check passes); it
    ;; answers 302 → an internal IP literal. Every hop is address-checked
    ;; at connect time, so the internal target is never dialed.
    (let [internal-hits (atom 0)
          internal (hk/run-server (fn [_]
                                    (swap! internal-hits inc)
                                    {:status 200 :body "{:name \"x\"}"})
                                  {:port 0})
          internal-url (str "http://127.0.0.1:" (:local-port (meta internal)) "/api/packages/acme.x/1.0.0")
          public (hk/run-server (fn [_] {:status 302 :headers {"Location" internal-url} :body ""})
                                {:port 0})
          real-resolve egress/resolve-public-ips]
      (try
        (with-redefs [egress/resolve-public-ips
                      (fn [host]
                        (if (= "registry.test" host)
                          [(java.net.InetAddress/getByName "127.0.0.1")]
                          (real-resolve host)))]
          (binding [cr/*allowed-effects* #{:network :db :env}]
            (is (thrown-with-msg?
                  clojure.lang.ExceptionInfo #"(?i)egress"
                  (run-remote "mirror-remote-package!"
                              {:source (str "http://registry.test:" (:local-port (meta public)))
                               :pkg-name "acme.x" :version "1.0.0"})))
            (is (zero? @internal-hits) "the internal address was never dialed")))
        (finally (public) (internal))))))


(deftest import-decodes-graphden-ref-wire-tags
  ;; Regression for the offline-epic fix (`_import-parsed` → `:parse-graph-edn`).
  ;; The exporter emits `#graphden/ref` for keywords no default EDN reader
  ;; accepts (root-ns `:/name`, version-qualified `:ns@ver/name`). With the
  ;; old `:parse-edn` (default readers) such a bundle read as nil → the whole
  ;; import 400'd "body-not-a-bundle". The wire readers must decode the tag.
  (let [branch (str "imp/wire-" (subs (str (random-uuid)) 0 8))
        bundle (str "[{:name :wt-root :namespace \"wt.demo\" :parent :core.strings/str-trim :bind {:string [:value \"hello\"]}}"
                    " {:name :wt-user :namespace \"wt.demo\" :parent :core.strings/str-upper"
                    "  :bind {:string [:ref #graphden/ref \"wt.demo/wt-root\"]}}]")
        {:keys [status json]} (import! (str "target=" branch "&create=true") bundle)]
    (is (not= "body-not-a-bundle" (:reason json))
        "the #graphden/ref bundle is parsed, not rejected as unreadable")
    (is (= 200 status) (pr-str json))
    (is (contains? (branch-fn-names branch) "wt-user")
        "the fn whose arg carries a wire-tag ref landed")
    (is (contains? (branch-fn-names branch) "wt-root"))))


(deftest imported-branch-and-prune-publish-policy-before-returning
  (binding [br-epoch/*epoch-state-override* (atom (br-epoch/epoch-state-seed))
            br-epoch/*epoch-check-ttl-ms* 0
            br/*active-router-override* (atom *router*)]
    (br-epoch/seed-watermark! *storage*)
    (let [branch (str "imp/epoch-" (random-uuid))
          both "[{:name :keep :namespace \"imp.epoch\" :parent :core.logic/const :bind {:value [:value 1]}} {:name :drop :namespace \"imp.epoch\" :parent :core.logic/const :bind {:value [:value 2]}}]"
          only-keep "[{:name :keep :namespace \"imp.epoch\" :parent :core.logic/const :bind {:value [:value 3]}}]"
          child-ctx (atom nil)]
      (doseq [[query bundle] [[(str "target=" branch "&create=true") both]
                              [(str "target=" branch "&prune=true") only-keep]]]
        (let [before (epoch/current (epoch/epoch-handle *storage*))
              response (import! query bundle)
              after (epoch/current (epoch/epoch-handle *storage*))]
          (is (= 200 (:status response)))
          (is (true? (get-in response [:json :ok])))
          (is (> after before))
          (is (= #{:applied} (epoch/classify-range *storage* before after 45000))
              "all branch/namespace/function/slot/binding writes are already published")
          (br-epoch/validate-graph-epoch! *router*)
          (is (= after (br-epoch/validated-watermark)) "no grace expiry or full heal is needed")
          (is (nil? (components/assert-current-policy! *storage*)))
          (if-let [child @child-ctx]
            (do (is (= 3 (installed/execute-branch-local child (records/fn-id "imp.epoch" :keep) {})))
                (is (thrown? Exception (installed/execute-branch-local child (records/fn-id "imp.epoch" :drop) {}))
                    "a cached descendant no longer executes the pruned closure"))
            (let [child (br-epoch/call-with-published-write!
                          *storage*
                          #(vs/create-branch! *storage* (str branch "-child")
                                              {:base-branch-id (:id (first (sp/query-entities (:base-storage *storage*)
                                                                                              :branch {:name branch})))}))
                  child (br/ctx-for *router* (:id child))]
              (reset! child-ctx child)
              (is (= 1 (installed/execute-branch-local child (records/fn-id "imp.epoch" :keep) {})))
              (is (= 2 (installed/execute-branch-local child (records/fn-id "imp.epoch" :drop) {}))))))))))


(deftest import-branch-create-does-not-certify-argument-writes-or-failed-create
  (let [create! (requiring-resolve 'graphden.packages.app.registry.impls/create-request-branch!)
        branch-name (str "imp/scoped-" (random-uuid))
        argument-epoch (atom nil)
        caller-log (atom [])]
    (binding [epoch/*request-bump-log* caller-log]
      (let [row (create! {:branch-name (delay (reset! argument-epoch (epoch/bump! *storage* :fn))
                                              branch-name) :write-policy "owner"} *ctx*)
            branch-epoch (epoch/current (epoch/epoch-handle *storage*))
            ledger (:graph-epoch-local (epoch/epoch-handle *storage*))]
        (is (= branch-name (:name row)))
        (is (= [@argument-epoch] @caller-log))
        (is (false? (:noted? (get @ledger @argument-epoch))))
        (is (true? (:noted? (get @ledger branch-epoch))))
        (is (thrown? Exception (create! {:branch-name branch-name :write-policy "owner"} *ctx*)))
        (is (false? (:noted? (get @ledger @argument-epoch)))
            "even the failed create must not drain the caller's earlier writes")))))
