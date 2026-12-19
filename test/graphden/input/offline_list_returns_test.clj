(ns graphden.input.offline-list-returns-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-list-returns :as list-returns]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- archived-owner
  []
  (let [ns-label "fixture"
        ns-id (random-uuid)
        branch (random-uuid)
        parent (ids/fn-id ns-label :producer)
        primitive (ids/primitive-fn-id :uuid)
        definition {:name :matching :namespace ns-label :parent :producer
                    :fn-id (ids/fn-id ns-label :matching) :return-type [:list :uuid]}
        names {:producer parent}
        owner (-> (parse/composed-declaration-record definition [parent] (ids/primitive-fn-id :sequence))
                  (dissoc :kind)
                  (assoc :namespace-id ns-id))
        stamp {:branch-id branch :change-id (random-uuid) :change-revision 7
               :created-at (java.util.Date. 1) :author-id "installer" :author-label "Package sync"}
        version (-> owner
                    (dissoc :namespace-id :parent-ids)
                    (merge stamp {:id (random-uuid) :fn-id (:id owner)}))]
    {:source {:branch [{:id branch}]
              :ns [{:id ns-id :name ns-label}]
              :fn [owner {:id primitive :name "uuid" :parent-ids []}]
              :fn-version [version (merge stamp {:id (random-uuid) :fn-id primitive :name "uuid"})]}
     :domains {:declarations [definition] :names names
               :prepared {:defs-by-name {:producer {:name :producer :namespace ns-label}}}}
     :owner owner :version version :primitive primitive :stamp stamp}))


(deftest restores-the-list-return-without-changing-the-owner-generation
  (let [{:keys [source domains owner version primitive stamp]} (archived-owner)
        owner-id (:id owner)
        input-id (random-uuid)
        plan {:changes {:fn [(assoc owner :input-type-fn-id input-id)]
                        :fn-version [(assoc version :input-type-fn-id input-id)]}}
        recovered (list-returns/replay source plan domains)
        [descriptor] (get-in recovered [:additions :fn])
        [descriptor-version] (get-in recovered [:additions :fn-version])
        type-id (:id descriptor)
        old (:return-type-fn-id owner)]
    (is (uuid? type-id))
    (is (= primitive (:element-fn-id descriptor) (:element-fn-id descriptor-version)))
    (is (= stamp (select-keys descriptor-version (keys stamp))))
    (is (= {:source-type-fn-id old :target-type-fn-id type-id :source-versions {(:id version) old}}
           (get-in recovered [:mapping :return-type-origins owner-id])))
    (is (= [(assoc owner :return-type-fn-id type-id :input-type-fn-id input-id)]
           (get-in recovered [:changes :fn])))
    (is (= [(assoc version :return-type-fn-id type-id :input-type-fn-id input-id)]
           (get-in recovered [:changes :fn-version])))
    (is (migration/same-edn? recovered (list-returns/replay source plan domains)))))


(deftest requires-the-published-identity-and-an-unmodified-generation
  (let [{:keys [source domains version]} (archived-owner)]
    (doseq [changed [(assoc-in source [:fn 0 :parent-ids] [(random-uuid)])
                     (assoc-in source [:fn 0 :org-id] "organization")
                     (assoc-in source [:fn-version 0 :return-type-fn-id] (ids/primitive-fn-id :any))
                     (update source :fn-version conj (assoc version :id (random-uuid) :change-revision 8))
                     (update source :branch conj {:id (random-uuid)})]]
      (is (= {} (list-returns/replay changed {} domains))))))


(deftest reuses-only-a-descriptor-visible-in-the-original-generation
  (let [{:keys [source domains owner primitive stamp]} (archived-owner)
        descriptor-id (random-uuid)
        descriptor {:id descriptor-id :name "uuid-list" :parent-ids [] :element-fn-id primitive}
        version (-> descriptor
                    (dissoc :parent-ids)
                    (merge stamp {:id (random-uuid) :fn-id descriptor-id}))
        plan-for (fn [descriptor-version]
                   (list-returns/replay (-> source
                                            (update :fn conj descriptor)
                                            (update :fn-version conj descriptor-version))
                                        {} domains))
        reused (plan-for version)
        fresh (plan-for (update version :change-revision inc))]
    (is (empty? (:additions reused)))
    (is (= descriptor-id (get-in reused [:mapping :return-type-origins (:id owner) :target-type-fn-id])))
    (is (= 1 (count (get-in fresh [:additions :fn]))))
    (is (not= descriptor-id (get-in fresh [:mapping :return-type-origins (:id owner) :target-type-fn-id])))))


(deftest unrelated-package-alias-does-not-change-structural-list-identity
  (let [{:keys [source domains owner primitive stamp]} (archived-owner)
        other (random-uuid)
        list-row {:id (ids/fn-id "other" :ids) :namespace-id other :name "ids"
                  :element-fn-id primitive :parent-ids []}
        version (merge stamp (select-keys list-row [:name :element-fn-id])
                       {:id (random-uuid) :fn-id (:id list-row)})
        extended (-> source
                     (update :ns conj {:id other :name "other"})
                     (update :fn conj list-row)
                     (update :fn-version conj version))
        original (list-returns/replay source {} domains)
        actual (list-returns/replay extended {} domains)]
    (is (uuid? (get-in actual [:mapping :return-type-origins (:id owner) :target-type-fn-id])))
    (is (migration/same-edn? original actual))))
