(ns ^:serial graphden.input.scoped-record-lookup-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-read-checks :as reads]))


(deftest subtype-proof-requires-a-frozen-validatable-consumer
  (is (reads/validated-subtype? {:label :any} [:map :keyword :any]))
  (doseq [[actual expected] [[:any :uuid] [[:list :any] [:list :uuid]]
                             ['a :text] [:text 'a] [[:fn {:value :text} :text] [:fn {:value :text} :text]]]]
    (is (not (reads/validated-subtype? actual expected)))))
