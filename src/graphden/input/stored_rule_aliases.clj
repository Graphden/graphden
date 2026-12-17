(ns graphden.input.stored-rule-aliases
  "Pin the primitive refinements used by audited native return rules.
   These dependencies need not occur in an argument or return FK."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.type-declaration :as declaration]
    [graphden.types.core :as types]))


(defn- refinement
  [definitions input-alias qualified]
  (when (and (simple-keyword? input-alias) (qualified-keyword? qualified)
             (= (name input-alias) (name qualified)) (not (types/primitive? input-alias)))
    (let [path (namespace qualified)
          candidates (filter #(and (= path (:namespace %)) (= input-alias (:name %))) definitions)
          [definition] candidates
          id (ids/fn-id path input-alias)]
      (when (and (not (next candidates)) (types/primitive? (get-in definition [:refine :base])))
        (let [rows (filter #(= :fn (:kind %)) (parse/parse-module [definition] {}))
              [row] rows
              body (declaration/type-row-alias-body definition)
              ctx (context/build-context {:fns {id row} :markers {}})]
          (when (and (not (next rows)) (= id (:id row)) (= path (:namespace-id row))
                     (= (name input-alias) (:name row)) (:base-fn-id row)
                     (= body (:type (descriptor/resolve-descriptor ctx id))))
            {:row (select-keys row [:id :name :base-fn-id :constraint]) :body body}))))))


(defn- catalog-entry
  [definitions id {:keys [local-type-rule-aliases return-type-rule] :as signature}]
  (let [entry (cond-> signature (::catalog (meta signature)) (vary-meta dissoc ::catalog))]
    (if (and (seq local-type-rule-aliases) (:physical-abi entry)
             (fn? return-type-rule) (identical? return-type-rule (get-in entry [:local-type-rule-evidence :return-type-rule]))
             (= id (:fn-id entry) (ids/fn-id (:namespace entry) (:name entry))))
      (let [entries (into {} (map (fn [[input-alias qualified]] [input-alias (refinement definitions input-alias qualified)])) local-type-rule-aliases)]
        (cond-> entry
          (every? some? (vals entries))
          (vary-meta assoc ::catalog {:signature entry :entries entries})))
      entry)))


(defn with-catalog
  "Decorate only the stored ABI copy at trusted package load. Partial package
   sets without the declarations cannot supply the evidence."
  [signatures definitions]
  (reduce-kv (fn [result id signature] (assoc result id (catalog-entry definitions id signature)))
             signatures signatures))


(defn- add-alias
  [ctx input-alias {:keys [row body]}]
  (let [id (:id row)
        visible (get-in ctx [:fns id])]
    (when-not (and (= body (get-in ctx [:aliases input-alias] body))
                   (= id (get-in ctx [:alias-ids input-alias] id))
                   (= body (get-in ctx [:type-bodies id] body))
                   (or (nil? visible)
                       (and (= row (select-keys visible (keys row)))
                            (empty? (:parent-ids visible))
                            (not-any? visible [:org-id :input-type-fn-id :return-type-fn-id :element-fn-id]))))
      (context/reject! :rule-alias-mismatch {:type-id id :alias input-alias}))
    (-> ctx (assoc-in [:aliases input-alias] body) (assoc-in [:alias-ids input-alias] id))))


(defn with-verified-aliases
  "Use only roots whose implementation, callbacks and physical ABI have
   already passed stored implementation resolution."
  [ctx implementations]
  (reduce-kv
    (fn [result id {:keys [base-fn-id root-entry]}]
      (if-let [{:keys [signature entries]} (and (= id base-fn-id) (::catalog (meta root-entry)))]
        (do
          (when-not (and (= id (:fn-id signature)) (= signature root-entry))
            (context/reject! :rule-signature-view-required {:fn-id id}))
          (reduce-kv add-alias result entries))
        result))
    ctx implementations))
