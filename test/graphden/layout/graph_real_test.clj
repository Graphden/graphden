(ns ^:integration ^{:cost :heavy} graphden.layout.graph-real-test
  "Round 3 of `layout.graph` coverage — laying out the REAL package
   graph.

   `build-graph-elements`' deep mutually-recursive branches (HOF
   migration, substitution-context binding migration, deep ref
   trees, MI convergence) are designed around the production graph's
   topology; synthetic mini-graphs don't reach them. The fixture used
   to `ig/init` a `:dev` system up to `:exec/fn-entities` — a full
   per-NS package sync (~50 s) producing rows the golden template
   already holds (the golden IS `bootstrap-from-packages!` over the
   same bundle, and every laid-out fn — `web-server`, `router`,
   `text-error-router`, the `_app-cached` chain — lives in
   core/web/app). Now a ~100 ms golden clone."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.entities.list :as entities]
    [graphden.crud.structured-input :as structured]
    [graphden.executor.test-setup :as setup]
    [graphden.layout.core :as lc]
    [graphden.layout.graph :as lg]
    [graphden.storage.protocol.core :as sp]))


(def ^:dynamic *storage* nil)
(def ^:dynamic *ctx* nil)
(def ^:dynamic *declarations* nil)


(use-fixtures :once
  (setup/create-container-fixture)
  (fn [f]
    ;; `examples` is in the set because `layout-migrate-on-fn-ref-test`
    ;; lays out the `ex-*` pedagogical fns (the :dev system this fixture
    ;; replaced loaded them implicitly). Without them the test's
    ;; `when-let` guards skip every assertion — kaocha's
    ;; zero-assertion failure is what catches that silent decay.
    (let [{:keys [storage ctx]} (setup/bootstrap-crud-graph-from-golden!*
                                  "graphden.layout.graph-real-test"
                                  ["core" "web" "app" "examples"])]
      (binding [*storage* storage *ctx* ctx
                *declarations* (delay (dissoc (lg/load-graph-entities-uncached storage) :args))]
        (try (f) (finally (sp/close storage)))))))


(defn- fn-id
  [nm]
  (:id (first (sp/query-entities *storage* :fn {:name nm}))))


(defn- layout
  ([root-id] (layout root-id {}))
  ([root-id expansions]
   (let [base @*declarations*
         {:keys [graph]} (entities/root-input-view *ctx* base root-id)]
     (lc/place-elements (lc/build-elements-for-viewer (lg/ensure-synth-args graph) root-id expansions)))))


(defn- visible-inputs
  [root]
  (let [view (structured/read-input *storage* root false *ctx*)]
    (is (= :available (:status view)) (pr-str (select-keys view [:status :reason])))
    (into #{} (keep :name) (tree-seq :fields :fields view))))


(defn- fn-node-count
  [result]
  (count (filter #(= "fn" (:type (:data %))) (:nodes result))))


;; ============================================================================
;; The whole package graph synced — sanity
;; ============================================================================

(deftest packages-synced-test
  (testing "the full package set synced — web-server and friends exist"
    (is (some? (fn-id "web-server")))
    (is (some? (fn-id "router")))
    (is (some? (fn-id "text-error-router")))
    (is (< 100 (count (sp/query-entities *storage* :fn {})))
        "hundreds of package fns present")))


;; ============================================================================
;; compute-layout over the real graph — collapsed + progressively expanded
;; ============================================================================

(deftest layout-web-server-test
  (let [ws (fn-id "web-server")
        root (str "fn-" ws)
        levels (mapv #(layout ws (if (zero? %) {} {root {:full-depth % :partial-fns #{}}})) (range 4))]
    (testing "web-server lays out at every expansion depth"
      (doseq [[depth result] (map-indexed vector levels)]
        (is (seq (:nodes result)) (str "depth " depth " produces nodes"))
        (is (:valid (:validation result)) (str "depth " depth " grid is valid"))
        (is (some #(= (str ws) (:originalFnId (:data %))) (:nodes result))
            "the root is always present")))

    (testing "only nested callback cards may show their local lambda parameters"
      (let [deep (filter #(and (:isUnset %) (:deepArg %)) (map :data (:edges (first levels))))]
        (is (not-any? #(= root (:source %)) deep))
        (is (every? :lambdaArg deep))))

    (testing "expanding deeper never produces fewer fn-cards"
      (is (<= (fn-node-count (levels 1)) (fn-node-count (levels 3)))))))


(deftest layout-text-error-router-test
  (testing "text-error-router — the 3-way MI of r404/r405/r500"
    (let [ter (fn-id "text-error-router")
          collapsed (layout ter)
          expanded  (layout ter {(str "fn-" ter) {:full-depth 1
                                                  :partial-fns #{}}})]
      (is (seq (:nodes collapsed)))
      (is (:valid (:validation expanded)))
      ;; r404 / r405 / r500 each surface exactly once (the dedupe
      ;; fixed by the declarative-sync change).
      (let [labels (mapcat #(str/split-lines (str (:label (:data %))))
                           (:nodes expanded))]
        (is (= 1 (count (filter #{"r404-body" "_r404-body"} labels)))
            "no duplicate r404-body card")))))


(deftest layout-router-default-handler-test
  (let [root (fn-id "_router")
        graph (layout root {(str "fn-" root) {:full-depth 5 :partial-fns #{}}})
        nodes (map (comp :originalFnId :data) (:nodes graph))]
    (doseq [label ["_router-default-handler" "_r404-body" "_r405-body" "_r500-body"]]
      (let [id (fn-id label)]
        (is (uuid? id) label)
        (is (= 1 (count (filter #{(str id)} nodes))) label)))
    (is (empty? (filter #(get-in % [:data :isUnset]) (:edges graph))))))


(deftest layout-router-and-handlers-test
  (testing "the router and a route handler lay out without error"
    (doseq [nm ["router" "_router" "health-handler" "_app-ring-response"]]
      (when-let [id (fn-id nm)]
        (let [result (layout id {(str "fn-" id) {:full-depth 1
                                                 :partial-fns #{}}})]
          (is (seq (:nodes result)) (str nm " produces nodes"))
          (is (:valid (:validation result)) (str nm " grid is valid")))))))


(deftest callback-parameters-stay-local-to-the-callee
  (let [root (fn-id "swap-conj")
        target (fn-id "_conj-into")
        result (layout root)
        inputs (visible-inputs root)]
    (is (some #(= (str target) (get-in % [:data :originalFnId])) (:nodes result)))
    (is (contains? inputs :value) (pr-str inputs))
    (is (not (contains? inputs :current)))
    (is (contains? (visible-inputs target) :current))))


(deftest layout-type-row-test
  (testing "a structural type-row root lays out its internal edges"
    (doseq [nm ["ring-response-shape" "positive-int" "port"]]
      (when-let [id (fn-id nm)]
        (let [result (layout id)]
          (is (seq (:nodes result)) (str nm " produces nodes")))))))


(deftest layout-migrate-on-fn-ref-test
  ;; Substitution semantics: when a level-0 value-binding migrates to the
  ;; fn-ref-reached descendant that actually consumes the slot, the literal
  ;; lives at the DEEPEST consumer and nowhere else. The bug rendered it in
  ;; BOTH places — in production, `text-error-router` showed :not-found /
  ;; :method-not-allowed / :not-acceptable twice each.
  ;;
  ;; The production half of this invariant is
  ;; `layout-router-default-handler-test` above ("no response binding sources
  ;; from the root _router card"). This is the minimal shape:
  ;; `_ex-pair-with-first` fixes :item1 = "first" and reaches its consumer
  ;; `_ex-list-of-one` through the :coll fn-ref.
  ;;
  ;; It used to assert only "produces nodes" + "grid is valid" — both true of
  ;; a layout that renders the literal twice. `tools/browser-test/
  ;; regression-migrate-on-fn-ref.test.js` held the real assertion and could
  ;; never run (the `examples` package is dev-only and absent from
  ;; graphden-executor, so the e2e stack has no such graph); it was deleted
  ;; The assertion moved here, where the fixture DOES load
  ;; `examples`.
  (doseq [nm ["ex-outer" "_ex-pair-with-first" "_ex-pair-like" "_ex-wrap-pair"]]
    (when-let [id (fn-id nm)]
      (doseq [depth [0 1 2 3 4]]
        (let [result (layout id {(str "fn-" id) {:full-depth depth
                                                 :partial-fns #{}}})
              overlays (->> (:nodes result)
                            (filter #(str/starts-with? (str (:id (:data %))) "arg-"))
                            (map #(:label (:data %))))
              cards (->> (:nodes result)
                         ;; Placeholder nodes are typed "fn" but labeled
                         ;; by their arg TYPE — two `any` placeholders are
                         ;; legitimately identical, so exclude them from
                         ;; the duplicate-card check (its subject is real
                         ;; fn CARDS drawn twice).
                         (filter #(and (= "fn" (:type (:data %)))
                                       (not (:isPlaceholder (:data %)))))
                         (map #(:label (:data %))))]
          (is (seq (:nodes result)) (str nm " @" depth " produces nodes"))
          (is (:valid (:validation result))
              (str nm " @" depth " grid is valid"))
          (is (>= 1 (count (filter #{"\"first\""} overlays)))
              (str nm " @" depth ": the migrated literal renders at its consumer "
                   "and nowhere else — overlays=" (pr-str (vec overlays))))
          (is (= (count cards) (count (distinct cards)))
              (str nm " @" depth ": no fn-card is drawn twice — cards="
                   (pr-str (vec cards)))))))))


(deftest cached-handler-shows-the-bound-callable-once
  (let [root (fn-id "_app-cached")
        handler (fn-id "_app-encoded")
        result (layout root {(str "fn-" root) {:full-depth 2 :partial-fns #{}}})
        nodes (keep #(when (= (str handler) (get-in % [:data :originalFnId]))
                       (get-in % [:data :id])) (:nodes result))
        edges (filter #(contains? (set nodes) (get-in % [:data :target])) (:edges result))]
    (is (uuid? root))
    (is (uuid? handler))
    (is (= 1 (count nodes)))
    (is (= 1 (count edges)))
    (is (not (get-in (first edges) [:data :isUnset])))))


(deftest text-ok-response-keeps-its-body-binder
  (let [root (fn-id "text-ok-response")
        result (layout root)]
    (is (uuid? root))
    (is (= #{:body} (visible-inputs root)))
    (is (not-any? #(get-in % [:data :isUnset]) (:edges result))
        "The structured input panel owns the free field without a duplicate placeholder.")))
