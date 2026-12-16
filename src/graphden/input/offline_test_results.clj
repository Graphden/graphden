(ns graphden.input.offline-test-results
  "Retain the selected test runner's result vector at the inspector's first read."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private route (ids/fn-id "app.routes" :partial-inspector-test-run))
(def ^:private reader (ids/fn-id "app.editor" :_insp-test-run-result-row))
(def ^:private applied (ids/fn-id "app.editor" :_insp-test-run-applied))
(def ^:private tests (partial ids/fn-id "app.test-api"))
(def ^:private collection (partial ids/fn-id "core.collections"))
(def ^:private port (ids/slot-id (collection :first) :coll))
(def ^:private writer (ids/binding-id reader port))
(def ^:private element (ids/fn-id "core.refinements" :keyword-map))
(def ^:private result-list (migration/derived-id :archived-list-return element))


(defn- same-results?
  [graph]
  (let [binding (fn [id op field] (get-in graph [:binding-by-fn-slot [id (ids/slot-id (collection op) field)]]))
        parent (fn [id] (get-in graph [:fn-map id :parent-ids]))
        getter (:ref-fn-id (binding reader :first :coll))
        summary (tests :_tests-run-apply)
        values (binding summary :zipmap :vals)
        items (get-in graph [:items-by-binding (:id values)])]
    (and (= [(collection :first)] (parent reader))
         (= [(collection :get)] (parent getter))
         (= applied (:ref-fn-id (binding getter :get :coll)))
         (= :results (:value (binding getter :get :key)))
         (= [] (:value (binding getter :get :default)))
         (= [summary] (parent applied))
         (= [(collection :zipmap)] (parent summary))
         (= [:total :passed :failed :other :results] (:value (binding summary :zipmap :keys)))
         (= [0 1 2 3 4] (mapv :position items))
         (= (tests :_tests-results) (:ref-fn-id (last items)))
         (= [(tests :_tests-execute-selected)] (parent (tests :_tests-results))))))


(defn- checked?
  [target trusted]
  (let [idx (ordinary/index-target target {})
        row (get-in idx [:by-id writer])]
    (and (= element (get-in idx [:fns result-list :element-fn-id]))
         (= [reader [] [port] "ref" result-list]
            (mapv row [:fn-id :scope-path :target-path :expression-kind :type-override-fn-id]))
         (= :checked (get-in (compile/compile-stored (view/collect-frozen route idx) route trusted)
                             [:analysis :status])))))


(defn replay
  "Narrow only the list read from :results, never the counts in the same map."
  [source plan {:keys [graph cuts births]} trusted]
  (let [birth (get births reader)
        signature (get-in trusted [(tests :_tests-execute-selected) :signature])
        [row & more] (filter #(= writer (:id %)) (:binding source))]
    (if (and graph birth (= birth (births route)) (contains? cuts birth)
             row (empty? more) (= 1 (count (:branch source)))
             (= [:list [:map :keyword :any]] (:return signature))
             (nil? (:type-override-fn-id row))
             (every? #(same-results? (graph %)) (subseq cuts >= birth)))
      (let [shape [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id]
            valid? (fn [k rows]
                     (let [[r & others] (filter #(= writer (k %)) rows)]
                       (and r (empty? others) (nil? (:deleted-at r))
                            (= [reader [] [port] "ref" (:ref-fn-id row) nil] (mapv r shape)))))
            annotate (fn [k rows] (mapv #(cond-> % (= writer (k %)) (assoc :type-override-fn-id result-list)) rows))]
        (if (and (valid? :id (get-in plan [:additions :input-binding]))
                 (valid? :input-binding-id (get-in plan [:additions :input-binding-version])))
          (let [candidate (-> plan
                              (update-in [:additions :input-binding] (partial annotate :id))
                              (update-in [:additions :input-binding-version] (partial annotate :input-binding-id)))
                at (revisions/structured-target-at source candidate)]
            (try
              (if (every? #(checked? (at %) trusted) (subseq cuts >= birth)) candidate plan)
              (catch clojure.lang.ExceptionInfo error
                (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                  plan (throw error)))))
          plan))
      plan)))
