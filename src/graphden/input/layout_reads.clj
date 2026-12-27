(ns graphden.input.layout-reads
  "Keep the complete closed result domain on the direct layout pipeline.
   Parsing and upstream errors can pass through several guarded stages."
  (:require
    [graphden.packages.records.ids :as ids]))


(def ^:private layout (partial ids/fn-id "app.layout"))
(def ^:private compute (layout :_compute-layout))
(def ^:private error-shape {:ok :bool :error :text})
(def ^:private request {:root-id :uuid :expansions [:map :text :any]})
(def ^:private elements {:nodes [:list :jsonb] :edges [:list :jsonb]})
(def parsed [:union error-shape request])


(def ^:private stages
  {compute #{[:invoke [:union {:nodes [:list :any]} error-shape request]]
             [:invoke [:union elements error-shape request]]
             [:read [:union elements error-shape request]]}
   (layout :_layout-elements-with-reprs) #{[:invoke [:union elements error-shape request]]}
   (layout :_layout-elements-with-strips) #{[:invoke [:union elements error-shape request]]}
   (layout :_layout-build-elements) #{[:read parsed] [:invoke [:union elements error-shape]]}
   (ids/fn-id "core.logic" :const) #{[:read parsed]}})


(defn read-type
  [analysis expressions scopes [scope :as address] expected]
  (when (= compute (:fn-id analysis))
    (let [{:keys [op type]} (expressions address)
          id (get-in scopes [scope :target-id])]
      (when (and (= expected type)
                 (= id (get-in analysis [:scopes (second scope) :fn-id]))
                 (contains? (stages id) [op expected]))
        expected))))
