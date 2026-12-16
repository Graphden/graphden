(ns graphden.input.test-selection-abi
  "Keep raw test selection inputs at the native operations that consume them."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.package-identity :as package]
    [graphden.packages.records.ids :as ids]))


(def ^:private getters #{(ids/fn-id "app.test-api" :_tests-run-fn-ids)
                        (ids/fn-id "app.mcp" :_mcp-run-tests-fn-ids)})
(def ^:private empty-id (ids/fn-id "core.collections" :empty?))
(def ^:private coalesce-id (ids/fn-id "core.logic" :coalesce))
(def ^:private get-id (ids/fn-id "core.collections" :get))


(defn- projection-chain
  [analysis expressions address]
  (loop [at address reads #{}]
    (when (and at (not (reads at)))
      (let [{:keys [op source]} (expressions at)
            [scope] at
            {:keys [expression reference]} (get-in analysis [:scopes (second scope) :bindings at])]
        (case op
          :read (when (and (= [:projection source] ((juxt :mode :source) reference))
                            (= {:kind :projection :scope (first source) :path (second source)} expression))
                  (recur source (conj reads at)))
          :invoke [reads at]
          nil)))))


(defn request-field-read?
  [analysis expressions scopes address field]
  (when-let [source (domain/value-scope analysis expressions address)]
    (and (domain/native? analysis scopes source get-id
                         '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
                         :any #{})
         (= [:literal field] ((juxt :op :value) (expressions [source [(ids/slot-id get-id :key)]])))
         (= [:literal nil] ((juxt :op :value) (expressions [source [(ids/slot-id get-id :default)]]))))))


(defn raw-selection-read-type
  "Both the empty test and the parse-uuid map use Clojure sequence admission.
   Keep the exact raw field on these two checked paths, including their
   original error on a scalar that cannot be read as a sequence."
  [analysis expressions scopes [scope :as address] expected]
  (when (= [:union :null [:list :text]] expected (get-in expressions [address :type]))
    (let [role (cond
                 (domain/native? analysis scopes scope empty-id
                                 '{:coll [:union :null :text [:list :any] [:map a :any]]} :bool #{}) :coll
                 (domain/native? analysis scopes scope coalesce-id
                                 '{:value [:union :null a] :default b} '[:union a b] #{}) :value)]
      (when role
        (let [[reads terminal] (projection-chain analysis expressions [scope (get-in scopes [scope :argument-paths role])])
              fallback (when terminal (raw-ring/callback-field-fallback analysis expressions scopes terminal))
              raw (if fallback (second (projection-chain analysis expressions fallback)) terminal)
              target (:target-id (expressions raw))]
          (when (and (or (contains? reads address) (and fallback (= terminal address)))
                     (getters target) (package/known? target)
                     (request-field-read? analysis expressions scopes raw :fn-ids))
            :any))))))
