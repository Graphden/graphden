(ns ^:integration graphden.packages.app.asset-override-test
  "UI Step 1 — the asset-override tier: `:read-resource-overridable`
   shadows classpath frontend assets with per-branch
   `:resource-override` rows, bundles build through it, and
   `:frontend-hash-effective` folds the overrides into every asset
   URL's `?v=` so the browser's immutable cache steps aside."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as pth]
    [graphden.test-infra.graph-harness :as gh]
    [graphden.test-infra.installed-stock :as installed]))


(def ^:dynamic *container* nil)


(use-fixtures :once
  setup/ensure-build-hashes-fixture
  (pth/create-container-fixture #'*container*)
  (gh/graph-fixture (str (ns-name *ns*))))


(def ^:private css-path "packages/app/editor/components.css")


(defn- asset-content
  [path]
  (let [{:keys [ctx all-name->id]} gh/*graph*]
    (installed/execute-repeated ctx (:read-resource-overridable all-name->id)
                                {:asset-path 3} {:asset-path path})))


(defn- asset-request
  [route path handler method {:keys [request]}]
  (gh/dispatch route path handler (assoc request :uri (str "/api" path) :request-method method)))


(deftest override-shadows-classpath-and-rolls-the-hash-test
  (let [storage (:storage gh/*graph*)
        baseline (asset-content css-path)
        hash0 (gh/exec-name :frontend-hash-effective {})]
    (testing "without an override, the classpath baseline is served"
      (testing "…and a multi-path bundle is exactly the files joined by a blank line"
        ;; `:concat-resources-overridable` is the `:concat-resources` child
        ;; that binds `:reader`; the bytes (and so the `?v=` content) must be
        ;; the plain classpath join.
        (let [paths (gh/exec-name :_editor-script-paths {})]
          (is (< 1 (count paths)))
          (is (= (str/join "\n\n" (map #(slurp (io/resource %)) paths))
                 (gh/exec-name :_script-raw {})))))
      (is (= (gh/exec-name :build-hash-frontend-short {}) hash0)
          "no override rows → the asset URLs carry the baked hash")
      (is (string? baseline))
      (is (str/includes? baseline "--gd-"))
      (is (= 12 (count hash0)) "effective hash = the baked short hash"))

    (testing "an override row shadows the classpath content"
      (sp/create-entity storage :resource-override
                        {:path css-path
                         :content "/* overridden */ .card{border:0}"})
      (is (= "/* overridden */ .card{border:0}"
             (asset-content css-path))))

    (testing "the bundle chain picks the override up"
      (let [css (gh/exec-name :_graphden-components-css {})]
        (is (str/includes? (str css) "/* overridden */"))))

    (testing "the effective hash rolled — asset URLs will re-fetch"
      (let [hash1 (gh/exec-name :frontend-hash-effective {})]
        (is (= 12 (count hash1)))
        (is (not= hash0 hash1))))

    (testing "an unrelated path still reads its classpath baseline"
      (is (str/includes?
            (str (asset-content "packages/app/editor/editor-styles.css"))
            "arg-value-edit")))

    (testing "deleting the override restores the baseline AND the hash"
      (let [row (first (sp/query-entities storage :resource-override
                                          {:path css-path}))]
        (sp/delete-entity storage :resource-override (:id row)))
      (is (= baseline (asset-content css-path)))
      (is (= hash0 (gh/exec-name :frontend-hash-effective {}))))))


(def ^:private form-headers
  {"content-type" "application/x-www-form-urlencoded"})


(deftest assets-panel-handlers-test
  (let [storage (:storage gh/*graph*)
        panel0 (:body (asset-request :partial-assets-panel "/partials/assets-panel" :_partial-assets-panel-handler :get {}))]
    (testing "the panel lists bundle files, all baseline"
      (is (str/includes? panel0 "data-assets-panel"))
      (is (str/includes? panel0 css-path))
      (is (str/includes? panel0 "packages/app/editor/editor-sidebar.js"))
      (is (not (str/includes? panel0 "gd-asset-chip-override"))))

    (testing "the edit partial prefills the classpath baseline, no revert offered"
      (let [resp (asset-request :partial-asset-edit "/partials/asset-edit" :_partial-asset-edit-handler :get
                                {:request {:query-string (str "path=" css-path)}})]
        (is (= 200 (:status resp)))
        (is (str/includes? (:body resp) "--gd-"))
        (is (str/includes? (:body resp) "/api/assets/save"))
        (is (not (str/includes? (:body resp) "gd-asset-revert-btn")))))

    (testing "save upserts an override; the refreshed panel shows it"
      (let [resp (asset-request :api-assets-save "/assets/save" :_asave-handler :post
                                {:request {:request-method :post
                                           :headers form-headers
                                           :body (str "path=" css-path
                                                      "&content=%2F*+panel+*%2F")}})]
        (is (= 200 (:status resp)))
        (is (str/includes? (:body resp) "gd-asset-chip-override")))
      (is (= "/* panel */"
             (asset-content css-path))))

    (testing "a second save updates in place — no duplicate row"
      (asset-request :api-assets-save "/assets/save" :_asave-handler :post
                     {:request {:request-method :post
                                :headers form-headers
                                :body (str "path=" css-path "&content=v2")}})
      (is (= "v2" (asset-content css-path)))
      (is (= 1 (count (sp/query-entities storage :resource-override
                                         {:path css-path})))))

    (testing "the edit partial now prefills the override and offers revert"
      (let [resp (asset-request :partial-asset-edit "/partials/asset-edit" :_partial-asset-edit-handler :get
                                {:request {:query-string (str "path=" css-path)}})]
        (is (str/includes? (:body resp) "v2"))
        (is (str/includes? (:body resp) "gd-asset-revert-btn"))))

    (testing "an orphan override (unknown path) still surfaces in the panel"
      (sp/create-entity storage :resource-override
                        {:path "no/such/file.css" :content "x"})
      (is (str/includes? (:body (asset-request :partial-assets-panel "/partials/assets-panel" :_partial-assets-panel-handler :get {}))
                         "no/such/file.css"))
      (let [row (first (sp/query-entities storage :resource-override
                                          {:path "no/such/file.css"}))]
        (sp/delete-entity storage :resource-override (:id row))))

    (testing "revert drops the override; the panel returns to baseline"
      (let [resp (asset-request :api-assets-revert "/assets/revert" :_arev-handler :delete
                                {:request {:query-string (str "path=" css-path)}})]
        (is (= 200 (:status resp)))
        (is (not (str/includes? (:body resp) "gd-asset-chip-override"))))
      (is (str/includes?
            (str (asset-content css-path))
            "--gd-")))

    (testing "the baseline endpoint serves the SHIPPED body even while overridden"
      (asset-request :api-assets-save "/assets/save" :_asave-handler :post
                     {:request {:request-method :post
                                :headers form-headers
                                :body (str "path=" css-path "&content=zz")}})
      (let [resp (asset-request :api-assets-baseline "/assets/baseline" :_abase-handler :get
                                {:request {:query-string (str "path=" css-path)}})]
        (is (= 200 (:status resp)))
        (is (str/includes? (:body resp) "--gd-") "baseline, not the override"))
      (asset-request :api-assets-revert "/assets/revert" :_arev-handler :delete
                     {:request {:query-string (str "path=" css-path)}}))

    (testing "a body without a path is a no-op, not a blank-path row"
      (let [resp (asset-request :api-assets-save "/assets/save" :_asave-handler :post
                                {:request {:request-method :post
                                           :headers form-headers
                                           :body "content=zzz"}})]
        (is (= 200 (:status resp))))
      (is (= [] (sp/query-entities storage :resource-override {}))))))


(deftest classpath-read-is-allowlisted-test
  ;; The baseline endpoint and the edit prefill must NOT turn `?path=`
  ;; into an arbitrary classpath read — an unknown path returns "", never
  ;; the resource, so an authenticated (in cloud: tenant) principal can't
  ;; slurp private source off the classpath.
  (let [traversal "graphden/tenancy/storage.clj"]
    (testing "baseline endpoint refuses an unknown path"
      (let [resp (asset-request :api-assets-baseline "/assets/baseline" :_abase-handler :get
                                {:request {:query-string (str "path=" traversal)}})]
        (is (= 200 (:status resp)))
        (is (= "" (:body resp)) "unknown path yields empty, not the file")))
    (testing "baseline endpoint still serves a KNOWN bundle path"
      (let [resp (asset-request :api-assets-baseline "/assets/baseline" :_abase-handler :get
                                {:request {:query-string (str "path=" css-path)}})]
        (is (str/includes? (:body resp) "--gd-"))))
    (testing "the edit prefill refuses an unknown path (empty textarea, not the file)"
      (let [resp (asset-request :partial-asset-edit "/partials/asset-edit" :_partial-asset-edit-handler :get
                                {:request {:query-string (str "path=" traversal)}})]
        (is (= 200 (:status resp)))
        (is (not (str/includes? (:body resp) "graphden.tenancy"))
            "no private source leaked into the editor")))))


(deftest path-rename-collision-rejected-test
  ;; The storage-layer update arm (`path-write?` in versioning/storage/core)
  ;; guards a path RE-POINT even though the panel only edits :content today
  ;; — pin it so the guard doesn't rot into a silent no-op if a future
  ;; surface exposes path renames.
  (let [storage (:storage gh/*graph*)
        a (sp/create-entity storage :resource-override
                            {:path "packages/app/editor/editor-styles.css" :content "a"})
        _ (sp/create-entity storage :resource-override
                            {:path "packages/app/editor/components.css" :content "b"})]
    (testing "renaming one override onto another's path is rejected"
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #"already exists"
            (sp/update-entity storage :resource-override (:id a)
                              {:path "packages/app/editor/components.css"}))))
    (sp/delete-entity storage :resource-override (:id a))
    (doseq [row (sp/query-entities storage :resource-override
                                   {:path "packages/app/editor/components.css"})]
      (sp/delete-entity storage :resource-override (:id row)))))
