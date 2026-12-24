(ns graphden.input.form-validation-memo
  "Keep the original single parse across the guard and selected merge."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private validation (ids/fn-id "web.crud" :_create-validation))
(def ^:private parser (ids/fn-id "web.crud" :_create-entity-data-or-error))


(def ^:private lookups
  #{(ids/fn-id "web.crud" :resolve-type-fn-id) (ids/fn-id "web.crud" :parse-constraint)})


(defn- read-only?
  [analysis scopes local]
  (every? (fn [scope]
            (let [{:keys [base-fn-id target-id root-entry]} (scopes scope)
                  {:keys [args return effects]} root-entry]
              (or (empty? effects)
                  (and (lookups base-fn-id) (package-identity/known? target-id)
                       (domain/native? analysis scopes scope base-fn-id args return #{:db})))))
          local))


(defn reads
  [{:keys [root-scope expressions scopes] :as plan} analysis]
  (when (= validation (:fn-id analysis) (first root-scope))
    (let [{:keys [address kind required]} (get-in analysis [:public-input :routes [:request]])
          calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
          entries (keep (fn [[_ {:keys [target-id op scope]}]]
                          (when (and (= parser target-id) (= :invoke op)) scope)) calls)]
      (when (and (= :input-field kind) required (= root-scope (first address))
                 (= :record (:op (expressions address))) (next entries)
                 (every? package-identity/known? [validation parser]))
        (let [creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
              program #(scoped/program analysis plan % #{address} creators (partial read-only? analysis scopes))]
          (when-let [first-program (program (first entries))]
            (when (every? #(= first-program (program %)) (rest entries))
              (zipmap entries (repeat address)))))))))
