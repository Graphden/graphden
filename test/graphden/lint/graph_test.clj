(ns graphden.lint.graph-test
  "`graph->fn-defs` over hand-built rows — the shape the branch snapshot
   carries — and the warnings the engine draws from it. No storage:
   the translation is pure, and `lint-branch` is one memoised call
   around it (pinned by the crud graph test)."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [graphden.input.read-view :as input-view]
    [graphden.lint.core :as lint]
    [graphden.lint.graph :as lg]
    [graphden.packages.owned :as owned]
    [graphden.storage.protocol.core :as sp]))


(defn- uid
  [n]
  (java.util.UUID/fromString (format "00000000-0000-0000-0000-%012d" n)))


(def ^:private ns-rows
  [{:id (uid 1) :name "app" :parent-id nil}
   {:id (uid 2) :name "editor" :parent-id (uid 1)}])


;; base-fns: assoc (map/key/value), const (value); type-row: text
(def ^:private assoc-id (uid 10))
(def ^:private const-id (uid 11))
(def ^:private text-id (uid 12))
(def ^:private slot-map (uid 20))
(def ^:private slot-key (uid 21))
(def ^:private slot-value (uid 22))
(def ^:private slot-const (uid 23))


(defn- base-rows
  []
  {:fns [{:id assoc-id :name "assoc" :parent-ids [] :return-type-fn-id text-id}
         {:id const-id :name "const" :parent-ids [] :return-type-fn-id text-id}
         {:id text-id :name "text" :parent-ids []}]
   :slots [{:id slot-map :name "map" :type-fn-id text-id}
           {:id slot-key :name "key" :type-fn-id text-id}
           {:id slot-value :name "value" :type-fn-id text-id}
           {:id slot-const :name "value" :type-fn-id text-id}]
   :fn-slots [{:fn-id assoc-id :slot-id slot-map :position 0}
              {:fn-id assoc-id :slot-id slot-key :position 1}
              {:fn-id assoc-id :slot-id slot-value :position 2}
              {:fn-id const-id :slot-id slot-const :position 0}]
   :input-bindings []})


(defn- composed
  "A named child of assoc in ns `editor` binding map/key literally and
   value by ref."
  [n nm value-ref]
  (let [fid (uid n)]
    {:fn {:id fid :name nm :namespace-id (uid 2) :parent-ids [assoc-id] :input-type-fn-id (uid 90)}
     :input-bindings [{:id (uid (+ 100 n)) :fn-id fid :scope-path [] :target-path [slot-map] :expression-kind "value" :value {:class "x"} :value-present true}
                      {:id (uid (+ 200 n)) :fn-id fid :scope-path [] :target-path [slot-key] :expression-kind "value" :value :title :value-present true}
                      {:id (uid (+ 300 n)) :fn-id fid :scope-path [] :target-path [slot-value] :expression-kind "ref" :ref-fn-id value-ref}]}))


(defn- graph-with
  [& composed-rows]
  (-> (base-rows)
      (update :fns into (map :fn composed-rows))
      (update :input-bindings into (mapcat :input-bindings composed-rows))))


(deftest graph->fn-defs-test
  (let [title {:fn {:id (uid 30) :name "title" :namespace-id (uid 1) :parent-ids [const-id]
                    :return-type-fn-id text-id :lambda-params [] :branch-local? true}
               :input-bindings [{:id (uid 130) :fn-id (uid 30) :scope-path [] :target-path [slot-const] :expression-kind "value" :value "t" :value-present true}]}
        page (composed 31 "page" (uid 30))
        {:keys [fn-defs base-fn-names]} (lg/graph->fn-defs (graph-with title page) ns-rows)
        by-name (into {} (map (juxt :name identity)) fn-defs)]
    (testing "only composed rows become fn-defs; base-fns and type-rows are the ref vocabulary"
      (is (= #{:title :page} (set (keys by-name))))
      (is (= #{:assoc :const :text} base-fn-names)))
    (testing "the fn-def carries id, dotted namespace, qualified parent + refs, and the declaration fields"
      (is (= {:id (uid 30) :name :title :namespace "app" :parents [:const]
              :return-type :text :lambda-params [] :branch-local? true}
             (dissoc (:title by-name) ::lint/stored-input)))
      (is (= #{["app" :title]} (::lint/input-references (:page by-name))))
      (is (= #{[[] [slot-map]] [[] [slot-key]] [[] [slot-value]]}
             (set (keys (::lint/stored-input (:page by-name)))))))))


(deftest graph->fn-defs-shapes-test
  (testing "two scoped uses of one nested field remain distinct without exposing literals"
    (let [g (graph-with (composed 40 "nested" const-id))
          inputs (for [scope [(uid 140) (uid 240)]]
                   {:id (random-uuid) :fn-id (uid 40) :scope-path [scope] :target-path [slot-key slot-value]
                    :expression-kind "value" :value "private" :value-present true})
          [fd] (:fn-defs (lg/graph->fn-defs (update g :input-bindings into inputs) ns-rows))]
      (is (= 5 (count (::lint/stored-input fd))))
      (is (not (str/includes? (pr-str fd) "private")))))
  (testing "a nameless row records its provenance independently from its label"
    (let [g (-> (base-rows) (update :fns conj {:id (uid 50) :name nil :parent-ids [assoc-id]}))
          [fd] (:fn-defs (lg/graph->fn-defs g ns-rows))]
      (is (lint/generated? fd))
      (is (= (keyword (str "_anon-" (uid 50))) (:name fd))))))


(deftest lint-graph-test
  (let [title {:fn {:id (uid 30) :name "title" :namespace-id (uid 1) :parent-ids [const-id]}
               :input-bindings [{:id (uid 130) :fn-id (uid 30) :scope-path [] :target-path [slot-const] :expression-kind "value" :value "t" :value-present true}]}
        a (composed 31 "page-attrs" (uid 30))
        b (composed 32 "row-attrs" (uid 30))
        g (graph-with title a b)]
    (testing "two composed rows with the same structure are one duplicate-definition warning, keyed by id"
      (let [[f :as fs] (lg/lint-graph g ns-rows #{})]
        (is (= 1 (count fs)))
        (is (= :duplicate-definition (:rule f)))
        (is (= [(uid 31) (uid 32)] (:fn-ids f)))
        (is (= [["app.editor" :page-attrs] ["app.editor" :row-attrs]] (:fns f)))))
    (testing "the finding's key suppresses it"
      (let [[f] (lg/lint-graph g ns-rows #{})]
        (is (empty? (lg/lint-graph g ns-rows #{(lint/finding-key f)})))))
    (testing "a suppression entry as the graph stores it (strings) matches the key"
      (is (empty? (lg/lint-graph g ns-rows
                                 #{[:duplicate-definition [(str (uid 31)) (str (uid 32))]]}))))))


(defn- stub-ctx
  "Just enough ctx for `lint-branch`: the graph cache it reads and a
   storage answering the `:ns` query (branch id → nil)."
  [graph-atom ns-atom]
  {:graph-cache graph-atom
   :storage #_{:clj-kondo/ignore [:missing-protocol-method]}
   (reify sp/StorageCRUD
     (query-entities [_ _ _] @ns-atom)

     (query-entities [_ _ _ _] @ns-atom)


     sp/StorageBoundedQuery

     (query-bounded-entities
       [_ _ where _]
       (filterv (comp (set (:fn-id where)) :fn-id) (:input-bindings @graph-atom))))})


(deftest lint-branch-relints-when-a-type-row-moves-test
  ;; Regression: the delta path only rebuilds the fn-defs whose rows moved
  ;; plus their COMPOSED referrers — a renamed type-row / base-fn left
  ;; every fn-def naming it spelled the old way. Here the rename makes two
  ;; fn-defs spell the same ref, so they become duplicates.
  (let [t-old (uid 60)
        t-new (uid 61)
        extra {:fns [{:id t-old :name "t-old" :parent-ids []}
                     {:id t-new :name "t-new" :parent-ids []}]}
        g (-> (graph-with (assoc-in (composed 62 "a-attrs" const-id) [:fn :return-type-fn-id] t-old)
                          (assoc-in (composed 63 "b-attrs" const-id) [:fn :return-type-fn-id] t-new))
              (update :fns into (:fns extra)))
        cache (atom g)
        ctx (stub-ctx cache (atom ns-rows))
        dups #(filterv (comp #{:duplicate-definition} :rule) (lg/lint-branch ctx #{}))]
    (is (empty? (dups)) "different refs — no duplicate")
    (swap! cache update :fns (fn [fns] (mapv #(if (= t-old (:id %)) (assoc % :name "t-new") %) fns)))
    (is (= [[(uid 62) (uid 63)]] (mapv :fn-ids (dups)))
        "after the rename both spell :t-new — the full re-lint sees it")))


(deftest a-namespace-write-relints-without-any-invalidation-test
  ;; `:ns` is not branch-versioned and a namespace write moves no graph
  ;; row: the snapshot keeps its identity. The memo used to be dropped
  ;; only for the WRITING branch on the WRITING pod, so another branch —
  ;; or any branch on another pod — kept the old dotted paths. The read
  ;; compares the `:ns` rows itself.
  (let [cache (atom (graph-with (composed 70 "c-attrs" const-id) (composed 71 "d-attrs" const-id)))
        nss (atom ns-rows)
        ctx (stub-ctx cache nss)
        paths #(set (mapcat :fns (lg/lint-branch ctx #{})))]
    (is (= #{["app.editor" :c-attrs] ["app.editor" :d-attrs]} (paths)))
    (reset! nss (assoc-in ns-rows [1 :name] "pages"))
    (is (= #{["app.pages" :c-attrs] ["app.pages" :d-attrs]} (paths)))))


(deftest branch-lint-distinguishes-live-input-values
  (let [probe (fn [n nm]
                (-> (composed n nm const-id)
                    (assoc-in [:fn :input-type-fn-id] (uid 90))
                    (dissoc :input-bindings)))
        cache (atom (graph-with (probe 62 "one") (probe 63 "two")))
        ctx (stub-ctx cache (atom ns-rows))
        value (atom "distinct")
        rows (fn [_ owners _]
               (for [owner owners
                     [field literal] [[slot-map {}] [slot-key "key"]
                                      [slot-value (if (= owner (uid 62)) "private-literal" @value)]]]
                 {:id (random-uuid) :fn-id owner :scope-path [] :target-path [field]
                  :expression-kind "value" :value-present true :value literal}))
        dups #(filterv (comp #{:duplicate-definition} :rule) (lg/lint-branch ctx #{}))]
    (with-redefs [input-view/reference-bindings (constantly [])
                  input-view/authorized-bindings rows]
      (is (empty? (dups)))
      (reset! value "private-literal")
      (swap! cache assoc :revision 2)
      (is (= [[(uid 62) (uid 63)]] (mapv :fn-ids (dups))))
      (is (not (str/includes? (pr-str (dups)) "private-literal")))
      (reset! value false)
      (swap! cache assoc :revision 3)
      (is (empty? (dups))))))


(deftest branch-lint-reuses-only-unchanged-installed-rows
  (let [installed (fn [n nm]
                    (-> (composed n nm const-id)
                        (assoc-in [:fn :input-type-fn-id] (uid 90))
                        (dissoc :input-bindings)))
        cache (atom (graph-with (installed 84 "first") (installed 85 "second")))
        ctx (stub-ctx cache (atom ns-rows))
        calls (atom [])]
    (with-redefs [owned/owned-fn-id? #{(uid 84) (uid 85)}
                  input-view/reference-bindings (fn [_ ids]
                                                  (swap! calls conj ids)
                                                  [{:fn-id (uid 84) :ref-fn-id (uid 85)}])]
      (lg/lint-branch ctx #{})
      (swap! cache assoc :revision 2)
      (lg/lint-branch ctx #{})
      (is (= [#{(uid 84) (uid 85)}] @calls))
      (swap! cache update :fns (fn [rows] (mapv #(if (= (uid 84) (:id %)) (into {} %) %) rows)))
      (lg/lint-branch ctx #{})
      (is (= [#{(uid 84) (uid 85)} #{(uid 84)}] @calls)))))
