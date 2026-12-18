(ns ^:serial graphden.crud.type-check-test
  "Tests for `graphden.crud.type-check` — the save-time type guards
   and type-row chain walkers behind the web/crud endpoints.

   `rich-type-from-row` is pure (no fixture); the rest reconstruct
   EDN-shape fn-defs from DB rows, so they use the shared container."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.type-check :as tc]
    [graphden.executor.compile.deps :as deps]
    [graphden.executor.context :as exec-ctx]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.types.diagnostics :as diag]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once
  (setup/create-container-fixture)
  ;; `record-rich-types(-raw)!` writes by this ns leak into sibling
  ;; integration tests otherwise — see check-test for the same fix.
  exec/with-isolated-rich-types)


;; ============================================================================
;; rich-type-from-row — pure
;; ============================================================================

(deftest rich-type-from-row-test
  (let [int-row  {:id :int-id :name "int" :parent-ids []}
        text-row {:id :text-id :name "text" :parent-ids []}
        fns      {:int-id int-row :text-id text-row}]
    (testing "nil row → nil"
      (is (nil? (tc/rich-type-from-row nil fns))))

    (testing "primitive row → its keyword"
      (is (= :int (tc/rich-type-from-row int-row fns))))

    (testing "refinement walks base-fn-id"
      (is (= [:refine :int [:> 0]]
             (tc/rich-type-from-row {:base-fn-id :int-id :constraint [:> 0]}
                                    fns))))

    (testing "value-carrying constraints preserve their string values"
      ;; The storage codec already round-trips keyword operators and
      ;; leaves string values intact — `rich-type-from-row` must NOT
      ;; keywordize them. Regression: `[:not= ""]` once became
      ;; `[:not= :]`, silently making `:non-empty-text` accept `""`.
      (is (= [:refine :text [:not= ""]]
             (tc/rich-type-from-row {:base-fn-id :text-id :constraint [:not= ""]}
                                    fns)))
      (is (= [:refine :text [:= "x"]]
             (tc/rich-type-from-row {:base-fn-id :text-id :constraint [:= "x"]}
                                    fns)))
      (is (= [:refine :text [:in ["a" "b"]]]
             (tc/rich-type-from-row
               {:base-fn-id :text-id :constraint [:in ["a" "b"]]} fns)))
      (is (= [:refine :text [:matches "^[a-z]+$"]]
             (tc/rich-type-from-row
               {:base-fn-id :text-id :constraint [:matches "^[a-z]+$"]} fns))))

    (testing "list walks element-fn-id"
      (is (= [:list :int]
             (tc/rich-type-from-row {:element-fn-id :int-id} fns))))

    (testing "union surfaces its constraint verbatim"
      (is (= [:union :int :text]
             (tc/rich-type-from-row {:constraint [:union :int :text]} fns))))

    (testing "map / tuple constraints surface verbatim"
      (is (= [:map :keyword :int]
             (tc/rich-type-from-row {:constraint [:map :keyword :int]} fns)))
      (is (= [:tuple :text :int]
             (tc/rich-type-from-row {:constraint [:tuple :text :int]} fns))))

    (testing "variant constraint is desugared"
      (is (some? (tc/rich-type-from-row
                   {:constraint [:variant :ok :int :err :text]} fns))))

    (testing "base-fn (return-type-fn-id set, no type role) degrades to :jsonb"
      (is (= :jsonb
             (tc/rich-type-from-row {:name "add" :parent-ids []
                                     :return-type-fn-id :any-id}
                                    fns))))))


;; ============================================================================
;; resolve-type-fn-id / resolve-type-fn-id-or-throw
;; ============================================================================

(deftest resolve-type-fn-id-test
  (testing "blank input → nil"
    (let [storage (setup/create-test-storage)]
      (try
        (is (nil? (tc/resolve-type-fn-id storage "")))
        (is (nil? (tc/resolve-type-fn-id storage nil)))
        (finally (sp/close storage)))))

  (testing "a raw UUID string is returned as-is"
    (let [storage (setup/create-test-storage)
          u (random-uuid)]
      (try
        (is (= u (tc/resolve-type-fn-id storage (str u))))
        (finally (sp/close storage)))))

  (testing "a known type-row name resolves to its id"
    (let [storage (setup/create-test-storage)]
      (try
        (let [f (setup/create-base-fn! storage "rtfi-known")]
          (is (= (:id f) (tc/resolve-type-fn-id storage "rtfi-known"))))
        (finally (sp/close storage)))))

  (testing "a PRIMITIVE name resolves to the deterministic primitive id,
            even when a same-named user fn exists (per-ns names make the
            name query pick an arbitrary row — the type position must
            never land on the impostor)"
    (let [storage (setup/create-test-storage)]
      (try
        (let [impostor (setup/create-base-fn! storage "fn")]
          (is (= (ids/primitive-fn-id :fn)
                 (tc/resolve-type-fn-id storage "fn")))
          (is (not= (:id impostor)
                    (tc/resolve-type-fn-id storage "fn")))
          (is (= (ids/primitive-fn-id :int)
                 (tc/resolve-type-fn-id storage "int"))))
        (finally (sp/close storage)))))

  (testing "an unknown name throws :crud/unknown-type-ref"
    ;; The enum-typed `fn.name` column makes an unmatched name an
    ;; invalid enum value; `query-fn-by-name` swallows the resulting
    ;; `:validation-error/type-mismatch` so the function's own
    ;; documented `:crud/unknown-type-ref` is the error that surfaces.
    (let [storage (setup/create-test-storage)]
      (try
        (let [ex (try (tc/resolve-type-fn-id storage "rtfi-nope")
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (instance? clojure.lang.ExceptionInfo ex))
          (is (= :crud/unknown-type-ref (:type (ex-data ex)))))
        (finally (sp/close storage))))))


(deftest resolve-type-fn-id-or-throw-test
  (testing "known name → id"
    (let [storage (setup/create-test-storage)]
      (try
        (let [f (setup/create-base-fn! storage "rtfiot-known")]
          (is (= (:id f) (tc/resolve-type-fn-id-or-throw storage "rtfiot-known"))))
        (finally (sp/close storage)))))

  (testing "blank input → throws :type-row/unknown-type"
    (let [storage (setup/create-test-storage)]
      (try
        (let [ex (try (tc/resolve-type-fn-id-or-throw storage "")
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (instance? clojure.lang.ExceptionInfo ex))
          (is (= :type-row/unknown-type (:type (ex-data ex)))))
        (finally (sp/close storage))))))


;; ============================================================================
;; chain-fns-by-id / type-fn->rich-type
;; ============================================================================

(deftest type-fn->rich-type-test
  (testing "a primitive type-row resolves to its keyword"
    (let [storage (setup/create-test-storage)
          int-row (sp/read-entity storage :fn (get setup/primitive-fn-ids :int))]
      (try
        (is (= :int (tc/type-fn->rich-type storage int-row)))
        (finally (sp/close storage)))))

  (testing "a refinement row walks its base chain to the primitive"
    (let [storage (setup/create-test-storage)
          int-id  (get setup/primitive-fn-ids :int)]
      (try
        (let [pos (sp/create-entity storage :fn
                                    {:name "tfrt-pos" :parent-ids []
                                     :base-fn-id int-id :constraint [:> 0]})]
          (is (= [:refine :int [:> 0]]
                 (tc/type-fn->rich-type storage pos)))
          ;; chain-fns-by-id loaded the int row into the chain map.
          (is (contains? (tc/chain-fns-by-id storage pos) int-id)))
        (finally (sp/close storage))))))


;; ============================================================================
;; list-items-for-binding
;; ============================================================================

(deftest list-items-for-binding-test
  (testing "items come back ordered by position"
    (let [storage (setup/create-test-storage)]
      (try
        (let [f    (setup/create-base-fn! storage "lifb-fn")
              slot (setup/create-slot! storage "items" :int)
              b    (sp/create-entity storage :binding
                                     {:fn-id (:id f) :slot-id (:id slot)})]
          (sp/create-entity storage :binding-list-item
                            {:binding-id (:id b) :position 1 :value 20})
          (sp/create-entity storage :binding-list-item
                            {:binding-id (:id b) :position 0 :value 10})
          (let [items (tc/list-items-for-binding storage (:id b))]
            (is (= [0 1] (mapv :position items)))
            (is (= [10 20] (mapv :value items)))))
        (finally (sp/close storage))))))


;; ============================================================================
;; reconstruct-fn-def
;; ============================================================================

(deftest reconstruct-fn-def-test
  (testing "a base-fn (no parents) → nil — nothing to type-check"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base (setup/create-base-fn! storage "rfd-base")]
          (is (nil? (tc/reconstruct-fn-def storage (:id base)))))
        (finally (sp/close storage)))))

  (testing "single-parent composed fn with a value binding"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base  (setup/create-base-fn! storage "rfd-add")
              slot  (setup/create-slot! storage "a" :int)
              _     (setup/attach-slot! storage (:id base) (:id slot) 0)
              child (setup/create-composed-fn! storage "rfd-add-5" (:id base))
              _     (setup/bind-value! storage (:id child) (:id slot) 5)
              fd    (tc/reconstruct-fn-def storage (:id child))]
          (is (= :rfd-add-5 (:name fd)))
          (is (= :rfd-add (:parent fd)))
          (is (= {:a {:value 5}} (:args fd))))
        (finally (sp/close storage)))))

  (testing "a type-only binding preserves its narrowing without a rename or value"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base (setup/create-base-fn! storage "rfd-typed")
              slot (setup/create-slot! storage "value" :text)
              _ (setup/attach-slot! storage (:id base) (:id slot) 0)
              target (setup/create-base-fn! storage "rfd-narrow")
              child (setup/create-composed-fn! storage "rfd-typed-child" (:id base))]
          (sp/create-entity storage :binding {:id (random-uuid) :fn-id (:id child)
                                              :slot-id (:id slot)
                                              :type-override-fn-id (:id target)})
          (is (= {:value {:type (keyword "" "rfd-narrow")}}
                 (:args (tc/reconstruct-fn-def storage (:id child))))))
        (finally (sp/close storage)))))

  (testing "an owned typed free argument survives reconstruction without a binding"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base (setup/create-base-fn! storage "rfd-free-parent")
              child (setup/create-composed-fn! storage "rfd-free-child" (:id base))
              slot (setup/create-slot! storage "extra" :int)]
          (setup/attach-slot! storage (:id child) (:id slot) 0)
          (is (= {:extra {:type :int}}
                 (:args (tc/reconstruct-fn-def storage (:id child))))))
        (finally (sp/close storage)))))

  (testing "an unbound inherited type view keeps its source and narrowed type"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base (setup/create-base-fn! storage "rfd-view-parent")
              source (setup/create-slot! storage "handlers" :any)
              _ (setup/attach-slot! storage (:id base) (:id source) 0)
              child (setup/create-composed-fn! storage "rfd-view-child" (:id base))
              view (sp/create-entity storage :slot
                                     {:name "handlers"
                                      :source-slot-id (:id source)
                                      :type-fn-id (ids/primitive-fn-id :int)})]
          (setup/attach-slot! storage (:id child) (:id view) 0)
          (is (= {:handlers {:as :handlers :type :int}}
                 (:args (tc/reconstruct-fn-def storage (:id child))))))
        (finally (sp/close storage)))))

  (testing "a checked structured projection supplies the renamed membership as well as the binding"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base (setup/create-base-fn! storage "rfd-structured-parent")
              source (setup/create-slot! storage "handlers" :any)
              _ (setup/attach-slot! storage (:id base) (:id source) 0)
              descriptor (setup/create-base-fn! storage "rfd-structured-input")
              id (random-uuid)
              child (binding [access/*package-input-types* {id (:id descriptor)}]
                      (sp/create-entity storage :fn {:id id :name "rfd-structured-child" :parent-ids [(:id base)]
                                                     :input-type-fn-id (:id descriptor)}))
              view (sp/create-entity storage :slot {:name "callbacks" :source-slot-id (:id source)
                                                    :type-fn-id (ids/primitive-fn-id :int)})
              member (setup/attach-slot! storage (:id descriptor) (:id view) 0)
              projected {:fn-slots [(assoc member :fn-id (:id child))]
                         :bindings [{:id (random-uuid) :fn-id (:id child) :slot-id (:id source) :value-present false}]}]
          (is (= {:handlers {:as :callbacks :type :int}}
                 (:args (#'tc/reconstruct-fn-def* storage (:id child) nil (constantly projected))))))
        (finally (sp/close storage)))))

  (testing "ref binding surfaces as the bound fn's name keyword"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base   (setup/create-base-fn! storage "rfd-host")
              slot   (setup/create-slot! storage "h" :int)
              _      (setup/attach-slot! storage (:id base) (:id slot) 0)
              target (setup/create-base-fn! storage "rfd-target")
              child  (setup/create-composed-fn! storage "rfd-uses-ref" (:id base))
              _      (setup/bind-ref! storage (:id child) (:id slot) (:id target))
              fd     (tc/reconstruct-fn-def storage (:id child))]
          (is (= {:h :rfd-target} (:args fd))))
        (finally (sp/close storage)))))

  (testing "list binding surfaces as a vector of item shapes"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base  (setup/create-base-fn! storage "rfd-listhost")
              slot  (setup/create-slot! storage "xs" :int)
              _     (setup/attach-slot! storage (:id base) (:id slot) 0)
              child (setup/create-composed-fn! storage "rfd-list" (:id base))
              b     (sp/create-entity storage :binding
                                      {:fn-id (:id child) :slot-id (:id slot)})
              _     (sp/create-entity storage :binding-list-item
                                      {:binding-id (:id b) :position 0 :value 1})
              _     (sp/create-entity storage :binding-list-item
                                      {:binding-id (:id b) :position 1 :value 2})
              fd    (tc/reconstruct-fn-def storage (:id child))]
          (is (= {:xs [{:value 1 :literal? false}
                       {:value 2 :literal? false}]}
                 (:args fd))))
        (finally (sp/close storage)))))

  (testing "multi-inheritance composed fn → :parents vector"
    (let [storage (setup/create-test-storage)]
      (try
        (let [p1    (setup/create-base-fn! storage "rfd-p1")
              p2    (setup/create-base-fn! storage "rfd-p2")
              child (sp/create-entity storage :fn
                                      {:name "rfd-mi"
                                       :parent-ids [(:id p1) (:id p2)]})
              fd    (tc/reconstruct-fn-def storage (:id child))]
          (is (= [:rfd-p1 :rfd-p2] (:parents fd)))
          (is (nil? (:parent fd))))
        (finally (sp/close storage))))))


;; A parent living in a depth-3 namespace. The ns rows the reconstruct
;; batch-reads were only the fns' OWN namespaces, so a missing
;; grandparent contributed just its `:name` and the walk stopped:
;; `my.app.utils/helper` came out as `:app.utils/helper`, the registry
;; (bare + FULL qualified keys only) missed it, and `check-fn-def!`
;; skipped the fn silently — no diagnostic for an ill-typed binding.
(defn- deep-ns-parent!
  "`<prefix>-a.<prefix>-b.<prefix>-c` ns chain + a base fn `<prefix>-helper`
   in the leaf, with an `:int` slot `a`, registered like the sync path
   (qualified key from `:namespace`). Returns `{:base :slot :ns-path}`."
  [storage prefix]
  (let [a     (sp/create-entity storage :ns {:name (str prefix "-a")})
        b     (sp/create-entity storage :ns {:name (str prefix "-b") :parent-id (:id a)})
        c     (sp/create-entity storage :ns {:name (str prefix "-c") :parent-id (:id b)})
        path  (str prefix "-a." prefix "-b." prefix "-c")
        base  (sp/create-entity storage :fn
                                {:name (str prefix "-helper")
                                 :namespace-id (:id c)
                                 :parent-ids nil
                                 :return-type-fn-id (:id (setup/create-base-fn! storage (str prefix "-rt")))})
        slot  (setup/create-slot! storage "a" :int)]
    (setup/attach-slot! storage (:id base) (:id slot) 0)
    {:base base :slot slot :ns-path path}))


(deftest reconstruct-fn-def-deep-namespace-parent-test
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [base slot ns-path]} (deep-ns-parent! storage "rfdns")
            child (setup/create-composed-fn! storage "rfdns-child" (:id base))
            _     (setup/bind-value! storage (:id child) (:id slot) 5)]
        (testing "the parent's full dotted path is emitted, not a suffix"
          (is (= (keyword ns-path "rfdns-helper")
                 (:parent (tc/reconstruct-fn-def storage (:id child)))))))
      (finally (sp/close storage)))))


(deftest type-check-deep-namespace-parent-test
  (testing "an ill-typed binding on a child of a depth-3-ns fn is diagnosed"
    (binding [diag/*diagnostics-override* (atom {})]
      (let [storage (setup/create-test-storage)]
        (try
          (let [{:keys [base slot ns-path]} (deep-ns-parent! storage "tcdns")
                _     (registry/record-rich-types-raw!
                        (:id base) :tcdns-helper
                        {:return :int :args {:a :int} :effects #{}
                         :namespace ns-path})
                ;; A same-named fn elsewhere owns the BARE key — the
                ;; editor-world duplicate that makes only the qualified
                ;; key precise.
                _     (registry/record-rich-types-raw!
                        (random-uuid) :tcdns-helper
                        {:return :int :args {} :effects #{} :namespace "tcdns-other"})
                child (setup/create-composed-fn! storage "tcdns-child" (:id base))
                _     (setup/bind-value! storage (:id child) (:id slot) "hello")
                rej   (tc/type-check-fn-after-mutation! storage (:id child))]
            (is (= {:expected :int :actual :text :arg-name :a}
                   (select-keys (:diagnostic rej) [:expected :actual :arg-name]))))
          (finally (sp/close storage)))))))


;; The parent is itself EDITOR-created (never synced): its registry entry
;; comes from its own post-write check, which must dual-key it under the
;; qualified name too — else every child's qualified parent lookup misses
;; and the child's check is skipped.
(deftest type-check-editor-parent-in-namespace-test
  (testing "a child of an editor-created fn in a namespace is still checked"
    (binding [diag/*diagnostics-override* (atom {})]
      (let [storage (setup/create-test-storage)]
        (try
          (let [{:keys [base slot ns-path]} (deep-ns-parent! storage "tcedp")
                _      (registry/record-rich-types-raw!
                         (:id base) :tcedp-helper
                         {:return :int :args {:a :int} :effects #{}
                          :namespace ns-path})
                leaf   (:namespace-id base)
                mid    (sp/create-entity storage :fn
                                         {:name "tcedp-mid" :namespace-id leaf
                                          :parent-ids [(:id base)]})
                _      (is (nil? (tc/type-check-fn-after-mutation! storage (:id mid))))
                child  (setup/create-composed-fn! storage "tcedp-child" (:id mid))
                _      (setup/bind-value! storage (:id child) (:id slot) "hello")
                rej    (tc/type-check-fn-after-mutation! storage (:id child))]
            (is (= {:expected :int :actual :text :arg-name :a}
                   (select-keys (:diagnostic rej) [:expected :actual :arg-name]))))
          (finally (sp/close storage)))))))


;; ============================================================================
;; type-check-fn-after-mutation!
;; ============================================================================

(deftest type-check-fn-after-mutation-test
  (testing "a base-fn short-circuits to nil (no parents → nothing to check)"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base (setup/create-base-fn! storage "tcfam-base-only")]
          (is (nil? (tc/type-check-fn-after-mutation! storage (:id base)))))
        (finally (sp/close storage)))))

  (testing "a well-typed composed fn passes (returns nil)"
    (let [storage (setup/create-test-storage)]
      (try
        (let [base  (setup/create-base-fn! storage "tcfam-base")
              slot  (setup/create-slot! storage "a" :int)
              _     (setup/attach-slot! storage (:id base) (:id slot) 0)
              _     (registry/record-rich-types-raw!
                      :tcfam-base {:return :int :args {:a :int} :effects #{}})
              child (setup/create-composed-fn! storage "tcfam-child" (:id base))
              _     (setup/bind-value! storage (:id child) (:id slot) 5)]
          (is (nil? (tc/type-check-fn-after-mutation! storage (:id child)))))
        (finally (sp/close storage))))))


;; ============================================================================
;; Phase 0+1 — structured diagnostics + the per-branch store
;; ============================================================================

(deftest structured-diagnostic-on-mutation-test
  (testing "a broken mutation records a structured diagnostic; fixing clears it"
    (binding [diag/*diagnostics-override* (atom {})]
      (let [storage (setup/create-test-storage)]
        (try
          (let [base  (setup/create-base-fn! storage "diagfam-base")
                slot  (setup/create-slot! storage "a" :int)
                _     (setup/attach-slot! storage (:id base) (:id slot) 0)
                _     (registry/record-rich-types-raw!
                        :diagfam-base {:return :int :args {:a :int} :effects #{}})
                child (setup/create-composed-fn! storage "diagfam-child" (:id base))
                bind  (setup/bind-value! storage (:id child) (:id slot) "hello")
                rej   (tc/type-check-fn-after-mutation! storage (:id child))]
            ;; Phase 0 — the rejection map keeps :reason (message string)
            ;; and adds the cleaned structured ex-data under :diagnostic.
            (is (some? rej))
            (is (string? (:reason rej)))
            (is (= :int (get-in rej [:diagnostic :expected])))
            (is (= :text (get-in rej [:diagnostic :actual])))
            (is (= :a (get-in rej [:diagnostic :arg-name])))
            (is (string? (get-in rej [:diagnostic :message])))
            ;; Phase 1 — the same diagnostic landed in the store under
            ;; the storage's branch (nil = unversioned/base storage).
            (is (= [(:diagnostic rej)]
                   (diag/errors-for-fn nil (:id child))))
            (is (= 1 (diag/error-count nil)))
            ;; Fix the binding → re-check passes → entry cleared.
            (sp/update-entity storage :binding (:id bind) {:value 5})
            (is (nil? (tc/type-check-fn-after-mutation! storage (:id child))))
            (is (nil? (diag/errors-for-fn nil (:id child))))
            (is (zero? (diag/error-count nil))))
          (finally (sp/close storage)))))))


(deftest diagnostics-branch-scoping-test
  (testing "a versioned storage records under ITS branch, absent elsewhere"
    (binding [diag/*diagnostics-override* (atom {})]
      (let [vstorage (setup/create-versioned-test-storage)]
        (try
          (let [branch-a (vs/current-branch-id vstorage)
                base  (setup/create-base-fn! vstorage "diagbr-base")
                slot  (setup/create-slot! vstorage "n" :int)
                _     (setup/attach-slot! vstorage (:id base) (:id slot) 0)
                _     (registry/record-rich-types-raw!
                        :diagbr-base {:return :int :args {:n :int} :effects #{}})
                child (setup/create-composed-fn! vstorage "diagbr-child" (:id base))
                _     (setup/bind-value! vstorage (:id child) (:id slot) "nope")
                rej   (tc/type-check-fn-after-mutation! vstorage (:id child))]
            (is (some? rej))
            (is (some? branch-a))
            ;; Recorded under branch A (the wrapper's branch)…
            (is (= [(:diagnostic rej)]
                   (diag/errors-for-fn branch-a (:id child))))
            ;; …and invisible from any other branch (incl. the nil
            ;; default) — per-branch validity is the point of the store.
            (is (nil? (diag/errors-for-fn (random-uuid) (:id child))))
            (is (nil? (diag/errors-for-fn nil (:id child)))))
          (finally (sp/close (vs/unwrap vstorage))))))))


;; ============================================================================
;; Dependents — a write to a callee re-checks its callers
;; ============================================================================

(defn- callee+caller!
  "A polymorphic-identity base (`:v a → a`) with a child pinning `:v`
   to 5 (so it returns `:int`), and an `:int`-slot base with a child
   binding that slot to the callee. Returns the rows the test drives."
  [storage]
  (let [id-base (setup/create-base-fn! storage "tcdep-id")
        v-slot (setup/create-slot! storage "v" :any)
        _ (setup/attach-slot! storage (:id id-base) (:id v-slot) 0)
        _ (registry/record-rich-types-raw!
            :tcdep-id {:return 'a :args {:v 'a} :effects #{}})
        callee (setup/create-composed-fn! storage "tcdep-callee" (:id id-base))
        v-bind (setup/bind-value! storage (:id callee) (:id v-slot) 5)
        middle (setup/create-composed-fn! storage "tcdep-middle" (:id id-base))
        middle-bind (setup/bind-ref! storage (:id middle) (:id v-slot) (:id callee))
        int-base (setup/create-base-fn! storage "tcdep-int")
        a-slot (setup/create-slot! storage "a" :int)
        _ (setup/attach-slot! storage (:id int-base) (:id a-slot) 0)
        _ (registry/record-rich-types-raw!
            :tcdep-int {:return :int :args {:a :int} :effects #{}})
        caller (setup/create-composed-fn! storage "tcdep-caller" (:id int-base))
        caller-bind (setup/bind-ref! storage (:id caller) (:id a-slot) (:id middle))]
    {:callee callee :v-bind v-bind :caller caller
     :middle middle
     ;; Retain the fixture rows instead of cold-reading the graph again.
     :graph {:fns [id-base callee middle int-base caller]
             :slots [v-slot a-slot] :bindings [v-bind middle-bind caller-bind]}}))


(deftest direct-dependents-read-only-what-the-ctx-holds-test
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [callee middle caller graph]} (callee+caller! storage)
            ctx (setup/default-registry-ctx storage)]
        (testing "a cold ctx (no index, no cache) knows no dependents — never a graph read"
          (is (= #{} (tc/direct-dependents ctx (:id callee)))))
        (testing "a primed graph cache is enough"
          (exec-ctx/fill-graph-cache! ctx graph (exec-ctx/invalidation-epoch ctx))
          (is (= #{(:id middle)} (tc/direct-dependents ctx (:id callee)))))
        (testing "the compiler's reverse index wins when primed"
          (reset! (:compile-deps ctx) (deps/build-deps-state graph))
          (is (= #{(:id middle)} (tc/direct-dependents ctx (:id callee))))
          (is (= #{(:id caller)} (tc/direct-dependents ctx (:id middle))))
          (is (= #{} (tc/direct-dependents ctx (:id caller))) "nothing depends on the caller"))
        (testing "no ctx at all (the test-only impl entry points) → none"
          (is (= #{} (tc/direct-dependents nil (:id callee))))))
      (finally (sp/close storage)))))


(deftest transitive-dependents-rechecked-in-dependency-order-test
  (binding [diag/*diagnostics-override* (atom {})]
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [callee v-bind middle caller graph]} (callee+caller! storage)
              ctx (setup/default-registry-ctx storage)]
          (is (nil? (tc/type-check-fn-after-mutation! storage (:id callee))))
          (is (= :int (:return (registry/rich-type-of :tcdep-callee))))
          (is (nil? (tc/type-check-fn-after-mutation! storage (:id middle))))
          (is (= :int (:return (registry/rich-type-of :tcdep-middle))))
          (is (nil? (tc/type-check-fn-after-mutation! storage (:id caller))))
          (reset! (:compile-deps ctx) (deps/build-deps-state graph))
          (testing "the callee's return moves :int → :text through an untouched middle fn"
            (sp/update-entity storage :binding (:id v-bind) {:value "hello"})
            (is (= {:dependent-type-warning-count 1}
                   (tc/type-check-fn-and-dependents! ctx storage (:id callee)))
                "the mutation reports a safe count for the newly invalid transitive caller")
            (is (= :text (:return (registry/rich-type-of :tcdep-callee))))
            (is (= :text (:return (registry/rich-type-of :tcdep-middle)))
                "the immediate caller is re-checked before its dependent")
            (let [[d :as ds] (diag/errors-for-fn nil (:id caller))]
              (is (= 1 (count ds)))
              (is (= :int (:expected d)))
              (is (= :text (:actual d)))
              (is (= :a (:arg-name d)))))
          (testing "moving it back clears the caller's entry"
            (sp/update-entity storage :binding (:id v-bind) {:value 7})
            (is (nil? (tc/type-check-fn-and-dependents! ctx storage (:id callee))))
            (is (= :int (:return (registry/rich-type-of :tcdep-callee))))
            (is (nil? (diag/errors-for-fn nil (:id caller))))))
        (finally (sp/close storage))))))


(deftest cold-context-dependent-recheck-loads-a-safe-graph-snapshot-test
  (binding [diag/*diagnostics-override* (atom {})]
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [callee v-bind middle caller]} (callee+caller! storage)
              ctx (setup/default-registry-ctx storage)]
          (is (nil? @(:compile-deps ctx)))
          (is (nil? @(:graph-cache ctx)))
          (doseq [id [(:id callee) (:id middle) (:id caller)]]
            (is (nil? (tc/type-check-fn-after-mutation! storage id))))
          (sp/update-entity storage :binding (:id v-bind) {:value "hello"})
          (is (= {:dependent-type-warning-count 1}
                 (tc/type-check-fn-and-dependents! ctx storage (:id callee)))
              "a cold editor context derives its reverse index from one privileged graph snapshot")
          (is (= :text (:return (registry/rich-type-of :tcdep-middle))))
          (is (= 1 (count (diag/errors-for-fn nil (:id caller))))))
        (finally (sp/close storage))))))


(deftest dependent-recheck-walk-is-cycle-safe-and-does-not-truncate-large-fanout-test
  (testing "a cycle terminates and all reachable fns are attempted once"
    (let [seen (atom [])
          ctx {:compile-deps
               (atom {:reverse-deps {:seed #{:a} :a #{:b} :b #{:a :c}}})}]
      (with-redefs [tc/type-check-fn-after-mutation!
                    (fn [_ id] (swap! seen conj id) nil)]
        (is (= #{:a :b :c} (tc/recheck-dependents! ctx nil :seed)))
        (is (= 3 (count @seen)))))
    (testing "a fan-out over the former 200-fn cap is fully checked"
      (let [ids (into #{} (map #(keyword (str "dependent-" %))) (range 205))
            seen (atom #{})
            ctx {:compile-deps (atom {:reverse-deps {:seed ids}})}]
        (with-redefs [tc/type-check-fn-after-mutation!
                      (fn [_ id] (swap! seen conj id) nil)]
          (is (= ids (tc/recheck-dependents! ctx nil :seed)))
          (is (= ids @seen)))))))


(deftest rename-reconstruction-preserves-scoped-identities-and-leaf-precedence
  (let [slots {:root {:id :root}
               :parent {:id :parent :source-slot-id :root}
               :old {:id :old :source-slot-id :parent}
               :new {:id :new :source-slot-id :old}
               :reader-a {:id :reader-a :source-slot-id :root}
               :reader-b {:id :reader-b :source-slot-id :root}
               :capture-a {:id :capture-a :source-slot-id :reader-a}
               :capture-b {:id :capture-b :source-slot-id :reader-b}}
        index #'tc/renamed-views-by-source
        owned #{:root :parent :old :new}]
    (doseq [ids [[:old :new] [:new :old]]]
      (let [result (index (mapv #(hash-map :slot-id %) ids) slots owned)]
        (is (= :new (get-in result [:root :id])))
        (is (= :new (get-in result [:parent :id])))
        (is (= :new (get-in result [:old :id])))))
    (let [result (index [{:slot-id :capture-a} {:slot-id :capture-b}] slots #{:root :capture-a :capture-b})]
      (is (= :capture-a (get-in result [:reader-a :id])))
      (is (= :capture-b (get-in result [:reader-b :id])))
      (is (not (contains? result :root)) "captured readers do not leak into a shared primitive source"))
    (is (thrown? clojure.lang.ExceptionInfo
          (index [{:slot-id :reader-a} {:slot-id :reader-b}] slots #{:root :reader-a :reader-b}))))
  (let [slots {:a {:id :a :source-slot-id :b} :b {:id :b :source-slot-id :a}}]
    (is (= [:b] (#'tc/scoped-rename-sources (:a slots) slots #{:a :b})))))
