(ns ^:integration ^:serial graphden.executor.composition.coherent-sync-test
  "A parsed bundle must apply against the graph snapshot used by its parser.
   Its commit-boundary fault injection replaces composition Vars globally."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.composition.core :as composition]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.sync :as packages]
    [graphden.storage.protocol.core :as sp]))


(use-fixtures :once (setup/create-container-fixture))


(deftest a-stale-bundle-refuses-before-namespace-or-function-writes
  (let [storage (setup/create-versioned-test-storage)]
    (try
      (let [base-id (:id (sp/create-entity storage :fn {:name "coherence-base"}))
            prepare composition/prepare-sync
            before (count (sp/query-entities storage :fn {}))
            defs [{:namespace "pending-bundle" :name :pending-child :type {:label :text}}]
            result (with-redefs [composition/prepare-sync
                                 (fn [s definitions]
                                   (let [prepared (prepare s definitions nil)]
                                     ;; This commits through a different connection before apply
                                     ;; acquires its writer. The changed description is part of
                                     ;; the parser basis even though function UUID stays unchanged.
                                     (sp/update-entity s :fn base-id {:description "changed after prepare"})
                                     prepared))]
                     (try (packages/sync-bundle! storage defs) :unexpected-success
                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
        (is (= :constraint-violation/stale-bundle result))
        (is (= before (count (sp/query-entities storage :fn {}))))
        (is (empty? (sp/query-entities storage :ns {:name "pending-bundle"})))
        (is (= "changed after prepare" (:description (sp/read-entity storage :fn base-id)))))
      (finally (sp/close storage)))))


(deftest bundle-row-failure-rolls-back-new-namespaces-too
  (let [storage (setup/create-versioned-test-storage)]
    (try
      (let [write-records composition/write-records!
            before (count (sp/query-entities storage :fn {}))
            result (with-redefs [composition/write-records!
                                 (fn [& args]
                                   (apply write-records args)
                                   (throw (ex-info "Failure after graph rows" {:type ::late-failure})))]
                     (try
                       (packages/sync-bundle!
                         storage [{:namespace "rolled-back-bundle" :name :child :type {:label :text}}])
                       :unexpected-success
                       (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
        (is (= ::late-failure result))
        (is (= before (count (sp/query-entities storage :fn {}))))
        (is (empty? (sp/query-entities storage :ns {:name "rolled-back-bundle"}))))
      (finally (sp/close storage)))))


(deftest standalone-types-resolve-qualified-fields-and-reconcile-membership
  (let [storage (setup/create-versioned-test-storage)
        address {:namespace "location" :name :address :type {:city :text}}
        profile {:namespace "person" :name :profile :type {:address :location/address :age :int}}]
    (try
      (packages/sync-bundle! storage [address])
      (packages/sync-bundle! storage [profile])
      (let [profile-id (:id (first (sp/query-entities storage :fn {:name "profile"})))
            address-id (:id (first (sp/query-entities storage :fn {:name "address"})))
            fields #(sp/query-entities storage :fn-slot {:fn-id profile-id})]
        (is (uuid? profile-id))
        (is (uuid? address-id))
        (is (= 2 (count (fields))))
        (packages/sync-bundle! storage [(update profile :type dissoc :age)])
        (is (= 1 (count (fields))))
        (is (= address-id (:type-fn-id (sp/read-entity storage :slot (:slot-id (first (fields)))))))
        (is (empty? (sp/query-entities storage :input-binding {:fn-id profile-id}))))
      (finally (sp/close storage)))))
