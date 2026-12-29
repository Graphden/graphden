(ns ^:integration graphden.packages.app.tour-route-test
  "`GET /api/tour` end-to-end against the golden DB: the payload the
   editor's tour and catalogue read, with the text base resolved at
   request time (`GRAPHDEN_TUTORIAL_BASE`, else the script's default)."
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.system.deploy-config :as deploy-config]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.seams :as ts]))


(use-fixtures :once ts/isolated-seams-fixture (ga/fixture (ns-name *ns*)))


(deftest the-tour-payload-carries-a-resolved-text-base
  ;; The env override composes `:env` → `:coalesce` → `:assoc-in` over the
  ;; script; an unbound OPTIONAL slot anywhere in that chain (get-in's
  ;; :default, once) surfaces as a free arg of the route and every tour
  ;; walk 500s on the first fetch. Executing the handler is the check.
  (let [resp (ga/exec-route :api-tour "/tour" :tour-lessons-handler {:uri "/api/tour" :request-method :get})
        body (json/parse-string (:body resp) true)]
    (is (= 200 (:status resp)))
    (testing "the script's default when the environment does not override"
      (is (= "https://graphden.dev/tutorial/" (get-in body [:text :base]))))
    (testing "every row still points at its written lesson"
      (is (seq (:lessons body)))
      (is (every? #(and (:id %) (:slug %) (:reads %)) (:lessons body))))
    (testing "the public catalogue retains the slot lessons and omits the staged structured Run lesson"
      (let [slugs (into #{} (map :slug) (:lessons body))]
        (is (contains? slugs "free-arguments"))
        (is (contains? slugs "executing-a-fn"))
        (is (not (contains? slugs "structured-input")))))))


(deftest the-deployment-setting-overrides-the-text-base
  ;; Installs the deploy snapshot for the length of the test — this
  ;; namespace's copy (`test-infra.seams`). `GRAPHDEN_TUTORIAL_BASE` is read through
  ;; `:deploy-config`, not `:env`: a tenant request on the cloud runs
  ;; under the effect gate, which excludes `:env`.
  (try
    (deploy-config/install! {:tutorial-base "https://example.test/ru/tutorial/"})
    (let [resp (ga/exec-route :api-tour "/tour" :tour-lessons-handler {:uri "/api/tour" :request-method :get})
          body (json/parse-string (:body resp) true)]
      (is (= 200 (:status resp)))
      (is (= "https://example.test/ru/tutorial/" (get-in body [:text :base]))))
    (finally (deploy-config/clear!))))
