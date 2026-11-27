(ns graphden.input.list-read-domain
  "Check native signature authority and retain the original type of a list read."
  (:require
    [graphden.packages.records.ids :as ids]))


(defn native?
  [analysis scopes scope id fields returned effects]
  (let [{:keys [base-fn-id root-entry argument-paths] :as source} (get-in analysis [:scopes (second scope) :signature-source])]
    (and (= id base-fn-id (:fn-id root-entry)) (= fields (:args root-entry)) (= returned (:return root-entry))
         (= effects (:effects root-entry)) (string? (:namespace root-entry)) (simple-keyword? (:name root-entry))
         (= id (ids/fn-id (:namespace root-entry) (:name root-entry)))
         (= argument-paths (into {} (map (fn [name] [name [(ids/slot-id id name)]])) (keys fields)))
         (= (select-keys source [:root-entry :base-fn-id :argument-paths])
            (select-keys (get scopes scope) [:root-entry :base-fn-id :argument-paths])))))


(defn retain-sequence-check
  [expressions address]
  (let [{::keys [declared] :keys [type]} (get expressions address)]
    (update expressions address assoc ::declared (or declared type) :type [:list :any])))


(defn read-type
  [expression expected]
  (when (and (some? expected) (= expected (::declared expression)))
    [:list :any]))
