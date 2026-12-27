(ns graphden.input.execution-trace-abi
  "Preserve the optional fields of a checked execution trace response."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package]
    [graphden.packages.records.ids :as ids]))


(def ^:private mcp (partial ids/fn-id "app.mcp"))
(def ^:private assoc-id (ids/fn-id "core.collections" :assoc))
(def ^:private facts-id (ids/fn-id "app.execution" :_execute-trace-facts))
(def ^:private required {:found? :bool :rows [:list [:map :keyword :any]]})
(def ^:private archived (assoc required :truncated? [:union :bool :null] :values-dropped? [:union :bool :null]))


(defn- argument
  [scope key]
  [scope [(ids/slot-id assoc-id key)]])


(defn- assoc-key?
  [analysis expressions scopes scope key]
  (and (domain/native? analysis scopes scope assoc-id
                       '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{})
       (= {:op :literal :value key} (select-keys (expressions (argument scope :key)) [:op :value]))))


(defn mcp-read-type
  "The native trace facts supply flags only when true. Keep the two required fields
   checked without asking the archived declaration to materialize the flags."
  [analysis expressions scopes address expected]
  (when (and (contains? #{(mcp :mcp-route) (mcp :_mcp-dispatch)} (:fn-id analysis)) (= {:trace archived} expected))
    (let [outcome (domain/value-scope analysis expressions address)
          trace (when outcome (domain/value-scope analysis expressions (argument outcome :value)))
          facts (when trace (domain/value-scope analysis expressions (argument trace :map)))
          owner #(get-in analysis [:scopes (second %) :fn-id])
          declarations [(owner (first address)) (owner outcome) (owner trace) (owner facts)]]
      (when (and (= [(mcp :_mcp-exec-result) (mcp :_mcp-exec-run-traced) (mcp :_mcp-exec-trace-rows) facts-id]
                    declarations)
                 (every? package/known? declarations)
                 (assoc-key? analysis expressions scopes outcome :trace)
                 (assoc-key? analysis expressions scopes trace :rows)
                 (some #(domain/native? analysis scopes facts facts-id {:id [:union :null :uuid]} % #{:db})
                       [archived (assoc required :truncated? [:union :null :bool] :values-dropped? [:union :null :bool])]))
        {:trace required}))))
