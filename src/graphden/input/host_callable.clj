(ns graphden.input.host-callable
  "JVM host callable boundaries without a purity or portability promise.
   These checks belong to the input compiler, never the data validator."
  (:require
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defn host-contract?
  "Only an unconstrained-effect, unknown-execution Fn can accept a host fn.
   Native JVM existence does not prove a pure or portable callable contract."
  [type]
  (and (types/fn-type? type) (= :any (types/fn-effects type)) (= :unknown (types/fn-execution type))))


(defn- validators
  [type]
  (when (host-contract? type)
    (try
      {:arguments (validator/build (types/fn-args type))
       :returned (validator/build (types/fn-ret type))}
      (catch clojure.lang.ExceptionInfo e
        (when-not (= :types/unsupported-validator (:type (ex-data e))) (throw e))
        nil))))


(defn read-type
  [type]
  (when (validators type) type))


(defn independent-unary-domain
  "Describe the runtime shape of an opaque unary payload with independent binders."
  [type]
  (when (host-contract? type)
    (let [arguments (types/fn-args type)
          [name argument] (first arguments)
          result (types/fn-ret type)]
      (when (and (= 1 (count arguments)) (types/type-var? argument) (types/type-var? result)
                 (not= argument result))
        [:fn {name :any} :any :any :unknown]))))


(defn- mismatch!
  [code]
  (throw (ex-info "Value does not match the required host callable contract"
                  {:type :execution-error/type-mismatch :errors [{:path [] :code code}]})))


(defn build-check
  "Retain a guarded function with Graphden's zero/scalar/named-map call ABI.
   Its argument and result checks run on invocation, never during routing.
   Metadata is preserved for ordinary tracing, not used as type authority."
  [type]
  (when-let [{:keys [arguments returned]} (validators type)]
    (let [parameters (vec (keys (types/fn-args type)))
          arity (if (empty? parameters) 0 1)]
      (fn [value]
        (when-not (fn? value) (mismatch! :type-mismatch))
        (with-meta
          (fn [& actual]
            (when-not (= arity (count actual)) (mismatch! :callable-arity))
            (let [named (case (count parameters)
                          0 {}
                          1 {(first parameters) (first actual)}
                          (first actual))]
              (when-not (and (map? named) (= (set parameters) (set (keys named))))
                (mismatch! :callable-parameters))
              (arguments named)
              (returned (apply value actual))))
          (meta value))))))


(defn list-read-type
  [type]
  (when (and (types/list-type? type) (read-type (types/list-elem type))) type))


(defn build-list-check
  "Check the realized result of an ordered constructor. Repeated references
   to one callable must still denote the same handle after guarding it."
  [type]
  (when-let [guard (and (types/list-type? type) (build-check (types/list-elem type)))]
    (fn [value]
      (when-not (sequential? value) (mismatch! :type-mismatch))
      (let [seen (java.util.IdentityHashMap.)]
        (mapv (fn [item]
                (or (java.util.IdentityHashMap/.get seen item)
                    (let [checked (guard item)]
                      (java.util.IdentityHashMap/.put seen item checked)
                      checked)))
              value)))))
