(ns graphden.input.generic-runtime
  "Runtime value domains for the unresolved binders of a checked native ABI.
   Static types and their common substitution remain unchanged."
  (:require
    [clojure.set :as set]
    [graphden.input.variables :as variables]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defn- value-variables
  [type]
  (let [found (volatile! #{})]
    (types/freshen-with (types/resolve-alias type)
                        (fn [kind variable]
                          (when (= :value kind) (vswap! found conj variable))
                          variable))
    @found))


(defn- unresolved-binders
  [analysis scope {:keys [base-fn-id root-entry argument-paths]}]
  (let [node (get-in analysis [:scopes (second scope)])
        native (:signature-source node)
        substitution (:substitution analysis)]
    (when (= [base-fn-id root-entry argument-paths]
             ((juxt :base-fn-id :root-entry :argument-paths) native))
      (into #{}
            (mapcat (fn [type]
                      (mapcat #(value-variables (types/resolve substitution (variables/type-in-scope % (types/resolve-alias type))))
                              [scope (variables/implementation-scope base-fn-id scope)])))
            (vals (:args root-entry))))))


(defn read-type
  "Only an uninstantiated, checked ABI binder imposes no value restriction.
   Preserve every enclosing constructor and every inferred concrete domain.
   The ordinary validator must support the resulting complete schema; in
   particular this cannot validate a supplied callable execution contract."
  [analysis scopes [scope] expected]
  (let [variables (value-variables expected)]
    (when (and (seq variables)
               (= expected (types/resolve (:substitution analysis) expected))
               (set/subset? variables (unresolved-binders analysis scope (get scopes scope))))
      (let [runtime-type (types/resolve (zipmap variables (repeat :any)) expected)]
        (try
          (when (= runtime-type (validator/checked-type runtime-type)) runtime-type)
          (catch clojure.lang.ExceptionInfo error
            (when-not (= :types/unsupported-validator (:type (ex-data error))) (throw error))
            nil))))))
