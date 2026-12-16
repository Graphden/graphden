(ns graphden.input.offline-marketplace-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-marketplace :as market]
    [graphden.input.source-env-routes :as routes]))


(deftest package-captures-must-reach-the-same-physical-input
  (let [[reader callback alias field other] (repeatedly 5 random-uuid)
        links {reader callback callback alias alias field}]
    (is (#'market/connected? links reader field))
    (is (not (#'market/connected? links reader other)))
    (is (not (#'market/connected? (assoc links alias reader) reader field)))
    (is (not (#'market/connected? (dissoc links callback) reader field)))))


(deftest the-name-must-reach-the-same-reader-for-nil-and-omission
  (let [reader {:name :pkg-name :slot-id (random-uuid)}
        owner (random-uuid)
        trace (fn [_ _ params]
                {:complete? true
                 :reads [{:reader reader
                          :origin (if (contains? params :pkg-name)
                                    {:kind :supplied :input-key :pkg-name :value (:pkg-name params)}
                                    {:kind :absent})}]})]
    (with-redefs [routes/origin-cell-index trace]
      (is (= #{reader} (#'market/package-reads {} owner))))
    (with-redefs [routes/origin-cell-index (fn [g i params] (trace g i (if (:pkg-name params) params {})))]
      (is (thrown? clojure.lang.ExceptionInfo (#'market/package-reads {} owner))))))
