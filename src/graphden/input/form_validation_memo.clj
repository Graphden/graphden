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


(def ^:private creation (ids/fn-id "web.crud" :process-create-entity))
(def ^:private update-owner (ids/fn-id "web.crud" :process-update-entity))
(def ^:private update-validation (ids/fn-id "web.crud" :_update-validation))
(def ^:private existing (ids/fn-id "web.crud" :_update-pre-existing))


(def ^:private handlers
  {(ids/fn-id "web.crud" :create-entity-handler) creation
   (ids/fn-id "web.crud" :update-entity-handler) update-owner})


(defn- read-only?
  [analysis scopes allowed local]
  (every? (fn [scope]
            (let [{:keys [base-fn-id target-id root-entry]} (scopes scope)
                  {:keys [args return effects]} root-entry]
              (or (empty? effects)
                  (and (allowed base-fn-id) (package-identity/known? target-id)
                       (domain/native? analysis scopes scope base-fn-id args return #{:db})))))
          local))


(defn- checked-request
  "The validation relay only checks keys already required at the root."
  [{:keys [expressions scopes container-obligations value-obligations] :as plan} anchor target]
  (let [{:keys [type required-fields fields]} (expressions anchor)
        [relay & others] (keep (fn [[address expr]]
                                 (when (and (= target (:target-id (scopes (first address))))
                                            (= {:op :read :source anchor :type type} expr))
                                   address)) expressions)
        keys-required (set (map first fields))]
    (when (and relay (empty? others) (package-identity/known? target)
               (= keys-required (set (keys type))) (= (set required-fields) (set (map second fields)))
               (empty? (get value-obligations relay))
               (= {:required (vec (sort keys-required)) :key-type :any} (get container-obligations relay)))
      (scoped/canonical-plan plan #{relay anchor} anchor))))


(defn reads
  [{:keys [root-scope expressions scopes] :as plan} analysis]
  (let [root (:fn-id analysis)
        process (get handlers root root)]
    (when (and (= root (first root-scope)) (#{validation creation update-owner} process))
      (let [{:keys [address kind required]} (get-in analysis [:public-input :routes [:request]])
            target (if (= process update-owner) existing parser)
            allowed (if (= process update-owner) #{(ids/fn-id "web.crud" :get-entity)} lookups)
            calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
            entries (keep (fn [[_ {:keys [target-id op scope]}]]
                            (when (and (= target target-id) (= :invoke op)) scope)) calls)]
        (when (and (= :input-field kind) required (= root-scope (first address))
                   (= :record (:op (expressions address))) (next entries)
                   (every? package-identity/known? [root target]))
          (when-let [comparable (if (= validation root) plan
                                    (when-let [request (if (handlers root) (checked-request plan address process) plan)]
                                      (checked-request request address (if (= process creation) validation update-validation))))]
            (let [creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
                  program #(scoped/program analysis comparable % #{address} creators (partial read-only? analysis scopes allowed))]
              (when-let [first-program (program (first entries))]
                (when (every? #(= first-program (program %)) (rest entries))
                  (zipmap entries (repeat address)))))))))))
