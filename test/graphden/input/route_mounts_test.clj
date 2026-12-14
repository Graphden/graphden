(ns graphden.input.route-mounts-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.route-mounts :as mounts]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(defn- checked-handler
  [owner target parameters]
  (let [scope [(random-uuid)]
        port (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)
        address [[owner scope] [port]]]
    {:fn-id owner
     :closures {address {:raw-envelope-parameters parameters}}
     :scopes {scope {:bindings {address {:reference {:mode :graph-callable}
                                         :expression {:fn-id target}}}}}}))


(deftest mounted-handler-uses-the-checked-envelope-and-the-branch-backend
  (doseq [parameters [[:storage-query :request] [:storage-query :fn-id :request] [:default :request]]]
    (let [owner (random-uuid)
          target (random-uuid)
          analysis (checked-handler owner target parameters)
          handler (with-meta identity #:graphden.executor{:fn-id target :lambda-params parameters})
          backend (constantly :branch)
          middleware (Object.)
          application-request {:request-method :post :uri "/run" :body "original"}
          method-request (assoc application-request :body "changed" :storage-query :untrusted
                                :fn-id (random-uuid) :default :untrusted)
          original ["/run" {"POST" {"handler" handler} "middleware" middleware}]]
      (with-redefs [owned/owned-fn-id? #{owner target}]
        (let [abi (#'mounts/method-handler-abi analysis)
              [path methods] (#'mounts/attach-method-envelope owner abi backend original)
              mounted (get-in methods ["POST" "handler"])]
          (is (= [target parameters] abi))
          (is (= "/run" path))
          (is (identical? middleware (get methods "middleware")))
          (is (= (meta handler) (meta mounted)))
          (is (thrown? clojure.lang.ExceptionInfo (mounted method-request)))
          (with-bindings {#'mounts/*application-request* application-request}
            (is (= (cond-> {:request application-request}
                     (some #{:storage-query} parameters) (assoc :storage-query backend))
                   (mounted method-request))))
          (is (= {:request :direct} (handler {:request :direct}))))))))


(deftest only-an-authenticated-method-handler-can-consume-the-branch-envelope
  (let [owner (random-uuid)
        target (random-uuid)
        analysis (checked-handler owner target [:storage-query :request])
        request-handler (with-meta identity #:graphden.executor{:fn-id target :lambda-params [:request]})
        map-handler (with-meta identity #:graphden.executor{:fn-id target :lambda-params [:storage-query :request]})]
    (with-redefs [owned/owned-fn-id? #{owner}]
      (is (nil? (#'mounts/method-handler-abi analysis))))
    (with-redefs [owned/owned-fn-id? #{target}]
      (is (nil? (#'mounts/method-handler-abi analysis))))
    (with-redefs [owned/owned-fn-id? #{owner target}]
      (let [abi (#'mounts/method-handler-abi analysis)]
        (is (nil? (#'mounts/method-handler-abi (assoc analysis :closures {}))))
        (is (thrown? clojure.lang.ExceptionInfo
              (#'mounts/attach-method-envelope owner abi identity ["/run" {:post {:handler request-handler}}])))
        (is (thrown? clojure.lang.ExceptionInfo
              (#'mounts/attach-method-envelope owner abi identity
                                               ["/run" {:post {:handler map-handler} :get {:handler map-handler}}])))))))
