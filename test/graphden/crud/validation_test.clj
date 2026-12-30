(ns graphden.crud.validation-test
  "DB-backed tests for the server-side write-time guards in
   `graphden.crud.validation` — cycle detection, MI-collision,
   constraint validation, and the `write-rej` aggregator.

   Follows the container pattern of `crud-tighten-test`: a shared
   PostgreSQL container, a fresh storage per test."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.validation :as v]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records :as records]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (setup/create-container-fixture))


;; ============================================================================
;; Storage scenario helpers
;; ============================================================================

(defn- reference!
  [storage owner slot target]
  (setup/create-input! storage owner [slot] {:expression-kind "ref" :ref-fn-id target}))


(defn- cyclic-ref-graph!
  "Build the canonical 3-fn ref cycle used by `constraints-test`:
   composed a / b / c all inheriting one base-fn, with bindings
   b.x→c and c.x→a. Validating an a→b edge then closes a→b→c→a.
   Returns `{:a :b :c :slot-x}` ids."
  [storage]
  (let [base   (setup/create-base-fn! storage "cyc-base")
        slot-x (setup/create-slot! storage "x" (:id base))
        _      (setup/attach-slot! storage (:id base) (:id slot-x) 0)
        a      (setup/create-composed-fn! storage "cyc-a" (:id base))
        b      (setup/create-composed-fn! storage "cyc-b" (:id base))
        c      (setup/create-composed-fn! storage "cyc-c" (:id base))]
    (reference! storage (:id b) (:id slot-x) (:id c))
    (reference! storage (:id c) (:id slot-x) (:id a))
    {:a (:id a) :b (:id b) :c (:id c) :slot-x (:id slot-x)}))


;; ============================================================================
;; cycle-check-pair
;; ============================================================================

(deftest cycle-check-pair-test
  (testing "nil owner or nil ref → nil (nothing to check)"
    (let [storage (setup/create-test-storage)]
      (try
        (let [f (setup/create-base-fn! storage "cp-a")]
          (is (nil? (v/cycle-check-pair storage nil (:id f))))
          (is (nil? (v/cycle-check-pair storage (:id f) nil))))
        (finally (sp/close storage)))))

  (testing "two unrelated fns → no cycle"
    (let [storage (setup/create-test-storage)]
      (try
        (let [a (setup/create-base-fn! storage "cp-x")
              b (setup/create-base-fn! storage "cp-y")]
          (is (nil? (v/cycle-check-pair storage (:id a) (:id b)))))
        (finally (sp/close storage)))))

  (testing "self-reference is allowed (recursion, depth-bounded at runtime)"
    (let [storage (setup/create-test-storage)]
      (try
        (let [a (setup/create-base-fn! storage "cp-self")]
          (is (nil? (v/cycle-check-pair storage (:id a) (:id a)))))
        (finally (sp/close storage)))))

  (testing "a→b that closes a→b→c→a is rejected"
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [a b]} (cyclic-ref-graph! storage)
              rej (v/cycle-check-pair storage a b)]
          (is (some? rej))
          (is (re-find #"[Dd]ependency cycle" (:reason rej))))
        (finally (sp/close storage))))))


;; ============================================================================
;; mi-collision-check / mi-collision-rej
;; ============================================================================

(deftest mi-collision-check-test
  (testing "fewer than two parents cannot collide"
    (let [storage (setup/create-test-storage)]
      (try
        (let [p (setup/create-base-fn! storage "mi-solo")]
          (is (nil? (v/mi-collision-check storage [(:id p)])))
          (is (nil? (v/mi-collision-check storage []))))
        (finally (sp/close storage)))))

  (testing "two parents exposing the SAME slot identity → no collision"
    (let [storage (setup/create-test-storage)]
      (try
        (let [p1   (setup/create-base-fn! storage "mi-shared-1")
              p2   (setup/create-base-fn! storage "mi-shared-2")
              slot (setup/create-slot! storage "shared" :int)]
          (setup/attach-slot! storage (:id p1) (:id slot) 0)
          (setup/attach-slot! storage (:id p2) (:id slot) 0)
          (is (nil? (v/mi-collision-check storage [(:id p1) (:id p2)]))))
        (finally (sp/close storage)))))

  (testing "two parents with distinct slots under the same name → collision"
    (let [storage (setup/create-test-storage)]
      (try
        (let [p1 (setup/create-base-fn! storage "mi-clash-1")
              p2 (setup/create-base-fn! storage "mi-clash-2")
              s1 (setup/create-slot! storage "dup" :int)
              s2 (setup/create-slot! storage "dup" :text)]
          (setup/attach-slot! storage (:id p1) (:id s1) 0)
          (setup/attach-slot! storage (:id p2) (:id s2) 0)
          (let [rej (v/mi-collision-check storage [(:id p1) (:id p2)])]
            (is (some? rej))
            (is (re-find #"collision" (:reason rej)))))
        (finally (sp/close storage))))))


(deftest mi-collision-rej-test
  (testing "non-:fn writes pass through; :fn write with a colliding parent set is rejected"
    (let [storage (setup/create-test-storage)]
      (try
        (let [p1 (setup/create-base-fn! storage "mir-1")
              p2 (setup/create-base-fn! storage "mir-2")
              s1 (setup/create-slot! storage "n" :int)
              s2 (setup/create-slot! storage "n" :text)]
          (setup/attach-slot! storage (:id p1) (:id s1) 0)
          (setup/attach-slot! storage (:id p2) (:id s2) 0)
          (is (nil? (v/mi-collision-rej storage :slot {:parent-ids [(:id p1) (:id p2)]})))
          (is (nil? (v/mi-collision-rej storage :fn {:parent-ids [(:id p1)]})))
          (is (some? (v/mi-collision-rej storage :fn
                                         {:parent-ids [(:id p1) (:id p2)]}))))
        (finally (sp/close storage))))))


(deftest resolve-base-name-test
  (testing "a primitive id resolves to its own keyword"
    (let [storage (setup/create-test-storage)]
      (try
        (is (= :int (v/resolve-base-name storage (get setup/primitive-fn-ids :int))))
        (finally (sp/close storage)))))

  (testing "refinement-of-refinement descends to the primitive base"
    (let [storage (setup/create-test-storage)
          int-id  (get setup/primitive-fn-ids :int)]
      (try
        (let [pos  (sp/create-entity storage :fn
                                     {:name "rbn-pos" :parent-ids []
                                      :base-fn-id int-id :constraint [:> 0]})
              big  (sp/create-entity storage :fn
                                     {:name "rbn-big" :parent-ids []
                                      :base-fn-id (:id pos) :constraint [:> 100]})]
          (is (= :int (v/resolve-base-name storage (:id big)))))
        (finally (sp/close storage)))))

  (testing "a non-refinement fn → nil (chain dead-ends)"
    (let [storage (setup/create-test-storage)]
      (try
        (let [f (setup/create-base-fn! storage "rbn-plain")]
          (is (nil? (v/resolve-base-name storage (:id f)))))
        (finally (sp/close storage))))))


;; ============================================================================
;; constraint-shape-rej
;; ============================================================================

(deftest constraint-shape-rej-test
  (let [storage (setup/create-test-storage)
        int-id  (get setup/primitive-fn-ids :int)
        text-id (get setup/primitive-fn-ids :text)
        rej?    (fn [data] (v/constraint-shape-rej storage :fn data))]
    (try
      (testing "non-:fn entity / nil constraint → nil"
        (is (nil? (v/constraint-shape-rej storage :slot {:constraint [:union :int]})))
        (is (nil? (rej? {:constraint nil}))))

      (testing "constraint must be a vector"
        (is (re-find #"must be a vector" (:reason (rej? {:constraint "nope"})))))

      (testing "union shape rules"
        (is (re-find #"≥ 2 branches" (:reason (rej? {:constraint [:union :int]}))))
        (is (re-find #"duplicate"    (:reason (rej? {:constraint [:union :int :int]}))))
        (is (nil? (rej? {:constraint [:union :int :text]}))))

      (testing "variant shape rules"
        (is (re-find #"≥ 1" (:reason (rej? {:constraint [:variant]}))))
        (is (re-find #"pairs" (:reason (rej? {:constraint [:variant :ok]}))))
        (is (re-find #"duplicate tags"
                     (:reason (rej? {:constraint [:variant :ok :int :ok :text]}))))
        (is (nil? (rej? {:constraint [:variant :ok :int :err :text]}))))

      (testing ":and / :or need at least one operand"
        (is (re-find #"≥ 1 operand" (:reason (rej? {:constraint [:and]}))))
        (is (nil? (rej? {:constraint [:and [:> 0]]}))))

      (testing "fn-type constraint shape"
        (is (re-find #"args-map"
                     (:reason (rej? {:constraint [:fn :int]}))))
        (is (re-find #"both args-map and return-type"
                     (:reason (rej? {:constraint [:fn {}]}))))
        (is (nil? (rej? {:constraint [:fn {} :int]}))))

      (testing "refinement op must be legal on the resolved base type"
        (is (re-find #"not legal on base type"
                     (:reason (rej? {:constraint [:>= 0] :base-fn-id text-id}))))
        (is (nil? (rej? {:constraint [:> 0] :base-fn-id int-id}))))
      (finally (sp/close storage)))))


;; ============================================================================
;; resolve-constraint-refs-to-ids
;; ============================================================================

(deftest resolve-constraint-refs-to-ids-test
  (testing "empty name set → empty id set"
    (let [storage (setup/create-test-storage)]
      (try
        (is (= #{} (v/resolve-constraint-refs-to-ids storage #{})))
        (finally (sp/close storage)))))

  (testing "known names resolve to ids; unknown names are dropped"
    (let [storage (setup/create-test-storage)]
      (try
        (let [a (setup/create-base-fn! storage "rcr-type-a")
              b (setup/create-base-fn! storage "rcr-type-b")
              ids (v/resolve-constraint-refs-to-ids
                    storage #{"rcr-type-a" "rcr-type-b" "rcr-nonexistent"})]
          (is (= #{(:id a) (:id b)} ids)))
        (finally (sp/close storage))))))


;; ============================================================================
;; cycle-check-rej / write-rej
;; ============================================================================

(deftest unchanged-fn-dependencies-test
  (let [row {:id (random-uuid) :name "example" :parent-ids [(random-uuid)]}
        current (atom row)
        check #(v/cycle-check-rej nil :fn %)]
    (with-redefs [sp/read-entity (fn [_ kind id]
                                   (when (and (= kind :fn) (= id (:id row))) @current))
                  v/cycle-check-pair (fn [_ _ _] :walk)]
      (is (nil? (check (assoc row :description "updated" :branch-local? true))))
      (doseq [k [:base-fn-id :element-fn-id :return-type-fn-id :input-type-fn-id]]
        (is (= :walk (check (assoc row k (random-uuid))))))
      (is (= :walk (check (assoc row :parent-ids [(random-uuid)]))))
      (is (= :walk (check (assoc row :name "other"))))
      (is (= :walk (check (assoc row :constraint [:union]))))
      (reset! current (assoc row :parent-ids []))
      (is (= :walk (check row)))
      (reset! current nil)
      (is (= :walk (check row))))))


(deftest cycle-check-rej-test
  (testing ":input-binding ref-fn-id that closes a cycle is rejected"
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [a b]} (cyclic-ref-graph! storage)]
          ;; a→b would close a→b→c→a.
          (is (some? (v/cycle-check-rej storage :input-binding
                                        {:fn-id a :ref-fn-id b})))
          ;; b→b self-ref, and an unrelated edge, are fine.
          (is (nil? (v/cycle-check-rej storage :input-binding
                                       {:fn-id b :ref-fn-id b}))))
        (finally (sp/close storage)))))

  (testing "a ref into a :fn-ref slot is an IDENTITY edge — no cycle, no walk"
    ;; The same a→b edge that closes a→b→c→a through a call slot is
    ;; legal through a `:fn-ref` slot: the target is named, never
    ;; evaluated. Before the skip, naming the editor's own listener
    ;; from a lesson-37 fn walked the whole app closure and answered
    ;; `chain-too-deep`.
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [a b slot-x]} (cyclic-ref-graph! storage)
              slot-s (setup/create-slot! storage "s" :fn-ref)]
          (is (some? (v/cycle-check-rej storage :input-binding
                                        {:fn-id a :target-path [slot-x] :ref-fn-id b}))
              "through the call slot the edge still closes the cycle")
          (is (nil? (v/cycle-check-rej storage :input-binding
                                       {:fn-id a :target-path [(str (random-uuid)) (str (:id slot-s))] :ref-fn-id b}))
              "through the identity slot it is not a dependency")
          (is (nil? (v/cycle-check-rej storage :input-binding
                                       {:fn-id a :target-path [slot-x] :ref-fn-id b
                                        :type-override-fn-id (:type-fn-id slot-s)}))
              "a binding-level override to :fn-ref makes the edge identity too")
          (is (some? (v/cycle-check-rej storage :input-binding
                                        {:fn-id a :target-path [(:id slot-s)] :ref-fn-id b
                                         :type-override-fn-id (:type-fn-id
                                                                (sp/read-entity storage :slot slot-x))}))
              "and an override away from :fn-ref makes it a call edge again"))
        (finally (sp/close storage))))))


(deftest write-rej-test
  (testing "aggregates cycle rejection with the dependency-cycle type tag"
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [a b]} (cyclic-ref-graph! storage)
              rej (v/write-rej storage :input-binding {:fn-id a :ref-fn-id b})]
          (is (= :constraint-violation/dependency-cycle (:type rej)))
          (is (string? (:reason rej))))
        (finally (sp/close storage)))))

  (testing "aggregates constraint-shape rejection with its type tag"
    (let [storage (setup/create-test-storage)]
      (try
        (let [rej (v/write-rej storage :fn {:constraint [:union :int]})]
          (is (= :constraint-violation/constraint-shape (:type rej))))
        (finally (sp/close storage)))))

  (testing "a clean write → nil"
    (let [storage (setup/create-test-storage)]
      (try
        (let [a (setup/create-base-fn! storage "wr-clean-a")
              b (setup/create-base-fn! storage "wr-clean-b")]
          (is (nil? (v/write-rej storage :input-binding
                                 {:fn-id (:id a) :ref-fn-id (:id b)}))))
        (finally (sp/close storage))))))


;; =============================================================================
;; route-handler-shape-rej — the bare-route handler calling convention
;; =============================================================================

(defn- bare-route-scenario!
  "Arbitrary owner and field labels with a physical Ring handler projection."
  [storage]
  (let [owner #(-> (setup/create-base-fn! storage %) :id)
        slot #(-> (setup/create-slot! storage % :any) :id)
        route (owner "example-route")
        list-owner (owner "pair")
        method (owner "verb")
        adapter (owner "entry")
        local (slot "callback-source")
        destination (slot "callback-target")
        edge (fn [id port to] (:id (reference! storage id (slot port) to)))
        scope [(edge route "components" list-owner)
               (edge list-owner "item-1" method)
               (edge method "value" adapter)]]
    (setup/bind-value! storage adapter (slot "key") "handler")
    (setup/create-input! storage adapter [(slot "value")]
                         {:expression-kind "projection" :projection-path [destination] :projection-scope-path []})
    (setup/create-input! storage route [destination]
                         {:scope-path scope :expression-kind "projection" :projection-path [local] :projection-scope-path []})
    {:route route :handler-slot local :other-slot (slot "path")}))


(defn- fn-with-params!
  [storage fn-name lambda-params]
  (sp/create-entity storage :fn
                    (cond-> {:id (records/fn-id nil (keyword fn-name))
                             :name fn-name
                             :parent-ids nil}
                      (some? lambda-params) (assoc :lambda-params lambda-params))))


(deftest route-handler-shape-rej-binding-test
  (testing "binding a handler onto a bare route's :handler slot"
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [route handler-slot other-slot]} (bare-route-scenario! storage)
              bad (fn-with-params! storage "rhs-bad" ["request" "limit"])
              good-req (fn-with-params! storage "rhs-good-req" ["request"])
              good-empty (fn-with-params! storage "rhs-good-empty" [])
              derived (fn-with-params! storage "rhs-derived" nil)]
          (let [rej (v/write-rej storage :input-binding {:fn-id route
                                                         :target-path [handler-slot]
                                                         :ref-fn-id (:id bad)})]
            (is (= :constraint-violation/route-handler-shape (:type rej))
                "a 2+-param declared shape mis-binds the raw ring request")
            (is (string? (:reason rej))))
          (is (nil? (v/write-rej storage :input-binding {:fn-id route
                                                         :target-path [handler-slot]
                                                         :ref-fn-id (:id good-req)}))
              "[:request] threads correctly")
          (is (nil? (v/write-rej storage :input-binding {:fn-id route
                                                         :target-path [handler-slot]
                                                         :ref-fn-id (:id good-empty)}))
              "[] (static response) threads correctly")
          (is (nil? (v/write-rej storage :input-binding {:fn-id route
                                                         :target-path [handler-slot]
                                                         :ref-fn-id (:id derived)}))
              "nil lambda-params = derived, validated by the compile pipeline")
          (is (nil? (v/write-rej storage :input-binding {:fn-id route
                                                         :target-path [other-slot]
                                                         :ref-fn-id (:id bad)}))
              "a non-:handler slot doesn't carry the contract"))
        (finally (sp/close storage)))))

  (testing "a bad-shaped handler bound at a NON-bare-route fn passes"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base (setup/create-base-fn! storage "rhs-plain-base")
              hslot (setup/create-slot! storage "handler" :any)
              _ (setup/attach-slot! storage (:id base) (:id hslot) 0)
              owner (setup/create-composed-fn! storage "rhs-plain-owner" (:id base))
              bad (fn-with-params! storage "rhs-bad-elsewhere" ["oops"])]
          (is (nil? (v/write-rej storage :input-binding {:fn-id (:id owner)
                                                         :target-path [(:id hslot)]
                                                         :ref-fn-id (:id bad)}))
              "only the :get-route/:post-route closure carries the raw
               positional calling convention"))
        (finally (sp/close storage))))))


(deftest route-handler-shape-rej-fn-update-test
  (testing "declaring a bad shape on a fn already bound as a bare-route handler"
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [route handler-slot]} (bare-route-scenario! storage)
              h (fn-with-params! storage "rhs-live" ["request"])]
          (reference! storage route handler-slot (:id h))
          (let [rej (v/write-rej storage :fn {:id (:id h)
                                              :lambda-params ["request" "limit"]})]
            (is (= :constraint-violation/route-handler-shape (:type rej))
                "the reverse lookup finds the bare-route :handler use"))
          (is (nil? (v/write-rej storage :fn {:id (:id h)
                                              :lambda-params ["request"]}))
              "a valid shape passes")
          (is (nil? (v/write-rej storage :fn {:id (records/fn-id nil :rhs-unbound)
                                              :lambda-params ["whatever"]}))
              "a fn not referenced as any handler declares what it likes"))
        (finally (sp/close storage))))))


;; =============================================================================
;; reparent-cross-branch-rej — parent-set edits require that no OTHER
;; branch holds live versions of the fn (root with converged branches,
;; or a fn born on the request branch and never seen elsewhere)
;; =============================================================================

(deftest reparent-cross-branch-gate-test
  (let [storage (setup/create-versioned-test-storage)]
    (try
      (let [p1 (setup/create-base-fn! storage "rcb-parent-1")
            p2 (setup/create-base-fn! storage "rcb-parent-2")
            f (sp/create-entity storage :fn {:name "rcb-child"
                                             :parent-ids [(:id p1)]})
            reparent {:id (:id f) :parent-ids [(:id p2)]}]
        (testing "root branch, no diverging versions → allowed"
          (is (nil? (v/write-rej storage :fn reparent))))
        (testing "parent-preserving update → allowed anywhere"
          (is (nil? (v/write-rej storage :fn {:id (:id f)
                                              :parent-ids [(:id p1)]
                                              :description "relabel"}))))
        (testing "off-root branch, fn resolved by root → rejected"
          (let [b (vs/create-branch! storage "rcb-feature")
                on-b (vs/switch-branch storage (:id b))]
            (is (re-find #"root branch"
                         (:reason (v/write-rej on-b :fn reparent))))
            (testing "…and a version row written on that branch blocks
                      the ROOT-side re-parent too"
              (sp/update-entity on-b :fn (:id f) {:description "branch edit"})
              (let [rej (v/write-rej storage :fn reparent)]
                (is (some? rej))
                (is (re-find #"rcb-feature" (:reason rej))
                    "the diverging branch is named in the reason")))
            (testing "branch-born fn (no other branch holds versions) →
                      allowed off-root — the branch-isolated tutorial's
                      create-then-set-parent flow"
              (let [born (sp/create-entity on-b :fn {:name "rcb-branch-born"
                                                     :parent-ids [(:id p1)]})]
                (is (nil? (v/write-rej on-b :fn {:id (:id born)
                                                 :parent-ids [(:id p2)]})))))))
        (testing "bare fn born off-root gets its FIRST parent assigned →
                  allowed (the exact lesson-01 shape)"
          (let [b2 (vs/create-branch! storage "rcb-tutorial")
                on-b2 (vs/switch-branch storage (:id b2))
                bare (sp/create-entity on-b2 :fn {:name "rcb-bare"})]
            (is (nil? (v/write-rej on-b2 :fn {:id (:id bare)
                                              :parent-ids [(:id p1)]}))))))
      (finally (sp/close storage)))))


;; =============================================================================
;; resolver-rej — generic resolver bindings can't launder hidden markers
;; =============================================================================

(deftest resolver-rej-test
  (let [storage (setup/create-versioned-test-storage)]
    (try
      (let [plain (setup/create-base-fn! storage "rr-plain" :text)
            plain-slot (setup/create-slot! storage "s" :text)
            _ (setup/attach-slot! storage (:id plain) (:id plain-slot) 0)
            owner (setup/create-base-fn! storage "rr-owner" :any)
            owner-slot (setup/create-slot! storage "x" :text)
            _ (setup/attach-slot! storage (:id owner) (:id owner-slot) 0)]
        (testing "nonexistent resolver → rejected"
          (is (re-find #"does not resolve"
                       (:reason (v/write-rej storage :input-binding
                                             {:fn-id (:id owner)
                                              :resolver-fn-id (random-uuid)
                                              :value "v" :value-present true})))))
        (testing "plain resolver into plain slot → allowed"
          (is (nil? (v/write-rej storage :input-binding
                                 {:fn-id (:id owner)
                                  :resolver-fn-id (:id plain)
                                  :value "v" :value-present true}))))
        (testing "hidden resolver results require a matching field in the caller's ancestry"
          (let [child (setup/create-composed-fn! storage "rr-child" (:id owner))
                command {:fn-id (:id child) :target-path [(:id owner-slot)] :scope-path []
                         :resolver-fn-id (:id plain) :value "path" :value-present true}
                types {(:id plain) {:return [:secret :text]}
                       (:id owner) {:args {:x [:secret :text]}}}]
            (binding [registry/*rich-types-override* (atom {:by-id types})]
              (is (nil? (v/write-rej storage :input-binding command)))
              (is (some? (v/write-rej storage :input-binding (assoc command :target-path [(:id plain-slot)])))))
            (binding [registry/*rich-types-override* (atom {:by-id (assoc types (:id owner) {:args {:x :text}})})]
              (is (some? (v/write-rej storage :input-binding command))))))
        (testing "resolver without a stored input → rejected (classify-slot
                  would silently treat the slot as free)"
          (is (re-find #"stored input"
                       (:reason (v/write-rej storage :input-binding
                                             {:fn-id (:id owner)
                                              :resolver-fn-id (:id plain)})))))
        (testing "SELF-resolver → rejected as a cycle (unbounded recursion
                  at first force; write guard mirrors forward-deps-of)"
          (is (some? (v/write-rej storage :input-binding
                                  {:fn-id (:id owner)
                                   :target-path [(:id owner-slot)]
                                   :resolver-fn-id (:id owner)
                                   :value "v" :value-present true})))))
      (finally (sp/close storage)))))


(deftest branch-local-rej-test
  (testing "declaring :branch-local? false under a sticky-local ancestor is refused"
    (let [storage (setup/create-test-storage)]
      (try
        (let [root  (setup/create-base-fn! storage "bl-root")
              _     (sp/update-entity storage :fn (:id root) {:branch-local? true})
              mid   (setup/create-composed-fn! storage "bl-mid" (:id root))
              leaf  (setup/create-composed-fn! storage "bl-leaf" (:id mid))
              other (setup/create-base-fn! storage "bl-other")]
          (is (= :constraint-violation/branch-local-widening
                 (:type (v/write-rej storage :fn {:id (:id leaf) :branch-local? false})))
              "a PUT that only carries the flag reads the stored parents — two levels up")
          (is (re-find #"bl-root" (:reason (v/write-rej storage :fn {:id (:id leaf) :branch-local? false})))
              "the refusal names the seed")
          (is (nil? (v/write-rej storage :fn {:id (:id leaf) :branch-local? true}))
              "saying true under a true ancestor changes nothing and is fine")
          (is (nil? (v/write-rej storage :fn {:id (:id other) :branch-local? false}))
              "a fn with no sticky ancestor may say false")
          (is (nil? (v/write-rej storage :fn {:id (:id leaf) :branch-local? false
                                              :parent-ids [(:id other)]}))
              "a re-parenting write is judged by the parents it declares")
          (is (= :constraint-violation/branch-local-widening
                 (:type (v/write-rej storage :fn {:id (:id other) :branch-local? false
                                                  :parent-ids [(:id root)]})))
              "…in both directions"))
        (finally (sp/close storage))))))


(deftest mi-collision-ignores-rename-views-test
  (testing "a renamed VIEW and the slot it renames are one arg — two axes over the same renamed base do not collide"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base  (setup/create-base-fn! storage "rv-base")
              value (setup/create-slot! storage "value" :text)
              _     (setup/attach-slot! storage (:id base) (:id value) 0)
              ;; `rv-mid` renames :value → :body the way `ring-response` does
              ;; (a view slot whose source-slot-id points at the base slot).
              mid   (setup/create-composed-fn! storage "rv-mid" (:id base))
              view  (setup/create-slot! storage "body" :text)
              _     (sp/update-entity storage :slot (:id view) {:source-slot-id (:id value)})
              _     (setup/attach-slot! storage (:id mid) (:id view) 0)
              ax1   (setup/create-composed-fn! storage "rv-ax1" (:id mid))
              ax2   (setup/create-composed-fn! storage "rv-ax2" (:id mid))]
          (is (nil? (v/mi-collision-check storage [(:id ax1) (:id ax2)]))
              "the view and its source count once — no collision on :body"))
        (finally (sp/close storage)))))
  (testing "two genuinely distinct slots under one name still collide"
    (let [storage (setup/create-test-storage)]
      (try
        (let [p1 (setup/create-base-fn! storage "rv-clash-1")
              p2 (setup/create-base-fn! storage "rv-clash-2")
              s1 (setup/create-slot! storage "body" :text)
              s2 (setup/create-slot! storage "body" :int)]
          (setup/attach-slot! storage (:id p1) (:id s1) 0)
          (setup/attach-slot! storage (:id p2) (:id s2) 0)
          (is (re-find #"collision" (:reason (v/mi-collision-check storage [(:id p1) (:id p2)])))))
        (finally (sp/close storage))))))
