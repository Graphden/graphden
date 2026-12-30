(ns graphden.http-host.handler-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.http-host.core :as host]))


(deftest prepared-handler-uses-only-its-public-request-input
  (let [request {:uri "/example" :request-method :get}]
    (doseq [[args expected] [[{} {}] [{:request :any} {:request request}]]]
      (let [invoke (with-meta (fn [inputs ctx]
                                (is (not (contains? (:allowed-effects ctx) :process)))
                                inputs)
                     {::runtime/named-input-arguments (vec (keys args))})
            serve (#'host/request-handler {} (random-uuid) {:args args :invoke invoke})]
        (is (= expected (serve request)))))))
