(ns graphden.test-infra.shared-container-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.shared-container :as shared]))


(deftest container-stop-is-bounded-after-all-tests-pass
  (let [stop! @#'shared/run-bounded-cleanup!
        interrupted (promise)]
    (is (nil? (stop! (constantly nil) 1000)))
    (is (thrown-with-msg? IllegalStateException #"stop failed"
          (stop! #(throw (IllegalStateException. "stop failed")) 1000)))
    (is (= :graphden.test-infra.shared-container/timeout
           (stop! #(try
                     (Thread/sleep 60000)
                     (catch InterruptedException _
                       (deliver interrupted true)))
                  100)))
    (is (true? (deref interrupted 1000 false))
        "a timed-out Docker stop is interrupted and cannot hold the JVM open")))


(deftest fixture-pools-close-on-failure-without-closing-the-outer-storage
  (let [closed (atom [])
        storage (fn [id]
                  (reify sp/Storage
                    (initialize [_ _])

                    (close [_] (swap! closed conj id))))]
    (shared/with-storage-cleanup
      (fn []
        (shared/register-storage! (storage :outer))
        (is (thrown-with-msg? Exception #"test failure"
              (shared/with-storage-cleanup
                (fn []
                  (let [inner (storage :inner)]
                    (shared/register-storage! inner)
                    (shared/register-storage! inner))
                  (throw (Exception. "test failure"))))))
        (is (= [:inner] @closed))))
    (is (= [:inner :outer] @closed))))
