(ns ^:integration graphden.packages.web.response-cache-test
  "Exercise the installed response-cache wrapper across separate requests.
   Its reader and writer must share one cell within a compiled application."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.test-infra.exec-harness :as eh]))


(use-fixtures :once
  (setup/create-container-fixture)
  (eh/exec-fixture (str (ns-name *ns*))))


(defn- cached-handler
  [calls control]
  (let [wrap (eh/prepare-stock "response-cache-wrap")
        handler (fn [_]
                  {:status 200 :headers {"Cache-Control" control}
                   :body (str "response-" (swap! calls inc))})]
    (fn [uri]
      (wrap {:request {:request-method :get :uri uri} :base-handler handler}))))


(deftest immutable-response-is-reused-across-requests
  (let [calls (atom 0)
        serve (cached-handler calls "public, max-age=31536000, immutable")
        first-response (serve "/asset.js")]
    (is (= 200 (:status first-response)))
    (is (= first-response (serve "/asset.js")))
    (is (= 1 @calls))
    (serve "/other.js")
    (is (= 2 @calls))))


(deftest mutable-response-is-never-reused
  (let [calls (atom 0)
        serve (cached-handler calls "no-cache")]
    (is (= 200 (:status (serve "/page"))))
    (is (= 200 (:status (serve "/page"))))
    (is (= 2 @calls))))


(deftest capacity-eviction-keeps-the-cell-bounded
  (let [calls (atom 0)
        serve (cached-handler calls "immutable")]
    (serve "/first")
    (dotimes [i 63] (serve (str "/asset-" i)))
    (serve "/first")
    (is (= 64 @calls))
    (serve "/overflow")
    (serve "/first")
    (is (= 66 @calls))))


(deftest response-immutable?-reads-the-cache-control-header
  ;; Graph composition (`:re-find?` over `:header-get`), formerly a base-fn.
  (let [immutable? (eh/prepare-stock "response-immutable?")
        run (fn [headers]
              (immutable?
                {:response {:status 200 :headers headers :body ""}}))]
    (is (true? (run {"Cache-Control" "public, max-age=31536000, immutable"})))
    (is (true? (run {"cache-control" "immutable"})) "the Ring lower-case spelling")
    (is (false? (run {"Cache-Control" "no-cache"})))
    (is (false? (run {"Cache-Control" "immutablefoo"})) "a whole word only")
    (is (false? (run {})) "no header → false")))
