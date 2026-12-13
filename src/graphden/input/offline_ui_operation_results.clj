(ns graphden.input.offline-ui-operation-results
  "Keep the archived UI operation value at its local declaration."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private renderer (ids/fn-id "app.ui-components" :_ui-operation-ok?))
(def ^:private result-field (ids/slot-id renderer :result))
(def ^:private result-type (ids/fn-id "core.refinements" :keyword-map))
(def ^:private native-map-field (ids/slot-id (ids/fn-id "core.collections" :get) :coll))


(def ^:private formatter-parents
  (into #{} (map (partial ids/fn-id "app.ui-components"))
        [:component-export-result :root-export-result :server-call-result :component-creation-result]))


(defn- port-shape
  [field]
  ((juxt :name :source-slot-id :type-fn-id) field))


(defn- forwarded-result-reads
  [{:keys [fields members fns by-id]}]
  (let [source (port-shape (fields result-field))]
    (group-by :fn-id
              (filter (fn [{:keys [fn-id expression-kind scope-path projection-scope-path projection-path] :as row}]
                        (let [[field & more] projection-path
                              input (get-in fns [fn-id :input-type-fn-id])]
                          (and (= "projection" expression-kind) (= [] projection-scope-path) (seq scope-path)
                               field (empty? more) (= source (port-shape (fields field)))
                               (some #(= field (:slot-id %)) (members input))
                               (not-any? some? (map row [:org-id :type-override-fn-id :required :description :terminal :public-name])))))
                      (vals by-id)))))


(defn- input-address
  [row]
  ((juxt :scope-path :target-path) row))


(defn- upstream-projections
  [{:keys [bindings by-id]} forwarded {:keys [owner writer reads] :as claim}]
  (let [overlap (for [{:keys [scope-path target-path] :as read} reads
                      depth (range 1 (count scope-path))
                      :let [callee (:ref-fn-id (by-id (nth scope-path (dec depth))))
                            suffix (subvec scope-path depth)]
                      row (forwarded callee)
                      :when (= [suffix target-path] (input-address row))]
                  {:read read :existing row :prefix (subvec scope-path 0 depth)})
        groups (group-by (juxt :prefix (comp :fn-id :existing) (comp :projection-path :existing)) overlap)
        replacement
        (keep (fn [[[prefix callee field] matches]]
                (let [expected (into #{} (comp (filter #(= field (:projection-path %))) (map :id)) (forwarded callee))]
                  (when (= expected (set (map (comp :id :existing) matches)))
                    {:replaced (mapv (comp :id :read) matches)
                     :row (assoc (:read (first matches)) :scope-path prefix :target-path field
                                 :id (migration/derived-id :archived-ordinary-lexical-reader writer prefix field))})))
              (sort-by key groups))
        replaced (set (mapcat :replaced replacement))
        occupied (into #{} (map input-address) (bindings owner))]
    (when (and (= (count overlap) (count replaced))
               (not-any? (comp occupied input-address :row) replacement))
      (assoc claim :reads (into (filterv #(not (replaced (:id %))) reads) (map :row) replacement)))))


(defn- checked-result?
  [target trusted result-ports {:keys [owner writer reads]} root]
  (try
    (let [{:keys [analysis]} (compile/analyze-stored (view/collect-frozen root target) root trusted)
          source [[root []] [result-field]]
          writer-node (get-in analysis [:scopes [] :bindings source])]
      (and (= :checked (:status analysis))
           (= [owner writer :value] [(:origin-fn-id writer-node) (:binding-id writer-node) (get-in writer-node [:reference :mode])])
           (not-any? #(= [:input-field source] ((juxt :kind :address) %)) (vals (get-in analysis [:public-input :routes])))
           (every? (fn [{:keys [id scope-path target-path]}]
                     (let [bound (get-in analysis [:scopes scope-path :bindings [[root scope-path] target-path]])]
                       (= [id source] [(:binding-id bound) (get-in bound [:reference :source])]))) reads)))
    (catch clojure.lang.ExceptionInfo error
      (let [{:keys [type code path]} (ex-data error)]
        (if (= [:input/unresolved-contract :unknown-field] [type code])
          (and (seq path) (every? (:fields target) path) (not-any? result-ports path)
               (not-any? #(= "result" (get-in target [:fields % :name])) path))
          (if (contains? #{"input" "types" "compile"} (some-> type namespace))
            false
            (throw error)))))))


(defn- verify
  [base claims trusted target]
  (let [storage (assoc target :bindings (:by-id target))
        result-ports (into #{result-field} (comp (mapcat :reads) (mapcat :target-path)) claims)]
    (try
      (every? (fn [{:keys [owner writer reads heirs] :as claim}]
                (let [original (get-in base [:by-id writer])]
                  (and (= original (get-in target [:by-id writer]))
                       (every? #(do (inputs/validate-row! storage %) true) (cons original reads))
                       (every? (partial checked-result? target trusted result-ports claim) (cons owner heirs)))))
              claims)
      (catch clojure.lang.ExceptionInfo error
        (if (= :input/invalid-row (:type (ex-data error))) false (throw error))))))


(defn replay
  "Restore each archived formatter result and route through any existing exact
   projection group. Leave independent legacy fields for their own replay."
  [source plan history trusted]
  (let [target (ordinary/index-target source plan)
        contributor (get-in target [:fns renderer])
        field (get-in target [:fields result-field])
        writers (filterv #(= result-field (:slot-id %)) (:binding source))]
    (if (and contributor (= ["result" native-map-field result-type] (port-shape field))
             (every? (fn [{:keys [fn-id ref-fn-id org-id type-override-fn-id]}]
                       (let [owner (get-in target [:fns fn-id])]
                         (and (uuid? ref-fn-id) (nil? org-id) (nil? type-override-fn-id)
                              (= (:namespace-id contributor) (:namespace-id owner))
                              (= 1 (count (:parent-ids owner))) (formatter-parents (first (:parent-ids owner)))))) writers))
      (let [forwarded (forwarded-result-reads target)
            claims (mapv #(when % (upstream-projections target forwarded %))
                         (ordinary/inherited-value-claims source target history writers))]
        (or (ordinary/install-group source plan claims (partial verify target claims trusted)) plan))
      plan)))
