(ns ^:serial graphden.crud.type-check-test
  "Stored type resolution, structured input signatures and mutation diagnostics."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.type-check :as tc]
    [graphden.executor.compile.deps :as deps]
    [graphden.executor.context :as exec-ctx]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.references :as refs]
    [graphden.packages.owned :as owned]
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


(defn- record!
  "A record type is its own constructor and supplies its declared input fields."
  [storage data fields]
  (let [row (sp/create-entity storage :fn data)]
    (doseq [[position field] (map-indexed vector fields)]
      (setup/attach-slot! storage (:id row) (:id field) position))
    row))


(defn- callable!
  [storage input data]
  (let [id (random-uuid)]
    (binding [access/*package-input-types* {id (:id input)}]
      (sp/create-entity storage :fn (assoc data :id id :input-type-fn-id (:id input))))))


(defn- child!
  [storage parent name]
  (callable! storage {:id (or (:input-type-fn-id parent) (:id parent))}
             {:name name :parent-ids [(:id parent)]}))


(defn- replace-value!
  [storage {:keys [fn-id id]} value]
  (access/with-binding-write fn-id id
                             #(sp/update-entity storage :input-binding id {:value value})))


(defn- recheck
  [ctx row]
  (tc/type-check-fn-and-dependents! ctx (:storage ctx) (:id row)))


(defn- signature
  [row]
  (registry/rich-type-of-id (:id row)))


(deftest stored-input-signature-preserves-free-fields-and-literal-types
  (let [storage (setup/create-test-storage)]
    (try
      (let [ctx (setup/default-registry-ctx storage)
            a (setup/create-slot! storage "a" :int)
            value (setup/create-slot! storage "value" :any)
            sequence-type (sp/create-entity storage :fn {:name "integers" :element-fn-id (ids/primitive-fn-id :int)})
            xs (setup/create-slot! storage "xs" (:id sequence-type))
            source (record! storage {:name "input-fields"} [a value xs])
            child (child! storage source "typed-child")]
        (is (nil? (recheck ctx source)))
        (is (nil? (recheck ctx child)))
        (is (= {:a :int :value :any :xs [:list :int]} (:args (signature child))))
        (setup/create-input! storage (:id child) [(:id value)]
                             {:type-override-fn-id (ids/primitive-fn-id :text)})
        (setup/bind-value! storage (:id child) (:id a) 5)
        (let [literal (setup/bind-value! storage (:id child) (:id xs) [1 2])]
          (is (nil? (recheck ctx child)))
          (is (= {:value :text} (:args (signature child))))
          (is (= [1 2] (:value (sp/read-entity storage :input-binding (:id literal)))))))
      (finally (sp/close storage)))))


(deftest child-declaration-and-diamond-inheritance-share-a-single-field-identity
  (let [storage (setup/create-test-storage)]
    (try
      (let [ctx (setup/default-registry-ctx storage)
            shared (setup/create-slot! storage "shared" :text)
            extra (setup/create-slot! storage "extra" :int)
            source (record! storage {:name "diamond-root"} [shared])
            left (child! storage source "diamond-left")
            right (child! storage source "diamond-right")
            local (record! storage {:name "local-fields"} [extra])
            child (callable! storage local {:name "diamond" :parent-ids [(:id left) (:id right)]})]
        (is (nil? (recheck ctx child)))
        (is (= {:shared :text :extra :int} (:args (signature child))))
        (setup/bind-value! storage (:id child) (:id shared) "ready")
        (is (nil? (recheck ctx child)))
        (is (= {:extra :int} (:args (signature child)))))
      (finally (sp/close storage)))))


(deftest qualified-editor-parent-keeps-its-identity-and-checks-descendants
  (binding [diag/*diagnostics-override* (atom {})]
    (let [storage (setup/create-test-storage)]
      (try
        (let [ctx (setup/default-registry-ctx storage)
              top (sp/create-entity storage :ns {:name "company"})
              mid (sp/create-entity storage :ns {:name "app" :parent-id (:id top)})
              leaf (sp/create-entity storage :ns {:name "utils" :parent-id (:id mid)})
              field (setup/create-slot! storage "a" :int)
              source (record! storage {:name "source"} [field])
              parent (callable! storage source {:name "helper" :namespace-id (:id leaf) :parent-ids [(:id source)]})
              child (child! storage parent "namespaced-child")]
          (is (nil? (recheck ctx parent)))
          (is (= (:id parent) (:fn-id (registry/rich-type-of :company.app.utils/helper))))
          (registry/record-rich-types-raw! (random-uuid) :helper
                                           {:args {:a :text} :return :text :namespace "other"})
          (setup/bind-value! storage (:id child) (:id field) "wrong")
          (is (= :types/check-failed (get-in (recheck ctx child) [:diagnostic :type])))
          (is (= {:a :int} (:args (signature parent)))))
        (finally (sp/close storage))))))


(deftest structured-diagnostic-on-mutation-test
  (binding [diag/*diagnostics-override* (atom {})]
    (let [storage (setup/create-test-storage)]
      (try
        (let [ctx (setup/default-registry-ctx storage)
              field (setup/create-slot! storage "a" :int)
              source (record! storage {:name "check-source"} [field])
              child (child! storage source "check-child")
              row (setup/bind-value! storage (:id child) (:id field) "private literal")
              {:keys [diagnostic reason]} (recheck ctx child)]
          (is (= :types/check-failed (:type diagnostic)))
          (is (string? reason))
          (is (string? (:message diagnostic)))
          (is (not (re-find #"private literal" (pr-str diagnostic))))
          (is (= [diagnostic] (diag/errors-for-fn nil (:id child))))
          (is (= 1 (diag/error-count nil)))
          (replace-value! storage row 5)
          (is (nil? (recheck ctx child)))
          (is (= {} (:args (signature child))))
          (is (nil? (diag/errors-for-fn nil (:id child))))
          (is (zero? (diag/error-count nil))))
        (finally (sp/close storage))))))


(deftest diagnostics-branch-scoping-test
  (binding [diag/*diagnostics-override* (atom {})]
    (let [storage (setup/create-versioned-test-storage)]
      (try
        (sp/upsert-entities storage :fn (sp/query-entities (vs/unwrap storage) :fn {}))
        (let [branch (vs/current-branch-id storage)
              ctx (setup/default-registry-ctx storage)
              field (setup/create-slot! storage "n" :int)
              source (record! storage {:name "branch-source"} [field])
              child (child! storage source "branch-child")
              _ (setup/bind-value! storage (:id child) (:id field) "wrong")
              rejection (recheck ctx child)]
          (is (= :types/check-failed (get-in rejection [:diagnostic :type])))
          (is (some? branch))
          (is (= [(:diagnostic rejection)] (diag/errors-for-fn branch (:id child))))
          (let [forbidden (fn [_] (throw (ex-info "No source access" {:type :authz/forbidden})))
                check! #(tc/type-check-fn-after-mutation! storage % {:record-structured! forbidden})]
            (is (= :authz/forbidden (get-in (check! (:id child)) [:diagnostic :type])))
            (is (= [(:diagnostic rejection)] (diag/errors-for-fn branch (:id child))))
            (is (= :authz/forbidden (get-in (check! (:id source)) [:diagnostic :type])))
            (is (nil? (diag/errors-for-fn branch (:id source)))))
          (is (nil? (diag/errors-for-fn (random-uuid) (:id child))))
          (is (nil? (diag/errors-for-fn nil (:id child)))))
        (finally (sp/close (vs/unwrap storage)))))))


(defn- callee+caller!
  "Install a trusted polymorphic identity with its physical input and use it
   twice. A record constructor at the final use requires an integer."
  [storage]
  (let [impl (fn [{:keys [v]} _] v)
        definition {:name :tcdep-id :input {:v {:type 'a}} :return-type 'a :impl impl :effects #{}}
        {:keys [native-signatures]} (registry/prepare-native-declarations!
                                      {:tcdep-id definition} setup/primitive-fn-ids nil)
        [id {:keys [physical-abi]}] (first native-signatures)
        {:keys [field-id type-id required]} (get-in physical-abi [:arguments :v])
        field (sp/create-entity storage :slot {:id field-id :name "v" :type-fn-id type-id :required required})
        input (record! storage {:name "identity-input"} [field])
        native (binding [access/*package-input-types* {id (:id input)}]
                 (sp/create-entity storage :fn {:name "tcdep-id" :id id :input-type-fn-id (:id input)
                                                :return-type-fn-id (:return-type-id physical-abi)}))
        _ (owned/record-owned-impls! {id impl})
        base-fns (with-meta {:tcdep-id impl} {::owned/native-signatures native-signatures})
        ctx (exec-ctx/create-context {:storage storage :base-fns base-fns})
        callee (child! storage native "tcdep-callee")
        v-bind (setup/bind-value! storage (:id callee) field-id 5)
        middle (child! storage native "tcdep-middle")
        middle-bind (setup/bind-ref! storage (:id middle) field-id (:id callee))
        arg (setup/create-slot! storage "a" :int)
        host (record! storage {:name "tcdep-int"} [arg])
        caller (child! storage host "tcdep-caller")
        caller-bind (setup/bind-ref! storage (:id caller) (:id arg) (:id middle))]
    {:callee callee :middle middle :caller caller :v-bind v-bind :ctx ctx
     :graph {:fns [input native callee middle host caller] :slots [field arg]
             :input-edges (refs/dependency-edges [middle-bind caller-bind])}}))


(deftest direct-dependents-read-only-what-the-ctx-holds-test
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [callee middle caller graph ctx]} (callee+caller! storage)]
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
        (let [{:keys [callee v-bind middle caller graph ctx]} (callee+caller! storage)]
          (is (nil? (recheck ctx callee)))
          (is (= :int (:return (signature callee))))
          (is (nil? (recheck ctx middle)))
          (is (= :int (:return (signature middle))))
          (is (nil? (recheck ctx caller)))
          (reset! (:compile-deps ctx) (deps/build-deps-state graph))
          (testing "the callee's return moves :int → :text through an untouched middle fn"
            (replace-value! storage v-bind "hello")
            (is (= {:dependent-type-warning-count 1}
                   (tc/type-check-fn-and-dependents! ctx storage (:id callee)))
                "the mutation reports a safe count for the newly invalid transitive caller")
            (is (= :text (:return (signature callee))))
            (is (= :text (:return (signature middle)))
                "the immediate caller is re-checked before its dependent")
            (let [[d :as ds] (diag/errors-for-fn nil (:id caller))]
              (is (= 1 (count ds)))
              (is (= :types/check-failed (:type d)))
              (is (string? (:message d)))))
          (testing "moving it back clears the caller's entry"
            (replace-value! storage v-bind 7)
            (is (nil? (tc/type-check-fn-and-dependents! ctx storage (:id callee))))
            (is (= :int (:return (signature callee))))
            (is (nil? (diag/errors-for-fn nil (:id caller))))))
        (finally (sp/close storage))))))


(deftest cold-context-dependent-recheck-loads-a-safe-graph-snapshot-test
  (binding [diag/*diagnostics-override* (atom {})]
    (let [storage (setup/create-test-storage)]
      (try
        (let [{:keys [callee v-bind middle caller ctx]} (callee+caller! storage)]
          (is (nil? @(:compile-deps ctx)))
          (is (nil? @(:graph-cache ctx)))
          (doseq [id [(:id callee) (:id middle) (:id caller)]]
            (is (true? (tc/record-input-signature! ctx id nil))))
          (replace-value! storage v-bind "hello")
          (is (= {:dependent-type-warning-count 1}
                 (tc/type-check-fn-and-dependents! ctx storage (:id callee)))
              "a cold editor context derives its reverse index from one privileged graph snapshot")
          (is (= :text (:return (signature middle))))
          (is (= 1 (count (diag/errors-for-fn nil (:id caller))))))
        (finally (sp/close storage))))))


(deftest dependent-recheck-walk-is-cycle-safe-and-does-not-truncate-large-fanout-test
  (testing "a cycle terminates and all reachable fns are attempted once"
    (let [seen (atom [])
          ctx {:compile-deps
               (atom {:reverse-deps {:seed #{:a} :a #{:b} :b #{:a :c}}})}]
      (with-redefs [tc/type-check-fn-after-mutation!
                    (fn [_ id _opts] (swap! seen conj id) nil)]
        (is (= #{:a :b :c} (tc/recheck-dependents! ctx nil :seed)))
        (is (= 3 (count @seen)))))
    (testing "a fan-out over the former 200-fn cap is fully checked"
      (let [ids (into #{} (map #(keyword (str "dependent-" %))) (range 205))
            seen (atom #{})
            ctx {:compile-deps (atom {:reverse-deps {:seed ids}})}]
        (with-redefs [tc/type-check-fn-after-mutation!
                      (fn [_ id _opts] (swap! seen conj id) nil)]
          (is (= ids (tc/recheck-dependents! ctx nil :seed)))
          (is (= ids @seen)))))))


(deftest projected-policies-never-replace-their-writer
  (let [field {:fn-id (random-uuid) :slot-id (random-uuid)}
        type-id (random-uuid)
        policy (assoc field :id (random-uuid) :type-override-fn-id type-id)]
    (doseq [writer [(assoc field :id (random-uuid) :value-present true :value nil)
                    (assoc field :id (random-uuid) :ref-fn-id (random-uuid))]]
      (doseq [rows [[policy writer] [writer policy]]]
        (is (= [(assoc writer :type-override-fn-id type-id)] (#'tc/checker-bindings rows))))
      (is (thrown? clojure.lang.ExceptionInfo (#'tc/checker-bindings [writer writer])))
      (is (thrown? clojure.lang.ExceptionInfo (#'tc/checker-bindings [writer policy policy]))))))
