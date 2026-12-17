(ns graphden.test-infra.lesson-optional
  "Operator pin for the nullable text lesson."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.lesson-pins :as pins]))


(def root (ids/fn-id "optionalinput.structured" :optional-label))


(def admission (pins/admission root))
