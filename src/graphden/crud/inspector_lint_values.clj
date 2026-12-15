(ns graphden.crud.inspector-lint-values
  "Read the current branch's versioned or archived lint suppression constant."
  (:require
    [graphden.crud.fn-execution.lookup :as lookup]
    [graphden.crud.request :as request]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.validator :as validator]))


(def store-name "lint-suppressions")
(def const-id (ids/fn-id "core.logic" :const))
(def value-port (ids/slot-id const-id :value))
(def ^:private entry-type {:rule [:union :null :text] :fn-ids [:list :text]})
(def check-entry (validator/build entry-type))
(def ^:private check-entries (validator/build [:list entry-type]))


(defn unavailable!
  []
  (throw (ex-info "Lint suppressions are unavailable" {:type :authz/forbidden})))


(defn- one
  [[first-row & others]]
  (when (seq others) (unavailable!))
  first-row)


(defn owner-row
  [storage]
  (when-let [owner (lookup/query-fn-by-name storage (str "/" store-name))]
    (when-not (and (nil? (:namespace-id owner)) (= [const-id] (:parent-ids owner)))
      (unavailable!))
    owner))


(defn snapshot
  [storage owner]
  (view/collect storage (:id owner) (tenancy/browser-source-policy storage)))


(defn store-row
  [storage owner frozen]
  (or (when-let [row (one (sequence (comp (filter #(= (:id owner) (:fn-id %)))
                                          (map rows/normalize)
                                          (filter #(and (= [[] [value-port]] ((juxt :scope-path :target-path) %))
                                                        (some? (:expression-kind %)))))
                                    (vals (:bindings frozen))))]
        (when-not (= ["value" true nil] ((juxt :expression-kind :value-present :resolver-fn-id) row))
          (unavailable!))
        {:structured row})
      (when-let [row (one (sp/query-bounded-entities storage :binding {:fn-id (:id owner) :slot-id value-port} 2))]
        (when (or (:ref-fn-id row) (:list-append row) (:list-closed row))
          (unavailable!))
        {:legacy row})))


(defn stored-entries
  [{:keys [structured legacy]}]
  (vec (check-entries (if structured (:value structured) (or (:value legacy) [])))))


(defn entries
  "Read the checked list from the active branch, including an archived literal."
  [ctx]
  (let [storage (request/require-storage ctx)]
    (if-let [owner (owner-row storage)]
      (stored-entries (store-row storage owner (snapshot storage owner)))
      [])))


(defn suppression-keys
  "Convert the active suppression entries to lint finding keys."
  [ctx]
  (into #{} (map (fn [{:keys [rule fn-ids]}] [(keyword rule) (vec (sort fn-ids))]))
        (entries ctx)))
