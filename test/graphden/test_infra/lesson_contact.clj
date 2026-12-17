(ns graphden.test-infra.lesson-contact
  "Operator pin for the optional lesson on independent contact records."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.lesson-pins :as pins]))


(def root (ids/fn-id "lesson-contact.structured-input" :lesson-contact-route))


(def admission (pins/admission root))
