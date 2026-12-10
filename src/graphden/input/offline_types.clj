(ns graphden.input.offline-types
  "Recover erased field domains from exact published declarations."
  (:require
    [graphden.input.binding-domains :as domains]
    [graphden.input.migration :as migration]
    [graphden.input.precise-storage :as precise]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.slot-resolution :as slots]
    [graphden.packages.records.types :as record-types]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(defn package-fields
  [packages source]
  (let [base-defs (into {} (map (fn [[name definition]] [name (assoc (dissoc definition :impl) :name name)]))
                        (:base-fn-defs packages))
        {:keys [fn-defs defs-by-name name->id]}
        (parse/prepare-module (:fn-defs packages) (sync/compute-all-fn-name-ids packages) base-defs)
        definitions (into {} (map (juxt :fn-id identity)) fn-defs)
        definitions (into definitions (map (fn [[name definition]]
                                             [(ids/fn-id (:namespace definition) name) definition])) base-defs)
        fields (into {} (map (juxt :id identity)) (:slot source))]
    {:fields (into {}
                   (keep (fn [{:keys [fn-id slot-id] :as membership}]
                           (when-let [{:keys [name type-fn-id] :as row} (fields slot-id)]
                             (when-let [definition (definitions fn-id)]
                               (let [spec (get-in definition [:args (keyword name)])
                                     type (or (when (some? spec) (if (vector? spec) spec (slots/arg-spec-type spec)))
                                              (slots/slot-type-of (slots/own-ref definition defs-by-name)
                                                                  (keyword name) defs-by-name))
                                     prior (history/prior-declaration-type slot-id type)]
                                 (when (and (= slot-id (ids/slot-id fn-id name)) type)
                                   (try
                                     (let [canonical (record-types/resolve-type-ref type name->id)]
                                       (when (or (= type-fn-id canonical)
                                                 (and prior (= type-fn-id (record-types/resolve-type-ref prior name->id))))
                                         [slot-id {:id slot-id :type type :type-id type-fn-id :canonical? (= type-fn-id canonical)
                                                   :module (:namespace definition) :row row :membership membership}]))
                                     (catch clojure.lang.ExceptionInfo _ nil))))))))
                   (:fn-slot source))
     :names name->id}))


(defn erased-aliases
  [{:keys [fields names]} source]
  (let [versions (group-by :fn-slot-id (:fn-slot-version source))]
    (into {}
          (keep (fn [[id {:keys [type type-id module row membership canonical?]}]]
                  (when (and (:source-slot-id row) canonical?
                             (vector? type) (#{:list :map :tuple :union :refine} (first type))
                             (not (types/type-any? #(or (types/type-var? %) (types/fn-type? %)) type))
                             (precise/erased-primitive? type type-id)
                             (every? #(= (:position membership) (:position %)) (versions (:id membership))))
                    [id {:type (precise/schema type names module) :physical type-id}])))
          fields)))


(defn- binding-receipts
  [bindings aliases]
  (into {}
        (keep (fn [[owner rows]]
                (let [policies (into {}
                                     (keep (fn [{:keys [id expression-kind projection-path type-override-fn-id target-path]}]
                                             (when-let [{:keys [type physical]} (aliases (first projection-path))]
                                               (when (and (= "projection" expression-kind) (= physical type-override-fn-id))
                                                 [id {:type type :type-override-fn-id physical :target-path target-path}]))))
                                     rows)]
                  (when-let [entries (seq (domains/authored owner rows policies identity))]
                    [(:id (migration/input-type-record {:id owner})) (vec entries)]))))
        (group-by :fn-id bindings)))


(defn attach-aliases
  [plan aliases]
  (if (seq aliases)
    (let [bindings (get-in plan [:additions :input-binding])
          projected (into #{} (keep #(when (= "projection" (:expression-kind %))
                                       (first (:projection-path %))))
                          bindings)
          entries (->> (get-in plan [:additions :fn-slot])
                       (keep (fn [{:keys [slot-id id fn-id position]}]
                               (when-let [{:keys [type physical]} (and (projected slot-id) (aliases slot-id))]
                                 [fn-id [(str slot-id) (str physical) (str id) position type]])))
                       (group-by first))
          receipts (reduce-kv (fn [result owner domains]
                                (update result owner (fn [[_ fields]] [receipt/binding-tag (or fields []) domains])))
                              (update-vals entries #(vector receipt/tag (mapv second %)))
                              (binding-receipts bindings aliases))
          attach (fn [id-key rows]
                   (mapv (fn [row]
                           (if-let [constraint (receipts (id-key row))]
                             (assoc row :constraint constraint)
                             row)) rows))]
      (-> plan
          (update-in [:additions :fn] (partial attach :id))
          (update-in [:additions :fn-version] (partial attach :fn-id))))
    plan))
