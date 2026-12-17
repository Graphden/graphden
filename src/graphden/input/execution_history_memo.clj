(ns graphden.input.execution-history-memo
  "Keep the two history panel readers on one checked, request-local result."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private history (ids/fn-id "app.editor" :_partial-exec-hist-rows))
(def ^:private call (ids/fn-id "core.system" :call))
(def ^:private assoc-id (ids/fn-id "core.collections" :assoc))


(def ^:private read-effects
  #{(ids/fn-id "app.execution" :resolve-fn-version-id)
    (ids/fn-id "app.execution" :viewer-path-trace)
    (ids/fn-id "storage.pg" :decode-row)})


(defn- query-map-source
  [analysis {:keys [expressions scopes]} address key]
  (when-let [scope (domain/value-scope analysis expressions address)]
    (let [paths (get-in scopes [scope :argument-paths])
          key-expr (expressions [scope (:key paths)])]
      (when (and (= [:literal key] ((juxt :op :value) key-expr))
                 (domain/native? analysis scopes scope assoc-id
                                 '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{}))
        [scope (:map paths)]))))


(defn- history-query?
  [analysis {:keys [expressions scopes] :as plan} scope]
  (when (and (= "_list-exec-by-version-raw" (get-in scopes [scope :name]))
             (domain/native? analysis scopes scope call '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{}))
    (let [argument [scope (get-in scopes [scope :argument-paths :arg])]
          limit (query-map-source analysis plan argument :limit)
          base (when limit (query-map-source analysis plan limit :where))]
      (= [:literal {:select [:*] :from :fn-execution :order-by [[:started-at :desc]]}]
         ((juxt :op :value) (expressions base))))))


(defn- read-only?
  [analysis {:keys [scopes] :as plan} local]
  (every? (fn [scope]
            (let [{:keys [base-fn-id root-entry]} (scopes scope)]
              (if (= call base-fn-id)
                (history-query? analysis plan scope)
                (or (= #{} (:effects root-entry))
                    (and (= #{:db} (:effects root-entry)) (read-effects base-fn-id))))))
          local))


(defn reads
  "Use the request cell only when both archived readers have the same closed
   program, callback frames, validations and read-only native operations."
  [{:keys [expressions] :as plan} analysis request]
  (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
        scopes (into [] (keep (fn [[_ {:keys [op target-id scope]}]]
                                (when (= [:invoke history] [op target-id]) scope))) calls)
        [first-scope second-scope] scopes]
    (when (= 2 (count scopes))
      (let [program #(scoped/program analysis plan % #{request} creators (partial read-only? analysis plan))
            left (program first-scope)
            right (when left (program second-scope))]
        (when (and left (= left right))
          {first-scope request second-scope request})))))
