(ns graphden.input.authoring-principal
  "Request-local authentication for named input authoring in a standalone host."
  (:require
    [graphden.auth.provider :as auth]
    [graphden.tenancy.context :as tenancy]))


(def ^:dynamic ^:private *standalone-proof* nil)


(defn with-standalone-request
  "Offer the authenticated request principal to structured authoring."
  [ctx request f]
  (if-let [provider (:auth-provider ctx)]
    (binding [*standalone-proof* (delay (auth/authenticate provider request))]
      (f))
    (f)))


(defn current
  []
  (or tenancy/*current-principal* (some-> *standalone-proof* deref)))
