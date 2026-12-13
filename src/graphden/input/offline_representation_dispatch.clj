(ns graphden.input.offline-representation-dispatch
  "Restore representation dispatch at the original non-null branch."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.conditional-reads :as conditional]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.offline-form-captures :as form-captures]
    [graphden.input.offline-layout :as layout]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.packages.records.ids :as ids]))


(def ^:private domain [:union :keyword :text [:list :any] [:map :keyword :any]])
(def ^:private render-route (ids/fn-id "app.routes" :partial-execute-result-inline))
(def ^:private selected (ids/fn-id "app.reprs" :_repr-render-selected))
(def ^:private typed (ids/fn-id "app.reprs" :_repr-render-typed))
(def ^:private safe-render (ids/fn-id "app.reprs" :_repr-render-safe))
(def ^:private value-type (ids/fn-id "app.reprs" :_repr-value-type))
(def ^:private dispatch (ids/fn-id "app.forms" :form-registry-target))
(def ^:private condition (ids/fn-id "core.logic" :if))
(def ^:private some-value (ids/fn-id "core.logic" :some?))


(defn- only-value-use?
  [graph target writer]
  (and writer (= [writer] (filterv #(= target (:ref-fn-id %)) (vals (:binding-by-fn-slot graph))))
       (not-any? #(= target (:ref-fn-id %)) (mapcat val (:items-by-binding graph)))
       (not-any? #(some #{target} (:parent-ids %)) (vals (:fn-map graph)))))


(defn- original-selector?
  [graph owner writer]
  (let [row (fn [id parent field] (get-in graph [:binding-by-fn-slot [id (ids/slot-id parent field)]]))
        parents #(get-in graph [:fn-map % :parent-ids])
        target (row selected safe-render :target)
        branch (row typed condition :then)
        missing (row typed condition :else)
        guard (:ref-fn-id (row typed condition :test))]
    (and (= [condition] (parents typed))
         (= [safe-render] (parents selected)) (= [dispatch] (parents owner))
         (= [some-value] (parents guard))
         (= [true nil] ((juxt :value-present :value) missing))
         (= owner (:ref-fn-id target)) (= selected (:ref-fn-id branch))
         (= value-type (:ref-fn-id writer) (:ref-fn-id (row guard some-value :value)))
         (= (:id writer) (get-in graph [:binding-by-fn-slot [owner (:slot-id writer)] :id]))
         (= "type-expr" (get-in graph [:slot-map (:slot-id writer) :name]))
         (only-value-use? graph owner target) (only-value-use? graph selected branch))))


(defn- original-readers
  [graph owner writer]
  (when (original-selector? graph owner writer)
    (let [trace (routes/reference-reader-index graph owner writer {})
          source? #(= (:id writer) (:binding-id (key %)))
          readers (into #{} (comp (filter source?) (mapcat val)) (:readers-by-origin trace))
          modes (into #{} (comp (filter source?) (mapcat val) (map :mode)) (:initializers trace))
          field (:slot-id (first readers))
          type-field (:slot-id writer)
          profiles (:profiles (form-captures/public-arguments graph owner))
          marker (Object.)]
      (when (and (:complete? trace) (= #{:value} modes) (= 3 (count readers)) (seq profiles)
                 (every? (fn [site]
                           (and (= :type-expr (:name site)) (= field (:slot-id site)) (not= field type-field)
                                (= (get-in graph [:slot-map field :type-fn-id])
                                   (get-in graph [:slot-map type-field :type-fn-id]))
                                (nil? (:item-id site)) (= 1 (count (routes/native-reader-slots graph site)))
                                (every? (fn [[_ args]]
                                          (routes/archived-reference-read? graph owner args [] writer site))
                                        profiles)
                                (every? #(routes/archived-supplied-read? graph owner {field %} field % (:uses site) site)
                                        [nil false marker])))
                         readers))
        (into #{} (map #(assoc % ::ordinary/default-source? true)) readers)))))


(defn- guarded-writer?
  [analysis implementations writer]
  (let [entries (into [] (comp (mapcat (comp vals :bindings val)) (filter #(= writer (:binding-id %)))) (:scopes analysis))]
    (and (seq entries)
         (every? (fn [{:keys [address reference] :as edge}]
                   (and (type-expression/nullable-type-expression? domain (:actual-type reference))
                        (conditional/non-null-read? analysis implementations (second (first address)) edge)))
                 entries))))


(defn- lexical-receivers
  [analysis type-field reads]
  (let [groups (group-by :scope-path reads)
        field (ffirst (map :target-path reads))
        forwarding (group-by :from (:input-routes analysis))
        receivers (reduce-kv
                    (fn [out path node]
                      (let [entry (descriptor/find-node (:configured-contract node) [field])
                            [[_ parent] donor] (:default-source entry)
                            relative (when (and (= [type-field] donor) (< (count parent) (count path)))
                                       (subvec path (count parent)))]
                        (if-let [[row] (get groups relative)]
                          (let [dest (some-> (layout/receiver-path analysis forwarding [render-route path] field) last first second)
                                relative-dest (when (and dest (< (count parent) (count dest)))
                                                (subvec dest (count parent)))]
                            (update out (:id row) (fnil conj #{}) relative-dest))
                          out)))
                    {} (:scopes analysis))]
    (when (and (= (count reads) (count receivers))
               (every? #(and (= 1 (count %)) (seq (first %))) (vals receivers)))
      (update-vals receivers first))))


(defn- connect-receivers
  [plan paths]
  (let [rows (fn [id-key entries]
               (mapv (fn [row]
                       (if-let [scope (paths (id-key row))]
                         (assoc row :scope-path scope)
                         row))
                     entries))]
    (-> plan
        (update-in [:additions :input-binding] (partial rows :id))
        (update-in [:additions :input-binding-version] (partial rows :input-binding-id))
        (update-in [:mapping :binding-origins] #(into {} (map (fn [[[[root uses] fields] id]]
                                                                [[[root (get paths id uses)] fields] id])) %)))))


(defn- compile-with-receivers
  [source plan trusted writer claim]
  (try
    (let [index (ordinary/index-target source plan)
          frozen (view/collect-frozen render-route index)
          {:keys [analysis implementations]} (compile/analyze-stored frozen render-route trusted)
          paths (when (guarded-writer? analysis implementations (:id writer))
                  (lexical-receivers analysis (:slot-id writer) (:reads claim)))]
      (when paths
        (let [connected (connect-receivers plan paths)
              target (ordinary/index-target source connected)
              {:keys [analysis]} (compile/compile-stored (view/collect-frozen render-route target) render-route trusted)]
          (when (= [:items] (mapv :name (get-in analysis [:public-input :root :fields])))
            connected))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn replay
  "Keep the original dispatch reference, its version, and its three guarded readers."
  [source plan history trusted]
  (if-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (let [owner (get-in graph [:binding-by-fn-slot [selected (ids/slot-id safe-render :target)] :ref-fn-id])
          [writer & extra] (filter #(and (= owner (:fn-id %)) (= value-type (:ref-fn-id %))) (:binding source))]
      (if (and writer (empty? extra))
        (let [index (ordinary/index-target source plan)
              original (get-in index [:by-id (:id writer)])
              [claim] (when (= [owner [] [(:slot-id writer)] "ref" value-type]
                               (mapv original [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                        (ordinary/inherited-capture-claims source index history original-readers [writer]))
              installed (when (and claim (empty? (:heirs claim)))
                          (ordinary/install-group source plan [claim] (constantly true)))]
          (or (when installed (compile-with-receivers source installed trusted writer claim)) plan))
        plan))
    plan))
