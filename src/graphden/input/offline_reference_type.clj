(ns graphden.input.offline-reference-type
  "Replay a proven physical type for a stored reference."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]))


(defn- checked?
  [target trusted {:keys [reader port writer result-type route valid-type?]}]
  (let [idx (ordinary/index-target target {})
        row (get-in idx [:by-id writer])]
    (and (valid-type? idx)
         (= [reader [] [port] "ref" result-type]
            (mapv #(get row %) [:fn-id :scope-path :target-path :expression-kind :type-override-fn-id]))
         (= :checked (get-in (compile/compile-stored (view/collect-frozen route idx) route trusted)
                             [:analysis :status])))))


(defn replay
  "Annotate a single unchanged stored reference and its version only after
   proving the archived producer and checking its caller at every cut."
  [source plan {:keys [graph cuts births]} trusted
   {:keys [reader port writer result-type route matches?] :as proof}]
  (let [birth (get births reader)
        [row & more] (filter #(= writer (:id %)) (:binding source))]
    (if (and graph birth (= birth (births route)) (contains? cuts birth)
             row (empty? more) (= 1 (count (:branch source)))
             (nil? (:type-override-fn-id row))
             (every? #(matches? (graph %) (:ref-fn-id row)) (subseq cuts >= birth)))
      (let [shape [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id]
            valid? (fn [k rows]
                     (let [[r & others] (filter #(= writer (k %)) rows)]
                       (and r (empty? others) (nil? (:deleted-at r))
                            (= [reader [] [port] "ref" (:ref-fn-id row) nil] (mapv r shape)))))
            annotate (fn [k rows] (mapv #(cond-> % (= writer (k %)) (assoc :type-override-fn-id result-type)) rows))]
        (if (and (valid? :id (get-in plan [:additions :input-binding]))
                 (valid? :input-binding-id (get-in plan [:additions :input-binding-version])))
          (let [candidate (-> plan
                              (update-in [:additions :input-binding] (partial annotate :id))
                              (update-in [:additions :input-binding-version] (partial annotate :input-binding-id)))
                at (revisions/structured-target-at source candidate)]
            (try
              (if (every? #(checked? (at %) trusted proof) (subseq cuts >= birth)) candidate plan)
              (catch clojure.lang.ExceptionInfo error
                (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                  plan (throw error)))))
          plan))
      plan)))
