(ns graphden.input.source-callback-cells-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.analysis :as analysis]
    [graphden.input.source-callback-cells :as cells]
    [graphden.packages.records.ids :as ids]))


(deftest a-records-function-valued-field-is-not-a-native-callback-port
  (let [owner (random-uuid)
        field (ids/slot-id owner :handler)
        call {:id (random-uuid) :fn-id owner :expression-kind "ref" :scope-path [] :target-path [field]}
        callable [:fn {:request :any} :any :any :unknown]
        implementation {:base-fn-id owner :argument-paths {:handler [field]}
                        :root-entry {:fn-id owner :args {:handler callable} :return {:handler callable}}}
        calls (atom 0)]
    (with-redefs [analysis/analyze-effective-input (fn [& _] (swap! calls inc) (throw (AssertionError. "Not a native callback")))]
      (doseq [extra [{} {:record-constructor? true} {:generated-list {:owner-id owner}}]]
        (let [frozen {:context {:bindings {(:id call) call}} :options {:implementations {owner (merge implementation extra)}}}]
          (is (= frozen (cells/install frozen {} {})))))
      (is (zero? @calls)))))
