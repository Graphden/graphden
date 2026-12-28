(ns graphden.crud.secrets-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.clients.vault :as vault]
    [graphden.crud.secrets :as secrets]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-secret :as secret]
    [graphden.packages.owned :as owned]
    [graphden.storage.protocol.core :as sp]))


(deftest native-vault-capabilities-follow-the-trusted-declaration
  (let [leaf (random-uuid)
        field (random-uuid)
        resolver (random-uuid)
        fake (random-uuid)
        leaf-impl (fn [_ _] nil)
        read-impl (fn [_ _] nil)
        reader {:name :lookup :tags #{:admin-only-vault} :effects #{:network}
                :args {:location :text} :return [:secret :text]}
        signatures {leaf (assoc reader :name :passthrough :tags #{:admin-only-vault :secret-shape}
                                :args {:credential [:secret :text]}
                                :physical-abi {:arguments {:credential {:field-id field}}})
                    resolver reader
                    fake reader}
        ctx {:base-fns (with-meta {:passthrough leaf-impl :lookup read-impl}
                         {::owned/native-signatures signatures})}]
    (owned/record-owned-impls! {leaf leaf-impl resolver read-impl})
    (is (= field (authoring/secret-field ctx leaf)))
    (is (nil? (authoring/secret-field ctx resolver)))
    (is (= resolver (secret/resolver-id ctx)))
    (testing "a copied declaration or a replacement implementation cannot grant Vault access"
      (is (not (authoring/vault-native? ctx fake)))
      (is (thrown? clojure.lang.ExceptionInfo (secret/resolver-id (assoc-in ctx [:base-fns :lookup] identity))))
      (is (nil? (authoring/secret-field (assoc-in ctx [:base-fns :passthrough] identity) leaf))))
    (testing "two trusted readers are ambiguous"
      (owned/record-owned-impls! {fake read-impl})
      (is (thrown? clojure.lang.ExceptionInfo (secret/resolver-id ctx))))))


(defn- query-storage
  [latest query]
  (reify sp/StorageCRUD
    (query-latest-per-group [_ entity where cols] (latest entity where cols))

    (query-entities [_ entity where] (query entity where))

    (query-entities [_ _ _ _] (throw (UnsupportedOperationException.)))

    (create-entity [_ _ _] (throw (UnsupportedOperationException.)))

    (read-entity [_ _ _] (throw (UnsupportedOperationException.)))

    (update-entity [_ _ _ _] (throw (UnsupportedOperationException.)))

    (delete-entity [_ _ _] (throw (UnsupportedOperationException.)))))


(deftest retention-reads-input-versions-across-branches
  (let [owner (random-uuid)
        id (random-uuid)
        resolver (random-uuid)
        versions [{:input-binding-id id :fn-id owner :value "////////////shared" :resolver-fn-id resolver}
                  {:input-binding-id id :fn-id owner :value "moved" :resolver-fn-id resolver}
                  {:input-binding-id id :fn-id owner :value "literal"}]
        visible? (atom true)
        storage (query-storage
                  (fn [entity where cols]
                    (is (= [:input-binding-version {} [:resolver-fn-id]] [entity where cols]))
                    [(last versions) (second versions)])

                  (fn [entity where]
                    (case entity
                      :input-binding (do (is (= [id] (:id where))) (when @visible? [{:id id :org-id "a"}]))
                      :input-binding-version
                      (cond
                        (or (= {:fn-id owner} where) (= {:input-binding-id id} where)) versions
                        (= {:resolver-fn-id [resolver]} where) (filterv :resolver-fn-id versions)))))
        expected #{{:path "////////////shared" :org "a"} {:path "moved" :org "a"}}]
    (is (= expected (secrets/secret-paths-of storage :fn owner)))
    (is (= expected (secrets/secret-paths-of storage :input-binding id)))
    (is (secrets/path-still-referenced? storage "shared"))
    (is (secrets/path-still-referenced? storage "/moved"))
    (is (not (secrets/path-still-referenced? storage "literal")))
    (is (empty? (secrets/secret-paths-of storage :slot id)))
    (reset! visible? false)
    (is (empty? (secrets/secret-paths-of storage :fn owner)))))


(deftest branch-reclamation-reads-resolver-history-once
  (let [resolver (random-uuid)
        reads (atom [])
        deleted (atom [])
        storage (query-storage
                  (fn [entity where cols]
                    (swap! reads conj [entity where cols])
                    [{:resolver-fn-id resolver}])

                  (fn [entity where]
                    (swap! reads conj [entity where])
                    [{:value "/shared" :resolver-fn-id resolver}]))]
    (with-redefs [vault/active-client (atom {:address "fixture"})]
      (binding [vault/*impl-override* {:delete-secret (fn [_ path] (swap! deleted conj path))}]
        (secrets/sweep-orphan-secrets! storage [{:path "shared"} {:path "first"} {:path "second"}])))
    (is (= ["first" "second"] @deleted))
    (is (= [[:input-binding-version {} [:resolver-fn-id]]
            [:input-binding-version {:resolver-fn-id [resolver]}]]
           @reads))))
