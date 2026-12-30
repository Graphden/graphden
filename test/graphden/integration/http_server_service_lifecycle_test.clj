(ns ^:integration graphden.integration.http-server-service-lifecycle-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.structured-run :as run]
    [graphden.packages.records :as records]
    [graphden.test-infra.golden-app :as golden]
    [graphden.test-infra.service :as service]))


(use-fixtures :once (golden/fixture (ns-name *ns*) ["core" "web"]))


(defn- listening?
  [port]
  (try
    (with-open [_ (java.net.Socket. "127.0.0.1" (int port))] true)
    (catch java.net.ConnectException _ false)))


(deftest ^:slow http-server-service-lifecycle-through-reconciler-test
  (let [port (with-open [socket (java.net.ServerSocket. 0)] (java.net.ServerSocket/.getLocalPort socket))]
    (is (contains? (run/service-blocking-free-args (:ctx golden/*bootstrap*) (records/fn-id "web.http" :http-server)) :port))
    (service/exercise!
      [{:name :ready-response :parent :json-ok-response :bind {:body [:value "{\"ready\":true}"]}}
       {:name :ready-handler :parent :encode-stringify-wrap :bind {:base-handler [:ref :ready-response]}}
       {:name :listener :parent :http-server :bind {:handler [:ref :ready-handler] :port [:value port]}}]
      :listener
      (fn [_] (is (= "{\"ready\":true}" (slurp (str "http://127.0.0.1:" port "/")))))
      #(is (service/await-condition 3000 (fn [] (not (listening? port))))))))
