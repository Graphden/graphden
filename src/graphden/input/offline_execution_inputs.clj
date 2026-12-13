(ns graphden.input.offline-execution-inputs
  "Replay the archived execution result and representation arguments at their physical readers."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as form-captures]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- argument-sites
  [graph owner argument caller]
  (let [field (ids/slot-id owner argument)
        entries (surface/surface-entries owner graph)
        named? (some #(= argument (:ext-name %)) entries)
        writer (when caller (get-in graph [:binding-by-fn-slot [caller field]]))
        caller? (and writer (some #{owner} (lookups/inheritance-chain* caller graph))
                     (= (:id writer) (ids/binding-id caller field))
                     (= [caller field false] ((juxt :fn-id :slot-id :value-present) writer))
                     (uuid? (:ref-fn-id writer))
                     (not-any? writer [:org-id :type-override-fn-id :resolver-fn-id :required
                                       :terminal :list-append :list-closed]))]
    (when (if caller (and caller? (empty? entries)) named?)
      (let [marker (Object.)
            args (if caller {argument marker}
                     (surface/translate-arguments entries {argument marker}))
            trace (routes/forwarding-origin-index graph owner args)
            sites (into #{} (comp (filter #(identical? marker (get-in % [:origin :value])))
                                  (map :reader)) (:reads trace))]
        (when (and (:complete? trace) (seq sites))
          {:writer writer :sites sites})))))


(defn- argument-rows
  [index list-uses owner field sites]
  (let [rows (into []
                   (keep (fn [{:keys [uses slot-id fn-id]}]
                           (let [[scope path] (scoped/replay-address list-uses [uses [slot-id]])]
                             (when (and (seq scope) (= fn-id (get-in index [:by-id (peek scope) :ref-fn-id])))
                               {:id (migration/derived-id :archived-execution-input-relay owner scope path)
                                :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                                :projection-scope-path [] :projection-path [field] :value-present false}))))
                   (sort-by (juxt :uses :slot-id :fn-id) sites))]
    (when (= (count sites) (count rows) (count (set (map :id rows))))
      rows)))


(defn- archived-argument
  [source history owner argument caller]
  (let [{:keys [graph births cuts latest]} history
        read #(argument-sites (graph %) owner argument caller)
        birth (births owner)
        [stamp & later] (filter #(= owner (:fn-id %)) (:fn-version source))]
    (when-let [original (when (and stamp birth (empty? later) (= birth (:change-revision stamp))
                                   (nil? (:deleted-at stamp)))
                          (read latest))]
      (when (every? #(= original (read %)) (subseq cuts >= birth < latest))
        (assoc original :stamp stamp)))))


(defn- replay-argument
  [source plan history uses owner argument caller]
  (if-let [{:keys [sites stamp]} (archived-argument source history owner argument caller)]
    (let [index (ordinary/index-target source plan)
          field (ids/slot-id owner argument)
          input (get-in index [:fns owner :input-type-fn-id])
          rows (when (and (= (name argument) (get-in index [:fields field :name]))
                          (some #(= field (:slot-id %)) (get-in index [:members input])))
                 (argument-rows index uses owner field sites))
          candidate (reduce #(ordinary/append-archived-projection %1 index stamp %2) plan rows)]
      (if (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                             (count (get-in plan [:additions :input-binding]))))
        candidate plan))
    plan))


(defn- relay-record-uses
  [source plan index matches record body body-field field stamp]
  (let [record-prefix (fn [{:keys [id scope-path target-path projection-path projection-scope-path]}]
                        (when (and (= id (migration/derived-id :archived-execution-input-relay body scope-path target-path))
                                   (= projection-path [body-field]) (= [] projection-scope-path))
                          (some (fn [n]
                                  (when (= record (get-in index [:by-id (nth scope-path n) :ref-fn-id]))
                                    (subvec scope-path 0 (inc n)))) (range (count scope-path)))))
        groups (dissoc (group-by record-prefix (get-in index [:bindings body])) nil)]
    (when (and (seq groups)
               (every? (fn [[prefix rows]]
                         (= matches (into #{} (map (fn [{:keys [scope-path target-path]}]
                                                     [(subvec scope-path (count prefix)) target-path])) rows)))
                       groups))
      (let [old-ids (into #{} (map :id) (mapcat val groups))
            remove-old (fn [key rows] (into [] (remove (comp old-ids key)) rows))
            trimmed (-> plan
                        (update-in [:additions :input-binding] (partial remove-old :id))
                        (update-in [:additions :input-binding-version] (partial remove-old :input-binding-id))
                        (update-in [:mapping :binding-origins] #(into {} (remove (comp old-ids val)) %)))
            target (ordinary/index-target source trimmed)
            resolved (reduce (fn [current prefix]
                               (ordinary/append-archived-projection
                                 current target stamp
                                 {:id (migration/derived-id :archived-execution-record-use body prefix field)
                                  :fn-id body :scope-path prefix :target-path [field] :expression-kind "projection"
                                  :projection-scope-path [] :projection-path [body-field] :value-present false}))
                             trimmed (sort (keys groups)))]
        (when (= (count groups) (- (count (get-in resolved [:additions :input-binding]))
                                   (count (get-in trimmed [:additions :input-binding]))))
          resolved)))))


(defn- replay-record
  [source plan history uses trusted]
  (let [record (ids/fn-id "app.execution" :_er-record-trs)
        body (ids/fn-id "app.execution" :_er-body)
        result (ids/fn-id "app.execution" :_er-result)
        [writer & extra] (filter #(and (= record (:fn-id %)) (= result (:ref-fn-id %))) (:binding source))]
    (if-let [{:keys [sites stamp]} (when (and writer (empty? extra))
                                     (archived-argument source history record :exec nil))]
      (let [index (ordinary/index-target source plan)
            field (ids/slot-id result :exec)
            input (get-in index [:fns record :input-type-fn-id])
            body-field (ids/slot-id body :exec)
            owner-stamp (:stamp (archived-argument source history body :exec nil))
            members (get-in index [:members input])
            reads (when (and owner-stamp (uuid? input) (= 2 (count sites))
                             (every? #(= [result field :exec] ((juxt :fn-id :slot-id :name) %)) sites)
                             (not-any? #(= field (:slot-id %)) members)
                             (= ["exec" false] ((juxt :name :required) (get-in index [:fields field]))))
                    (argument-rows index uses record field sites))
            [capture] (when (seq reads)
                        (form-captures/unary-reference-claims source index history [writer]))
            installed (when capture
                        (let [argument {:owner record :public :exec :inputs #{:exec} :stamp stamp :name "exec"
                                        :position (inc (reduce max -1 (keep :position members)))
                                        :member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field
                                                 :input-default {:value nil}}
                                        :reads reads}]
                          (ordinary/install-group
                            source plan [capture argument]
                            (fn [target]
                              (try
                                (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen record target) record trusted)]
                                  (= [[:exec false]] (mapv (juxt :name :required-now?) (get-in analysis [:public-input :root :fields]))))
                                (catch clojure.lang.ExceptionInfo error
                                  (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                                    (throw error))))))))]
        (or (when installed
              (relay-record-uses source installed index (set (map (juxt :scope-path :target-path) reads))
                                 record body body-field field owner-stamp))
            plan))
      plan)))


(defn replay
  "Retain the original supplied argument in every archived reader scope."
  [source plan history trusted]
  (if (:graph history)
    (let [index (ordinary/index-target source plan)
          uses (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                 (get-in source [:branch 0 :id]))
          repr (ids/fn-id "app.reprs" :render-value-repr)
          caller (ids/fn-id "app.execution" :_er-repr-hiccup)
          relayed (reduce (fn [current [owner argument caller]]
                            (replay-argument source current history uses owner argument caller))
                          plan [[(ids/fn-id "app.execution" :_er-body) :exec nil]
                                [(ids/fn-id "app.execution" :get-execution) :id nil]
                                [repr :fn-id caller]
                                [repr :value caller]])]
      (replay-record source relayed history uses trusted))
    plan))
