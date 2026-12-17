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
        [_ guard relay input-read annotation] (mapv second (#'rendered/copied-bindings input))]
    (is (= (ids/fn-id "core.logic" :assert-some) (:ref-fn-id guard)))
    (is (= source (:ref-fn-id relay)))
    (is (= [(private-id call)] (:scope-path relay)))
    (is (= [(:id guard) (:id relay) (private-id marker)] (:scope-path input-read)))
    (is (= [(:id guard) (:id relay)] (:projection-scope-path input-read)))
    (is (nil? (:expression-kind annotation)))))


(deftest a-receipt-alone-cannot-authorize-parent-changes
  (is (nil? (rendered/verified-parents {} {})))
  (is (thrown? clojure.lang.ExceptionInfo
        (rendered/verified-parents {} {:mapping {:rendered-values [(random-uuid)]}}))))


(deftest boot-local-namespace-ids-do-not-change-the-guarded-program
  (let [[app tests owner] (repeatedly 3 random-uuid)
        fingerprint (fn [id root name value]
                      (#'rendered/program-fingerprint
                        {:ns [{:id app :name root} {:id id :name name :parent-id app}]}
                        {:fn [{:id owner :namespace-id id}] :binding [{:fn-id owner :value value}]}))
        expected (fingerprint tests "app" "tests" [1 2])]
    (is (= expected (fingerprint (random-uuid) "app" "tests" [1 2])))
    (is (not= expected (fingerprint tests "other" "tests" [1 2])))
    (is (not= expected (fingerprint tests "app" "reprs" [1 2])))
    (is (not= expected (fingerprint tests "app" "tests" [1 nil])))))
