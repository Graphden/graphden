(ns graphden.test-infra.lesson-profile
  "Operator pin for the optional structured profile fixture."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.lesson-pins :as pins]))


(def root (ids/fn-id "lessons.structured-input" :lesson-profile))


(def admission (pins/admission root))
