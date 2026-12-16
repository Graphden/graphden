(ns graphden.input.offline-rendered-values-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-rendered-values :as rendered]
    [graphden.packages.records.ids :as ids]))


(deftest guarded-type-read-retains-its-nested-scope
  (let [call @#'rendered/type-call
        private-id @#'rendered/private-id
        reader (random-uuid)
        source (random-uuid)
        owner (random-uuid)
        marker (random-uuid)
        input [{:id call :expression-kind "ref" :fn-id owner :ref-fn-id source :scope-path []}
               {:id reader :expression-kind "projection" :fn-id owner :scope-path [call marker]
                :projection-scope-path [call]}
               {:id marker :fn-id owner :scope-path [] :expression-kind nil}]
        [_ guard relay read annotation] (mapv second (#'rendered/copied-bindings input))]
    (is (= (ids/fn-id "core.logic" :assert-some) (:ref-fn-id guard)))
    (is (= source (:ref-fn-id relay)))
    (is (= [(private-id call)] (:scope-path relay)))
    (is (= [(:id guard) (:id relay) (private-id marker)] (:scope-path read)))
    (is (= [(:id guard) (:id relay)] (:projection-scope-path read)))
    (is (nil? (:expression-kind annotation)))))


(deftest a-receipt-alone-cannot-authorize-parent-changes
  (is (nil? (rendered/verified-parents {} {})))
  (is (thrown? clojure.lang.ExceptionInfo
        (rendered/verified-parents {} {:mapping {:rendered-values [(random-uuid)]}}))))
