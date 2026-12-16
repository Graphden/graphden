(ns graphden.input.offline-test-results
  "Retain the selected test runner's result vector at the inspector's first read."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-reference-type :as reference-type]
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


(defn replay
  "Narrow only the list read from :results, never the counts in the same map."
  [source plan history trusted]
  (if (= [:list [:map :keyword :any]] (get-in trusted [(tests :_tests-execute-selected) :signature :return]))
    (reference-type/replay source plan history trusted
                           {:reader reader :port port :writer writer :result-type result-list :route route
                            :valid-type? #(= element (get-in % [:fns result-list :element-fn-id]))
                            :matches? (fn [graph getter]
                                        (and (= getter (get-in graph [:binding-by-fn-slot [reader port] :ref-fn-id]))
                                             (same-results? graph)))})
    plan))
