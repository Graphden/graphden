(ns graphden.executor.composition.write-records-test
  "A declaration owns field membership. Only the input writer can change expressions."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.composition.core :as cc]
    [graphden.executor.source-contract :as source-contract]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (setup/create-container-fixture))


(defn- fn-rec
  [id nm parent-ids]
  {:kind :fn :id id :name nm :namespace-id nil
   :parent-ids parent-ids :base-fn-id nil
   :element-fn-id nil :return-type-fn-id nil
   :anonymous-hash nil :constraint nil})


(defn- slot-rec
  [id nm type-fn-id]
  {:kind :slot :id id :name nm :type-fn-id type-fn-id :required true})


(defn- fn-slot-rec
  "Mirror the package parser: the fn-slot id is deterministic in
   `(fn-id, slot-id)`, so a re-sync upserts the same row in place."
  [fn-id slot-id position]
  {:kind :fn-slot :id (ids/fn-slot-id fn-id slot-id)
   :fn-id fn-id :slot-id slot-id :position position})


(deftest writer-source-receipt-certifies-prepared-not-unresolved-or-duplicate-input
  (let [storage (setup/create-test-storage)]
    (try
      (tenancy/with-org "receipt-org"
                        (let [namespace-id (:id (sp/create-entity storage :ns {:name "source-receipt"}))
                              known-id (random-uuid)
                              preferred-id (random-uuid)
                              id (random-uuid)
                              slot (random-uuid)
                              shape-hash (str (random-uuid))
                              _ (sp/create-entity storage :fn
                                                  (assoc (dissoc (fn-rec known-id nil []) :kind)
                                                         :anonymous-hash shape-hash :org-id "receipt-org"))
                              records [(assoc (fn-rec preferred-id nil []) :anonymous-hash shape-hash :org-id "receipt-org")
                                       (assoc (fn-rec id "written" [(get setup/primitive-fn-ids :int)])
                                              :namespace-id "published" :return-type-fn-id preferred-id)
                                       (assoc (fn-rec id "ignored-duplicate" []) :namespace-id "published")
                                       (slot-rec slot "value" preferred-id)
                                       (fn-slot-rec id slot 0)]
                              receipt (cc/write-records! storage records {"published" namespace-id})
                              row (sp/read-entity storage :fn id)
                              graph {:fns [row] :slots [(sp/read-entity storage :slot slot)]
                                     :fn-slots (sp/query-entities storage :fn-slot {:fn-id id})}]
                          (is (= {:written id} receipt))
                          (is (= namespace-id (:namespace-id row)))
                          (is (= known-id (:return-type-fn-id row)))
                          (is (= known-id (:type-fn-id (first (:slots graph)))))
                          (is (= (get (::cc/source-fingerprints (meta receipt)) id)
                                 (get (source-contract/fingerprints graph) id)))))
      (finally (sp/close storage)))))


(defn- reconcile-fields
  [storage]
  (let [[owner sibling left right] (repeatedly 4 random-uuid)
        field-type (ids/primitive-fn-id :int)
        declaration (fn [id fields]
                      (into [(fn-rec id (str "fields-" id) [])]
                            (map-indexed (fn [position field] (fn-slot-rec id field position)))
                            fields))
        read-fields (fn [id]
                      (->> (sp/query-entities storage :fn-slot {:fn-id id})
                           (sort-by :position)
                           (mapv :slot-id)))]
    (cc/write-records! storage
                       (into [(slot-rec left "left" field-type) (slot-rec right "right" field-type)]
                             (concat (declaration owner [left right]) (declaration sibling [left]))) {})
    (doseq [fields [[left right] [right] [] [left] [left right] [left right]]]
      (cc/write-records! storage (declaration owner fields) {})
      (is (= fields (read-fields owner)))
      (is (= [left] (read-fields sibling)) "a shared field remains attached to its other owner"))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Declaration writer"
          (cc/write-records! storage
                             (conj (declaration owner []) {:kind :input-binding :fn-id owner}) {})))
    (is (= [left right] (read-fields owner)) "the invalid batch was rejected before changing membership")))


(deftest reconcile-current-declaration
  (let [storage (setup/create-test-storage)]
    (try (reconcile-fields storage)
         (finally (sp/close storage)))))


(deftest reconcile-versioned-declaration
  (let [storage (setup/create-versioned-test-storage)]
    (try (reconcile-fields storage)
         (finally (sp/close (vs/unwrap storage))))))


(deftest remap-anonymous-ids-reuses-the-org-row-for-a-known-shape-test
  ;; An anonymous row's identity is its (org, hash); the deterministic id
  ;; is only the preferred id of a NEW row. A batch whose inline shape
  ;; this org already holds under another id (a row from before the id
  ;; mixed the org in) must land on that row: its own row is dropped and
  ;; every reference — a slot's type, a return type, a constraint mention
  ;; — follows.
  (let [batch-id (random-uuid)
        legacy-id (random-uuid)
        other-id (random-uuid)
        records [{:kind :fn :id batch-id :name nil :anonymous-hash "h1" :parent-ids []}
                 {:kind :fn :id other-id :name nil :anonymous-hash "h2" :parent-ids []}
                 {:kind :fn :id (random-uuid) :name "f" :parent-ids [] :return-type-fn-id batch-id
                  :constraint [:union batch-id other-id]}
                 {:kind :slot :id (random-uuid) :name "x" :type-fn-id batch-id}]
        out (cc/remap-anonymous-ids records {"h1" legacy-id})]
    (is (= 3 (count out)) "the batch's own row for the known shape is dropped")
    (is (not-any? #(= batch-id (:id %)) out))
    (is (= legacy-id (:return-type-fn-id (first (filter #(= "f" (:name %)) out)))))
    (is (= [:union legacy-id other-id] (:constraint (first (filter #(= "f" (:name %)) out))))
        "references are rewritten; an unknown shape keeps its batch id")
    (is (= legacy-id (:type-fn-id (first (filter #(= :slot (:kind %)) out)))))
    (testing "a batch id that already IS the existing id needs no rewrite"
      (is (= records (cc/remap-anonymous-ids records {"h1" batch-id}))))
    (testing "no known shapes → the batch is returned untouched"
      (is (= records (cc/remap-anonymous-ids records {}))))))
