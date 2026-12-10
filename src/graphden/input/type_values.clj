(ns graphden.input.type-values
  "Resolve a stored type value only at the native validator's type input."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.types.nominal :as nominal]))


(def validator-id (ids/fn-id "core.logic" :ensure-type))
(def validator-field (ids/slot-id validator-id :type))


(defn validator-literal?
  [{:keys [target-path expression-kind value-present resolver-fn-id]}]
  (and (= "value" expression-kind) (true? value-present) (nil? resolver-fn-id)
       (= [(str validator-field)] (mapv str target-path))))


(defn reference-id
  [row]
  (when (validator-literal? row)
    (nominal/nominal-id (:value row))))


(defn resolve-literal
  [row resolve-type]
  (if-let [id (reference-id row)]
    (resolve-type id)
    (:value row)))
