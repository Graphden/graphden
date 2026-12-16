(ns graphden.input.offline-usage-rollups-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-usage-rollups :as rollups]
    [graphden.versioning.storage.input :as inputs]))


(deftest retargeting-preserves-the-writer-and-diagnostic-identity
  (let [[writer owner source target other] (repeatedly 5 random-uuid)
        row {:id writer :fn-id owner :target-path [source] :scope-path [] :value-present true :value false}
        before {:by-id {writer row}}
        changed (assoc row :target-path [target])
        verify #(#'rollups/verify-retargeted! before {:by-id {writer %}} #{writer} target)
        unrelated [{:code :rename-projection-required :id writer} {:code :cross-reference-input :id other}]]
    (with-redefs [inputs/validate-row! (fn [idx e] (is (= changed e (get-in idx [:bindings writer]))))]
      (verify changed)
      (is (thrown? clojure.lang.ExceptionInfo (verify (assoc changed :value nil))))
      (is (thrown? clojure.lang.ExceptionInfo (verify (assoc changed :fn-id other)))))
    (is (= unrelated (:exceptions (#'rollups/close-writers
                                   {:exceptions (conj unrelated {:code :cross-reference-input :id writer})}
                                   #{writer}))))))
