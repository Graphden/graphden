(ns graphden.system.moved-identity-test
  "Reference discovery and identity repair on structured rows."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.packages.records :as records]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.identity-repair :as ir])
  (:import
    (java.time
      Instant)))


(use-fixtures :once (setup/create-container-fixture))


(defn- ns-row!
  [storage path parent-id]
  (sp/create-entity storage :ns
                    {:id (random-uuid)
                     :name (last (str/split path #"\."))
                     :parent-id parent-id}))


(deftest inbound-refs-many-matches-per-fn-surface
  ;; The batch scan must agree with the per-fn `inbound-refs` on the
  ;; same storage — same targets reported, plus owner attribution.
  (let [storage (setup/create-test-storage)]
    (try
      (let [pkgd (ns-row! storage "pkgd" nil)
            m1 (ns-row! storage "pkgd.a" (:id pkgd))
            t1 (records/fn-id "pkgd.a" :t-one)
            t2 (records/fn-id "pkgd.a" :t-two)
            _ (sp/create-entity storage :fn {:id t1 :name "t-one"
                                             :namespace-id (:id m1)
                                             :parent-ids []})
            _ (sp/create-entity storage :fn {:id t2 :name "t-two"
                                             :namespace-id (:id m1)
                                             :parent-ids [t1]})
            base (setup/create-base-fn! storage "irm-base")
            slot (setup/create-slot! storage "cz" :int)
            _ (setup/attach-slot! storage (:id base) (:id slot) 0)
            caller (setup/create-composed-fn! storage "irm-caller" (:id base))
            binding-id (random-uuid)
            _ (access/with-binding-write
                (:id caller) binding-id
                #(sp/create-entity storage :input-binding
                                   {:id binding-id :fn-id (:id caller) :target-path [(:id slot)]
                                    :scope-path [] :expression-kind "ref" :value-present false :ref-fn-id t1}))
            many (ir/inbound-refs-many storage #{t1 t2})]
        (is (= (set (map #(dissoc % :owner-fn-id) (get many t1)))
               (set (ir/inbound-refs storage t1)))
            "batch scan reports the same refs as the per-fn scan (t1)")
        (is (= (set (map #(dissoc % :owner-fn-id) (get many t2)))
               (set (ir/inbound-refs storage t2)))
            "batch scan reports the same refs as the per-fn scan (t2)")
        (is (= #{(:id caller) t2}
               (into #{} (map :owner-fn-id) (get many t1)))
            "owner attribution: the caller's binding and t-two's parent edge"))
      (finally (sp/close storage)))))


(deftest repoint-refs-updates-identity-and-version
  (let [storage (setup/create-test-storage)
        original (random-uuid)
        replacement (random-uuid)
        row {:id (random-uuid) :fn-id (random-uuid) :scope-path [] :target-path [(random-uuid)]
             :expression-kind "ref" :ref-fn-id original :value-present false}]
    (try
      (access/with-binding-write
        (:fn-id row) (:id row)
        (fn []
          (sp/create-entity storage :input-binding row)
          (let [version (sp/create-entity storage :input-binding-version
                                          (assoc row :id (random-uuid) :input-binding-id (:id row)
                                                 :branch-id (random-uuid) :created-at (Instant/now)))]
            (ir/repoint-refs! storage {original replacement})
            (is (= replacement (:ref-fn-id (sp/read-entity storage :input-binding (:id row)))))
            (is (= replacement (:ref-fn-id (sp/read-entity storage :input-binding-version (:id version))))))))
      (finally (sp/close storage)))))
