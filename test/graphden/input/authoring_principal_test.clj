(ns graphden.input.authoring-principal-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.auth.provider :as auth]
    [graphden.input.authoring-principal :as principal]))


(deftest standalone-authoring-uses-the-request-principal
  (let [provider (auth/single-token-provider "structured-authoring-test")
        ctx {:auth-provider provider :base-fns {}}
        request {:headers {"authorization" "Bearer structured-authoring-test"}}
        read-principal #(principal/with-standalone-request %1 %2 principal/current)]
    (is (true? (:authenticated? (read-principal ctx request))))
    (is (false? (:authenticated? (read-principal ctx {:headers {}}))))
    (is (nil? (read-principal {} request)))
    (is (nil? (principal/current)))))
