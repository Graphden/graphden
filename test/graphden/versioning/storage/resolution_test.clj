(ns graphden.versioning.storage.resolution-test
  "Pure-helper unit tests for `versioning.storage.resolution`. The
   resolve-version / resolve-entity public surface is exercised by
   the integration suite (`versioning.storage.core-test`); this NS
   pins the pure transforms that the resolution algorithm builds on
   so they're independently verified at unit speed."
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tc]
    [graphden.versioning.branch-local :as bl]
    [graphden.versioning.storage.resolution :as res]))


(deftest versioned-entity?-test
  (testing "function-owned versions"
    (is (true? (res/versioned-entity? :fn)))
    (is (true? (res/versioned-entity? :fn-slot)))
    (is (true? (res/versioned-entity? :input-binding)))
    (is (false? (res/versioned-entity? :binding)))
    (is (false? (res/versioned-entity? :binding-list-item))))

  (testing "branch, service, execution → false (not versioned)"
    (is (false? (res/versioned-entity? :branch)))
    (is (false? (res/versioned-entity? :service)))
    (is (false? (res/versioned-entity? :execution))))

  (testing "unknown / nil → false"
    (is (false? (res/versioned-entity? :something-made-up)))
    (is (false? (res/versioned-entity? nil)))))


(deftest latest-by-created-at-test
  (let [latest-by-created-at @#'res/latest-by-created-at
        t1 #inst "2025-01-01T00:00:00.000-00:00"
        t2 #inst "2025-06-01T00:00:00.000-00:00"
        t3 #inst "2025-12-31T23:59:59.000-00:00"]

    (testing "nil for empty seq"
      (is (nil? (latest-by-created-at [])))
      (is (nil? (latest-by-created-at nil))))

    (testing "single record returned as-is"
      (let [r {:id 1 :created-at t1 :payload "only"}]
        (is (= r (latest-by-created-at [r])))))

    (testing "picks the record with the latest :created-at"
      (let [r1 {:id 1 :created-at t1}
            r2 {:id 2 :created-at t2}
            r3 {:id 3 :created-at t3}]
        (is (= r3 (latest-by-created-at [r1 r2 r3])))
        (is (= r3 (latest-by-created-at [r3 r1 r2])) "order-independent")
        (is (= r3 (latest-by-created-at [r2 r3 r1])))))

    (testing "stable on ties — first-encountered with equal stamp wins"
      (let [a {:id :a :created-at t1}
            b {:id :b :created-at t1}]
        ;; Implementation note: reduce chooses `r` only when `pos?`,
        ;; so equal stamps keep the accumulator (= first arg).
        (is (= a (latest-by-created-at [a b])))))))


(deftest extract-version-data-test
  (let [extract-version-data @#'res/extract-version-data
        version-row {:id #uuid "00000000-0000-0000-0000-000000000001"
                     :branch-id #uuid "00000000-0000-0000-0000-000000000002"
                     :created-at #inst "2025-01-01"
                     :fn-id #uuid "00000000-0000-0000-0000-000000000003"
                     :name "my-fn"
                     :description "doc"
                     :branch-local? false}]

    (testing "strips :id, :branch-id, :created-at, and the version-id-field"
      (let [stripped (extract-version-data version-row :fn-id)]
        (is (not (contains? stripped :id)))
        (is (not (contains? stripped :branch-id)))
        (is (not (contains? stripped :created-at)))
        (is (not (contains? stripped :fn-id))
            ":fn-id is the version-id-field for :fn — must be stripped")))

    (testing "preserves all other data fields"
      (let [stripped (extract-version-data version-row :fn-id)]
        (is (= "my-fn"        (:name stripped)))
        (is (= "doc"          (:description stripped)))
        (is (false? (:branch-local? stripped)))))

    (testing "different version-id-field stays / strips correctly"
      ;; e.g. :input-binding rows use :input-binding-id as the version-id-field;
      ;; calling with the wrong field would leave it in the result.
      (let [binding-row {:id 1 :branch-id 2 :created-at 3
                         :input-binding-id #uuid "00000000-0000-0000-0000-000000000004"
                         :fn-id #uuid "00000000-0000-0000-0000-000000000005"
                         :value 42}
            stripped (extract-version-data binding-row :input-binding-id)]
        (is (not (contains? stripped :input-binding-id)))
        (is (contains? stripped :fn-id)
            ":fn-id is NOT the version-id-field for :input-binding, must remain")
        (is (= 42 (:value stripped)))))))


(deftest branch-local-version-uses-owner
  (let [local? @#'res/branch-local-version?
        owner (random-uuid)
        child (random-uuid)]
    (with-redefs [bl/effective-branch-local? (fn [storage id] (and (= :storage storage) (= owner id)))]
      (is (local? :storage :fn owner {:fn-id child}))
      (doseq [kind [:fn-slot :input-binding]]
        (is (local? :storage kind child {:fn-id owner}))
        (is (not (local? :storage kind owner {:fn-id child}))))
      (is (nil? (local? :storage :branch owner {:fn-id owner}))))))


(deftest execution-graph-chases-only-explicit-references
  (let [[owner resolver ref-id override literal] (repeatedly 5 random-uuid)
        inputs [{:resolver-fn-id resolver :value-present true}
                {:ref-fn-id ref-id :type-override-fn-id override}
                {:value literal :value-present true}]
        graph (res/execution-graph-from-index
                owner {:all-fns (into {} (map (fn [id] [id {:id id}]) [owner resolver ref-id override literal]))
                       :input-bindings-by-fn {owner inputs}})]
    (is (= #{owner resolver ref-id override} (set (keys (:fns graph)))))
    (is (= inputs (:input-bindings graph)))))


(deftest branch-chain-cache-requires-visible-root
  (let [child (random-uuid)
        root (random-uuid)
        visible? (atom false)
        unexpected #(throw (AssertionError. "Expected only branch reads"))
        storage (reify sp/StorageCRUD
                  (read-entity
                    [_ _ id]
                    (when (and (= "tenant" (tc/current-org)) @visible?)
                      (if (= id child) {:id child :base-branch-id root} {:id root})))

                  (create-entity [_ _ _] (unexpected))

                  (update-entity [_ _ _ _] (unexpected))

                  (delete-entity [_ _ _] (unexpected))

                  (query-entities [_ _ _] (unexpected))

                  (query-entities [_ _ _ _] (unexpected))

                  (query-latest-per-group [_ _ _ _] (unexpected)))
        chain #(res/collect-branch-chain storage child)]
    (binding [res/*branch-chain-cache* (atom {})]
      (is (= [child] (chain)))
      (binding [tc/*current-org* "tenant"]
        (is (= [child] (chain)))
        (reset! visible? true)
        (is (= [child root] (chain))))
      (is (= [child] (chain))))))
