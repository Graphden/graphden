(ns graphden.versioning.storage.uniqueness-test
  "Unit tests for the per-branch RESOLVED-VIEW collision checks, driven
   through an in-memory map-backed storage stub (loud-stub pattern from
   `storage.protocol.traits-seed-test`: every method a check must not
   touch fails loud). The real-SQL write paths stay covered by the
   integration suites (`versioning.storage.core-test`,
   `collision-parity-test`); this NS pins the resolution semantics the
   checks promise — soft-deleted / off-branch rows never collide, the
   batch's own writes overlay the view (position swaps), a merge can
   surface a collision — plus the advisory-lock key builders (the lock
   ACQUISITION itself needs real SQL and is not unit-testable here)."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [graphden.storage.postgres.util :as util]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.resolution :as res]
    [graphden.versioning.storage.uniqueness :as uniq]))


(defn- unexpected!
  [method]
  (throw (AssertionError. (str method " must not run in this test"))))


(defn- row-matches?
  "Query-predicate semantics of `query-entities`: a collection value is
   membership, a scalar is equality."
  [row where]
  (every? (fn [[k v]]
            (let [rv (get row k)]
              (if (and (coll? v) (not (map? v)))
                (contains? (set v) rv)
                (= rv v))))
          where))


(defn- latest-row
  [rows]
  (reduce (fn [a b] (if (pos? (compare (:created-at b) (:created-at a))) b a))
          (first rows)
          (rest rows)))


(defn- mem-storage
  "In-memory read-only storage over `db`, a map `{entity → {id → row}}`.
   Implements exactly the read surface the collision checks (and the
   resolution layer under them) use; every write method throws. The
   optional `calls` atom counts each read by `[method entity]` — how the
   batch tests pin one query per batch, not one per row."
  [db & [calls]]
  (reify
    sp/StorageCRUD

    (create-entity [_ _ _] (unexpected! "create-entity"))

    (read-entity
      [_ entity-name id]
      (some-> calls (swap! update [:read-entity entity-name] (fnil inc 0)))
      (get-in db [entity-name id]))

    (update-entity [_ _ _ _] (unexpected! "update-entity"))

    (delete-entity [_ _ _] (unexpected! "delete-entity"))

    (query-entities
      [_ entity-name where]
      (some-> calls (swap! update [:query-entities entity-name] (fnil inc 0)))
      (filterv #(row-matches? % where) (vals (get db entity-name))))

    (query-entities [_ _ _ _] (unexpected! "query-entities/4"))

    (query-latest-per-group
      [_ entity-name where group-cols]
      (->> (vals (get db entity-name))
           (filter #(row-matches? % where))
           (group-by (apply juxt group-cols))
           vals
           (mapv latest-row)))


    sp/StorageBatchCRUD

    (create-entities [_ _ _] (unexpected! "create-entities"))

    (read-entities
      [_ entity-name ids]
      (some-> calls (swap! update [:read-entities entity-name] (fnil inc 0)))
      (into {}
            (keep (fn [id]
                    (when-let [row (get-in db [entity-name id])]
                      [id row])))
            ids))

    (update-entities [_ _ _] (unexpected! "update-entities"))

    (upsert-entities [_ _ _] (unexpected! "upsert-entities"))

    (delete-entities [_ _ _] (unexpected! "delete-entities"))

    (query-ref-many-owners [_ _ _ _] (unexpected! "query-ref-many-owners"))))


(defn- loud-storage
  "A storage where EVERY method throws — for the short-circuit paths
   that must never touch storage at all."
  []
  (reify
    sp/StorageCRUD

    (create-entity [_ _ _] (unexpected! "create-entity"))

    (read-entity [_ _ _] (unexpected! "read-entity"))

    (update-entity [_ _ _ _] (unexpected! "update-entity"))

    (delete-entity [_ _ _] (unexpected! "delete-entity"))

    (query-entities [_ _ _] (unexpected! "query-entities/3"))

    (query-entities [_ _ _ _] (unexpected! "query-entities/4"))

    (query-latest-per-group [_ _ _ _] (unexpected! "query-latest-per-group"))))


(defn- err-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(defmacro with-isolated-chain-cache
  "Run `body` against a fresh branch-chain cache so test branch rows
   never leak into (or read from) the process-wide chain cache."
  [& body]
  `(binding [res/*branch-chain-cache* (atom {})]
     (let [res# (do ~@body)]
       res#)))


;; === check-fn-name-collision! ===

(defn- fn-name-db
  "Branch b1 and (unrelated) b2, both roots. On b1's resolved view:
   :f-live holds \"taken\" in :ns1, :f-other-ns holds \"taken\" in :ns2,
   :f-dead once held \"freed\" but is tombstoned, :f-renamed once held
   \"old-name\" but resolves to \"renamed\" now. :f-elsewhere holds
   \"b2-only\" — versioned only on b2."
  []
  {:branch {:b1 {:id :b1}
            :b2 {:id :b2}}
   :fn {:f-live {:id :f-live :parent-ids []}
        :f-dead {:id :f-dead :parent-ids []}
        :f-elsewhere {:id :f-elsewhere :parent-ids []}
        :f-other-ns {:id :f-other-ns :parent-ids []}
        :f-renamed {:id :f-renamed :parent-ids []}}
   :fn-version
   {:v-live {:id :v-live :fn-id :f-live :branch-id :b1
             :name "taken" :namespace-id :ns1 :created-at 1}
    :v-dead-1 {:id :v-dead-1 :fn-id :f-dead :branch-id :b1
               :name "freed" :namespace-id :ns1 :created-at 1}
    :v-dead-2 {:id :v-dead-2 :fn-id :f-dead :branch-id :b1
               :name "freed" :namespace-id :ns1 :created-at 2 :deleted-at 2}
    :v-elsewhere {:id :v-elsewhere :fn-id :f-elsewhere :branch-id :b2
                  :name "b2-only" :namespace-id :ns1 :created-at 1}
    :v-other-ns {:id :v-other-ns :fn-id :f-other-ns :branch-id :b1
                 :name "taken" :namespace-id :ns2 :created-at 1}
    :v-renamed-1 {:id :v-renamed-1 :fn-id :f-renamed :branch-id :b1
                  :name "old-name" :namespace-id :ns1 :created-at 1}
    :v-renamed-2 {:id :v-renamed-2 :fn-id :f-renamed :branch-id :b1
                  :name "renamed" :namespace-id :ns1 :created-at 2}}})


(deftest fn-name-collision-throws-on-live-duplicate
  (with-isolated-chain-cache
    (let [storage (mem-storage (fn-name-db))
          data (err-data #(uniq/check-fn-name-collision!
                            storage :b1 :fn
                            {:id :f-new :name "taken" :namespace-id :ns1}))]
      (is (= :constraint-violation/fn-name-collision (:type data)))
      (is (= [:f-live] (:colliding-fn-ids data)))
      (is (= "taken" (:name data)))
      (is (= :ns1 (:namespace-id data)))
      (is (string? (:reason data))))))


(deftest fn-name-collision-resolved-view-exemptions
  (with-isolated-chain-cache
    (let [storage (mem-storage (fn-name-db))]
      (testing "a soft-deleted (tombstoned) fn no longer blocks its name"
        (is (nil? (uniq/check-fn-name-collision!
                    storage :b1 :fn
                    {:id :f-new :name "freed" :namespace-id :ns1}))))

      (testing "a same-named fn in ANOTHER namespace does not collide"
        (is (nil? (uniq/check-fn-name-collision!
                    storage :b1 :fn
                    {:id :f-new :name "taken" :namespace-id :ns-fresh}))))

      (testing "a name held only on an unrelated branch does not collide here"
        (is (nil? (uniq/check-fn-name-collision!
                    storage :b1 :fn
                    {:id :f-new :name "b2-only" :namespace-id :ns1}))))

      (testing "after a rename the OLD name no longer collides even though
                old version rows still carry it"
        (is (nil? (uniq/check-fn-name-collision!
                    storage :b1 :fn
                    {:id :f-new :name "old-name" :namespace-id :ns1}))))

      (testing "the live holder itself (self-id) is excluded"
        (is (nil? (uniq/check-fn-name-collision!
                    storage :b1 :fn
                    {:id :f-live :name "taken" :namespace-id :ns1})))))))


(deftest fn-name-collision-on-unrelated-branch-detects-its-own-live-row
  (with-isolated-chain-cache
    (let [storage (mem-storage (fn-name-db))
          data (err-data #(uniq/check-fn-name-collision!
                            storage :b2 :fn
                            {:id :f-new :name "b2-only" :namespace-id :ns1}))]
      (is (= :constraint-violation/fn-name-collision (:type data)))
      (is (= [:f-elsewhere] (:colliding-fn-ids data))))))


(deftest fn-name-collisions-batch-checks-post-batch-view
  (with-isolated-chain-cache
    (let [storage (mem-storage (fn-name-db))]
      (testing "a batch that moves the live holder away frees its name for a sibling"
        (is (nil? (uniq/check-fn-name-collisions!
                    storage :b1 :fn
                    [{:id :f-live :name "moved-away" :namespace-id :ns1}
                     {:id :f-new :name "taken" :namespace-id :ns1}]))))
      (testing "two batch rows claiming one key collide with each other"
        (let [data (err-data #(uniq/check-fn-name-collisions!
                                storage :b1 :fn
                                [{:id :f-a :name "fresh" :namespace-id :ns1}
                                 {:id :f-b :name "fresh" :namespace-id :ns1}]))]
          (is (= :constraint-violation/fn-name-collision (:type data)))
          (is (= [:f-b] (:colliding-fn-ids data)))))
      (testing "a batch row that lands on a live holder still collides"
        (let [data (err-data #(uniq/check-fn-name-collisions!
                                storage :b1 :fn
                                [{:id :f-a :name "fresh" :namespace-id :ns1}
                                 {:id :f-b :name "taken" :namespace-id :ns1}]))]
          (is (= "taken" (:name data)))
          (is (= [:f-live] (:colliding-fn-ids data))))))))


(deftest fn-name-collisions-batch-reads-once
  ;; The boot sync checks thousands of named fns per batch — the version
  ;; table and the identity table are read ONCE for the whole batch, not
  ;; once per row (the old per-fn loop cost ~3 round trips a fn).
  (with-isolated-chain-cache
    (let [calls (atom {})
          storage (mem-storage (fn-name-db) calls)
          shapes (for [i (range 25)]
                   {:id (keyword (str "f-new-" i)) :name (str "n-" i) :namespace-id :ns1})]
      (is (nil? (uniq/check-fn-name-collisions!
                  storage :b1 :fn (conj (vec shapes)
                                        {:id :f-x :name "renamed" :namespace-id :ns2}))))
      (is (= 1 (get @calls [:query-entities :fn-version])))
      (is (= 1 (get @calls [:read-entities :fn])))
      (is (nil? (get @calls [:read-entity :fn])) "no per-candidate resolve"))))


(deftest fn-name-collision-short-circuits
  (testing "non-:fn entities and anonymous fns never touch storage"
    (is (nil? (uniq/check-fn-name-collision!
                (loud-storage) :b1 :fn-slot {:id :x :name "whatever"})))
    (is (nil? (uniq/check-fn-name-collision!
                (loud-storage) :b1 :fn {:id :x})))))


;; === check-list-item-position-collisions! ===

(defn- override-db
  []
  {:branch {:b1 {:id :b1}}
   :resource-override {:o-live {:id :o-live}
                       :o-dead {:id :o-dead}}
   :resource-override-version
   {:ov-live {:id :ov-live :override-id :o-live :branch-id :b1
              :path "/editor.js" :created-at 1}
    :ov-dead-1 {:id :ov-dead-1 :override-id :o-dead :branch-id :b1
                :path "/gone.css" :created-at 1}
    :ov-dead-2 {:id :ov-dead-2 :override-id :o-dead :branch-id :b1
                :path "/gone.css" :created-at 2 :deleted-at 2}}})


(deftest resource-override-path-collision-test
  (with-isolated-chain-cache
    (let [storage (mem-storage (override-db))]
      (testing "a live override's path collides"
        (let [data (err-data #(uniq/check-resource-override-path-collision!
                                storage :b1 :resource-override
                                {:id :o-new :path "/editor.js"}))]
          (is (= :constraint-violation/resource-override-path-collision
                 (:type data)))
          (is (= [:o-live] (:colliding-ids data)))
          (is (= "/editor.js" (:path data)))))

      (testing "a tombstoned override's path is free again"
        (is (nil? (uniq/check-resource-override-path-collision!
                    storage :b1 :resource-override
                    {:id :o-new :path "/gone.css"}))))

      (testing "self-update of the live override does not collide"
        (is (nil? (uniq/check-resource-override-path-collision!
                    storage :b1 :resource-override
                    {:id :o-live :path "/editor.js"})))))))


(deftest resource-override-path-collision-short-circuits
  (is (nil? (uniq/check-resource-override-path-collision!
              (loud-storage) :b1 :fn {:id :x :path "/y"})))
  (is (nil? (uniq/check-resource-override-path-collision!
              (loud-storage) :b1 :resource-override {:id :x}))))


;; === advisory-lock key builder ===
;;
;; Only the KEY construction is unit-testable — taking the lock itself
;; is a pg_advisory_xact_lock call and stays integration-covered.

(deftest collision-lock-key-fn-test
  (testing "a named :fn write yields the (namespace, name) key"
    (is (= "fn-name|ns1|taken"
           (uniq/collision-lock-key "b1" :fn {:name "taken" :namespace-id "ns1"}))))

  (testing "the branch is not in it — a write collides with the branches forked off it"
    (is (= (uniq/collision-lock-key "main" :fn {:name "taken" :namespace-id "ns1"})
           (uniq/collision-lock-key "feature" :fn {:name "taken" :namespace-id "ns1"}))))

  (testing "root fns (nil namespace) still key deterministically"
    (is (= "fn-name||taken"
           (uniq/collision-lock-key "b1" :fn {:name "taken"}))))

  (testing "anonymous fns and entities that can't collide need no lock"
    (is (nil? (uniq/collision-lock-key "b1" :fn {})))
    (is (nil? (uniq/collision-lock-key "b1" :fn-slot {:name "x"})))))


(deftest collision-lock-key-resource-override-test
  (is (= "resource-override-path|/editor.js"
         (uniq/collision-lock-key "b1" :resource-override {:path "/editor.js"})))
  (is (nil? (uniq/collision-lock-key "b1" :resource-override {})))
  (is (nil? (uniq/collision-lock-key "b1" :fn {:path "/x"}))))


(deftest overlapping-input-addresses-share-a-lock
  (let [root (random-uuid)
        parent (uniq/collision-lock-key "b1" :input-binding {:target-path [root]})
        child (uniq/collision-lock-key "b1" :input-binding {:target-path [root (random-uuid)]})]
    (is (some? parent))
    (is (= parent child))))


(deftest row-lock-keys-are-bounded-and-stable-test
  (let [ids (repeatedly 5000 random-uuid)
        ks (uniq/row-lock-keys "b1" :fn-slot ids)]
    (testing "thousands of rows take a bounded number of locks"
      (is (<= (count ks) 256)))
    (testing "the same row always maps to the same key"
      (is (= (uniq/row-lock-keys "b1" :fn-slot [(first ids)])
             (uniq/row-lock-keys "b1" :fn-slot [(first ids)]))))
    (testing "keys are per branch and entity"
      (is (not= (uniq/row-lock-keys "b1" :fn [(first ids)])
                (uniq/row-lock-keys "b2" :fn [(first ids)]))))))


(deftest xact-lock-takes-a-bounded-number-of-locks-test
  ;; A transaction holding one lock per key ran a managed Postgres out of
  ;; its lock table on the boot sync of ~6000 fns (prod, 2026-09-24).
  (let [issued (atom nil)
        ks (map #(str "fn|ns|name-" %) (range 6000))]
    (binding [util/*jdbc-override*
              {:execute! (fn [_ [_sql arr] _opts] (reset! issued (vec arr)) [])}]
      (uniq/xact-lock! ::conn ks))
    (testing "thousands of keys take a bounded number of locks"
      (is (<= (count @issued) 256)))
    (testing "the same key always takes the same lock"
      (is (= (uniq/advisory-key "fn|ns|name-1") (uniq/advisory-key "fn|ns|name-1"))))
    (testing "sorted, so two transactions never lock in opposite orders"
      (is (= (sort @issued) @issued)))))


(deftest advisory-keys-stay-in-their-group-test
  ;; Writes take their locks group by group — branch → row → collision —
  ;; in separate statements; that order is what rules out a wait cycle. A
  ;; key must therefore never share a lock with another group's key
  ;; (a19696f6 folded every group into one bucket space and made
  ;; row-then-collision vs collision-then-row a possible deadlock).
  (let [ks (concat ["branch|b1" "branch|b2"]
                   (uniq/row-lock-keys "b1" :fn (repeatedly 500 random-uuid))
                   (map #(str "fn-name|ns|n" %) (range 3000))
                   (map #(str "item|" %) (range 3000))
                   (map #(str "resource-override-path|p" %) (range 3000)))
        by-group (group-by #(first (str/split (uniq/advisory-key %) #"\|" 2)) ks)]
    (testing "every lock stays inside the key's own group"
      (is (every? (fn [k]
                    (= (first (str/split k #"\|" 2))
                       (first (str/split (uniq/advisory-key k) #"\|" 2))))
                  ks)))
    (testing "branch and row keys pass through untouched"
      (is (= "branch|b1" (uniq/advisory-key "branch|b1"))))
    (testing "each collision group is bounded"
      (doseq [g ["fn-name" "item" "resource-override-path"]]
        (is (<= (count (set (map uniq/advisory-key (get by-group g)))) 256) g)))))


(deftest xact-lock-takes-groups-in-rank-order-test
  ;; branch → row → ident → collision in ONE statement too: a create takes
  ;; its identity and collision keys together, a branch delete its branch
  ;; lock and then identity keys — a lexicographic sort put `fn-name|…`
  ;; before `ident|…` and made the two orders cross.
  (let [issued (atom nil)
        ident (first (uniq/identity-lock-keys :fn [(random-uuid)]))]
    (binding [util/*jdbc-override*
              {:execute! (fn [_ [_sql arr] _opts] (reset! issued (vec arr)) [])}]
      (uniq/xact-lock! ::conn ["fn-name|ns|a" ident "row|b1|fn|3" "branch|b1"]))
    (is (= ["branch|b1" "row|b1|fn|3" ident] (take 3 @issued)))
    (is (= "ident" (first (str/split ident #"\|" 2))) "identity keys pass through")
    (is (= ident (uniq/advisory-key ident)))))


(deftest identity-lock-keys-are-bounded-and-cover-referenced-slots-test
  (let [ids (repeatedly 5000 random-uuid)]
    (is (<= (count (uniq/identity-lock-keys :fn ids)) 64))
    (is (= #{} (uniq/write-identity-lock-keys :fn [{:slot-id (first ids)}]))
        "an fn write (no :id here) names no slot")
    (is (contains? (uniq/write-identity-lock-keys :fn-slot [{:id (second ids) :slot-id (first ids)}])
                   (first (uniq/identity-lock-keys :slot [(first ids)])))
        "a fn-slot write locks the slot it exposes")))


(deftest xact-lock-without-connection-is-a-no-op-test
  (is (nil? (uniq/xact-lock! nil ["k"])))
  (is (nil? (uniq/xact-lock! ::conn [])) "no keys → no statement"))
