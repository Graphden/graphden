(ns ^:serial graphden.types.union-canonicalization-test
  "Canonical union order, absorption and bounded per-member preprocessing."
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]))


(deftest mutually-subtyping-aliases-retain-the-first-canonical-member
  (binding [types/*type-aliases-override* (atom {})
            types/*alias-view* nil]
    (types/register-type-alias! :union-a [:list :int])
    (types/register-type-alias! :union-z [:list :int])
    (is (types/subtype? :union-a :union-z))
    (is (types/subtype? :union-z :union-a))
    (is (= :union-a (types/make-union [:union-z :union-a])))
    (is (= :union-a (types/make-union [:union-a :union-z :union-a])))))


(deftest equal-printed-keys-retain-input-order
  ;; Distinct keyword identities can print alike. A stable sort must preserve
  ;; their original order, which also chooses the mutually-subtype survivor.
  (let [bare (keyword "union-scope/value")
        qualified (keyword "union-scope" "value")
        unqualified (keyword nil "union-scope/value")]
    (is (= bare qualified))
    (is (not= qualified unqualified))
    (is (= (pr-str qualified) (pr-str unqualified)))
    (binding [types/*type-aliases-override* (atom {})
              types/*alias-view* nil]
      (types/register-type-alias! qualified :int)
      (types/register-type-alias! unqualified :int)
      (is (= qualified (types/make-union [qualified unqualified])))
      (is (= unqualified (types/make-union [unqualified qualified]))))))


(deftest nested-execution-variables-remain-separate-union-arms
  (let [callback (fn [execution] {:handler [:fn {} :int #{} execution]})
        e (callback [:execution-var 'E])
        f (callback [:execution-var 'F])
        concrete (callback #{:browser-main})
        result (types/make-union [e concrete f])]
    (is (= #{e f concrete} (set (types/union-members result))))
    (is (= 3 (count (types/union-members result))))
    (is (= result (types/make-union [f concrete e e])))
    (testing "a regular subtype is still absorbed beside protected arms"
      (is (= (types/make-union [e :numeric 'a])
             (types/make-union [e :int :numeric 'a]))))
    (testing "execution constraints do not leak between calls"
      (is (= [:union :int :text] (types/make-union [:text :int]))))))


(deftest union-preprocessing-is-linear-in-distinct-members
  (let [members [:text :uuid :bool :int :text]
        printed (atom 0) inspected (atom 0)
        printer pr-str inspect types/has-execution-vars?
        result (with-redefs [clojure.core/pr-str (fn [& values]
                                                   (swap! printed inc)
                                                   (apply printer values))
                             types/has-execution-vars? (fn [value]
                                                         (swap! inspected inc)
                                                         (inspect value))]
                 (types/make-union members))]
    (is (= [:union :bool :int :text :uuid] result))
    (is (<= @printed 4) "Sort keys are printed at most once per distinct member")
    (is (= 4 @inspected) "Execution-variable walks do not repeat for sibling pairs")))


(deftest snapshot-unions-follow-alias-and-marker-changes
  (let [members [:alias :numeric]
        calls (atom 0)
        subtype? types/subtype?
        check (fn [a b] (swap! calls inc) (subtype? a b))]
    (binding [types/*type-aliases-override* (atom {:alias :int})
              shapes/*marker-registry-override* (atom {})]
      (with-redefs [types/subtype? check]
        (types/call-with-union-cache
          (fn []
            (is (= :numeric (types/make-union members)))
            (reset! calls 0)
            (is (= :numeric (types/make-union members)))
            (is (zero? @calls))
            (binding [types/*type-aliases-override* (atom @types/*type-aliases-override*)
                      shapes/*marker-registry-override* (atom (shapes/markers-snapshot))]
              (types/call-with-union-cache #(is (= :numeric (types/make-union members))))
              (is (zero? @calls)))
            (binding [shapes/*marker-registry-override* (atom {:private {}})]
              (is (= :numeric (types/make-union members)))
              (is (pos? @calls)))
            (swap! types/*type-aliases-override* assoc :alias :text)
            (is (= [:union :alias :numeric] (types/make-union members))))))
      (types/call-with-union-cache
        #(is (= [:union :alias :numeric] (types/make-union members)))))))


(deftest nested-unions-respect-the-comparison-budget
  (binding [types/*type-aliases-override* (atom {:alias :int})
            shapes/*marker-registry-override* (atom {})]
    (types/call-with-union-cache
      (fn []
        (let [members [:alias :numeric]]
          (binding [types/*type-compare-depth* 1]
            (is (= :numeric (types/make-union members)))
            (binding [types/*type-aliases-override* (atom {:alias :text})]
              (is (= [:union :alias :numeric] (types/make-union members)))))
          (binding [types/*type-compare-depth* 513]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"recursion limit exceeded"
                  (types/make-union members)))))))))


(deftest compound-expansion-cache-preserves-identity-and-snapshot-boundaries
  (let [members [:union :alias :numeric]
        row (array-map :left members :right :text)
        reordered (array-map :right :text :left members)]
    (binding [types/*type-aliases-override* (atom {:alias :int})
              shapes/*marker-registry-override* (atom {})]
      (types/call-with-union-cache
        (fn []
          (let [expanded (types/resolve-alias row)]
            (is (= {:left :numeric :right :text} expanded))
            (is (identical? expanded (types/resolve-alias row)))
            (is (= [:right :left] (vec (keys (types/resolve-alias reordered)))))
            (binding [shapes/*marker-registry-override* (atom {:private {}})]
              (is (not (identical? expanded (types/resolve-alias row)))))
            (binding [types/*type-compare-depth* 513]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"recursion limit exceeded"
                    (types/resolve-alias row))))
            (swap! types/*type-aliases-override* assoc :alias :text)
            (is (= [:union :numeric :text] (:left (types/resolve-alias row))))))))))


(deftest union-cache-retains-field-order-and-symbol-metadata
  (binding [types/*type-aliases-override* (atom {:alias :int})
            shapes/*marker-registry-override* (atom {})]
    (types/call-with-union-cache
      (fn []
        (let [nullable #(types/make-union [:null %])
              row (array-map :left :text :right :int)
              reversed (array-map :right :int :left :text)
              variable (with-meta 'a {:line 42})]
          (is (identical? (nullable row) (nullable (into (array-map) row))))
          (is (= [:right :left] (vec (keys (some #(when (map? %) %) (nullable reversed))))))
          (is (identical? (nullable '[:map a :any]) (nullable [:map (symbol "a") :any])))
          (is (= {:line 42} (meta (second (some #(when (vector? %) %) (nullable [:map variable :any]))))))
          (let [cached (nullable row)]
            (binding [types/*alias-view* {:alias :text}]
              (is (not (identical? cached (nullable row)))))
            (is (identical? cached (nullable row)))))))))
