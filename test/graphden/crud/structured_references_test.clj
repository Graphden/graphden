(ns ^:serial graphden.crud.structured-references-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.entities.list :as listing]
    [graphden.crud.types-api :as types]
    [graphden.input.authority :as authority]
    [graphden.input.read-view :as view]
    [graphden.packages.pin-usage :as pin]
    [graphden.storage.protocol.core :as sp]))


(defn- unexpected
  [method]
  (throw (ex-info "Unexpected storage access" {:method method})))


(deftest structured-references-respect-visibility-and-protect-package-pins
  (let [visible (random-uuid)
        hidden (random-uuid)
        contract (random-uuid)
        target (random-uuid)
        field (random-uuid)
        fns [{:id visible :input-type-fn-id contract}
             {:id hidden :input-type-fn-id contract}
             {:id contract}
             {:id target}]
        slots [{:id field :name "callback"}]
        snapshot {:fns fns :slots slots :input-bindings []}
        reads (atom [])
        storage (reify
                  sp/StorageCRUD
                  (create-entity [_ _ _] (unexpected :create-entity))

                  (read-entity [_ _ _] (unexpected :read-entity))

                  (update-entity [_ _ _ _] (unexpected :update-entity))

                  (delete-entity [_ _ _] (unexpected :delete-entity))

                  (query-entities [_ _ _ _] (unexpected :query-entities))

                  (query-latest-per-group [_ _ _ _] (unexpected :query-latest-per-group))

                  (query-entities
                    [_ entity where]
                    (case entity
                      :fn (if-let [ids (seq (:id where))] (filterv (comp (set ids) :id) fns) fns)
                      :slot slots
                      :input-binding (do
                                       (is (#{{:ref-fn-id target} {:resolver-fn-id target}} where))
                                       [{:fn-id visible} {:fn-id hidden} {:fn-id (random-uuid)}])
                      []))


                  sp/StorageBoundedQuery

                  (query-identity-candidates [_ _ _ _ _] (unexpected :query-identity-candidates))

                  (query-bounded-entities
                    [_ entity where _]
                    (is (= :input-binding entity))
                    (swap! reads conj (set (:fn-id where)))
                    (for [id (:fn-id where)
                          link [{:ref-fn-id target}
                                {:resolver-fn-id target :value "private"}
                                {:type-override-fn-id target}]]
                      (assoc link :fn-id id :target-path [(str (random-uuid)) (str field)]))))
        cache (atom snapshot)
        acquire #(types/types-usages-facts {:root-id visible :target-id %}
                                           {:storage storage :graph-cache cache}
                                           (fn [graph] (listing/strip-impl-of graph #{hidden})))
        graph (types/usage-graph {:storage storage} identity snapshot)]
    (is (empty? @reads) "filters without a dependency axis need no physical inputs")
    (is (seq (types/usage-edges graph)))
    (is (seq (types/usage-edges graph)))
    (is (= [#{visible hidden}] @reads))
    (reset! reads [])
    (let [facts (acquire target)]
      (is (= [#{visible}] @reads))
      (is (= #{[:ref-of visible "callback"] [:resolver-of visible "callback"]
               [:binding-of visible "callback"]}
             (set (map (juxt :kind :fn-id :slot-name) (:links facts)))))
      (is (= :reachable (get-in facts [:reachability :state]))))
    (is (= #{:input-of} (set (map :kind (:links (acquire contract))))))
    (reset! reads [])
    (let [owners #(types/live-input-owners {:storage storage}
                                           (fn [g] (listing/strip-impl-of g #{hidden})) % target)]
      (is (= [{:fn-id visible}] (owners :ref-fn-id)))
      (is (= [{:fn-id visible}] (owners :resolver-fn-id)))
      (is (= [#{visible} #{visible}] @reads)))
    (is (identical? snapshot @cache))
    (let [links (view/reference-bindings storage #{visible})]
      (is (not-any? #(contains? % :value) links))
      (is (every? #(and (= 2 (count (:target-path %))) (= field (peek (:target-path %)))) links)))
    (is (true? (pin/in-use? storage #{target})))
    (is (= #{visible hidden} (last @reads)))))


(deftest incoming-counts-use-two-batches-and-respect-visibility
  (let [[visible hidden resolver unrelated target other contract] (repeatedly 7 random-uuid)
        targets [target other]
        reads (atom [])
        storage (reify
                  sp/StorageCRUD
                  (create-entity [_ _ _] (unexpected :create-entity))

                  (read-entity [_ _ _] (unexpected :read-entity))

                  (update-entity [_ _ _ _] (unexpected :update-entity))

                  (delete-entity [_ _ _] (unexpected :delete-entity))

                  (query-entities [_ _ _ _] (unexpected :query-entities))

                  (query-latest-per-group [_ _ _ _] (unexpected :query-latest-per-group))

                  (query-entities
                    [_ entity where]
                    (is (= :input-binding entity))
                    (swap! reads conj where)
                    (case (ffirst where)
                      :ref-fn-id [{:fn-id visible} {:fn-id hidden}]
                      :resolver-fn-id [{:fn-id resolver}]))


                  sp/StorageBoundedQuery

                  (query-identity-candidates [_ _ _ _ _] (unexpected :query-identity-candidates))

                  (query-bounded-entities
                    [_ _ where _]
                    (is (= #{visible resolver} (set (:fn-id where))))
                    [{:fn-id visible :target-path [] :ref-fn-id target}
                     {:fn-id resolver :target-path [] :resolver-fn-id other}]))
        snapshot {:fns (into [{:id target} {:id other}]
                             (map #(hash-map :id % :input-type-fn-id contract))
                             [visible hidden resolver unrelated])}
        probes (atom 0)
        ctx {:storage storage}
        usage (types/usage-graph ctx (fn [graph] (swap! probes inc) (listing/strip-impl-of graph #{hidden})) snapshot)
        graph (types/scope-input-links ctx usage {:count-targets targets})]
    (is (= 2 (count @(::types/input-links (types/scope-input-links ctx usage {:closure #{visible resolver hidden}})))))
    (is (= 1 @probes))
    (is (empty? @reads))
    (is (= #{[visible target] [resolver other]}
           (into #{} (comp (filter #(#{:ref-of :resolver-of} (:kind %)))
                           (map (juxt :fn-id :target-id)))
                 (types/usage-edges graph))))
    (is (= [{:ref-fn-id targets} {:resolver-fn-id targets}] @reads))
    (is (= #{} (view/incoming-owners storage #{visible} [])))
    (is (= 2 (count @reads)))))


(defn- bindings-storage
  [fetch]
  (reify
    sp/StorageBatchCRUD
    (create-entities [_ _ _] (unexpected :create-entities))

    (update-entities [_ _ _] (unexpected :update-entities))

    (upsert-entities [_ _ _] (unexpected :upsert-entities))

    (delete-entities [_ _ _] (unexpected :delete-entities))

    (query-ref-many-owners [_ _ _ _] (unexpected :query-ref-many-owners))

    (read-entities
      [_ entity ids]
      (is (= :fn entity))
      (into {} (map (fn [id] [id {:id id}])) ids))


    sp/StorageBoundedQuery

    (query-identity-candidates [_ _ _ _ _] (unexpected :query-identity-candidates))

    (query-bounded-entities
      [_ entity where _limit]
      (is (= :input-binding entity))
      (fetch (set (:fn-id where))))))


(deftest visible-view-clauses-are-read-in-authorized-batches
  (let [ids (vec (repeatedly 100 random-uuid))
        owner (first ids)
        binding {:id (random-uuid) :fn-id owner :scope-path [] :target-path [(random-uuid)]
                 :expression-kind "value" :value-present true :value 1}
        reads (atom [])
        authorized (atom #{})
        storage (bindings-storage (fn [owners]
                                    (is (= @authorized owners))
                                    (swap! reads conj owners)
                                    [binding]))
        result (view/bindings-by-owner storage (conj ids owner)
                                       (fn [{:keys [id]}] (swap! authorized conj id) nil))]
    (is (= [(set ids)] @reads))
    (is (= (set ids) (set (keys result))))
    (is (= [1] (mapv :value (get result owner))))
    (is (= [] (get result (second ids))))
    (is (thrown? clojure.lang.ExceptionInfo
          (view/bindings-by-owner storage ids (fn [_] :denied))))
    (is (= 1 (count @reads)))))


(deftest view-read-splits-only-on-the-candidate-budget
  (let [ids (vec (repeatedly 4 random-uuid))
        calls (atom [])
        storage (bindings-storage (fn [owners]
                                    (swap! calls conj (count owners))
                                    (when (> (count owners) 2)
                                      (throw (ex-info "over budget" {:type :storage-error/candidate-limit})))
                                    []))]
    (is (= (zipmap ids (repeat [])) (view/bindings-by-owner storage ids (constantly nil))))
    (is (= [4 2 2] @calls))))


(deftest negative-incoming-lookups-avoid-reading-unrelated-function-bodies
  (let [[owner target contract] (repeatedly 3 random-uuid)
        reads (atom [])
        probes (atom [])
        snapshot {:fns [{:id owner :input-type-fn-id contract} {:id target}]}
        ctx {:storage :test}
        graph #(types/usage-graph ctx identity snapshot)]
    (with-redefs [view/reference-bindings (fn [_ owners]
                                            (swap! reads conj owners)
                                            [{:fn-id owner :type-override-fn-id target}])]
      (with-redefs [view/reference-candidates (fn [_ field id]
                                                (is (= id target))
                                                (swap! probes conj field)
                                                #{})]
        (is (empty? (filter #(= target (:target-id %)) (#'types/target-usage-edges ctx (graph) target))))
        (is (= [:ref-fn-id :resolver-fn-id :type-override-fn-id] @probes))
        (is (empty? @reads)))
      (doseq [result [nil #{owner}]]
        (with-redefs [view/reference-candidates (fn [_ field _] (if (= field :type-override-fn-id) result #{}))]
          (is (some #(= :binding-of (:kind %)) (#'types/target-usage-edges ctx (graph) target)))))
      (is (= [#{owner} #{owner}] @reads)))))


(deftest decorated-incoming-lookup-only-narrows-the-authorized-set
  (let [[branch visible hidden unrelated target] (repeatedly 5 random-uuid)
        allowed #{visible unrelated}
        reject (fn [& _] (throw (ex-info "Unexpected source read" {})))
        ops {:source-bindings reject :validate-candidates! reject :version-ids reject}
        storage {:branch-id branch ::authority/operations ops}
        narrow (fn [base id owners targets]
                 (is (= branch id))
                 (is (= {:operation :incoming :branch branch :owners allowed :targets [target]}
                        (authority/current base)))
                 (is (= [allowed [target]] [owners targets]))
                 #{visible hidden})
        decorated (assoc-in storage [::authority/operations :incoming-owners] narrow)]
    (is (= allowed (view/incoming-owners storage allowed [target])))
    (is (= #{visible} (view/incoming-owners decorated allowed [target])))
    (is (nil? (authority/current decorated)))))


(deftest reverse-usage-walk-preserves-equal-length-paths-and-direct-overrides
  (let [[target left right root other override] (repeatedly 6 random-uuid)
        owners #{left right root other override}
        reads (atom [])
        structural [{:fn-id left :target-id target :kind :parent-of}
                    {:fn-id other :target-id target :kind :input-of}]
        candidates {target #{right} right #{root} left #{root} root #{other}}]
    (with-redefs [view/override-owners (fn [_ _ ids] (is (= [target] ids)) #{override})
                  view/incoming-owners (fn [_ _ ids]
                                         (swap! reads conj (set ids))
                                         (into #{} (mapcat candidates) ids))]
      (is (= #{override right root} (#'types/path-owners nil owners structural target #{root})))
      (is (= [#{target} #{left right}] @reads))
      (reset! reads [])
      (is (= #{override right} (#'types/path-owners nil owners structural target #{override})))
      (is (= [#{target} #{left right} #{root} #{other}] @reads))
      (reset! reads [])
      (is (= #{override right} (#'types/path-owners nil owners structural target #{})))
      (is (= [#{target}] @reads)))))
