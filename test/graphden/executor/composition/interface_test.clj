(ns graphden.executor.composition.interface-test
  "Dependency analysis and identifier validation for the composition compiler."
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.composition.deps :as deps]
    [graphden.executor.composition.parsing :as parsing]
    [graphden.packages.records :as records]
    [graphden.packages.records.parse :as record-parse]))


(deftest extract-dependencies-test
  (testing "extracts dependencies from fn-def args"
    (let [fn-def {:name :my-fn
                  :parent :base
                  :args {:a :other-fn   ; fn ref
                         :b :third-fn   ; fn ref
                         :c 42}}        ; literal (ignored)
          fn-names #{:other-fn :third-fn}
          deps (#'deps/extract-dependencies fn-def fn-names (constantly false))]
      (is (= #{:other-fn :third-fn} deps))))

  (testing "ignores refs to fns not in the set"
    (let [fn-def {:name :my-fn
                  :parent :base
                  :args {:a :external-fn}}  ; not in fn-names set
          fn-names #{:other-fn}
          deps (#'deps/extract-dependencies fn-def fn-names (constantly false))]
      (is (empty? deps))))

  (testing "handles empty args"
    (let [fn-def {:name :my-fn :parent :base}
          deps (#'deps/extract-dependencies fn-def #{} (constantly false))]
      (is (empty? deps)))))


;; === build-dependency-graph test ===

(deftest build-dependency-graph-test
  (testing "builds correct dependency graph"
    (let [fn-defs [{:name :a :parent :base :args {:x :b}}
                   {:name :b :parent :base :args {:x :c}}
                   {:name :c :parent :base}]
          index (record-parse/name->id-index {} fn-defs)
          graph (#'deps/build-dependency-graph fn-defs (constantly false) index)
          [a b c] (map #(records/fn-id nil %) [:a :b :c])]
      (is (= {a #{b} b #{c} c #{}} graph))))

  (testing "same-named dependencies retain their namespace identities"
    (let [fn-defs [{:name :use :namespace "a" :parent :base :args {:x :helper}}
                   {:name :helper :namespace "a" :parent :base :args {:x :b/helper}}
                   {:name :helper :namespace "b" :parent :base}]
          index (record-parse/name->id-index {} fn-defs)
          graph (#'deps/build-dependency-graph fn-defs (constantly false) index)
          use-a (records/fn-id "a" :use)
          helper-a (records/fn-id "a" :helper)
          helper-b (records/fn-id "b" :helper)]
      (is (= {use-a #{helper-a} helper-a #{helper-b} helper-b #{}} graph)))))


(deftest valid-identifier-edge-cases-test
  (testing "returns falsy for empty string"
    (is (not (parsing/valid-identifier? ""))))

  (testing "returns falsy for string with whitespace"
    (is (not (parsing/valid-identifier? "hello world"))))

  (testing "returns falsy for non-string input"
    (is (not (parsing/valid-identifier? nil)))
    (is (not (parsing/valid-identifier? 123))))

  (testing "returns truthy for valid identifiers"
    (is (parsing/valid-identifier? "hello"))
    (is (parsing/valid-identifier? "my-fn"))
    (is (parsing/valid-identifier? "_private"))
    (is (parsing/valid-identifier? "fn123"))))


(deftest extract-dependencies-with-parent-dep-test
  (testing "extracts parent as dependency when parent is in fn-names set"
    (let [fn-def {:name :child-fn
                  :parent :parent-fn  ; parent is another fn-def
                  :args {:a 1}}
          fn-names #{:parent-fn :child-fn}
          deps (#'deps/extract-dependencies fn-def fn-names (constantly false))]
      (is (contains? deps :parent-fn)))))


;; `unresolved-arg-error-test` removed — binding a non-existent slot
;; name silently no-ops in the new model (sync doesn't track which
;; slot names a fn defines vs. which are caller free args).


;; `parse-fn-ref` and `topological-sort` live in `composition.parsing` and
;; `composition.deps`; their edge cases are pinned by `core-test` and
;; `deps-test`. This file used to carry a second copy of each under the same
;; deftest name — the cases those copies had and the originals did not were
;; merged there by the audit.
