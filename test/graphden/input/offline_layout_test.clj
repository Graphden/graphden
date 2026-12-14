(ns graphden.input.offline-layout-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.offline-form-captures :as captures]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-origin-cells-test :as fixtures]
    [graphden.packages.records.ids :as ids]))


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
      (is (not (routes/archived-reference-read? graph root {} [] writer (assoc reader :callbacks [[:other]]))))
      (is (routes/archived-reference-read? graph (ids/fn-id "origin-cells" :inherited) {} [] writer reader))
      (is (not (routes/archived-reference-read? graph (ids/fn-id "origin-cells" :shadowed) {} [] writer reader))))))


(deftest keep-reference-groups-atomic
  (let [owner (random-uuid)
        slots (mapv #(hash-map :id (random-uuid) :name %) ["branches" "fn-id"])
        writers (mapv #(hash-map :fn-id owner :id (random-uuid) :slot-id (:id %) :ref-fn-id (random-uuid)) slots)
        source {:binding writers :slot slots}
        names (set (map :name slots))
        plan {:exceptions (mapv #(hash-map :code :cross-reference-input :id (:id %)) writers)}
        partial-plan (update plan :exceptions pop)
        complete (assoc plan :exceptions [])
        attempt (fn [original resolved]
                  (with-redefs-fn {#'captures/replay-claims (constantly resolved)}
                    #(captures/replay-reference-group source original nil nil owner names)))]
    (is (identical? plan (attempt plan partial-plan)))
    (is (identical? partial-plan (attempt partial-plan complete)))
    (is (identical? complete (attempt plan complete)))
    (is (identical? complete (attempt complete plan)))))
