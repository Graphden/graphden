(ns graphden.input.offline-layout-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-origin-cells-test :as fixtures]))


(deftest archived-reader-requires-the-actual-allocation-frame
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [{:keys [graph root]} (fixtures/original)
          reads (:reads (routes/origin-cell-index graph root))
          {:keys [origin reader]} (first (filter #(= [:writer :ref :deferred]
                                                     (mapv (:origin %) [:kind :writer-kind :transport])) reads))
          writer (get-in graph [:binding-by-fn-slot [root (:slot-id origin)]])]
      (is (some? writer))
      (is (routes/archived-reference-read? graph root {} [] writer reader))
      (is (not (routes/archived-reference-read? graph root {} [] (assoc writer :id (random-uuid)) reader)))
      (is (not (routes/archived-reference-read? graph root {} [(random-uuid)] writer reader)))
      (is (not (routes/archived-reference-read? graph root {} [] writer (assoc reader :callbacks [[:other]])))))))
