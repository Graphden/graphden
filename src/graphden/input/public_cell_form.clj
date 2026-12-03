(ns graphden.input.public-cell-form
  "Ordinary optional-value expression shared by the source emitter and reader."
  (:require
    [graphden.packages.records.ids :as ids]))


(def expression
  [:ref {:parent :core.collections/get
         :input {:raw {:type :any :required false}}
         :bind {:coll [:value {}] :key [:value nil] :default [:project [:raw]]}}])


(defn field-name
  [owner field]
  (keyword (str "_public_value_" (ids/slot-id owner field))))
