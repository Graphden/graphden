(ns ^:serial graphden.packages.app.value-repr-test
  "Typed value representations in the execute-result body — the
   `:_value-repr-registry` dispatch (`app/reprs`), the component-
   preview clause, and the safety properties: repr purity enforcement
   and hiccup sanitization. Runs `:_er-body` over the real
   synced graph (golden clone)."
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.type-check :as type-check]
    [graphden.crud.value-form :as vform]
    [graphden.crud.value-repr :as vrepr]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.exec-harness :as harness]
    [graphden.types.check :as check]
    [graphden.types.check.provenance :as provenance]
    [graphden.types.core :as types]))


;; The component preview's srcdoc links the components stylesheet by its
;; hash-busted URL (`:_graphden-components-css-url` → the baked frontend
;; hash), so this namespace now renders through `:build-hashes` like the
;; page tests do — and states that precondition itself.
(use-fixtures :once
  setup/ensure-build-hashes-fixture
  (harness/exec-fixture (str (ns-name *ns*))))


(defn- in-tree?
  [form x]
  (boolean (some #(= x %) (tree-seq coll? seq form))))


(defn- tree-string-containing
  [form s]
  (some #(and (string? %) (str/includes? % s))
        (tree-seq coll? seq form)))


(defn- succeeded-body
  ([result] (succeeded-body result nil))
  ([result fn-id]
   (harness/execute-stock "_er-body"
                          {:exec (cond-> {:status "succeeded" :result result}
                                   fn-id (assoc :fn-id (str fn-id)))})))


(deftest numeric-list-sparkline-test
  (testing "a numeric list renders the sparkline repr (runtime-shape fallback dispatch)"
    (let [f (succeeded-body [3 1 4 1 5 9 2 6])]
      (is (in-tree? f "repr-sparkline-wrap"))
      (is (in-tree? f "polyline") "sanitized output carries string tags")
      (is (tree-string-containing f "8 values"))))

  (testing "floats count as numeric"
    (is (in-tree? (succeeded-body [1.5 2.25 0.5]) "repr-sparkline-wrap")))

  (testing "a mixed list keeps the plain list pane"
    (let [f (succeeded-body [1 "two" 3])]
      (is (not (in-tree? f "repr-sparkline-wrap")))
      (is (in-tree? f "execute-result-list"))))

  (testing "a scalar keeps the scalar pane"
    (let [f (succeeded-body 42)]
      (is (not (in-tree? f "repr-sparkline-wrap")))
      (is (in-tree? f "execute-result-scalar")))))


(deftest component-preview-test
  (harness/sync! [{:name :vr-comp
                   :parent :const
                   :return-type :hiccup-node
                   :args {:value ["div" {"class" "c"} "hello-comp"]}}
                  {:name :vr-scalar
                   :parent :const
                   :return-type :int
                   :args {:value 42}}])
  (testing "the declared return type is recorded and readable"
    (let [rt (harness/execute-stock "fn-return-type"
                                    {:fn-id (str (harness/fn-id "vr-comp"))})]
      (is (some? rt) (str "fn-return-type for vr-comp: " (pr-str rt)))))
  (testing "a declared :hiccup-node return renders the sandboxed component preview"
    (let [f (succeeded-body ["div" {"class" "c"} "hello-comp"]
                            (harness/fn-id "vr-comp"))
          attrs (first (filter #(and (map? %) (contains? % :srcdoc))
                               (tree-seq coll? seq f)))]
      (is (in-tree? f :iframe))
      (is (in-tree? f "Component preview"))
      (is (some? attrs) "iframe attrs carry the rendered markup as srcdoc")
      (is (str/includes? (str (:srcdoc attrs)) "hello-comp"))
      (is (= "" (:sandbox attrs))
          "component preview is fully sandboxed — no scripts, no same-origin")))

  (testing "without the fn-id the same value renders as a plain list"
    (let [f (succeeded-body ["div" {"class" "c"} "hello-comp"])]
      (is (not (in-tree? f :iframe)))))

  (testing "a scalar-returning fn never lands in an iframe (union-membership trap)"
    (let [f (succeeded-body 42 (harness/fn-id "vr-scalar"))]
      (is (not (in-tree? f :iframe)))
      (is (in-tree? f "execute-result-scalar")))))


(defn- with-repr-target
  "Override only the selected registry row. Keep renderer execution, effect
   checks and sanitization real without rewriting a shipped function."
  [target run]
  (let [read-pairs vform/registry-pairs]
    (with-redefs [vform/registry-pairs
                  (fn
                    ([ctx] (read-pairs ctx))
                    ([ctx registry-name]
                     (if (= vrepr/registry-fn-name registry-name)
                       [[:any target]]
                       (read-pairs ctx registry-name))))]
      (run))))


(deftest repr-safety-test
  (let [installed? (:stock-source harness/*context*)
        effectful (if installed? "current-time-ms" "_vr-effectful-repr")
        identity-target (if installed? "const" "_vr-identity-repr")]
    (if installed?
      (is (= :effectful-presentation
             (try (vform/execute-presentation harness/*context* effectful {})
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
      (harness/sync! [{:name :_vr-effectful-repr
                       :parent :coalesce
                       :args {:value {:parent :env
                                      :args {:name {:value "GRAPHDEN_VR_TEST_UNSET"}}}
                              :default {:as :value}}}
                      {:name :_vr-identity-repr
                       :parent :coalesce
                       :args {:default {:value "n/a"}}}]))
    (testing "an effectful repr target is refused (runtime effect gate)"
      (let [f (with-repr-target effectful #(succeeded-body [1 2 3]))]
        (is (not (tree-string-containing f "execute-result-repr")))
        (is (in-tree? f "execute-result-list") "falls back to the shape pane")))
    (testing "hostile attrs are stripped, content survives"
      (let [f (with-repr-target identity-target
                #(succeeded-body ["div" {"hx-get" "/api/secret" "onclick" "alert(1)" "class" "ok"}
                                  "evil-content"]))]
        (is (tree-string-containing f "execute-result-repr") "repr pane fired")
        (is (in-tree? f "evil-content"))
        (is (not (in-tree? f "hx-get")))
        (is (not (in-tree? f "onclick")))))
    (testing "a script-rooted repr sanitizes to nothing and falls through"
      (let [f (with-repr-target identity-target #(succeeded-body ["script" {} "alert(1)"]))]
        (is (not (tree-string-containing f "execute-result-repr")))
        (is (in-tree? f "execute-result-list"))))))


(deftest render-value-repr-direct-test
  (testing "the base-fn itself: numeric list -> sanitized sparkline hiccup"
    (let [h (harness/execute-stock "render-value-repr"
                                   {:value [1 2 3] :fn-id nil})]
      (is (vector? h))
      (is (in-tree? h "polyline"))))

  (testing "nil / unrepresentable values -> nil"
    (is (nil? (harness/execute-stock "render-value-repr"
                                     {:value nil :fn-id nil})))
    (is (nil? (harness/execute-stock "render-value-repr"
                                     {:value "plain" :fn-id nil})))))


(deftest tabulate-records-projection-test
  (let [run #(harness/execute-stock "tabulate-records"
                                    {:records %1 :columns %2})
        id #uuid "123e4567-e89b-12d3-a456-426614174000"]
    (is (= [["a" "1" "true" "word" (str id) "" "{\"deep\":true}" "[1,2]" ""]
            ["b" "2.5" "false" "other" "" "" "" "" ""]]
           (run [{:s "a" :n 1 :b true :k :ns/word :id id :nil nil
                  :m {:deep true} :xs [1 2]}
                 {:s "b" :n 2.5 :b false :k :other}]
                [:s :n :b :k :id :nil :m :xs :missing])))
    (is (= [["2" "1" "2"] ["4" "3" "4"]]
           (run [{:a 1 :b 2} {:a 3 :b 4}] [:b :a :b])))
    (is (vector? (run [] [:a])))
    (is (every? vector? (run [{:a 1} {:a 2}] [:a])))
    (is (= [] (run [] [:a])))
    (is (= [[] []] (run [{:a 1} {:a 2}] [])))))


(deftest record-list-table-repr-test
  (testing "a list of keyword-keyed records renders as a table"
    (let [v [{:name "a" :n 1 :extra {:deep true}}
             {:name "b" :n 2 :extra nil}]
          f (succeeded-body v)]
      (is (tree-string-containing f "repr-record-table")
          (str "DIAG dt=" (pr-str (vrepr/runtime-repr-type v))
               " pairs=" (pr-str (vform/registry-pairs
                                   harness/*context* "_value-repr-registry"))
               " direct=" (pr-str (try (harness/execute-stock "render-value-repr"
                                                              {:value v :fn-id nil})
                                       (catch Exception e (ex-message e))))))
      (is (in-tree? f "th") "header cells present")
      (is (in-tree? f "name") "column from record keys")
      (is (in-tree? f "a") "simple cell as text")
      (is (some #(and (string? %) (str/includes? % "deep"))
                (tree-seq coll? seq f))
          "complex cell falls back to JSON text")
      (is (tree-string-containing f "2 rows"))))

  (testing "records with disagreeing shapes keep the plain list pane"
    (let [f (succeeded-body [{:a 1} "not-a-record" {:b 2}])]
      (is (not (tree-string-containing f "repr-record-table")))
      (is (in-tree? f "execute-result-list"))))

  (testing "a single record (not a list) keeps the record pane"
    (let [f (succeeded-body {:a 1 :b "x"})]
      (is (not (tree-string-containing f "repr-record-table")))
      (is (in-tree? f "execute-result-record"))))

  (testing "numeric lists still sparkline (registry rows are disjoint)"
    (is (in-tree? (succeeded-body [1 2 3]) "repr-sparkline-wrap"))))


(deftest asset-tag-repr-test
  ;; The golden bootstrap seeds rich-types WITHOUT the fn-def sweep,
  ;; so the shipped `:wrap-script` return declaration is not recorded
  ;; in a fresh clone and the harness checker cannot re-derive it for
  ;; descendants (platform composed ancestors carry no recorded free
  ;; args here). The children below therefore declare their return
  ;; types explicitly — same pattern as `component-preview-test`'s
  ;; `:vr-comp`. The PRODUCTION inheritance path (boot sweep records
  ;; `:wrap-script`'s declared return; editor-created descendants
  ;; inherit the computed form) is covered end-to-end by the tour
  ;; e2e's lesson-15 Run step, whose check requires this repr.
  (harness/sync! [{:name :vr-script
                   :parent :wrap-custom-script
                   :return-type :script-tag
                   :args {:body {:value "document.title = 'Graphden';"}}}
                  {:name :vr-style
                   :parent :wrap-custom-style
                   :return-type :style-tag
                   :args {:body {:value ".x { color: red; }"}}}
                  {:name :vr-src-script
                   :parent :const
                   :return-type :script-tag
                   :args {:value ["script" {"src" "/assets/x.js"}]}}])

  (testing "the narrowed return types hold the intended subtype shape"
    (let [script (types/resolve-alias :script-tag)
          style  (types/resolve-alias :style-tag)
          hic    (types/resolve-alias :hiccup-node)]
      (is (types/subtype? script hic) "script-tag ⊆ hiccup-node — binds in :scripts slots")
      (is (not (types/subtype? hic script)) "hiccup-node ⊄ script-tag — components never dispatch here")
      (is (not (types/subtype? script style)) "distinct elem-constraints discriminate")
      (is (not (types/subtype? style script)))))

  (testing "running a wrap-custom-script child shows the source repr, not a blank iframe"
    (let [result (if (:stock-source harness/*context*)
                   (harness/execute-stock "wrap-custom-script" {:content "document.title = 'Graphden';"})
                   (exec/execute-by-name harness/*context* "vr-script" {}))
          f (succeeded-body result (harness/fn-id "vr-script"))]
      (is (= "document.title = 'Graphden';" (last result)) "sanity: the composition builds the tag")
      (is (tree-string-containing f "repr-source-wrap"))
      (is (tree-string-containing f "‹script› tag"))
      (is (tree-string-containing f "document.title = 'Graphden';"))
      (is (not (in-tree? f :iframe)))
      (is (not (in-tree? f "Component preview")))))

  (testing "the wire form (string tag, post JSON/JSONB round-trip) renders identically"
    (let [f (succeeded-body ["script" {} "document.title = 'Graphden';"]
                            (harness/fn-id "vr-script"))]
      (is (tree-string-containing f "‹script› tag"))
      (is (tree-string-containing f "document.title = 'Graphden';"))))

  (testing "a style tag captions as ‹style›"
    (let [f (succeeded-body (if (:stock-source harness/*context*)
                              (harness/execute-stock "wrap-custom-style" {:content ".x { color: red; }"})
                              (exec/execute-by-name harness/*context* "vr-style" {}))
                            (harness/fn-id "vr-style"))]
      (is (tree-string-containing f "‹style› tag"))
      (is (tree-string-containing f ".x { color: red; }"))))

  (testing "a body-less bundle-loading tag falls back to its src"
    (let [f (succeeded-body ["script" {:src "/assets/x.js"}]
                            (harness/fn-id "vr-src-script"))]
      (is (tree-string-containing f "‹script› tag"))
      (is (tree-string-containing f "src: /assets/x.js"))))

  (testing "a plain :hiccup-node component still component-previews (no regression)"
    (harness/sync! [{:name :vr-plain-comp
                     :parent :const
                     :return-type :hiccup-node
                     :args {:value ["div" {"class" "c"} "still-a-component"]}}])
    (let [f (succeeded-body ["div" {"class" "c"} "still-a-component"]
                            (harness/fn-id "vr-plain-comp"))]
      (is (in-tree? f :iframe))
      (is (in-tree? f "Component preview")))))


(deftest source-text-repr-test
  ;; As in asset-tag-repr-test, declare the return explicitly.
  (harness/sync! [{:name :vr-js-const
                   :parent :const
                   :return-type :js-source
                   :args {:value "console.log(1);\nconsole.log(2);"}}])
  (testing "a declared :js-source return renders the formatted source repr"
    (let [f (succeeded-body "console.log(1);\nconsole.log(2);"
                            (harness/fn-id "vr-js-const"))]
      (is (tree-string-containing f "repr-source-wrap"))
      (is (tree-string-containing f "console.log(1);\nconsole.log(2);"))
      (is (not (in-tree? f "execute-result-scalar")))))
  (testing "an untyped plain string keeps the scalar pane (no runtime-shape overreach)"
    (let [f (succeeded-body "just a string")]
      (is (not (tree-string-containing f "repr-source-wrap")))
      (is (in-tree? f "execute-result-scalar")))))


(defn- attach-literal-reprs
  [elements graph]
  (harness/execute-stock
    "_layout-literal-reprs-apply"
    (if (:stock-source harness/*context*)
      (let [model {:elements elements :graph (merge {:args [] :fn-slots [] :list-items []} graph)}]
        {:elements elements :test {:a {:elements elements}}
         :else {:elements elements :value {:coll {:coll model}}}})
      {:elements elements :graph graph})))


(deftest compact-literal-representations
  (let [color-id (harness/fn-id "color")
        color-row (sp/read-entity harness/*storage* :fn color-id)
        type-rows (vals (type-check/chain-fns-by-id harness/*storage* color-row))
        parent-id (random-uuid)
        child-id (random-uuid)
        slot-id (random-uuid)
        view-id (random-uuid)
        unrelated-id (random-uuid)
        unrelated-slot-id (random-uuid)
        graph {:fns (into (vec type-rows)
                          [{:id parent-id :name "typed-parent"}
                           {:id child-id :parent-ids [parent-id]}
                           {:id unrelated-id :name "color"}])
               :slots [{:id slot-id}
                       {:id view-id :source-slot-id slot-id}
                       {:id unrelated-slot-id :type-fn-id unrelated-id}]
               :bindings [{:fn-id parent-id :slot-id slot-id
                           :type-override-fn-id color-id}]}
        node (fn [v]
               {:data {:type "arg" :argType "jsonb" :value v
                       :fnId (str child-id) :slotId (str view-id)}})
        unrelated (assoc-in (node "#abc") [:data :slotId] (str unrelated-slot-id))
        values {:nodes (into (vec (repeat 100 unrelated))
                             [(node "#abc") (node "#abc") (node "wrong")
                              (assoc-in (node "#abc") [:data :secretRef] true)])
                :edges []}
        rendered (attach-literal-reprs values graph)
        [first-node second-node invalid-node secret-node] (drop 100 (:nodes rendered))]
    (is (vector? (:nodes rendered)) "literal preview attachment keeps indexed layout nodes")
    (is (= first-node (get-in rendered [:nodes 100])))
    (is (every? #(nil? (get-in % [:data :literalRepr])) (take 100 (:nodes rendered)))
        "same-named unrelated types neither render nor consume the preview budget")
    (is (in-tree? (get-in first-node [:data :literalRepr]) "#abc")
        "inherited narrowing survives a rename and an uninformative display label")
    (is (= (get-in first-node [:data :literalRepr]) (get-in second-node [:data :literalRepr])))
    (is (nil? (get-in invalid-node [:data :literalRepr])))
    (is (nil? (get-in secret-node [:data :literalRepr])))
    (is (= (:edges values) (:edges rendered)))
    (let [empty-rendered (attach-literal-reprs {:nodes [] :edges []} graph)]
      (is (= [] (:nodes empty-rendered)))
      (is (vector? (:nodes empty-rendered))))))


(deftest preview-selection-is-shared-and-failed-renders-consume-budget
  (let [color-id (harness/fn-id "color")
        color-row (sp/read-entity harness/*storage* :fn color-id)
        type-rows (vals (type-check/chain-fns-by-id harness/*storage* color-row))
        owner (random-uuid)
        slot (random-uuid)
        graph {:fns (conj (vec type-rows) {:id owner})
               :slots [{:id slot :type-fn-id color-id}]
               :bindings []}
        node (fn [v]
               {:data {:type "arg" :value v
                       :fnId (str owner) :slotId (str slot)}})
        nodes (mapv #(node (format "#%06x" %)) (range 65))
        selected (atom [])
        rendered (atom [])
        select-repr (fn [dispatch]
                      (swap! selected conj dispatch)
                      "_repr-color")]
    (with-redefs [vrepr/render-selected-repr
                  (fn [_ target value]
                    (swap! rendered conj [target value])
                    (throw (ex-info "render failed" {})))]
      (let [result (vrepr/literal-preview-entries
                     harness/*context*
                     {:nodes (into [(first nodes)] nodes)} graph select-repr)]
        (is (= 66 (count result)))
        (is (every? (comp nil? :repr) result))
        (is (= 1 (count @selected)) "one selection per canonical type")
        (is (= 64 (count @rendered)) "failures count toward the hard render budget")
        (is (= 64 (count (distinct @rendered))) "duplicate previews share failed memo entries")))))


(deftest shipped-color-specialization-roundtrip
  (let [source (->> (edn/read-string (slurp "resources/packages/core/refinements/fns.edn"))
                    :fns (filter #(= :color-const (:name %))) first
                    (#(assoc % :namespace "core.refinements")))
        id (harness/fn-id "color-const")]
    (if (:stock-source harness/*context*)
      (let [run (harness/prepare-stock "color-const")]
        (is (= {[:value] {:type :core.refinements/color}} (:configure source)))
        (is (= "#abc" (run {:value "#abc"})))
        (is (= :execution-error/type-mismatch
               (try (run {:value "wrong"}) (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
      (let [_ (check/check-fn-def! source)
            stored (type-check/reconstruct-fn-def harness/*storage* id)]
        (is (= {:value {:type :core.refinements/color}} (:args stored)))
        (is (provenance/matches? (registry/rich-type-of-id id)
                                 (check/checker-view stored))
            "the browser backend accepts the exact stored specialization it checked")))))


(deftest typed-same-name-rename-checker-view
  (is (= {:value {:type :text}}
         (:args (check/checker-view {:args {:value {:as :value :type :text}}}))))
  (is (= {:value {:as :other :type :text}}
         (:args (check/checker-view {:args {:value {:as :other :type :text}}})))))


(deftest built-in-color-registry-ignores-a-user-namesake
  (binding [types/*type-aliases-override* (atom (types/aliases-snapshot))
            types/*alias-view* nil]
    (types/register-type-alias! :color :int)
    (let [builtin (types/resolve-alias :core.refinements/color)
          inline (vform/registry-pairs harness/*context* "_value-inline-repr-registry")
          forms (vform/registry-pairs harness/*context*)]
      (is (= "_repr-color" (harness/execute-stock "form-registry-target" {:registry inline :type-expr builtin})))
      (is (nil? (harness/execute-stock "form-registry-target" {:registry inline :type-expr :color})))
      (is (= "_form-color" (harness/execute-stock "form-registry-target" {:registry forms :type-expr builtin})))
      (is (not= "_form-color" (harness/execute-stock "form-registry-target" {:registry forms :type-expr :color}))))))
