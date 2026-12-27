(ns ^:serial graphden.types.check-test
  "`^:serial` because of `with-redefs` of process-global root Vars —
   root rebinds are visible to every concurrently running NS-thread
   and no isolation-var covers them:
   - `check/allowed-type-check-failures` (the allowlist set) in the
     allowlist tests near the bottom of the file;
   - `clojure.tools.logging/log*` in the warn-capture test.
   Un-pin path: the cluster-A wrapper seam (batch 7) — convert both
   to dynamic-binding seams.

   (Historical note: earlier revisions attributed the pin to the
   `core-base-fns` `defonce` and an `:int-add` rich-type race. That
   was mis-attributed: the `defonce` is test-local and idempotent,
   and the rich-type seeding is covered by the parallel plugin's
   seeded `*rich-types-override*`.)"
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [clojure.tools.logging :as log]
    [graphden.editor.template-compiler :as compiler]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.packages.loader :as loader]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.check :as check]
    [graphden.types.check.literals :as lit]
    [graphden.types.check.narrowing :as narrowing]
    [graphden.types.core :as types-core]))


;; The check namespace reads from the rich-types registry. Each test
;; runs against the real core base-fn registry — so the per-base-fn
;; type-rules (`:return-type-rule` etc., declared in each base-fn's
;; impls.clj) resolve — plus a few synthetic signatures the type-var /
;; HOF tests need. No DB / sync; `load-packages` only eval's the
;; package resources.
(defonce ^:private core-base-fns
  (:base-fn-defs (native-packages/load-native ["core"])))


;; `with-isolated-rich-types` keeps the synthetic `:map` / `:filter`
;; / `:int-add` shapes this ns writes via `record-rich-types!` from
;; leaking into sibling integration tests (e.g. execute-http-test
;; would crash with `AFunction$1 cannot be cast to Associative`
;; deep in compile-eager when the simplified `:map` shape replaced
;; the production-rich one mid-suite).
(use-fixtures :once exec/with-isolated-rich-types)


(use-fixtures :each
  exec/with-clean-registry
  (fn [test-fn]
    ;; Built-ins normally registered by the package loader at boot —
    ;; tests here run outside that path, so seed manually. Replay
    ;; every alias the `core` package declares so a `core-base-fns`
    ;; entry whose return-type references e.g. `[:list :path-segment]`
    ;; doesn't trip `validate-arg-type!` here.
    (types-core/clear-aliases!)
    (types-core/register-type-alias! :positive-int     [:refine :int     [:> 0]])
    (types-core/register-type-alias! :non-negative-int [:refine :int     [:>= 0]])
    (types-core/register-type-alias! :non-empty-text   [:refine :text    [:not= ""]])
    ;; Bulk-replay every fn-row in `core` that resolves to a
    ;; structural type-alias (`:refine` / `:union` / `:variant` /
    ;; `:list` / `:map` / record `:type {…}`) so the per-test
    ;; `record-rich-types!` reseed doesn't reject any return-type
    ;; that names a `core/refinements`-declared alias.
    ((requiring-resolve 'graphden.packages.sync/register-type-aliases!)
     (:fn-defs (native-packages/load-native ["core"])))
    (test-fn))
  (fn [t]
    ;; Real core base-fns first — their per-base-fn type-rules ride in
    ;; through `record-rich-types!` so the type-checker resolves them.
    (doseq [[fn-name fn-def] core-base-fns]
      (registry/record-rich-types! fn-name fn-def))
    ;; Synthetic signatures layered on top (overriding on collision)
    ;; for the type-var / HOF tests.
    (registry/record-rich-types! :int-add
                                 {:args {:a :int :b :int}
                                  :return-type :int})
    (registry/record-rich-types! :map
                                 {:args {:func {:type [:fn {:item 'a} 'b]}
                                         :coll {:type [:list 'a]}}
                                  :return-type [:list 'b]})
    (registry/record-rich-types! :filter
                                 {:args {:pred {:type [:fn {:item 'a} :bool]}
                                         :coll {:type [:list 'a]}}
                                  :return-type [:list 'a]})
    (registry/record-rich-types! :get-text
                                 {:args {} :return-type :text})
    (registry/record-rich-types! :get-int
                                 {:args {} :return-type :int})
    ;; Rule-LESS polymorphic base-fns for the signature-fallback tests
    ;; (`signature-return`): declared vars must resolve from actuals
    ;; with no hand `:return-type-rule` present.
    (registry/record-rich-types! :sig-head
                                 {:args {:coll {:type [:list 'a]}}
                                  :return-type [:union :null 'a]})
    (registry/record-rich-types! :sig-pair
                                 {:args {:left {:type 'a}
                                         :right {:type 'a}}
                                  :return-type [:list 'a]})
    (registry/record-rich-types! :sig-wrap
                                 {:args {:value {:type 'a}}
                                  :return-type [:list 'a]})
    (t)))


(deftest classify-literal-test
  (is (= :int     (lit/classify-literal 42)))
  (is (= :float   (lit/classify-literal 3.14)))
  (is (= :text    (lit/classify-literal "hi")))
  (is (= :bool    (lit/classify-literal true)))
  (is (= :null    (lit/classify-literal nil)))
  (is (= :keyword (lit/classify-literal :kw)))
  (testing "vectors classify structurally as [:list T]"
    (is (= [:list :int] (lit/classify-literal [1 2 3])))
    (is (= [:list :any] (lit/classify-literal [1 "two"])) "mixed elems → :any")
    (is (= [:list :any] (lit/classify-literal []))        "empty → :any elem"))
  (testing "keyword-keyed maps classify structurally as record-types"
    (is (= {:a :int}          (lit/classify-literal {:a 1})))
    (is (= {:a :int :b :text} (lit/classify-literal {:a 1 :b "x"})))
    (is (= {:a {:b :int}}     (lit/classify-literal {:a {:b 1}})) "recurses"))
  (testing "string-keyed homogeneous-value maps classify as [:map :text V]"
    (is (= [:map :text :int]  (lit/classify-literal {"a" 1})))
    (is (= [:map :text :text] (lit/classify-literal {"Content-Type" "text/html"}))
        "headers-shaped literal classifies against [:map :text :text]"))
  (testing "string-keyed heterogeneous-value maps fall back to :jsonb"
    (is (= :jsonb (lit/classify-literal {"a" 1 "b" "x"}))
        "values disagree → :jsonb, the conservative catch-all"))
  (testing "mixed-keyed map stays :jsonb"
    (is (= :jsonb (lit/classify-literal {:a 1 "b" 2}))))
  (testing "empty map classifies as :empty-map — vacuous-truth sentinel"
    ;; `(empty? v) → :empty-map` instead of `:jsonb` so a `{}` literal
    ;; subtypes any structural map shape (`[:map K V]`, record-type,
    ;; `:jsonb`) without bouncing off the `:jsonb ⊄ [:map …]` rule.
    (is (= :empty-map (lit/classify-literal {})))))


(deftest accepts-matching-literals
  (testing "int-add with two int literals — passes"
    (is (some? (check/check-fn-def! {:name :add-five
                                     :parent :int-add
                                     :args {:a 5 :b 10}})))))


(deftest uuid-parent-runs-the-same-type-check-as-a-named-parent
  (let [parent-id (random-uuid)]
    (registry/record-rich-types! parent-id :uuid-parent
                                 {:args {:a :int :b :int} :return-type :int})
    (check/check-fn-def! {:name :uuid-parent-child :parent parent-id
                          :args {:a 5 :b 10}})
    (is (= :int (:return (registry/rich-type-of :uuid-parent-child))))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :uuid-parent-invalid :parent parent-id
                                :args {:a "bad" :b 10}})))))


(deftest ensure-type-narrows-from-a-literal-tag
  (testing "the checked runtime boundary also narrows its static result"
    (check/check-fn-def! {:name :checked-int
                          :parent :ensure-type
                          :args {:value {:as :incoming}
                                 :type {:value :int}}})
    (is (= :int (:return (registry/rich-type-of :checked-int)))))
  (testing "a dynamic tag does not promise a static type"
    (check/check-fn-def! {:name :checked-dynamic
                          :parent :ensure-type
                          :args {:value {:as :incoming}
                                 :type {:as :expected-type}}})
    (is (= :any (:return (registry/rich-type-of :checked-dynamic))))))


(deftest rejects-text-where-int-expected
  (testing "literal :text into :int slot"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :bad
                                :parent :int-add
                                :args {:a "hello" :b 5}})))))


(deftest effects-declared-on-composed-fn-is-noop
  (testing "composed fn-def's declared :effects is silently dropped — the rich-type records the COMPUTED set. Sync-time WARN is logged but not asserted here (the log channel runs through SLF4J and is hard to intercept). Authors who want a binding contract should use :expects-effects."
    (registry/record-rich-types! :pure-base
                                 {:args {:x :int} :return-type :int})
    (check/check-fn-def! {:name :under-claimed
                          :parent :pure-base
                          :args {:x 1}
                          :effects #{:db}})  ; lies — pure-base is pure
    (is (= #{} (:effects (registry/rich-type-of :under-claimed)))
        "rich-type records the COMPUTED #{} pure, not the declared #{:db}")))


(deftest rejects-branch-local-widening
  (testing "descendant cannot set `:branch-local? false` when ancestor is sticky-local — mirrors `:required` monotonicity"
    ;; Seed: parent base-fn is effective-branch-local true (mirrors
    ;; the `:http-server` / `:secret-leaf` / `:schedule` / `:env`
    ;; seeds in fns.edn). The type-checker reads `:branch-local?`
    ;; off rich-types-registry — `record-rich-types!` propagates
    ;; the flag from parent to child at registration time, but the
    ;; widening guard fires BEFORE the registry entry for the new
    ;; def is written, so the parent's flag is what matters.
    (registry/record-rich-types! :sticky-parent
                                 {:args {} :return-type :int
                                  :branch-local? true})
    (try
      (check/check-fn-def! {:name :sticky-child
                            :parent :sticky-parent
                            :branch-local? false})
      (is false "should have thrown — :branch-local? false widens true ancestor")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :types/branch-local-widening-forbidden (:type d)))
          (is (= :sticky-child (:fn-name d)))
          (is (= :sticky-parent (:parent-name d)))))))
  (testing "leaving `:branch-local?` absent (inherit) is allowed under a sticky ancestor"
    (registry/record-rich-types! :sticky-parent-2
                                 {:args {} :return-type :int
                                  :branch-local? true})
    (is (some? (check/check-fn-def!
                 {:name :inheriting-child
                  :parent :sticky-parent-2}))
        "no :branch-local? key in the descendant → effective true via inheritance"))
  (testing "explicit `:branch-local? true` on a sticky descendant is fine (redundant but not widening)"
    (registry/record-rich-types! :sticky-parent-3
                                 {:args {} :return-type :int
                                  :branch-local? true})
    (is (some? (check/check-fn-def!
                 {:name :double-local-child
                  :parent :sticky-parent-3
                  :branch-local? true}))))
  (testing "`:branch-local? false` is fine when no ancestor is sticky (no widening to forbid)"
    (registry/record-rich-types! :plain-parent
                                 {:args {} :return-type :int})
    (is (some? (check/check-fn-def!
                 {:name :explicit-non-local-child
                  :parent :plain-parent
                  :branch-local? false}))))
  (testing "MI: any single sticky parent is enough to trigger widening rejection"
    (registry/record-rich-types! :mi-plain
                                 {:args {} :return-type :int})
    (registry/record-rich-types! :mi-sticky
                                 {:args {} :return-type :int
                                  :branch-local? true})
    (try
      (check/check-fn-def! {:name :mi-widener
                            :parents [:mi-plain :mi-sticky]
                            :branch-local? false})
      (is false "should have thrown — `:mi-sticky` parent forces effective true")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :types/branch-local-widening-forbidden (:type d)))
          (is (= :mi-sticky (:parent-name d))
              "widening guard names the FIRST sticky ancestor it finds"))))))


(deftest rejects-type-override-widening
  (testing "`{:ref :_x :type T}` where T is NOT a subtype of `:_x`'s declared return — the override is supposed to be a narrowing claim (e.g. asserting non-nil in a guarded path), not a widening / incompatible lie"
    (registry/record-rich-types! :text-ref
                                 {:args {} :return-type :text})
    (try
      (check/check-fn-def! {:name :lie
                            :parent :int-add
                            :args {:a {:ref :text-ref :type :int}
                                   :b 5}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :bindings/type-override-widens (:type d)))
          (is (= :a (:arg-name d)))))))
  (testing "subtype narrowing (nullable-text → :text override) passes"
    (registry/record-rich-types! :nullable-text-ref
                                 {:args {} :return-type [:union :null :text]})
    (registry/record-rich-types! :takes-text
                                 {:args {:s :text} :return-type :text})
    (is (some? (check/check-fn-def!
                 {:name :ok-narrowing
                  :parent :takes-text
                  :args {:s {:ref :nullable-text-ref :type :text}}}))))
  (testing "value-binding `{:value V :type T}` where (classify V) is NOT a subtype of T — also rejected (text literal claimed as :int)"
    (try
      (check/check-fn-def! {:name :literal-lie
                            :parent :int-add
                            :args {:a {:value "hello" :type :int}
                                   :b 5}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :bindings/type-override-widens (:type d)))
          (is (= :literal-value (:actual-source d))))))))


(deftest rejects-type-override-that-strips-a-secret-marker
  ;; A `:type` override that DROPS a hide-result marker (`:secret`) is a taint
  ;; launder: `subtype?` accepts it because marker auto-promotion makes
  ;; `:text ⊆ [:secret :text]` true, so the widening check passes — but the
  ;; recorded return loses the marker (redaction bypass + plain-sink smuggling).
  (registry/record-rich-types! :secret-ref {:args {} :return-type [:secret :text]})
  (registry/record-rich-types! :takes-text {:args {:s :text} :return-type :text})
  (testing "stripping the :secret marker via `{:ref secret :type :text}` is REJECTED"
    (try
      (check/check-fn-def! {:name :launder
                            :parent :takes-text
                            :args {:s {:ref :secret-ref :type :text}}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :bindings/type-override-strips-marker (:type d)))
          (is (= :s (:arg-name d)))
          (is (= :ref-return (:actual-source d)))))))
  (testing "an override that PRESERVES the marker (`:type [:secret :text]`) passes"
    (registry/record-rich-types! :takes-secret {:args {:s [:secret :text]} :return-type :text})
    (is (some? (check/check-fn-def!
                 {:name :ok-preserves
                  :parent :takes-secret
                  :args {:s {:ref :secret-ref :type [:secret :text]}}})))))


(deftest rejects-ref-on-sequence-slot-with-elem-type-mismatch
  (testing "sequence-slot bound to a ref whose return is [:list T'] with T'≠T is rejected (previously deferred under `deferred-binding?`'s loose 'sequence slot expects vector' arm, a silent footgun for typevar conflicts like :filter :pred :int-pred :coll :text-list-fn)"
    (registry/record-rich-types! :_text-list-source
                                 {:args {} :return-type [:list :text]})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :mismatched-coll
                                :parent :filter
                                :args {:pred :int-add
                                       :coll :_text-list-source}})))))


(deftest rejects-mi-slot-value-conflict
  (testing "two parents binding the SAME slot to different values — error names the conflict so last-wins silent shadow doesn't bite"
    (registry/record-rich-types-raw! :a-pins-x-to-foo
                                     {:return :text
                                      :args {}
                                      :resolved-bindings {:x {:type :text :value "foo" :value-present true}}})
    (registry/record-rich-types-raw! :b-pins-x-to-bar
                                     {:return :text
                                      :args {}
                                      :resolved-bindings {:x {:type :text :value "bar" :value-present true}}})
    (try
      (check/check-fn-def! {:name :mi-value-conflict
                            :parents [:a-pins-x-to-foo :b-pins-x-to-bar]
                            :args {}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :bindings/mi-slot-value-conflict (:type d)))
          (is (= :x (:slot-name d))))))))


(deftest pb-decl-not-mi-value-conflict
  (testing "PB' own-slot decl (`{:type T}` no value) does NOT trigger MI value-conflict against a sibling's real binding — distinguished from `{:value nil}` via `:value-present` flag"
    ;; Parent A: PB' own-slot decl — surfaces as `{:type :text :value nil}` (no `:value-present`).
    (registry/record-rich-types-raw! :a-pb-decl-x
                                     {:return :text
                                      :args {}
                                      :resolved-bindings {:x {:type :text :value nil}}})
    ;; Parent B: real ref-binding on the same slot.
    (registry/record-rich-types-raw! :b-binds-x-by-ref
                                     {:return :text
                                      :args {}
                                      :resolved-bindings {:x {:type :text :value nil :ref :some-fn}}})
    ;; Child inherits both — PB' decl should DEFER to the real binding,
    ;; no conflict. Without the asymmetry fix, the PB' `{:value nil}`
    ;; entry would falsely conflict with B's ref pin.
    (is (some? (check/check-fn-def! {:name :child-mixes-pb-and-ref
                                     :parents [:a-pb-decl-x :b-binds-x-by-ref]
                                     :args {}}))
        "PB' decl should not conflict with sibling's real ref-binding")))


(deftest rejects-mi-explicit-nil-vs-real-binding
  (testing "Author writes `{:value nil}` (literal nil binding, `:value-present true`) on one parent and `{:value :foo}` on another — that IS a real conflict, must trip"
    (registry/record-rich-types-raw! :a-binds-x-to-nil
                                     {:return :text
                                      :args {}
                                      :resolved-bindings {:x {:type :text :value nil :value-present true}}})
    (registry/record-rich-types-raw! :b-binds-x-to-foo
                                     {:return :text
                                      :args {}
                                      :resolved-bindings {:x {:type :text :value "foo" :value-present true}}})
    (try
      (check/check-fn-def! {:name :mi-nil-vs-foo
                            :parents [:a-binds-x-to-nil :b-binds-x-to-foo]
                            :args {}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :bindings/mi-slot-value-conflict (:type d)))
          (is (= :x (:slot-name d))))))))


(deftest rejects-mi-slot-type-conflict
  (testing "two parents with same slot name but incompatible types — error names the conflict at sync time"
    (registry/record-rich-types! :parent-int-slot
                                 {:args {:x :int} :return-type :int})
    (registry/record-rich-types! :parent-text-slot
                                 {:args {:x :text} :return-type :int})
    (try
      (check/check-fn-def! {:name :mi-bad
                            :parents [:parent-int-slot :parent-text-slot]
                            :args {}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :bindings/mi-slot-type-conflict (:type d)))
          (is (= :x (:slot-name d))))))))


(deftest rejects-literal-bound-to-fn-slot
  (testing "binding a literal text to a fn-typed slot — the value can't be invoked, error catches the bug at sync time"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #":types/literal-bound-to-fn-slot|literal value, not a callable"
          (check/check-fn-def! {:name :bad
                                :parent :filter
                                :args {:pred {:value "hello"}
                                       :coll {:value [1 2 3]}}})))
    (try
      (check/check-fn-def! {:name :bad
                            :parent :map
                            :args {:func {:value 42}
                                   :coll {:value [1 2 3]}}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :types/literal-bound-to-fn-slot (:type d)))
          (is (= :int (:actual d))))))))


(deftest rejects-unknown-effect-category
  (testing "expects-effects with typo (`:do` for `:db`) is rejected at sync time"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #":bindings/unknown-effect-category|unknown effect category"
          (check/check-fn-def! {:name :bad-effects
                                :parent :int-add
                                :args {:a 5 :b 10}
                                :expects-effects #{:do}})))
    (try
      (check/check-fn-def! {:name :bad-effects
                            :parent :int-add
                            :args {:a 5 :b 10}
                            :effects #{:netowrk}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :bindings/unknown-effect-category (:type d)))
          (is (= #{:netowrk} (:unknown-categories d))))))))


(deftest rejects-typo-slot-name
  (testing "binding key not in parent's slot set is a typo — error suggests nearest match"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)did you mean"
          (check/check-fn-def! {:name :typo
                                :parent :int-add
                                :args {:c 5 :b 10}})))
    (try
      (check/check-fn-def! {:name :typo
                            :parent :int-add
                            :args {:c 5 :b 10}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (= :bindings/unknown-slot (:type d)))
          (is (= :c (:arg-name d)))
          (is (#{:a :b} (:suggestion d))
              (str "suggestion should be :a or :b, got " (pr-str (:suggestion d)))))))))


(deftest composed-own-slot-declarations-extend-the-callable-contract
  (let [callback [:fn {:inputs :keyword-map} :keyword-map]]
    (check/check-fn-def! {:name :root-handler :parent :int-add
                          :args {:root {:type callback}}})
    (is (= (types-core/resolve-alias callback)
           (get-in (registry/rich-type-of :root-handler) [:args :root])))
    (registry/record-rich-types! :root-body {:args {:inputs :keyword-map} :return-type :keyword-map})
    (is (some? (check/check-fn-def! {:name :bound-root-handler :parent :root-handler
                                     :args {:root {:ref :root-body}}})))
    (registry/record-rich-types! :invalid-root-body {:args {:inputs :keyword-map} :return-type :int})
    (is (thrown? clojure.lang.ExceptionInfo
          (check/check-fn-def! {:name :invalid-bound-root-handler :parent :root-handler
                                :args {:root {:ref :invalid-root-body}}})))
    (doseq [binding [{:ref :root-body} {:type callback :ref :root-body}
                     {:value nil} {:type callback :value nil}
                     {:as :root :type callback}]]
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #"neither a slot"
            (check/check-fn-def! {:name :unknown-root-handler :parent :int-add
                                  :args {:root binding}})) (pr-str binding)))))


(deftest error-message-contains-fn-def-context
  (testing "error message names the fn-def, the binding, and gives a hint"
    (try
      (check/check-fn-def! {:name :bad-add
                            :parent :int-add
                            :args {:a "hello"}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (let [msg (Throwable/.getMessage e)
              data (ex-data e)]
          (is (re-find #":bad-add" msg) "names the fn-def being checked")
          (is (re-find #":a" msg) "names the failing arg")
          (is (re-find #"\"hello\"" msg) "shows the literal binding")
          (is (re-find #":int-add" msg) "names the parent")
          (is (re-find #":int" msg) "shows the expected type")
          (is (re-find #":text" msg) "shows the actual type")
          (is (= "hello" (:binding data)) "binding preserved in ex-data")
          (is (= :int (:expected data)))
          (is (= :text (:actual data))))))))


(deftest accepts-ref-with-matching-return-type
  (testing "fn-ref returning :int → fed into :int slot"
    (is (some? (check/check-fn-def! {:name :ok
                                     :parent :int-add
                                     :args {:a :get-int :b 7}})))))


(deftest rejects-ref-with-wrong-return-type
  (testing "fn-ref returning :text → fed into :int slot"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :bad
                                :parent :int-add
                                :args {:a :get-text :b 7}})))))


(deftest filter-rejects-int-returning-pred
  ;; #14b lit up structural fn-type unification for ref bindings.
  ;; :filter expects [:fn {:item a} :bool]; :int-add's structural type
  ;; is [:fn {:a :int :b :int} :int]. Cardinality mismatch (1 vs 2)
  ;; OR return-type mismatch (:bool vs :int) — either way, fail.
  (testing "filter expects :bool-returning callable; int-returning ref-fn rejected"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :bad
                                :parent :filter
                                :args {:pred :int-add}})))))


(deftest map-accepts-shape-matching-pred
  (testing ":map :func :str-upper-stub — matching shape, passes"
    ;; Single-arg fn returning :text. :map expects [:fn {:item a} b];
    ;; unify binds 'a=:text 'b=:text.
    (registry/record-rich-types! :str-upper-stub
                                 {:args {:string :text}
                                  :return-type :text})
    (is (some? (check/check-fn-def! {:name :ok
                                     :parent :map
                                     :args {:func :str-upper-stub}})))))


(deftest hof-effect-constraint-rejects-effectful-callback
  (testing ":filter requires a PURE predicate (`#{}` constraint) — :env-reading-pred is rejected"
    ;; Override the seeded :filter to use the new 4-element fn-type
    ;; with an effect constraint, mirroring core/hof/fns.edn.
    (registry/record-rich-types! :filter-pure
                                 {:args {:pred {:type [:fn {:item 'a} :bool #{}]}
                                         :coll {:type [:list 'a]}}
                                  :return-type [:list 'a]})
    ;; Seed a predicate that DOES read env — same shape as a real
    ;; ring-handler-side guard but with :env effect tagged.
    (registry/record-rich-types-raw!
      :env-flag-pred
      {:args {:item :any} :return :bool :effects #{:env}})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :bad
                                :parent :filter-pure
                                :args {:pred :env-flag-pred}}))
        ":env-tainted predicate violates :pred's #{} (pure) constraint")))


(deftest hof-effect-constraint-accepts-pure-callback
  (testing ":filter accepts pure predicates (effects #{} ⊆ #{})"
    (registry/record-rich-types! :filter-pure
                                 {:args {:pred {:type [:fn {:item 'a} :bool #{}]}
                                         :coll {:type [:list 'a]}}
                                  :return-type [:list 'a]})
    (registry/record-rich-types-raw!
      :pure-bool-pred
      {:args {:item :any} :return :bool :effects #{}})
    (is (some? (check/check-fn-def! {:name :ok
                                     :parent :filter-pure
                                     :args {:pred :pure-bool-pred}}))
        "pure predicate satisfies the constraint")))


(deftest hof-effect-constraint-accepts-unannotated-callback
  (testing "callback without :effects in the registry is PURE — accepted by a pure slot"
    ;; A rich-types entry that lacks an `:effects` key reads as nil
    ;; on the actual side. graphden computes effects totally —
    ;; `compute-effects` runs on every fn-def and treats an absent
    ;; `:effects` as `#{}`, and `record-result!` only stores the key
    ;; when non-empty — so a missing effect set IS `#{}`
    ;; (computed-pure), not \"unknown\". `effects-compatible?` reads
    ;; nil sub-effects as pure, consistent with `compute-effects`;
    ;; the opposite would make a `#{}` slot unsatisfiable by any
    ;; ordinary pure fn (`:some?`, `:add`, …).
    (registry/record-rich-types! :filter-pure
                                 {:args {:pred {:type [:fn {:item 'a} :bool #{}]}
                                         :coll {:type [:list 'a]}}
                                  :return-type [:list 'a]})
    (registry/record-rich-types-raw!
      :unannotated-pred
      {:args {:item :any} :return :bool})
    (is (some? (check/check-fn-def! {:name :ok
                                     :parent :filter-pure
                                     :args {:pred :unannotated-pred}}))
        "absent :effects is computed-pure, satisfies the #{} constraint")))


;; -----------------------------------------------------------------------------
;; `has-type-var?` — gates whether check-binding! falls back from
;; subtype to unify. Each compound-type arm covers a real bug class:
;; without the arm, a ref-binding whose unification would have bound a
;; type-var gets rejected by the strict-subtype check that doesn't
;; reason about type-vars at all. Test every compound shape so a
;; future refactor can't silently drop an arm.
;; -----------------------------------------------------------------------------

(deftest has-type-var-covers-every-compound-shape
  (let [htv? @#'check/has-type-var?]
    (testing "leaf cases"
      (is (htv? 'a))
      (is (not (htv? :int)))
      (is (not (htv? :any)))
      (is (not (htv? nil))))
    (testing ":map — type-var in key OR value"
      (is (htv? [:map 'a :int]))
      (is (htv? [:map :keyword 'b]))
      (is (not (htv? [:map :keyword :int]))))
    (testing ":tuple — type-var at any position"
      (is (htv? [:tuple 'a :int]))
      (is (htv? [:tuple :int 'b :text]))
      (is (not (htv? [:tuple :int :text]))))
    (testing ":refine — type-var in the base"
      (is (htv? [:refine 'a [:> 0]]))
      (is (not (htv? [:refine :int [:> 0]]))))
    (testing ":union — type-var in any member"
      (is (htv? [:union :null 'a]))
      (is (htv? [:union 'a :int]))
      (is (not (htv? [:union :null :int]))))
    (testing ":list / :fn / record (regression baseline)"
      (is (htv? [:list 'a]))
      (is (htv? [:fn {:item 'a} 'b]))
      (is (htv? {:k 'a}))
      (is (not (htv? [:list :int])))
      (is (not (htv? [:fn {:item :int} :bool]))))))


(deftest unknown-parent-skips-check
  (testing "non-base-fn parent or unknown parent → no-op"
    ;; :no-such-parent isn't seeded; check returns nil, no throw.
    (is (nil? (check/check-fn-def! {:name :ok
                                    :parent :no-such-parent
                                    :args {:x 5}})))))


(deftest unknown-arg-name-rejected
  (testing "binding to a non-existent slot of parent throws — previously this was silently dropped (the binding had no runtime effect), which made typos like `:assoc :m :_x` (correct slot is `:map`) misbehave invisibly. The new check enforces every `:args` key is either a parent slot, a closure-capture seed, or a type-row field."
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #":bindings/unknown-slot|neither a slot"
          (check/check-fn-def! {:name :bad
                                :parent :int-add
                                :args {:not-a-real-arg 99}})))))


(deftest rename-binding-skipped
  (testing "{:as :new-name} is a rename, not a value flow — type-check skips"
    ;; Even when the parent slot is :int, the rename can't be checked
    ;; without seeing the caller's binding. Skipped.
    (is (some? (check/check-fn-def! {:name :ok
                                     :parent :int-add
                                     :args {:a {:as :renamed}}})))))


(deftest sequence-binding-int-add-skipped
  (testing "vector binding to a non-sequence slot — sequence-item check is gated on slot type, falls through"
    ;; :int-add :a is :int (scalar). My checker doesn't even reach
    ;; the sequence branch because the slot isn't sequence-typed.
    (is (some? (check/check-fn-def! {:name :ok
                                     :parent :int-add
                                     :args {:a [1 2 3]}})))))


(deftest sequence-items-checked-against-element-type
  (testing "[:list :int] slot accepts a vector of ints"
    (registry/record-rich-types! :sum-ints
                                 {:args {:nums {:type [:list :int]}}
                                  :return-type :int})
    (is (some? (check/check-fn-def! {:name :ok-sum
                                     :parent :sum-ints
                                     :args {:nums [1 2 3]}}))))

  (testing "[:list :int] slot rejects a string item — caught at sync time"
    ;; Same parent as the success case, but with a :text item mixed in.
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"(?i)type-check failed"
          (check/check-fn-def! {:name :bad-sum
                                :parent :sum-ints
                                :args {:nums [1 "two" 3]}}))))

  (testing "[:list :int] slot accepts a fn-ref item whose return is :int"
    (is (some? (check/check-fn-def! {:name :ok-sum-with-ref
                                     :parent :sum-ints
                                     :args {:nums [1 :get-int 3]}}))))

  (testing "[:list :int] slot rejects a fn-ref item whose return is :text"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"(?i)type-check failed"
          (check/check-fn-def! {:name :bad-sum-with-text-ref
                                :parent :sum-ints
                                :args {:nums [1 :get-text 3]}})))))


;; -----------------------------------------------------------------------------
;; Phase 4 step 2 — literal vs refinement at sync time
;; -----------------------------------------------------------------------------

(deftest refinement-accepts-literal-satisfying-constraint
  (testing ":positive-int slot accepts a positive int literal at sync time"
    (registry/record-rich-types! :pos-int-fn
                                 {:args {:n {:type :positive-int}}
                                  :return-type :int})
    (is (some? (check/check-fn-def! {:name :ok :parent :pos-int-fn :args {:n 5}})))))


(deftest refinement-rejects-literal-violating-constraint
  (testing ":positive-int slot rejects 0 / negative literals — caught at sync"
    (registry/record-rich-types! :pos-int-fn
                                 {:args {:n {:type :positive-int}}
                                  :return-type :int})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"(?i)refinement constraint failed"
          (check/check-fn-def! {:name :bad :parent :pos-int-fn :args {:n -5}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"(?i)refinement constraint failed"
          (check/check-fn-def! {:name :bad-zero :parent :pos-int-fn :args {:n 0}})))))


(deftest ensure-flow-narrows-int-to-positive-int
  (testing ":ensure-positive-int feeds a generic :int into a :positive-int slot"
    ;; Stub the validator so its rich-type matches the production
    ;; base-fn (return-type = :positive-int alias resolved).
    (registry/record-rich-types! :ensure-positive-int
                                 {:args {:value {:type :int}}
                                  :return-type :positive-int})
    (registry/record-rich-types! :sqrt-pos
                                 {:args {:n {:type :positive-int}}
                                  :return-type :float})
    ;; A fn-def whose `:n` is bound to the validator's output —
    ;; computed-return of :ensured = :positive-int → matches sqrt's slot.
    (registry/record-rich-types! :get-int-stub
                                 {:args {} :return-type :int})
    (is (some? (check/check-fn-def! {:name :ensured
                                     :parent :ensure-positive-int
                                     :args {:value :get-int-stub}})))
    (is (some? (check/check-fn-def! {:name :ok-sqrt
                                     :parent :sqrt-pos
                                     :args {:n :ensured}})))))


(deftest non-empty-text-checks-string-equality
  (testing ":non-empty-text rejects empty literal"
    (registry/record-rich-types! :greet
                                 {:args {:name {:type :non-empty-text}}
                                  :return-type :text})
    (is (some? (check/check-fn-def! {:name :ok :parent :greet :args {:name "Alice"}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"(?i)refinement constraint failed"
          (check/check-fn-def! {:name :bad :parent :greet :args {:name ""}})))))


(deftest sequence-untyped-slot-accepts-anything
  (testing ":sequence primitive (no element type) accepts mixed items"
    (registry/record-rich-types! :sum-anything
                                 {:args {:nums {:type :sequence}}
                                  :return-type :any})
    (is (some? (check/check-fn-def! {:name :ok
                                     :parent :sum-anything
                                     :args {:nums [1 "two" :get-int]}})))))


(deftest check-all-defs-stops-at-first-mismatch
  (testing "the first failing fn raises; preceding ones still ran"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-all-defs!
            [{:name :good :parent :int-add :args {:a 1 :b 2}}
             {:name :bad  :parent :int-add :args {:a "no" :b 2}}])))))


(deftest source-location-shown-in-type-error
  (testing "fn-def carrying :source-file / :source-line surfaces them in the message"
    (registry/record-rich-types! :greet
                                 {:args {:name {:type :text}}
                                  :return-type :text})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          ;; Order matters: the location prefix lands BEFORE the
          ;; "Type-check failed in fn-def" line.
          #"(?s)at packages/example/fns\.edn:42.*Type-check failed in fn-def"
          (check/check-fn-def!
            {:name        :bad-greet
             :parent      :greet
             :args        {:name 123}
             :source-file "packages/example/fns.edn"
             :source-line 42})))))


(deftest ancestor-source-shown-in-type-error
  (testing "parent's source-file/line is inlined next to the expected line"
    (registry/record-rich-types! :greet-loc
                                 {:args        {:name {:type :text}}
                                  :return-type :text
                                  :source-file "packages/greetings/fns.edn"
                                  :source-line 7})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"(?s)parent :greet-loc \(packages/greetings/fns\.edn:7\) expects:"
          (check/check-fn-def!
            {:name   :bad-greet-loc
             :parent :greet-loc
             :args   {:name 123}}))))
  (testing "ref-binding's actual line carries the ref's source-info too"
    (registry/record-rich-types! :wants-int
                                 {:args        {:n {:type :int}}
                                  :return-type :int
                                  :source-file "packages/math/fns.edn"
                                  :source-line 12})
    (registry/record-rich-types! :gives-text
                                 {:args        {}
                                  :return-type :text
                                  :source-file "packages/strings/fns.edn"
                                  :source-line 99})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"(?s)actual:\s+:text \(packages/strings/fns\.edn:99\)"
          (check/check-fn-def!
            {:name   :bad-int-via-ref
             :parent :wants-int
             :args   {:n :gives-text}})))))


(deftest effects-propagate-from-parent
  (testing "fn-def whose parent has :effects inherits the same set"
    (registry/record-rich-types! :do-io
                                 {:args {:x {:type :int}}
                                  :return-type :int
                                  :effects #{:io}})
    (check/check-fn-def! {:name :wraps-do-io :parent :do-io :args {:x 1}})
    (is (= #{:io} (:effects (registry/rich-type-of :wraps-do-io))))
    (is (true? (registry/effectful-rich-type? (registry/rich-type-of :wraps-do-io))))))


(deftest effects-union-from-multiple-refs
  (testing "pure parent + two refs each with distinct effects ⇒ union"
    (registry/record-rich-types! :pure-pair
                                 {:args {:a {:type :int} :b {:type :int}}
                                  :return-type :int})
    (registry/record-rich-types! :reads-env  {:args {} :return-type :int :effects #{:env}})
    (registry/record-rich-types! :reads-time {:args {} :return-type :int :effects #{:time}})
    (check/check-fn-def!
      {:name   :env-and-time
       :parent :pure-pair
       :args   {:a :reads-env :b :reads-time}})
    (is (= #{:env :time}
           (:effects (registry/rich-type-of :env-and-time))))))


(deftest effects-union-across-three-mi-parents
  (testing "MI fn-def with ≥3 parents — child's effects = union of every parent's"
    (registry/record-rich-types! :mi-eff-db
                                 {:args {:x {:type :int}}
                                  :return-type :int
                                  :effects #{:db}})
    (registry/record-rich-types! :mi-eff-env
                                 {:args {:y {:type :int}}
                                  :return-type :int
                                  :effects #{:env}})
    (registry/record-rich-types! :mi-eff-io-network
                                 {:args {:z {:type :int}}
                                  :return-type :int
                                  :effects #{:io :network}})
    (check/check-fn-def!
      {:name :mi-effect-triple
       :parents [:mi-eff-db :mi-eff-env :mi-eff-io-network]
       :args {:x 1 :y 2 :z 3}})
    ;; compute-effects taints across the parent chain: child sees
    ;; every parent's :effects category, unioned. With 3 parents
    ;; each declaring disjoint effects the child's :effects is the
    ;; full union — under-declaration via MI is the regression we
    ;; want pinned.
    (is (= #{:db :env :io :network}
           (:effects (registry/rich-type-of :mi-effect-triple))))))


(deftest pure-fn-def-stays-pure
  (testing "pure parent + pure ref ⇒ fn-def carries explicit empty :effects"
    (registry/record-rich-types! :pure-id-2
                                 {:args {:x {:type :int}} :return-type :int})
    (check/check-fn-def! {:name :pure-composed :parent :pure-id-2 :args {:x 7}})
    ;; Post-P8: :effects is always stored; pure fns carry an explicit
    ;; #{} marker rather than relying on key-absence.
    (is (= #{} (:effects (registry/rich-type-of :pure-composed))))
    (is (false? (registry/effectful-rich-type? (registry/rich-type-of :pure-composed))))))


(deftest mi-fn-def-merges-parent-args-and-takes-first-return
  (testing "fn-def with :parents [...] gets union args + first parent's return"
    (registry/record-rich-types! :base-l
                                 {:args {:x {:type :int}} :return-type :int})
    (registry/record-rich-types! :base-r
                                 {:args {:y {:type :text}} :return-type :int})
    (check/check-fn-def!
      {:name :mi-child
       :parents [:base-l :base-r]
       :args {}})
    (let [info (registry/rich-type-of :mi-child)]
      (testing "args from BOTH parents propagate as free args"
        (is (= :int  (get-in info [:args :x])))
        (is (= :text (get-in info [:args :y]))))
      (testing "return-type taken from first parent"
        (is (= :int (:return info)))))))


(deftest expects-effects-rejects-drift
  (testing ":expects-effects #{:io} but child pulls in :db ⇒ sync-time rejection"
    (registry/record-rich-types! :db-base
                                 {:args {} :return-type :int :effects #{:db}})
    (registry/record-rich-types! :pure-host
                                 {:args {:x {:type :int}} :return-type :int})
    ;; Drift used to be a soft WARN; the contract is now strict —
    ;; a fn-def declaring `:expects-effects #{:io}` whose closure
    ;; actually produces `#{:db}` is a real bug the system catches
    ;; immediately on sync.
    (let [thrown (try
                   (check/check-fn-def!
                     {:name :uses-db
                      :parent :pure-host
                      :args {:x :db-base}
                      :expects-effects #{:io}})
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
      (is (some? thrown) "drift triggers an exception, not just a log")
      (is (= :types/expects-effects-drift (:type (ex-data thrown))))
      (is (= #{:db} (:unexpected (ex-data thrown)))
          "ex-data names the categories that exceeded the contract"))))


(deftest expects-effects-passes-when-subset
  (testing ":expects-effects accepts proper subset / equal sets"
    (registry/record-rich-types! :env-base
                                 {:args {} :return-type :int :effects #{:env}})
    (registry/record-rich-types! :pure-host-2
                                 {:args {:x {:type :int}} :return-type :int})
    (let [warnings (atom [])
          orig (deref #'log/log*)]
      (with-redefs [log/log*
                    (fn [logger level throwable msg]
                      (when (= :warn level) (swap! warnings conj msg))
                      (orig logger level throwable msg))]
        (check/check-fn-def!
          {:name :uses-env-only
           :parent :pure-host-2
           :args {:x :env-base}
           :expects-effects #{:env :db :io}}))     ; broader set
      (is (empty? @warnings) "no warnings when computed ⊆ declared"))))


(deftest mi-effects-still-union
  (testing "MI fn-def unions :effects from every parent"
    (registry/record-rich-types! :env-base   {:args {} :return-type :int :effects #{:env}})
    (registry/record-rich-types! :db-base    {:args {} :return-type :int :effects #{:db}})
    (check/check-fn-def!
      {:name :mi-effects
       :parents [:env-base :db-base]
       :args {}})
    (is (= #{:env :db} (:effects (registry/rich-type-of :mi-effects))))))


(deftest source-location-recorded-in-registry
  (testing "successful fn-def stashes its :source-file / :source-line"
    (registry/record-rich-types! :id-fn
                                 {:args {:x {:type :int}}
                                  :return-type :int})
    (check/check-fn-def!
      {:name        :ok-id
       :parent      :id-fn
       :args        {:x 7}
       :source-file "packages/example/fns.edn"
       :source-line 17})
    (let [entry (registry/rich-type-of :ok-id)]
      (is (= "packages/example/fns.edn" (:source-file entry)))
      (is (= 17 (:source-line entry))))))


(deftest literal-satisfies-and-or-compound-constraints
  (testing ":and — every child must hold"
    (is (true?  (lit/literal-satisfies-refinement? 50 [:and [:>= 0] [:<= 100]])))
    (is (false? (lit/literal-satisfies-refinement? -1 [:and [:>= 0] [:<= 100]])))
    (is (false? (lit/literal-satisfies-refinement? 101 [:and [:>= 0] [:<= 100]]))))
  (testing ":or — at least one must hold"
    (is (true?  (lit/literal-satisfies-refinement? 0   [:or [:= 0] [:= 1]])))
    (is (true?  (lit/literal-satisfies-refinement? 1   [:or [:= 0] [:= 1]])))
    (is (false? (lit/literal-satisfies-refinement? 7   [:or [:= 0] [:= 1]]))))
  (testing "empty :and is true; empty :or is false"
    (is (true?  (lit/literal-satisfies-refinement? 0 [:and])))
    (is (false? (lit/literal-satisfies-refinement? 0 [:or]))))
  (testing "compound with :matches (now decidable) + equality"
    ;; :matches now decides against a string literal; the :and's decisive
    ;; false from the second clause still wins.
    (is (false? (lit/literal-satisfies-refinement? "x" [:and [:matches #"."] [:= "y"]])))
    ;; :or with one true short-circuits to true.
    (is (true?  (lit/literal-satisfies-refinement? "x" [:or  [:matches #"."] [:= "x"]])))))


(deftest literal-satisfies-matches-decides-against-string-literals
  (testing ":matches decides — Pattern or string rhs, string value"
    (is (true?  (lit/literal-satisfies-refinement? "abc" [:matches #"^a"])))
    (is (false? (lit/literal-satisfies-refinement? "xbc" [:matches #"^a"])))
    ;; string rhs is the form authored in fns.edn (`[:matches "^https?://"]`)
    (is (true?  (lit/literal-satisfies-refinement? "abc" [:matches "^a"])))
    (is (true?  (lit/literal-satisfies-refinement? "http://x" [:matches "^https?://"])))
    (is (false? (lit/literal-satisfies-refinement? "ftp://x" [:matches "^https?://"])))
    ;; a blank string fails :non-blank-text's `\S` — this is the build-time
    ;; rejection that was previously deferred to runtime.
    (is (false? (lit/literal-satisfies-refinement? "   " [:matches "\\S"]))))
  (testing ":matches defers to :unknown for a non-string value or a bad pattern"
    (is (= :unknown (lit/literal-satisfies-refinement? 42 [:matches "^a"])))
    (is (= :unknown (lit/literal-satisfies-refinement? "x" [:matches "("])))))


(deftest literal-satisfies-atomic-ops
  (testing "every atomic op decides numeric literals correctly"
    (is (true?  (lit/literal-satisfies-refinement? 5  [:>  0])))
    (is (false? (lit/literal-satisfies-refinement? 0  [:>  0])))
    (is (true?  (lit/literal-satisfies-refinement? 5  [:>= 5])))
    (is (false? (lit/literal-satisfies-refinement? 4  [:>= 5])))
    (is (true?  (lit/literal-satisfies-refinement? 3  [:<  5])))
    (is (false? (lit/literal-satisfies-refinement? 5  [:<  5])))
    (is (true?  (lit/literal-satisfies-refinement? 5  [:<= 5])))
    (is (false? (lit/literal-satisfies-refinement? 6  [:<= 5])))
    (is (true?  (lit/literal-satisfies-refinement? 5  [:=  5])))
    (is (false? (lit/literal-satisfies-refinement? "" [:not= ""]))))
  (testing ":in membership decides on a set"
    (is (true?  (lit/literal-satisfies-refinement? :ok  [:in #{:ok :err}])))
    (is (false? (lit/literal-satisfies-refinement? :nope [:in #{:ok :err}]))))
  (testing ":in membership decides on a VECTOR operand too (app/forms + app/branches author it as `[:in [:get :post …]]`)"
    (is (true?  (lit/literal-satisfies-refinement? :get  [:in [:get :post :put :delete]])))
    (is (false? (lit/literal-satisfies-refinement? :head [:in [:get :post :put :delete]])))
    (is (true?  (lit/literal-satisfies-refinement? 2 [:in [1 2 3]])))
    (is (false? (lit/literal-satisfies-refinement? 9 [:in [1 2 3]]))))
  (testing ":matches regex decides against a string literal"
    (is (true?  (lit/literal-satisfies-refinement? "abc" [:matches #"."])))
    (is (false? (lit/literal-satisfies-refinement? "abc" [:matches #"^z"])))
    ;; a non-string value still defers (base-type check handles it)
    (is (= :unknown (lit/literal-satisfies-refinement? 42 [:matches #"."]))))
  (testing "non-vector / unknown-shape / bad-arity constraints defer"
    (is (= :unknown (lit/literal-satisfies-refinement? 5 nil)))
    (is (= :unknown (lit/literal-satisfies-refinement? 5 [:bogus])))
    (is (= :unknown (lit/literal-satisfies-refinement? 5 [:>])))
    (is (= :unknown (lit/literal-satisfies-refinement? 5 [:> 0 1])))))


;; -----------------------------------------------------------------------------
;; describe-binding / hint-for-actual surface in error MESSAGE strings.
;; Cover each binding shape by triggering a mismatch and asserting the
;; message text. Keeps the formatting code paths exercised.

(deftest error-message-renders-each-binding-shape
  (testing "literal binding → '(literal 42)' shape"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"\(literal \"hello\"\)"
          (check/check-fn-def! {:name :a :parent :int-add :args {:a "hello"}}))))

  (testing "fn-ref binding → 'fn-ref → :name'"
    (registry/record-rich-types! :returns-text
                                 {:args {} :return-type :text})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"fn-ref → :returns-text"
          (check/check-fn-def! {:name :b :parent :int-add :args {:a :returns-text}}))))

  (testing "the explicit {:ref X} map form is checked identically to the bare keyword"
    ;; It used to be deferred - the old comment here even claimed it
    ;; keeps the slot free, which was false: collect-free-args
    ;; classifies {:ref X} as real-bound and the ref's return flows
    ;; at runtime. Same mismatch, same throw.
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"ref .*:returns-text"
          (check/check-fn-def! {:name :b2 :parent :int-add
                                :args {:a {:ref :returns-text}}}))))
  ;; Bare-vector bindings still defer to the sequence-item walker.
  )


;; -----------------------------------------------------------------------------
;; Sequence-item shapes inside a literal-vector binding — `:value`,
;; `:ref`, `:as`, bare keyword, plain literal. Each routes through
;; `sequence-item-actual-type`.

(deftest sequence-item-shapes-each-classify
  (registry/record-rich-types! :sum-ints
                               {:args {:nums [:list :int]}
                                :return-type :int})
  (registry/record-rich-types! :returns-int
                               {:args {} :return-type :int})
  (registry/record-rich-types! :returns-text
                               {:args {} :return-type :text})

  (testing "literal-int items pass"
    (is (some? (check/check-fn-def! {:name :ok-1 :parent :sum-ints
                                     :args {:nums [1 2 3]}}))))
  (testing "{:value 7} items pass"
    (is (some? (check/check-fn-def! {:name :ok-2 :parent :sum-ints
                                     :args {:nums [{:value 1} {:value 2}]}}))))
  (testing "bare keyword items take ref's :return"
    (is (some? (check/check-fn-def! {:name :ok-3 :parent :sum-ints
                                     :args {:nums [:returns-int]}}))))
  (testing "{:ref :name} items take the named ref's :return"
    (is (some? (check/check-fn-def! {:name :ok-4 :parent :sum-ints
                                     :args {:nums [{:ref :returns-int}]}}))))
  (testing "{:as :x} item-rename surfaces as :any (caller-supplied)"
    (is (some? (check/check-fn-def! {:name :ok-5 :parent :sum-ints
                                     :args {:nums [{:as :x}]}}))))
  (testing ":text-returning ref items trip the elem check"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :bad :parent :sum-ints
                                :args {:nums [:returns-text]}})))))


;; -----------------------------------------------------------------------------
;; item-free-args lift — sequence items contribute their refs' free-args
;; (or, for `{:as :x}`, an :any-typed slot at the call site).

(deftest sequence-item-free-args-flow-up
  (testing "vector item that is a fn-ref lifts the ref's free args"
    (registry/record-rich-types! :id-on-int
                                 {:args {:x {:type :int}} :return-type :int})
    ;; Compose a fn-def whose item is a ref of :id-on-int — the ref's
    ;; :x free arg should surface in the registered fn-def's :args.
    (registry/record-rich-types! :sum-anything
                                 {:args {:nums [:list :any]}
                                  :return-type :int})
    (check/check-fn-def!
      {:name :uses-it
       :parent :sum-anything
       :args {:nums [:id-on-int]}})
    (let [info (registry/rich-type-of :uses-it)]
      (is (contains? (:args info) :x)
          "free arg :x lifts from the sequence-item ref")))

  (testing "vector item with {:as :name} introduces a free slot of :any"
    (registry/record-rich-types! :sum-anything-2
                                 {:args {:nums [:list :any]}
                                  :return-type :int})
    (check/check-fn-def!
      {:name :uses-rename
       :parent :sum-anything-2
       :args {:nums [{:as :z}]}})
    (let [info (registry/rich-type-of :uses-rename)]
      (is (contains? (:args info) :z)
          "rename adds a free slot under the new name"))))


;; -----------------------------------------------------------------------------
;; Identity edges — a ref into a `:fn-ref` slot names its target without
;; evaluating it, so NEITHER the target's free args NOR its effects belong
;; to the fn-def. Before this, naming the editor's own listener from a
;; lesson-37 consumer made the Run form list every free arg of the app and
;; declared the consumer `:process` + `:io` + … (the effect gate would then
;; have demanded a producer's effects from its consumer).

(deftest identity-edge-lifts-nothing
  (registry/record-rich-types! :ie-listener
                               {:args {:port {:type :int}}
                                :return-type :any
                                :effects #{:process :io}})
  (registry/record-rich-types! :ie-endpoint-of
                               {:args {:service {:type :fn-ref}}
                                :return-type :text
                                :effects #{:db}})
  (registry/record-rich-types! :ie-call-any
                               {:args {:f {:type :any}}
                                :return-type :any})

  (testing "a ref into a declared :fn-ref slot lifts no free args and no effects"
    (check/check-fn-def!
      {:name :ie-consumer
       :parent :ie-endpoint-of
       :args {:service :ie-listener}})
    (let [info (registry/rich-type-of :ie-consumer)]
      (is (not (contains? (:args info) :port))
          "the listener's :port is the listener's, not the consumer's")
      (is (= #{:db} (:effects info))
          "only the consumer's own effect remains")))

  (testing "a binding-level {:type :fn-ref} override makes the edge identity too"
    (check/check-fn-def!
      {:name :ie-holder
       :parent :ie-call-any
       :args {:f {:ref :ie-listener :type :fn-ref}}})
    (let [info (registry/rich-type-of :ie-holder)]
      (is (not (contains? (:args info) :port)))
      (is (= #{} (or (:effects info) #{})))))

  (testing "the same ref through a call slot still lifts both (the control)"
    (registry/record-rich-types! :ie-call-listener
                                 {:args {:f {:type :any}}
                                  :return-type :any})
    (check/check-fn-def!
      {:name :ie-caller
       :parent :ie-call-listener
       :args {:f :ie-listener}})
    (let [info (registry/rich-type-of :ie-caller)]
      (is (contains? (:args info) :port))
      (is (= #{:process :io} (:effects info))))))


;; -----------------------------------------------------------------------------
;; Refinement on a literal that satisfies the BASE but FAILS the constraint.
;; This is a different code path from :base-not-ok (which throws when the
;; classified literal type isn't a subtype of the refinement's base).

(deftest refinement-base-mismatch-throws
  (testing ":positive-int slot with a TEXT literal — base mismatch path"
    (registry/record-rich-types! :need-pos
                                 {:args {:n {:type :positive-int}}
                                  :return-type :int})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"(?i)type-check failed"
          (check/check-fn-def! {:name :wrong-base
                                :parent :need-pos
                                :args {:n "not-a-number"}})))))


(deftest nested-literal-refinements-are-checked-at-the-binding
  (let [color [:refine :text [:matches "^#[0-9a-fA-F]{6}$"]]
        shape {:accent color :canvas-background color}]
    (registry/record-rich-types! :theme-input
                                 {:args {:theme {:type shape}} :return-type :text})
    (is (some? (check/check-fn-def!
                 {:name :local-theme :parent :theme-input
                  :args {:theme {:value {:accent "#7c3aed" :canvas-background "#f5f3ff"}}}})))
    (is (thrown? clojure.lang.ExceptionInfo
          (check/check-fn-def!
            {:name :bad-theme :parent :theme-input
             :args {:theme {:value {:accent "invalid" :canvas-background "#f5f3ff"}}}})))
    (registry/record-rich-types! :plain-theme
                                 {:args {} :return-type {:accent :text :canvas-background :text}})
    (is (thrown? clojure.lang.ExceptionInfo
          (check/check-fn-def! {:name :unproved-theme :parent :theme-input
                                :args {:theme :plain-theme}})))))


;; -----------------------------------------------------------------------------
;; Passthrough polymorphism — :value carries 'a all the way to return-type.
;; Covers `:constantly` / `:const` / `:identity` after the type-var fix.

(deftest shared-input-typevar-accepts-compatible-numeric-bindings-in-both-orders
  (registry/record-rich-types! :numeric-count-total
                               {:args {} :return-type :numeric})
  (doseq [args [(array-map :a :numeric-count-total :b 0)
                (array-map :b 0 :a :numeric-count-total)
                (array-map :a 0 :b :numeric-count-total)
                (array-map :b :numeric-count-total :a 0)]]
    (let [definition {:name :numeric-zero-equality :parent :equal? :args args}]
      (is (some? (check/check-fn-def! definition)) (pr-str (vec (keys args))))
      (is (= :bool (:return (registry/rich-type-of :numeric-zero-equality)))))))


(deftest shared-input-typevar-rejects-incompatible-bindings-in-both-orders
  (registry/record-rich-types! :text-count-total
                               {:args {} :return-type :text})
  (doseq [args [(array-map :a :text-count-total :b 0)
                (array-map :b 0 :a :text-count-total)]]
    (try
      (check/check-fn-def! {:name :text-zero-equality :parent :equal? :args args})
      (is false "The shared type variable must not accept incompatible inputs")
      (catch clojure.lang.ExceptionInfo error
        (is (= :types/check-failed (:type (ex-data error))))))))


(deftest shared-input-typevar-accepts-identity-and-uuid-values-in-both-orders
  (registry/record-rich-types! :identity-scalar-input {:args {} :return-type :fn-ref})
  (registry/record-rich-types! :uuid-scalar-input {:args {} :return-type :uuid})
  (doseq [args [(array-map :a :identity-scalar-input :b :uuid-scalar-input)
                (array-map :b :uuid-scalar-input :a :identity-scalar-input)]]
    (check/check-fn-def! {:name :identity-value-equality :parent :equal? :args args})
    (is (= :bool (:return (registry/rich-type-of :identity-value-equality))))))


(deftest shared-numeric-input-inference-preserves-authored-and-concrete-pins
  (registry/record-rich-types! :numeric-pinned-input {:args {} :return-type :numeric})
  (registry/record-rich-types! :shared-pinned-input
                               {:args {:a {:type 'a} :b {:type 'a}} :return-type 'a})
  (registry/record-rich-types! :concrete-int-input
                               {:args {:a {:type :int} :b {:type :int}} :return-type :int})
  (doseq [args [(array-map :a :numeric-pinned-input :b 0)
                (array-map :b 0 :a :numeric-pinned-input)]
          definition [{:name :declared-int-input :parent :shared-pinned-input :return-type :int :args args}
                      {:name :concrete-int-input-child :parent :concrete-int-input :args args}]]
    (is (thrown? clojure.lang.ExceptionInfo (check/check-fn-def! definition)))))


(deftest shared-numeric-input-inference-does-not-launder-secret-inputs
  (registry/record-rich-types! :secret-numeric-input
                               {:args {} :return-type [:secret :numeric]})
  (registry/record-rich-types! :plain-numeric-input
                               {:args {:a {:type :numeric} :b {:type :numeric}} :return-type :numeric})
  (doseq [args [(array-map :a :secret-numeric-input :b 0)
                (array-map :b 0 :a :secret-numeric-input)]]
    (is (thrown? clojure.lang.ExceptionInfo
          (check/check-fn-def! {:name :plain-numeric-output :parent :plain-numeric-input
                                :args args})))))


(deftest passthrough-pins-return-to-bound-literal
  (testing "binding :value to an int literal narrows the child's return-type to :int"
    (registry/record-rich-types! :passthrough
                                 {:args {:value {:type 'a}
                                         :_item {:type :any :required false}}
                                  :return-type 'a})
    (check/check-fn-def! {:name :always-42 :parent :passthrough :args {:value 42}})
    (is (= :int (:return (registry/rich-type-of :always-42))))))


(deftest identity-const-can-declare-a-uuid-without-calling-its-target
  (registry/record-rich-types! :identity-target
                               {:args {:secret-input {:type :text}}
                                :return-type [:secret :text] :effects #{:db}})
  (check/check-fn-def! {:name :identity-uuid :parent :const
                        :return-type :uuid
                        :args {:value {:ref :identity-target :type :fn-ref}}})
  (let [info (registry/rich-type-of :identity-uuid)]
    (is (= :uuid (:return info)))
    (is (empty? (:args info)))
    (is (empty? (:effects info))))
  (check/check-fn-def! {:name :identity-descriptor :parent :zipmap
                        :return-type {:fn-id :uuid}
                        :args {:keys [{:value :fn-id}] :vals [:identity-uuid]}})
  (check/check-fn-def! {:name :identity-manifest :parent :list
                        :return-type [:list {:fn-id :uuid}]
                        :args {:items [:identity-descriptor]}})
  (is (= [:list {:fn-id :uuid}] (:return (registry/rich-type-of :identity-manifest)))))


(deftest passthrough-pins-return-to-fn-ref-return
  (testing "binding :value to a fn-ref propagates the ref's return-type up"
    (registry/record-rich-types! :passthrough
                                 {:args {:value {:type 'a}
                                         :_item {:type :any :required false}}
                                  :return-type 'a})
    ;; :get-text is seeded by the global fixture (return :text).
    (check/check-fn-def! {:name :always-text :parent :passthrough :args {:value :get-text}})
    (is (= :text (:return (registry/rich-type-of :always-text))))))


(deftest passthrough-rename-preserves-type-var
  (testing "{:as :renamed} keeps 'a free — child still polymorphic"
    (registry/record-rich-types! :passthrough
                                 {:args {:value {:type 'a}
                                         :_item {:type :any :required false}}
                                  :return-type 'a})
    (check/check-fn-def! {:name :renamed-passthrough
                          :parent :passthrough
                          :args {:value {:as :response}}})
    (let [info (registry/rich-type-of :renamed-passthrough)]
      ;; Args are stored as {arg-name rich-type} directly (no spec wrapper).
      (is (types-core/type-var? (get-in info [:args :response])))
      (is (types-core/type-var? (:return info))))))


;; -----------------------------------------------------------------------------
;; Record-builder via :assoc chain — verify that the `:assoc` rule fires
;; through walk-to-root (immediate parent is a composition, not :assoc
;; itself) and that bogus :get keys on a known-record :coll get rejected
;; at sync time. End-to-end sanity for the type-builder UX.

(deftest assoc-empty-chain-builds-record-via-walk-to-root
  (testing "child of :assoc-empty (which is parent :assoc) gets :assoc's record-builder rule"
    ;; Seed :assoc as a base-fn and :assoc-empty as a fn-def whose
    ;; :primary-parent is :assoc — same shape as the production setup.
    (registry/record-rich-types! :assoc
                                 {:args {:map :any :key :any :value :any}
                                  :return-type :any
                                  :return-type-rule (:return-type-rule (core-base-fns :assoc))})
    (check/check-fn-def! {:name :assoc-empty
                          :parent :assoc
                          :args {:map {}}})
    (check/check-fn-def! {:name :singleton-record
                          :parent :assoc-empty
                          :args {:key "name" :value "Alice"}})
    (is (= {:name :text}
           (:return (registry/rich-type-of :singleton-record)))
        "rule on :assoc fires even when immediate parent is :assoc-empty")))


(deftest get-rejects-bogus-field-on-known-record
  (testing ":get with a literal key not in the :coll's record type throws at sync"
    (registry/record-rich-types! :get
                                 {:args {:coll :jsonb :key :any}
                                  :return-type :any
                                  :return-type-rule (:return-type-rule (core-base-fns :get))})
    (registry/record-rich-types! :produces-user-record
                                 {:args {} :return-type {:name :text :age :int}})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"field :nonexistent not found"
          (check/check-fn-def! {:name :wrong-get
                                :parent :get
                                :args {:coll :produces-user-record
                                       :key  "nonexistent"}})))))


;; -----------------------------------------------------------------------------
;; Optional declared :return-type on fn-defs — verified against computed.

(deftest declared-return-type-accepted-when-computed-subtypes
  (testing "fn-def's declared :return-type is accepted when computed ⊆ declared"
    (registry/record-rich-types! :assoc
                                 {:args {:map :any :key :any :value :any}
                                  :return-type :any
                                  :return-type-rule (:return-type-rule (core-base-fns :assoc))})
    ;; Computed: {:status :int}. Declared: :jsonb (a wider type — record ⊆ jsonb).
    (check/check-fn-def! {:name :status-builder
                          :parent :assoc
                          :args {:map {} :key "status" :value 200}
                          :return-type :jsonb})
    ;; The recorded type is the DECLARED one (the user's contract).
    (is (= :jsonb (:return (registry/rich-type-of :status-builder))))))


(deftest declared-return-type-rejected-when-computed-incompatible
  (testing "fn-def's declared :return-type fails when computed isn't a subtype"
    (registry/record-rich-types! :assoc
                                 {:args {:map :any :key :any :value :any}
                                  :return-type :any})
    ;; Computed: {:status :int}. Declared: :int — record is NOT a subtype of int.
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"declares :return-type"
          (check/check-fn-def! {:name :wrong-assertion
                                :parent :assoc
                                :args {:map {} :key "status" :value 200}
                                :return-type :int})))))


(deftest declared-return-type-narrowing-assertion-mode
  (testing "structural declared type narrower than computed is accepted as an author runtime assertion"
    ;; Mimic the :_create-parsed pattern: parent's rule yields a wider/looser
    ;; record (some fields :any, some nullable). Author asserts a tighter
    ;; record. The rule's view (each declared field ⊆ matching computed
    ;; field) makes the narrowing sound; runtime guarantees come from
    ;; upstream validation, declared is the post-validation contract.
    (registry/record-rich-types!
      :parsed-base
      {:args {} :return-type {:entity-type :any :id [:union :null :uuid]}})
    (check/check-fn-def! {:name :tightened-parsed
                          :parent :parsed-base
                          :args {}
                          :return-type {:entity-type :keyword :id :uuid}})
    (is (= {:entity-type :keyword :id :uuid}
           (:return (registry/rich-type-of :tightened-parsed)))
        "registry records the declared (tightened) shape")))


;; -----------------------------------------------------------------------------
;; :pairs->map — static field reconstruction (the :zipmap counterpart
;; for entry lists). Full static knowledge → record; ANY unknown key
;; → the declared [:map :any :any] fallback (no partial records).

(deftest pairs->map-literal-pairs-reconstruct-record
  (testing "whole-binding literal pair list → exact record, later pair wins"
    (check/check-fn-def! {:name :pm-lit
                          :parent :pairs->map
                          :args {:entries {:value [[:a 1] [:b "x"] [:a "y"]]}}})
    (is (= {:a :text :b :text}
           (:return (registry/rich-type-of :pm-lit)))
        "keys from literal halves; duplicate :a takes the LATER value type"))
  (testing "raw vector items inside a vector binding are literal pairs too"
    (check/check-fn-def! {:name :pm-raw
                          :parent :pairs->map
                          :args {:entries [[:a 1] [:b true]]}})
    (is (= {:a :int :b :bool}
           (:return (registry/rich-type-of :pm-raw))))))


(deftest pairs->map-list-entry-refs-reconstruct-record
  (testing "fn-ref entries built via :list with literal key halves → record"
    (registry/record-rich-types-raw!
      :pm-text-src {:args {} :return :text})
    ;; Entry fn-defs — checked first (topo order), so their
    ;; :resolved-bindings land in the registry for the rule to read.
    (check/check-fn-def! {:name :pm-entry-a
                          :parent :list
                          :args {:items [{:value :alpha} :pm-text-src]}})
    (check/check-fn-def! {:name :pm-entry-b
                          :parent :list
                          :args {:items [{:value :beta} {:value 7}]}})
    (check/check-fn-def! {:name :pm-refs
                          :parent :pairs->map
                          :args {:entries [:pm-entry-a :pm-entry-b]}})
    (is (= {:alpha :text :beta :int}
           (:return (registry/rich-type-of :pm-refs)))
        "field types come from the entries' recorded value-half types")))


(deftest pairs->map-any-unknown-key-degrades-whole-result
  (testing "one dynamic-key entry among static ones → declared fallback"
    (registry/record-rich-types-raw!
      :pm-kw-src {:args {} :return :keyword})
    (check/check-fn-def! {:name :pm-entry-static
                          :parent :list
                          :args {:items [{:value :alpha} {:value 1}]}})
    (check/check-fn-def! {:name :pm-entry-dynkey
                          :parent :list
                          :args {:items [:pm-kw-src {:value 2}]}})
    (check/check-fn-def! {:name :pm-mixed
                          :parent :pairs->map
                          :args {:entries [:pm-entry-static :pm-entry-dynkey]}})
    (is (= [:map :any :any]
           (:return (registry/rich-type-of :pm-mixed)))
        "no partial records — the computed-key entry degrades everything"))
  (testing "entries bound to a dynamic list-returning ref → declared fallback"
    (registry/record-rich-types-raw!
      :pm-dyn-entries {:args {} :return [:list :any]})
    (check/check-fn-def! {:name :pm-dynamic
                          :parent :pairs->map
                          :args {:entries :pm-dyn-entries}})
    (is (= [:map :any :any]
           (:return (registry/rich-type-of :pm-dynamic))))))


(deftest pairs->map-secret-value-marker-survives-reconstruction
  (testing "a [:secret T] value half stays marked inside the record field"
    (registry/record-rich-types-raw!
      :pm-secret-src {:args {} :return [:secret :text]})
    (check/check-fn-def! {:name :pm-secret-entry
                          :parent :list
                          :args {:items [{:value :token} :pm-secret-src]}})
    (check/check-fn-def! {:name :pm-secret-map
                          :parent :pairs->map
                          :args {:entries [:pm-secret-entry]}})
    (let [ret (:return (registry/rich-type-of :pm-secret-map))
          ;; The central `:taint-propagate?` pass may additionally wrap
          ;; the whole record — accept either form, the field marker is
          ;; what this test pins.
          inner (if (types-core/secret-type? ret)
                  (types-core/secret-inner ret)
                  ret)]
      (is (types-core/contains-secret? ret)
          "marker not dropped by reconstruction")
      (is (= [:secret :text] (:token inner))
          "the :token field carries the per-field marker"))))


(deftest sweep-allowlist-accepts-exact-match
  (testing "actual failure set equals the allowlist → no throw"
    (is (= :ok
           (check/assert-sweep-failures-match-allowlist!
             check/allowed-type-check-failures)))))


(deftest sweep-allowlist-rejects-new-failures
  (testing "actual failures include a name NOT in the allowlist → :types/sweep-regression"
    (let [extra-failures (conj check/allowed-type-check-failures :ex-some-new-failure)
          thrown (try
                   (check/assert-sweep-failures-match-allowlist! extra-failures)
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
      (is (some? thrown))
      (is (= :types/sweep-regression (:type (ex-data thrown))))
      (is (contains? (:unexpected (ex-data thrown)) :ex-some-new-failure)))))


(deftest sweep-allowlist-rejects-stale-entries
  (testing "allowlist contains a name that no longer fails → :types/sweep-stale-allowlist"
    ;; Independent of the live allowlist's contents (which may legitimately
    ;; be empty after a closure pass) — construct an ad-hoc allowlist with
    ;; a known entry and verify the stale check fires.
    (with-redefs [check/allowed-type-check-failures #{:_ex-stale-name}]
      (let [thrown (try
                     (check/assert-sweep-failures-match-allowlist! #{})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
        (is (some? thrown))
        (is (= :types/sweep-stale-allowlist (:type (ex-data thrown))))
        (is (contains? (:stale (ex-data thrown)) :_ex-stale-name))))))


(deftest sweep-allowlist-mixed-stale-and-regression-reports-both-arms
  (testing "actual ≠ allowlist with disjoint members on both sides — regression arm trips first"
    (with-redefs [check/allowed-type-check-failures #{:_known-debt}]
      (let [thrown (try
                     (check/assert-sweep-failures-match-allowlist! #{:_some-new-failure})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
        (is (some? thrown))
        (is (= :types/sweep-regression (:type (ex-data thrown))))))))


(deftest declared-record-keeps-known-fields-when-a-lookup-is-dynamic
  (let [declared {:value [:union :null :int] :message [:union :null :text]}
        check-record #'check/enforce-declared-return!]
    (is (= (types-core/resolve-alias declared) (check-record :outcome {:return-type declared} {:value :null :message :any})))
    (doseq [actual [{:value :null :message :bool} {:value :null} {:value :keyword :message :any}]]
      (is (thrown? clojure.lang.ExceptionInfo (check-record :outcome {:return-type declared} actual))))))


(deftest declared-return-type-narrowing-assertion-stays-sound
  (testing "narrowing-assertion only accepts when declared ⊆ computed; unrelated narrowing still rejects"
    (registry/record-rich-types!
      :returns-int-or-null
      {:args {} :return-type [:union :null :int]})
    ;; :keyword is NOT a subtype of [:union :null :int]. Author lying.
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"declares :return-type"
          (check/check-fn-def! {:name :wrong-narrowing
                                :parent :returns-int-or-null
                                :args {}
                                :return-type :keyword})))))


(deftest typevar-binds-to-any-shape-actual
  (testing ":if's `:then a` slot bound to an actual `[:map :any :any]` BINDS the typevar instead of silent-passing"
    ;; Without the fix, structural-any actual silent-passed against a
    ;; typevar slot, leaving `a` unbound in the substitution. `:if`'s
    ;; declared `[:union a b]` return then surfaced a literal "a"
    ;; typevar string in the registry, polluting downstream consumers.
    (registry/record-rich-types!
      :returns-loose-map
      {:args {} :return-type [:map :any :any]})
    (registry/record-rich-types!
      :returns-record
      {:args {} :return-type {:k :int}})
    ;; Use :if as the parent; its :then/:else are independent typevars
    ;; and the return is their union.
    (let [recorded (check/check-fn-def! {:name :branched
                                         :parent :if
                                         :args {:test true
                                                :then :returns-loose-map
                                                :else :returns-record}})
          info (registry/rich-type-of :branched)
          ret (:return info)]
      (is (some? recorded))
      ;; The recorded return must NOT contain a raw typevar — both
      ;; branches' types should be present in the resolved union (after
      ;; absorption it may collapse, but no bare typevar leaks).
      (is (not-any? types-core/type-var? (tree-seq coll? seq ret))
          (str "no typevar leaks; got " (pr-str ret))))))


;; -----------------------------------------------------------------------------
;; :required widening rejection — bindings cannot widen required → optional

(deftest binding-required-false-rejected-as-widening
  (testing "binding with :required false on any slot is rejected — widening forbidden"
    (registry/record-rich-types! :base-with-opt
                                 {:args {:flag :bool}
                                  :return-type :bool})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"(?i)widen"
          (check/check-fn-def! {:name :tries-to-widen
                                :parent :base-with-opt
                                :args {:flag {:required false}}})))
    (let [thrown (try
                   (check/check-fn-def! {:name :tries-to-widen
                                         :parent :base-with-opt
                                         :args {:flag {:required false}}})
                   (catch clojure.lang.ExceptionInfo e e))]
      (is (= :bindings/widening-required (:type (ex-data thrown)))
          "tagged with the dedicated :bindings/widening-required type")
      (is (= :flag (:arg-name (ex-data thrown)))
          "diagnostic names the offending slot"))))


(deftest optional-owned-slots-do-not-relax-inherited-required-slots
  (registry/record-rich-types! :required-flag
                               {:args {:flag :bool} :return-type :bool})
  (check/check-fn-def! {:name :extra-optional :parent :required-flag
                        :args {:flag true :extra {:type :bool :required false}}})
  (is (= {:extra :bool} (:args (registry/rich-type-of :extra-optional))))
  (doseq [binding [{:type :bool :required false}
                   {:as :flag :type :bool :required false}
                   {:as :extra :type :bool :required false}]]
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)widen"
          (check/check-fn-def! {:name :optional-inherited :parent :required-flag
                                :args {:flag binding}})))))


(deftest binding-required-true-accepted-as-narrowing
  (testing "binding with :required true is accepted — narrowing optional → required is allowed"
    (registry/record-rich-types! :base-with-opt
                                 {:args {:flag :bool}
                                  :return-type :bool})
    (is (some? (check/check-fn-def! {:name :narrows-flag
                                     :parent :base-with-opt
                                     :args {:flag {:required true}}}))
        ":required true on its own (no value, no ref) is a valid narrowing")))


;; -----------------------------------------------------------------------------
;; :type widening rejection — bindings cannot widen the inherited slot type

(deftest binding-type-override-widening-rejected
  (testing "{:type :any} on an :int slot is rejected — widening forbidden"
    (registry/record-rich-types! :wants-int
                                 {:args {:n {:type :int}}
                                  :return-type :int})
    (let [thrown (try
                   (check/check-fn-def! {:name :widens-n
                                         :parent :wants-int
                                         :args {:n {:type :any}}})
                   (catch clojure.lang.ExceptionInfo e e))]
      (is (= :bindings/widening-type (:type (ex-data thrown)))
          "tagged with the dedicated :bindings/widening-type category")
      (is (re-find #"cannot widen the inherited type" (ex-message thrown))
          "diagnostic explicitly names the widening direction"))))


(deftest binding-type-override-narrowing-accepted
  (testing "{:type :positive-int} on an :int slot is accepted — narrowing is allowed"
    (registry/record-rich-types! :wants-int-2
                                 {:args {:n {:type :int}}
                                  :return-type :int})
    (is (some? (check/check-fn-def! {:name :narrows-to-positive
                                     :parent :wants-int-2
                                     :args {:n {:type :positive-int}}}))
        ":positive-int ⊆ :int — valid narrowing")))


(deftest binding-type-multi-level-widening-rejected
  (testing "grandchild can't widen back to :int after parent narrowed to :positive-int"
    ;; Grandparent has :int slot
    (registry/record-rich-types! :gp-wants-int
                                 {:args {:n {:type :int}}
                                  :return-type :int})
    ;; Parent narrows to :positive-int — valid
    (registry/record-rich-types! :p-narrows-positive
                                 {:args {:n {:type :positive-int}}
                                  :return-type :int})
    ;; Grandchild trying to widen :positive-int → :int — invalid.
    ;; check-binding-monotonicity! compares the child's :type override
    ;; against its IMMEDIATE parent's resolved slot type, which already
    ;; reflects the upstream narrowing.
    (let [thrown (try
                   (check/check-fn-def! {:name :gc-widens-to-int
                                         :parent :p-narrows-positive
                                         :args {:n {:type :int}}})
                   (catch clojure.lang.ExceptionInfo e e))]
      (is (= :bindings/widening-type (:type (ex-data thrown)))
          "widening at the grandchild against the narrowed grandparent → reject")
      ;; Alias resolution flattens :positive-int to its structural form
      ;; before comparison, so the diagnostic carries the refine vector.
      (is (re-find #":refine :int" (ex-message thrown))
          "diagnostic names the narrower (refinement) type that the override tried to widen"))))


(deftest binding-type-widening-via-union-rejected
  (testing "{:type [:union :int :null]} on an :int slot is rejected — nullability widens"
    (registry/record-rich-types! :wants-strict-int
                                 {:args {:n {:type :int}}
                                  :return-type :int})
    (let [thrown (try
                   (check/check-fn-def! {:name :widens-via-union
                                         :parent :wants-strict-int
                                         :args {:n {:type [:union :int :null]}}})
                   (catch clojure.lang.ExceptionInfo e e))]
      (is (= :bindings/widening-type (:type (ex-data thrown)))
          "adding :null to a non-null slot is widening, not narrowing"))))


(deftest binding-type-narrowing-via-union-accepted
  (testing "{:type :int} on a [:union :int :null] slot is accepted — null-stripping is narrowing"
    (registry/record-rich-types! :wants-nullable
                                 {:args {:n {:type [:union :int :null]}}
                                  :return-type [:union :int :null]})
    (is (some? (check/check-fn-def! {:name :strips-null
                                     :parent :wants-nullable
                                     :args {:n {:type :int}}}))
        ":int ⊆ [:union :int :null] — dropping the null branch is narrowing")))


(deftest binding-type-override-on-type-var-slot-skipped
  (testing "type-var slots skip the monotonicity check (unification handles them later)"
    (registry/record-rich-types! :wants-polymorphic
                                 {:args {:value {:type 'a}}
                                  :return-type 'a})
    ;; Pinning a polymorphic slot to a concrete type is the standard
    ;; way to instantiate a parametric base-fn — must not be flagged
    ;; as widening even though 'a ≠ :int by literal comparison.
    (is (some? (check/check-fn-def! {:name :instantiates-polymorphic
                                     :parent :wants-polymorphic
                                     :args {:value {:type :int}}}))
        "binding {:type :int} on a type-var slot is instantiation, not widening")))


(deftest binding-required-false-rejected-under-mi
  (testing "MI fn-def cannot widen to :required false even with multiple parents"
    ;; Two parents, neither knows about :required narrowing — but the
    ;; widening rule fires regardless of how the slot got there. The
    ;; rule is "no binding writes :required false", full stop.
    (registry/record-rich-types! :parent-one
                                 {:args {:flag :bool}
                                  :return-type :bool})
    (registry/record-rich-types! :parent-two
                                 {:args {:other :int}
                                  :return-type :int})
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"(?i)widen"
          (check/check-fn-def! {:name :mi-tries-widen
                                :parents [:parent-one :parent-two]
                                :args {:flag {:required false}}}))
        "MI doesn't unlock widening — the structural rule fires uniformly")))


(deftest mi-fn-def-inherits-parents-resolved-bindings
  (testing "an MI fn-def merges :resolved-bindings from every parent"
    ;; Each parent carries a binding the other lacks — accumulated up
    ;; its own chain. The MI child must inherit BOTH: without this a
    ;; return-type rule re-firing on the child (or a descendant) loses
    ;; slots bound deeper up the chain — the bug that collapsed the
    ;; Ring-response record to :jsonb for the `:r404`/`:r405`/`:r500`
    ;; multiple-inheritance presets.
    (registry/record-rich-types-raw!
      :mi-rb-parent-a
      {:return :int :args {} :resolved-bindings {:x {:type :int :value 1}}})
    (registry/record-rich-types-raw!
      :mi-rb-parent-b
      {:return :int :args {} :resolved-bindings {:y {:type :text :value "z"}}})
    (check/check-fn-def! {:name :mi-rb-child
                          :parents [:mi-rb-parent-a :mi-rb-parent-b]})
    (let [rb (:resolved-bindings (registry/rich-type-of :mi-rb-child))]
      (is (contains? rb :x) "binding from the first parent survives")
      (is (contains? rb :y) "binding from the second parent survives"))))


(deftest mi-fn-def-drops-slot-bound-by-a-sibling-parent
  (testing "a slot left free by one MI parent but bound by another is NOT free in the child"
    ;; closer-fn-wins MI: parent-b's binding of :s applies to the
    ;; child, so :s must not survive as a free arg even though
    ;; parent-a still lists it. merge-mi-parent-infos subtracts the
    ;; union of every parent's :resolved-bindings keys from the merged
    ;; free-arg map.
    (registry/record-rich-types-raw!
      :mi-a-parent {:return :int :args {:s :int :a :int}})
    (registry/record-rich-types-raw!
      :mi-b-parent {:return :int :args {:b :text}
                    :resolved-bindings {:s {:type :int :value 1}}})
    (check/check-fn-def! {:name :mi-drop-child
                          :parents [:mi-a-parent :mi-b-parent]})
    (let [args (:args (registry/rich-type-of :mi-drop-child))]
      (is (not (contains? args :s))
          ":s — bound by mi-b-parent — does not re-leak as a free arg")
      (is (contains? args :a) ":a (unbound by every parent) stays free")
      (is (contains? args :b) ":b (unbound by every parent) stays free"))))


(deftest hof-slot-ref-free-args-split-call-site-vs-captured
  ;; Closure-capture (docs/CLOSURE_CAPTURE.md commits 2–4):
  ;; - call-site args of an HOF slot (declared in the slot's structural
  ;;   `[:fn {ARGS} _]` shape) are supplied per-invocation by the
  ;;   parent's impl and DO NOT lift.
  ;; - everything else in the wrapped ref's free args is CAPTURED and
  ;;   DOES lift onto the outer fn-def's surface.
  ;; - bare `:fn` primitive has no structural shape → call-site is
  ;;   empty → every free arg is captured.
  (registry/record-rich-types-raw!
    :hb-parent-bare {:return :any :args {:func :fn :coll :any}})
  (registry/record-rich-types-raw!
    :hb-parent-struct {:return :any
                       :args {:func [:fn {:item :int} :bool] :coll :any}})
  (registry/record-rich-types-raw!
    :hb-ref-cap-only {:return :bool :args {:r-free :int}})
  (registry/record-rich-types-raw!
    :hb-ref-with-callsite {:return :bool
                           :args {:item :int :r-free :int}})

  (testing "bare :fn slot — ref's free args are ALL captured and lift"
    (check/check-fn-def! {:name :hb-on-bare-fn-slot
                          :parent :hb-parent-bare
                          :args {:func :hb-ref-cap-only}})
    (let [args (:args (registry/rich-type-of :hb-on-bare-fn-slot))]
      (is (contains? args :r-free)
          "bare :fn has empty structural shape → all ref args captured")
      (is (contains? args :coll) "the unbound non-fn slot stays free")))

  (testing "structural [:fn {ARGS} _] slot — call-site args do NOT lift"
    (check/check-fn-def! {:name :hb-on-struct-fn-slot
                          :parent :hb-parent-struct
                          :args {:func :hb-ref-with-callsite}})
    (let [args (:args (registry/rich-type-of :hb-on-struct-fn-slot))]
      (is (not (contains? args :item))
          ":item is in slot's call-site shape → consumed by hof-wrap")
      (is (contains? args :r-free)
          ":r-free is NOT in slot's call-site shape → captured, lifts")))

  (testing "ref bound to a NON-fn slot lifts all its free args (contrast)"
    (check/check-fn-def! {:name :hb-on-coll-slot
                          :parent :hb-parent-bare
                          :args {:coll :hb-ref-cap-only}})
    (let [args (:args (registry/rich-type-of :hb-on-coll-slot))]
      (is (contains? args :r-free)
          "non-HOF slot — closure-capture doesn't apply, all args lift"))))


(deftest get-real-path-rejects-missing-record-field-typo
  ;; :get of a known record with a literal key that isn't a field, and
  ;; NO :default — a typo. get-return-rule should throw at
  ;; check-fn-def! time. This exercises the REAL bindings-info path
  ;; (not the rules_test shim): parent-arg fallback injects a :default
  ;; entry into bindings-info, so the rule must tell "bound" from
  ;; "free" to keep typo-detection alive.
  (testing ":get with a typo'd literal key and no :default is rejected"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"not found in record"
          (check/check-fn-def!
            {:name :typo-get :parent :get
             :args {:coll {:value {:a 1}}
                    :key {:value :nope}}})))))


;; ============================================================================
;; Secret taint propagation (T2)
;; ============================================================================

(defn- register-propagate-stub!
  "Canonical shape any T3 string-op will use: a slot declared as
   `[:secret :text]` so BOTH plain `:text` and `[:secret :text]` can
   flow in (the slot is secret-aware; plain values auto-promote on
   entry), plus a `:return-type-rule` that propagates the taint to
   the result iff any actual binding was already secret-marked."
  []
  (registry/record-rich-types! :propagate-stub
                               {:args {:s {:type [:secret :text]}}
                                :return-type :text
                                :return-type-rule (fn [bi default-ret]
                                                    (types-core/taint-with-secret-if-tainted
                                                      bi default-ret))}))


(deftest secret-tainted-input-bubbles-into-recorded-return
  (testing "an arg ref'd to a :secret-returning fn taints the fn-def's return"
    (registry/record-rich-types! :get-secret-stub
                                 {:args {} :return-type [:secret :text]})
    (register-propagate-stub!)

    (check/check-fn-def! {:name :tainted-via-ref
                          :parent :propagate-stub
                          :args {:s :get-secret-stub}})

    (testing "recorded return-type is :secret(:text) even though declared was :text"
      (is (= [:secret :text]
             (:return (registry/rich-type-of :tainted-via-ref)))))))


(deftest secret-untainted-input-leaves-return-plain
  (testing "no secret in inputs → static return verbatim, no auto-wrap"
    (registry/record-rich-types! :clean-text-stub
                                 {:args {} :return-type :text})
    (register-propagate-stub!)
    (check/check-fn-def! {:name :clean-via-ref
                          :parent :propagate-stub
                          :args {:s :clean-text-stub}})
    (is (= :text (:return (registry/rich-type-of :clean-via-ref))))))


(deftest enforce-declared-return-allows-secret-taint-over-plain-declaration
  ;; Direct test of `enforce-declared-return!` semantics — a fn-def
  ;; that PINS its declared return to plain `:text` MUST still type-check
  ;; when the rule-computed return is `[:secret :text]`. The marker is
  ;; propagation metadata, not a widening; without this exemption every
  ;; tainted fn would have to declare `[:secret …]` explicitly, breaking
  ;; the "declare base type, let propagation lift it" model.
  (registry/record-rich-types! :get-secret-stub
                               {:args {} :return-type [:secret :text]})
  (register-propagate-stub!)
  (check/check-fn-def! {:name :pinned-text-with-secret-input
                        :parent :propagate-stub
                        :return-type :text
                        :args {:s :get-secret-stub}})
  (is (= [:secret :text]
         (:return (registry/rich-type-of :pinned-text-with-secret-input)))))


(deftest secret-tainted-result-cannot-flow-into-plain-text-slot
  ;; The downstream check — once a fn-def's return is `:secret(:text)`,
  ;; passing IT as a binding to a slot typed plain `:text` must REJECT.
  ;; This is the structural enforcement that closes the "compose with
  ;; arbitrary string op, get secret in result" leak.
  (registry/record-rich-types! :get-secret-stub
                               {:args {} :return-type [:secret :text]})
  (registry/record-rich-types! :plain-text-sink
                               {:args {:s {:type :text}}
                                :return-type :int})
  (is (thrown-with-msg?
        clojure.lang.ExceptionInfo #"(?i)type-check failed"
        (check/check-fn-def! {:name :leak-attempt
                              :parent :plain-text-sink
                              :args {:s :get-secret-stub}}))))


(deftest secret-tainted-result-flows-into-secret-aware-slot
  ;; Inverse — a sink that DECLARES the slot as :secret(:text) accepts
  ;; a secret-returning ref.
  (registry/record-rich-types! :get-secret-stub
                               {:args {} :return-type [:secret :text]})
  (registry/record-rich-types! :secret-aware-sink
                               {:args {:token {:type [:secret :text]}}
                                :return-type :int})
  (is (some? (check/check-fn-def! {:name :auth-call
                                   :parent :secret-aware-sink
                                   :args {:token :get-secret-stub}}))))


(deftest plain-text-promotes-into-secret-aware-slot
  ;; Auto-promote on entry — a sink with a `[:secret :text]` slot
  ;; accepts a literal `:text` binding too, and the propagation rule
  ;; correctly leaves the return untainted (the binding was actually
  ;; plain; the slot's secret-typing only marks "this slot can hold
  ;; secrets, treat its contents as such").
  (register-propagate-stub!)
  (check/check-fn-def! {:name :plain-into-secret-slot
                        :parent :propagate-stub
                        :args {:s {:value "literal-text"}}})
  (is (= :text (:return (registry/rich-type-of :plain-into-secret-slot)))))


;; -----------------------------------------------------------------------------
;; Phase #170 — control-flow narrowing through `:if` / `:cond` direct
;; `:some?`/`:nil?` guards.

(defn- seed-phase-170-fixture!
  "Register direct registry entries (raw write — `record-rich-types!`
   would reject the `{:ref X}` shape on `:resolved-bindings`)."
  [pred-name pred-parent]
  (registry/record-rich-types-raw! :_nullable-text
                                   {:args {} :return [:union :null :text]})
  (registry/record-rich-types-raw! pred-name
                                   {:args {:value {:type [:union :null :text]}}
                                    :resolved-bindings {:value {:ref :_nullable-text}}
                                    :primary-parent pred-parent
                                    :return :bool})
  (registry/record-rich-types-raw! :_then-consumer
                                   {:args {} :return :text})
  (registry/record-rich-types-raw! :_else-consumer
                                   {:args {} :return :text}))


(deftest phase-170-if-some-builds-then-override
  (testing ":if :test (:some? :nullable) → :then sees :nullable narrowed to non-null"
    (seed-phase-170-fixture! :_is-some? :some?)
    (let [fds [{:name :_guarded
                :parent :if
                :args {:test :_is-some?
                       :then :_then-consumer
                       :else nil}}
               {:name :_then-consumer :args {} :return-type :text}]
          overrides (narrowing/build-ref-return-overrides fds)]
      (is (= {:_nullable-text :text}
             (get overrides :_then-consumer))
          ":then ref-target inherits non-null narrowing"))))


(deftest phase-170-if-nil-narrows-else
  (testing ":if :test (:nil? :nullable) → :else sees non-null narrowing"
    (seed-phase-170-fixture! :_is-nil? :nil?)
    (let [fds [{:name :_guarded-nil
                :parent :if
                :args {:test :_is-nil?
                       :then nil
                       :else :_else-consumer}}
               {:name :_else-consumer :args {} :return-type :text}]
          overrides (narrowing/build-ref-return-overrides fds)]
      (is (= {:_nullable-text :text}
             (get overrides :_else-consumer))
          ":else under `:nil?` test gets non-null narrowing"))))


(deftest phase-170-cond-result-sees-prior-not-taken-narrowings
  (testing ":cond clauses — result inherits narrowings from prior negated tests"
    (seed-phase-170-fixture! :_is-nil? :nil?)
    (registry/record-rich-types-raw! :_clause-result-1 {:args {} :return :text})
    (registry/record-rich-types-raw! :_else-result {:args {} :return :text})
    (let [fds [{:name :_cond-guarded
                :parent :cond
                :args {:clauses [:_is-nil? :_clause-result-1
                                 true :_else-result]}}
               {:name :_clause-result-1 :args {} :return-type :text}
               {:name :_else-result :args {} :return-type :text}]
          overrides (narrowing/build-ref-return-overrides fds)]
      (is (= :null (get-in overrides [:_clause-result-1 :_nullable-text]))
          "clause-1 result sees :_nullable-text as :null (test was truthy)")
      (is (= :text (get-in overrides [:_else-result :_nullable-text]))
          "else-result sees :_nullable-text non-null (prior :nil? was false)"))))


;; --- Phase #170 — `:is-a?` predicate narrowing -----------------------------
;;
;; `:is-a?` extension lets `:if`/`:cond` narrow a target's type to the
;; structural type for the predicate's `:type` tag inside the taken
;; branch. Mirrors the `:some?` / `:nil?` shape but the predicate
;; carries TWO slots (`:value` + `:type`).

(defn- seed-is-a-fixture!
  "Register the same `:_anyv` target the `:is-a?` predicates point at,
   plus the predicate itself with the right `:resolved-bindings` shape
   (`{:value {:ref :_anyv} :type {:value <tag>}}`)."
  [pred-name type-tag]
  (registry/record-rich-types-raw! :_anyv {:args {} :return :any})
  (registry/record-rich-types-raw!
    pred-name
    {:args {:value {:type :any} :type {:type :keyword}}
     :resolved-bindings {:value {:ref :_anyv}
                         :type {:type :keyword
                                :value type-tag
                                :value-present true}}
     :primary-parent :is-a?
     :return :bool}))


(deftest phase-170-if-is-a-sequence-narrows-then-to-list
  (testing ":if :test (:is-a? :v :sequence) → :then sees :_v as [:list :any]"
    (seed-is-a-fixture! :_is-seq? :sequence)
    (registry/record-rich-types-raw! :_then-list-consumer
                                     {:args {} :return :any})
    (let [fds [{:name :_guarded-seq
                :parent :if
                :args {:test :_is-seq?
                       :then :_then-list-consumer
                       :else nil}}
               {:name :_then-list-consumer :args {} :return-type :any}]
          overrides (narrowing/build-ref-return-overrides fds)]
      (is (= {:_anyv [:list :any]}
             (get overrides :_then-list-consumer))
          ":then ref-target sees :_anyv narrowed to [:list :any]"))))


(deftest phase-170-if-is-a-map-narrows-then-to-map
  (testing ":if :test (:is-a? :v :map) → :then sees :_v as [:map :any :any]"
    (seed-is-a-fixture! :_is-map? :map)
    (registry/record-rich-types-raw! :_then-map-consumer
                                     {:args {} :return :any})
    (let [fds [{:name :_guarded-map
                :parent :if
                :args {:test :_is-map?
                       :then :_then-map-consumer
                       :else nil}}
               {:name :_then-map-consumer :args {} :return-type :any}]
          overrides (narrowing/build-ref-return-overrides fds)]
      (is (= {:_anyv [:map :any :any]}
             (get overrides :_then-map-consumer))
          ":then ref-target sees :_anyv narrowed to [:map :any :any]"))))


(deftest phase-170-cond-multi-is-a-narrows-each-clause-result
  (testing ":cond over :is-a? clauses — each result sees its own taken-branch narrowing"
    (registry/record-rich-types-raw! :_anyv {:args {} :return :any})
    (registry/record-rich-types-raw!
      :_is-seq?
      {:args {:value {:type :any} :type {:type :keyword}}
       :resolved-bindings {:value {:ref :_anyv}
                           :type {:type :keyword :value :sequence :value-present true}}
       :primary-parent :is-a? :return :bool})
    (registry/record-rich-types-raw!
      :_is-map?
      {:args {:value {:type :any} :type {:type :keyword}}
       :resolved-bindings {:value {:ref :_anyv}
                           :type {:type :keyword :value :map :value-present true}}
       :primary-parent :is-a? :return :bool})
    (registry/record-rich-types-raw! :_list-result {:args {} :return :any})
    (registry/record-rich-types-raw! :_map-result  {:args {} :return :any})
    (registry/record-rich-types-raw! :_else-result {:args {} :return :any})
    (let [fds [{:name :_cond-is-a
                :parent :cond
                :args {:clauses [:_is-seq? :_list-result
                                 :_is-map? :_map-result
                                 true      :_else-result]}}
               {:name :_list-result :args {} :return-type :any}
               {:name :_map-result  :args {} :return-type :any}
               {:name :_else-result :args {} :return-type :any}]
          overrides (narrowing/build-ref-return-overrides fds)]
      (is (= [:list :any] (get-in overrides [:_list-result :_anyv]))
          "list-result sees :_anyv as [:list :any] (its own :is-a? :sequence was taken)")
      (is (= [:map :any :any] (get-in overrides [:_map-result :_anyv]))
          "map-result sees :_anyv as [:map :any :any] (its own :is-a? :map was taken)"))))


(deftest phase-170-is-a-narrows-then-for-each-tag
  (testing "every entry in is-a-tag->structural-type narrows :then branch correctly"
    ;; Sentinel against silent drift in `is-a-tag->structural-type`
    ;; — adding a tag without wiring (or removing one) immediately
    ;; surfaces here. Covers primitives + collection shapes that
    ;; weren't drilled in the :sequence / :map deftests above.
    (doseq [[tag expected-narrowed]
            {:text         :text
             :int          :int
             :numeric      :numeric
             :bool         :bool
             :keyword      :keyword
             :null         :null
             :uuid         :uuid
             :bytes        :bytes
             :timestamptz  :timestamptz
             :float        :float
             :vector       [:list :any]}]
      (let [pred-name (keyword (str "_is-" (name tag) "?"))
            then-name (keyword (str "_then-" (name tag) "-consumer"))]
        (seed-is-a-fixture! pred-name tag)
        (registry/record-rich-types-raw! then-name {:args {} :return :any})
        (let [fds [{:name :_guarded-tag
                    :parent :if
                    :args {:test pred-name
                           :then then-name
                           :else nil}}
                   {:name then-name :args {} :return-type :any}]
              overrides (narrowing/build-ref-return-overrides fds)]
          (is (= {:_anyv expected-narrowed}
                 (get overrides then-name))
              (str ":then narrowing for :is-a? tag " tag
                   " — expected " expected-narrowed)))))))


(deftest phase-170-if-is-a-not-taken-leaves-type-unchanged
  (testing ":else branch of :if (:is-a? :v :sequence) does NOT narrow :_anyv"
    ;; Rationale (check.clj narrowed-type-for-predicate): no useful
    ;; subtraction of a structural-type from `:any` without row-poly.
    ;; This guards against future "smart" narrowings that introduce
    ;; false positives in negative branches.
    (seed-is-a-fixture! :_is-seq?-neg :sequence)
    (registry/record-rich-types-raw! :_else-stays-any {:args {} :return :any})
    (let [fds [{:name :_guarded-not-seq
                :parent :if
                :args {:test :_is-seq?-neg
                       :then nil
                       :else :_else-stays-any}}
               {:name :_else-stays-any :args {} :return-type :any}]
          overrides (narrowing/build-ref-return-overrides fds)]
      (is (= {:_anyv :any}
             (get overrides :_else-stays-any))
          ":else under :is-a? :sequence keeps :_anyv as :any (no subtraction)"))))


(deftest phase-170-is-a-unknown-tag-skips-narrowing
  (testing ":is-a? with a :type not in is-a-tag->structural-type falls through to target-static"
    ;; Sentinel for map-churn — if someone removes a tag from the
    ;; lookup table, callers see :_anyv :: target-static (`:any`)
    ;; instead of crashing. Guards graceful fallback.
    (registry/record-rich-types-raw! :_anyv {:args {} :return :any})
    (registry/record-rich-types-raw!
      :_is-unknown?
      {:args {:value {:type :any} :type {:type :keyword}}
       :resolved-bindings {:value {:ref :_anyv}
                           :type {:type :keyword :value :totally-unknown-tag
                                  :value-present true}}
       :primary-parent :is-a? :return :bool})
    (registry/record-rich-types-raw! :_unknown-then {:args {} :return :any})
    (let [fds [{:name :_guarded-unknown
                :parent :if
                :args {:test :_is-unknown?
                       :then :_unknown-then
                       :else nil}}
               {:name :_unknown-then :args {} :return-type :any}]
          overrides (narrowing/build-ref-return-overrides fds)]
      (is (= {:_anyv :any}
             (get overrides :_unknown-then))
          "unknown tag → target-static fall-through, not crash"))))


;; -----------------------------------------------------------------------------
;; Signature fallback (`signature-return`) — declared polymorphic
;; signatures act as the structural rule when no hand rule exists.

(deftest signature-fallback-resolves-declared-vars
  (testing "[:list a] → [:union :null a] resolves from a literal coll"
    (check/check-fn-def! {:name :sig-head-use
                          :parent :sig-head
                          :args {:coll [1 2 3]}})
    (is (= #{:null :int}
           (set (types-core/union-members
                  (:return (registry/rich-type-of :sig-head-use)))))))
  (testing "a → [:list a] lifts the single arg's type"
    (check/check-fn-def! {:name :sig-wrap-use
                          :parent :sig-wrap
                          :args {:value "hi"}})
    (is (= [:list :text]
           (:return (registry/rich-type-of :sig-wrap-use))))))


(deftest signature-fallback-var-conflict-rejected-at-check
  (testing "same var bound to :int and :text across args — the
            sequential check-binding! unify is HM-strict, so the
            SECOND binding mismatches the already-bound var and the
            author gets a type error (the engine's union-join only
            serves the uncheckable re-fire path)"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :sig-pair-use
                                :parent :sig-pair
                                :args {:left 1 :right "two"}})))
    (testing "agreeing bindings resolve the var"
      (check/check-fn-def! {:name :sig-pair-ok
                            :parent :sig-pair
                            :args {:left 1 :right 2}})
      (is (= [:list :int]
             (:return (registry/rich-type-of :sig-pair-ok)))))))


(deftest signature-fallback-degrades-without-information
  (testing "free arg (no binding) leaves the declared return as-is"
    (check/check-fn-def! {:name :sig-head-free
                          :parent :sig-head
                          :args {}})
    ;; Nothing bound → subst empty → static (the subst-resolved
    ;; declared return) stands; the var itself never leaks as a
    ;; concrete narrowing.
    (is (some? (:return (registry/rich-type-of :sig-head-free))))))


(deftest fn-ref-slot-accepts-any-ref-and-rejects-a-literal
  (registry/record-rich-types! :fr-endpoint
                               {:args {:service :fn-ref} :return-type :jsonb})
  (registry/record-rich-types! :fr-some-listener
                               {:args {} :return-type [:fn {} :null]})
  (testing "a fn-ref — of any return type, even a callable-producer — is well-typed"
    (is (some? (check/check-fn-def! {:name :fr-ok
                                     :parent :fr-endpoint
                                     :args {:service :fr-some-listener}})))
    (is (some? (check/check-fn-def! {:name :fr-ok-map
                                     :parent :fr-endpoint
                                     :args {:service {:ref :fr-some-listener}}}))))
  (testing "a rename keeps the slot free for the caller"
    (is (some? (check/check-fn-def! {:name :fr-renamed
                                     :parent :fr-endpoint
                                     :args {:service {:as :target}}}))))
  (testing "a literal has no identity to pass"
    (try
      (check/check-fn-def! {:name :fr-bad
                            :parent :fr-endpoint
                            :args {:service {:value 42}}})
      (is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (is (= :types/fn-ref-slot-needs-ref (:type (ex-data e))))
        (is (= :service (:arg-name (ex-data e))))))))


(deftest uuid-literal-cannot-become-an-identity-slot-binding
  (registry/record-rich-types! :identity-endpoint
                               {:args {:service :fn-ref} :return-type :uuid})
  (try
    (check/check-fn-def! {:name :literal-identity :parent :identity-endpoint
                          :args {:service {:value (random-uuid)}}})
    (is false "A UUID value does not supply an identity edge")
    (catch clojure.lang.ExceptionInfo error
      (is (= :types/fn-ref-slot-needs-ref (:type (ex-data error)))))))


(deftest value-and-ref-mixture-cannot-bypass-type-override-checks
  (registry/record-rich-types! :mixed-secret-target
                               {:args {} :return-type [:secret :text]})
  (try
    (check/check-fn-def! {:name :mixed-identity :parent :const
                          :return-type :uuid
                          :args {:value {:value "secret" :ref :mixed-secret-target :type :fn-ref}}})
    (is false "A value binding does not select the identity branch")
    (catch clojure.lang.ExceptionInfo error
      (is (= :bindings/type-override-strips-marker (:type (ex-data error)))))))


(deftest the-checker-reads-a-flagged-list-binding-as-its-items
  ;; `{:append [items] :closed true}` (the form that closes a list) is a
  ;; vector to the checker — otherwise it read as a literal MAP against a
  ;; `:sequence` slot and every closed list failed the sweep.
  (let [fd {:name :r :parent :list
            :args {:items {:append [{:as :path} :method-map] :closed true}
                   :method {:type :text}}}
        viewed (check/checker-view fd)]
    (is (= [{:as :path} :method-map] (get-in viewed [:args :items])))
    (is (= {:type :text} (get-in viewed [:args :method])) "other bindings untouched")
    (is (= [1 2] (get-in (check/checker-view (assoc-in fd [:args :items] [1 2])) [:args :items]))
        "a bare vector is already the checker's view")))


(deftest typevar-unify-fallback-is-directional
  ;; `check-binding!` falls back to `unify` when `subtype?` fails and a
  ;; type variable is in play. `unify` is a SYMMETRIC relation with
  ;; subtype-aware leniency arms (`:int ↔ :numeric`, `T ↔ [:refine T
  ;; c]`, the union chain's `(or (subtype? a b) (subtype? b a))`), so
  ;; the one type variable let a WIDER concrete sibling field through
  ;; in the wrong direction. The fallback now re-runs `subtype?` on
  ;; the substituted sides — the variable is bound, the rest is
  ;; checked the way every var-free binding is.
  (registry/record-rich-types! :dir-rec-int-y
                               {:args {:rec {:type {:x :int :y 'a}}}
                                :return-type 'a})
  (registry/record-rich-types! :dir-rec-pos-y
                               {:args {:rec {:type {:n :positive-int :y 'a}}}
                                :return-type 'a})
  (registry/record-rich-types! :dir-rec-n-y
                               {:args {:rec {:type {:n :int :y 'a}}}
                                :return-type 'a})
  (registry/record-rich-types! :dir-hof
                               {:args {:f {:type [:fn {:item :int} 'b]}}
                                :return-type 'b})
  (registry/record-rich-types! :dir-numeric-x
                               {:args {} :return-type {:x :numeric :y :text}})
  (registry/record-rich-types! :dir-int-n
                               {:args {} :return-type {:n :int :y :text}})
  (registry/record-rich-types! :dir-nullable-n
                               {:args {} :return-type {:n [:union :null :int] :y :text}})
  (registry/record-rich-types! :dir-pos-to-text
                               {:args {:item :positive-int} :return-type :text})
  (registry/record-rich-types! :dir-int-y-ok
                               {:args {} :return-type {:x :int :y :text}})
  (testing "a wider sibling field (:numeric into :int) is rejected"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :dir-p1 :parent :dir-rec-int-y
                                :args {:rec :dir-numeric-x}}))))
  (testing "a refinement base (:int into :positive-int) is rejected"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :dir-p2 :parent :dir-rec-pos-y
                                :args {:rec :dir-int-n}}))))
  (testing "a nullable field into a non-null one is rejected"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :dir-p3 :parent :dir-rec-n-y
                                :args {:rec :dir-nullable-n}}))))
  (testing "a callback demanding a NARROWER arg than the slot feeds is rejected"
    ;; The slot feeds any :int; the callee only accepts :positive-int —
    ;; contravariant args, `fn-subtype?` refuses it once `b` is bound.
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"(?i)type-check failed"
          (check/check-fn-def! {:name :dir-p4 :parent :dir-hof
                                :args {:f :dir-pos-to-text}}))))
  (testing "the var still binds and the matching shape passes"
    (is (some? (check/check-fn-def! {:name :dir-ok :parent :dir-rec-int-y
                                     :args {:rec :dir-int-y-ok}})))
    (is (= :text (:return (registry/rich-type-of :dir-ok))))))


(deftest pinned-call-domain-accepts-narrower-jsonb-reference
  (let [domain {:sql :text :params [:list :jsonb] :limit :int}
        callable [:fn {:request domain} :text #{} #{:jvm-server}]]
    (doseq [[actual accepted?]
            [[{:sql :text :params [:list :int] :limit :int} true]
             [{:sql :text :params [:list :jsonb] :limit :int} true]
             [{:sql :text :params [:list :int] :limit :numeric} false]
             [{:sql :text :params [:list [:secret :int]] :limit :int} false]
             [{:sql :bool :params [:list :int] :limit :int} false]]
            reverse-bindings? [false true]]
      (registry/record-rich-types! :pinned-request {:args {} :return-type actual})
      (let [bindings [[:func {:as :query :type callable}] [:arg :pinned-request]]
            definition {:name :pinned-application :parent :call
                        :args (into (array-map) (if reverse-bindings? (reverse bindings) bindings))}]
        (if accepted?
          (do
            (is (some? (check/check-fn-def! definition)))
            (is (= :text (:return (registry/rich-type-of :pinned-application)))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Type-check failed"
                (check/check-fn-def! definition)))))))
  (testing "new jsonb compatibility does not relax callable inputs or execution"
    (let [domain {:params [:list :jsonb] :limit :numeric}
          expected [:fn {:request domain} :text #{} #{:browser-main}]]
      (registry/record-rich-types! :jsonb-callback-consumer
                                   {:args {:func {:type expected}} :return-type :text})
      (doseq [[actual-domain execution accepted?]
              [[domain #{:browser-main} true]
               [{:params [:list :int] :limit :int} #{:browser-main} false]
               [domain :unknown false]]]
        ;; This synthetic callable needs exact evidence, not native-capability
        ;; derivation for an unregistered primitive implementation.
        (registry/record-rich-types-raw! :jsonb-callback
                                         {:args {:request actual-domain} :return :text
                                          :effects #{} :execution execution})
        (is (= execution (:execution (registry/rich-type-of :jsonb-callback))))
        (let [definition {:name :checked-jsonb-callback :parent :jsonb-callback-consumer
                          :args {:func :jsonb-callback}}]
          (if accepted?
            (is (some? (check/check-fn-def! definition)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Type-check failed"
                  (check/check-fn-def! definition)))))))))


(deftest jsonb-collection-check-uses-the-representable-alternatives
  (let [source #'check/jsonb-binding-target]
    (is (= [:union :null [:list :text]]
           (source [:union :null [:list [:union :text [:set :text]]]] :jsonb)))
    (is (nil? (source [:set :text] :jsonb)))
    (is (nil? (source [:list [:set :text]] :jsonb)))
    (is (nil? (source [:list [:union :text [:set :text]]] [:list :any])))))


(deftest zipmap-string-keys-keep-their-type-through-literal-wrapping
  (doseq [[keys-form vals-form]
          [[["up" "down"] ["before" "after"]]
           [[{:value "up" :literal? false} {:value "down" :literal? false}]
            [{:value "before" :literal? false} {:value "after" :literal? false}]]]]
    (check/check-fn-def! {:name :string-key-map :parent :zipmap
                          :args {:keys keys-form :vals vals-form}})
    (is (= [:map :text :text] (:return (registry/rich-type-of :string-key-map))))
    (check/check-fn-def! {:name :dynamic-key :parent :const
                          :args {:value {:as :key :type :text}}})
    (check/check-fn-def! {:name :string-key-read :parent :get :return-type :text
                          :args {:coll :string-key-map :key :dynamic-key :default ""}})
    (is (= :text (:return (registry/rich-type-of :string-key-read)))))
  (testing "keyword literals remain an exact record"
    (check/check-fn-def! {:name :keyword-key-map :parent :zipmap
                          :args {:keys [{:value :up} {:value :down}]
                                 :vals ["before" 2]}})
    (is (= {:up :text :down :int}
           (:return (registry/rich-type-of :keyword-key-map))))))


(deftest inherited-callable-slot-informs-polymorphic-return-rules
  (let [signature [:fn {:input :int} [:secret :text] #{:db}]
        canonical-signature [:fn {:input :int} [:secret :text] #{:db} :unknown]]
    (registry/record-rich-types! :configured-body
                                 {:args {:input :int :config :text}
                                  :lambda-params [:input]
                                  :return-type [:secret :text] :effects #{:db}})
    (check/check-fn-def! {:name :callable-constant :parent :const
                          :args {:value {:type signature}}
                          :return-type signature})
    (check/check-fn-def! {:name :configured-constructor :parent :callable-constant
                          :args {:value :configured-body}})
    (let [result (:return (registry/rich-type-of :configured-constructor))]
      (is (= [:secret canonical-signature] result)
          "Returning the callable does not substitute its future evaluated result")
      (is (= canonical-signature (check/assemble-fn-type :configured-constructor)))
      (is (not (types-core/subtype? result signature)))
      (is (thrown? clojure.lang.ExceptionInfo
            (check/check-fn-def! {:name :declassified-constructor :parent :const
                                  :args {:value {:ref :configured-constructor
                                                 :type (assoc signature 2 :text)}}}))
          "A marked callable cannot claim a public invocation result"))))


(deftest stored-own-bindings-keep-parent-context-out-of-reference-rules
  (let [validated [:refine :text [:matches "^validated$"]]]
    ;; The checked source's return is narrower than the generic get rule.
    ;; A coll on an unrelated parent must not replace that checked result.
    (registry/record-rich-types-raw!
      :validated-field
      {:args {:coll [:map :keyword :any]} :return validated :primary-parent :get
       :resolved-bindings {:key {:type :keyword :value :field :value-present true}}})
    (registry/record-rich-types-raw!
      :unrelated-parent-context
      {:args {:value 'a} :return :any :primary-parent :const
       :resolved-bindings {:coll {:type [:map :keyword :text] :value nil}}})
    (check/check-fn-def! {:name :isolated-own-binding :parent :unrelated-parent-context
                          :args {:value :validated-field}})
    (is (= validated
           (get-in (registry/rich-type-of :isolated-own-binding)
                   [:resolved-bindings :value :type])))
    (check/check-fn-def! {:name :own-context-binding :parent :unrelated-parent-context
                          :args {:value :validated-field :coll {:type [:map :keyword :int]}}})
    (is (= (types-core/make-union [:int :null])
           (get-in (registry/rich-type-of :own-context-binding)
                   [:resolved-bindings :value :type]))
        "Direct own capture still narrows a reference through the original own-context pass")))


(deftest assoc-fn-keeps-map-keys-independent-of-callback-inputs
  (let [module (#'loader/read-resource-edn-with-meta "packages/core/collections/fns.edn")
        declaration (first (filter #(= :assoc-fn (:name %)) (:fns module)))
        assoc-fn (compiler/interface (assoc declaration :namespace (:namespace module)))]
    (check/check-fn-def! assoc-fn)
    (check/check-fn-def! {:name :record-callback :parent :get
                          :args {:coll {:as :input :type {:label :text}}
                                 :key {:value :label} :default ""}})
    (check/check-fn-def! {:name :typed-callable-field :parent :assoc-fn
                          :args {:value {:as :value :type [:fn {:input {:label :text}} :text]}}})
    (check/check-fn-def! {:name :retained-record-callback :parent :typed-callable-field
                          :args {:map {:value {:existing "kept"}} :key {:value :callback}
                                 :value {:ref :record-callback}}})
    (let [result (:return (registry/rich-type-of :retained-record-callback))]
      (is (= :text (:existing result)))
      (is (= {:input {:label :text}} (types-core/fn-args (:callback result)))))))
