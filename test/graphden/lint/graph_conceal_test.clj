(ns ^:serial graphden.lint.graph-conceal-test
  "`lint-branch` lints the graph AS THE VIEWER MAY SEE IT (the view-impl
   seam, docs/SECURITY_MODEL.md layer 9): a finding about a fn whose
   composition is concealed — a duplicate of it, its parent chain —
   would state that composition, so the concealed fn lints as a leaf.

   `^:serial` — the seam is a process-global atom."
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.crud.entities :as entities]
    [graphden.lint.graph :as lg]
    [graphden.storage.protocol.core :as sp]))


(defn- uid
  [n]
  (java.util.UUID/fromString (format "00000000-0000-0000-0000-%012d" n)))


(def ^:private ns-rows [{:id (uid 1) :name "app" :parent-id nil}])
(def ^:private assoc-id (uid 10))
(def ^:private text-id (uid 12))
(def ^:private slot-map (uid 20))
(def ^:private slot-key (uid 21))
(def ^:private slot-value (uid 22))


(defn- twin
  "A named child of `assoc` binding every slot the same way."
  [n nm]
  (let [fid (uid n)]
    {:fn {:id fid :name nm :namespace-id (uid 1) :parent-ids [assoc-id] :input-type-fn-id (uid 20)}
     :input-bindings [{:id (uid (+ 100 n)) :fn-id fid :scope-path [] :target-path [slot-map] :expression-kind "value" :value {:class "x"} :value-present true}
                      {:id (uid (+ 200 n)) :fn-id fid :scope-path [] :target-path [slot-key] :expression-kind "value" :value :title :value-present true}
                      {:id (uid (+ 300 n)) :fn-id fid :scope-path [] :target-path [slot-value] :expression-kind "ref" :ref-fn-id text-id}]}))


(defn- graph
  []
  (let [a (twin 31 "mine") b (twin 32 "theirs")]
    {:fns [{:id assoc-id :name "assoc" :parent-ids [] :return-type-fn-id text-id}
           {:id text-id :name "text" :parent-ids []}
           (:fn a) (:fn b)]
     :slots [{:id slot-map :name "map" :type-fn-id text-id}
             {:id slot-key :name "key" :type-fn-id text-id}
             {:id slot-value :name "value" :type-fn-id text-id}]
     :fn-slots [{:fn-id assoc-id :slot-id slot-map :position 0}
                {:fn-id assoc-id :slot-id slot-key :position 1}
                {:fn-id assoc-id :slot-id slot-value :position 2}]
     :input-bindings (into (:input-bindings a) (:input-bindings b))}))


(defn- stub-ctx
  [g]
  {:graph-cache (atom g)
   :storage #_{:clj-kondo/ignore [:missing-protocol-method]}
   (reify sp/StorageCRUD
     (query-entities [_ _ _] ns-rows)

     (query-entities [_ _ _ _] ns-rows)


     sp/StorageBoundedQuery

     (query-bounded-entities
       [_ _ where _]
       (filterv (comp (set (:fn-id where)) :fn-id) (:input-bindings g))))})


(defn- dup-ids
  [ctx]
  (into [] (comp (filter (comp #{:duplicate-definition} :rule)) (map :fn-ids))
        (lg/lint-branch ctx #{})))


(deftest a-concealed-fn-is-no-duplicate-of-anything
  (let [ctx (stub-ctx (graph))]
    (testing "control — the two fns are built the same way"
      (is (= [[(uid 31) (uid 32)]] (dup-ids ctx))))
    (reset! entities/view-impl-filter
            (fn [g]
              (entities/strip-impl-of g (into #{} (comp (filter (comp #{"theirs"} :name)) (map :id))
                                              (:fns g)))))
    (try
      (is (= [] (dup-ids ctx)) "the finding would state how `theirs` is built")
      (finally (reset! entities/view-impl-filter nil)))
    (testing "the memo is keyed per concealed set — the unfiltered view is not served the filtered answer"
      (is (= [[(uid 31) (uid 32)]] (dup-ids ctx))))))


(deftest structured-input-reachability-follows-visible-bindings-after-edits
  (let [owner (uid 51)
        target (uid 52)
        epoch (atom 0)
        reads (atom [])
        links (atom [])
        g (update {:fns [{:id assoc-id :name "assoc" :parent-ids []}]} :fns into
                  [{:id owner :name "run" :namespace-id (uid 1) :parent-ids [assoc-id] :input-type-fn-id (uid 53)}
                   {:id target :name "_helper" :namespace-id (uid 1) :parent-ids [assoc-id]}])
        ctx (assoc (stub-ctx g) :invalidation-count epoch
                   :storage #_{:clj-kondo/ignore [:missing-protocol-method]}
                   (reify sp/StorageCRUD
                     (query-entities [_ _ _] ns-rows)

                     (query-entities [_ _ _ _] ns-rows)


                     sp/StorageBoundedQuery

                     (query-bounded-entities
                       [_ table where _]
                       (swap! reads conj [table where])
                       @links)))
        unused? #(boolean (some (fn [finding]
                                  (and (= :unreferenced-private (:rule finding))
                                       (= [target] (:fn-ids finding))))
                                (lg/lint-branch ctx #{})))]
    (is (unused?))
    (is (unused?))
    (is (= [[:input-binding {:fn-id [owner]}]] @reads))
    (doseq [role [:ref-fn-id :resolver-fn-id :type-override-fn-id]]
      (reset! links [(merge {:id (uid 56) :fn-id owner :scope-path [] :target-path [(uid 54) (uid 55)] role target}
                            (case role
                              :ref-fn-id {:expression-kind "ref"}
                              :resolver-fn-id {:expression-kind "value" :value-present true :value "test"}
                              :type-override-fn-id {}))])
      (swap! epoch inc)
      (is (not (unused?)) (name role))
      (reset! links [])
      (swap! epoch inc)
      (is (unused?)))
    (let [before @reads]
      (reset! entities/view-impl-filter #(entities/strip-impl-of % #{owner}))
      (try
        (is (unused?))
        (is (= before @reads))
        (finally (reset! entities/view-impl-filter nil))))))
