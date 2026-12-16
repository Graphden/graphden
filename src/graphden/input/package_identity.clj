(ns graphden.input.package-identity
  "Package identities for stored input compilation and isolated offline verification."
  (:require
    [graphden.packages.owned :as owned]))


(def ^:dynamic ^:private *declarations* nil)


(defn known?
  [id]
  (if *declarations*
    (contains? *declarations* id)
    (owned/owned-fn-id? id)))


(defn verify-with-packages
  "Use the loaded package definitions, including prepared anonymous functions.
   Never add snapshot identities to the running deployment's ownership registry."
  [{:keys [declarations native-ids]} verify]
  (binding [*declarations* (into (set native-ids) (keep :fn-id) declarations)]
    (verify)))
