(ns graphden.input.offline-type-picker
  "Restore the editor's guarded expected type and the two option renderers."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-positional-callbacks :as positional]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private route (ids/fn-id "app.routes" :partial-compatible-type-options))
(def ^:private rows (ids/fn-id "app.editor" :_cto-rows))
(def ^:private valid (ids/fn-id "app.editor" :_cto-expected-ok?))
(def ^:private decoded (ids/fn-id "app.editor" :_cto-expected))
(def ^:private expected (ids/slot-id (ids/fn-id "web.crud" :subtype?) :expected))
(def ^:private expression (ids/fn-id "core.refinements" :type-expression))
(def ^:private condition (ids/fn-id "core.logic" :if))
(def ^:private present (ids/fn-id "core.logic" :some?))
(def ^:private then-id (ids/binding-id rows (ids/slot-id condition :then)))


(defn- guarded?
  [idx owner]
  (let [edge (fn [id port]
               (let [row (get-in idx [:by-id (ids/binding-id id port)])]
                 (when (= [id [] [port] "ref"] (mapv row [:fn-id :scope-path :target-path :expression-kind]))
                   (:ref-fn-id row))))]
    (and (= [condition] (get-in idx [:fns rows :parent-ids]))
         (= [present] (get-in idx [:fns valid :parent-ids]))
         (= [(ids/fn-id "web.crud" :compatible-type-names)] (get-in idx [:fns owner :parent-ids]))
         (= owner (edge rows (ids/slot-id condition :then)))
         (= valid (edge rows (ids/slot-id condition :test)))
         (= decoded (edge valid (ids/slot-id present :value)) (edge owner expected))
         (= expression (get-in idx [:fields expected :type-fn-id]))
         (= [then-id] (map :id (filter #(= owner (:ref-fn-id %)) (vals (:by-id idx))))))))


(defn- predicate-reader?
  [_ {:keys [fn-id slot-id uses callbacks]}]
  (let [entries (ids/fn-id "web.crud" :_type-name-compatible-entries)
        pred (ids/slot-id (ids/fn-id "core.hof" :filter) :pred)
        binding (ids/binding-id entries pred)]
    (and (= expected slot-id) (= fn-id (ids/fn-id "web.crud" :_type-name-compatible?))
         (= binding (peek uses)) (= [[entries pred fn-id binding]] callbacks))))


(defn- narrow
  [plan writer]
  (let [annotate (fn [k items]
                   (let [row (paths/one (filter #(= writer (k %)) items))]
                     (paths/prove! (and (nil? (:deleted-at row)) (nil? (:type-override-fn-id row))
                                        (= [decoded [] [expected]] (mapv row [:ref-fn-id :scope-path :target-path]))))
                     (mapv #(if (= writer (k %)) (assoc % :type-override-fn-id expression) %) items)))]
    (-> plan
        (update-in [:additions :input-binding] (partial annotate :id))
        (update-in [:additions :input-binding-version] (partial annotate :input-binding-id)))))


(defn- checked?
  [idx owner trusted]
  (and (guarded? idx owner)
       (let [a (:analysis (compile/compile-stored (view/collect-frozen route idx) route trusted))]
         (and (= :checked (:status a)) (empty? (get-in a [:public-input :root :fields]))))))


(defn replay
  "Require the same guarded branch and a closed route at every published cut.
   Replay positional aliases at each caller so the other type list is unchanged."
  [source plan {:keys [births graph cuts] :as history} original trusted]
  (let [owner (:ref-fn-id (some #(when (= then-id (:id %)) %) (:binding source)))
        writer (when owner (ids/binding-id owner expected))]
    (if (and graph writer (births owner) (= (births route) (births owner)) (contains? cuts (births owner))
             (some #(and (= writer (:id %)) (= :cross-reference-input (:code %))) (:exceptions plan)))
      (try
        (let [idx (ordinary/index-target source plan)
              writers (filterv #(= writer (:id %)) (:binding source))
              claims (original #(ordinary/inherited-capture-claims
                                  source idx history (partial ordinary/stable-value-readers predicate-reader?) writers))]
          (paths/prove! (and (guarded? idx owner) (= 1 (count claims)) (empty? (:heirs (first claims)))))
          (let [prepared (ordinary/install-group source (narrow plan writer) claims (constantly true))]
            (paths/prove! prepared)
            (let [candidate (positional/replay source prepared history trusted [route])
                  at (revisions/structured-target-at source candidate)]
              (if (and (not (identical? prepared candidate))
                       (every? #(checked? (ordinary/index-target (at %) {}) owner trusted)
                               (subseq cuts >= (births owner))))
                candidate plan))))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"graphden.input.offline-reader-paths" "input" "types" "compile"
                           "graphden.input.source-env-routes"} (some-> error ex-data :type namespace))
            plan (throw error))))
      plan)))
