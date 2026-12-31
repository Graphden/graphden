(ns graphden.crud.graph-refs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.graph-refs :as refs]))


(deftest structural-edges-cover-shared-slots-and-captured-calls
  (let [root (random-uuid)
        parent (random-uuid)
        target (random-uuid)
        other (random-uuid)
        slot-id (random-uuid)
        binding-id (random-uuid)
        graph {:fns [{:id root :parent-ids [parent]
                      :base-fn-id target :return-type-fn-id target
                      :element-fn-id target}
                     {:id other :parent-ids []}
                     {:id parent :parent-ids []}
                     {:id target :parent-ids []}]
               :slots [{:id slot-id :name "callback" :type-fn-id target}]
               :fn-slots [{:fn-id root :slot-id slot-id}
                          {:fn-id other :slot-id slot-id}]
               :input-bindings [{:id binding-id :fn-id root :scope-path [] :target-path [slot-id]
                                 :expression-kind "ref" :ref-fn-id target}
                                {:id (random-uuid) :fn-id root :scope-path [binding-id] :target-path [slot-id]
                                 :expression-kind "ref" :ref-fn-id target}
                                {:id (random-uuid) :fn-id root :scope-path [] :target-path [slot-id]
                                 :type-override-fn-id target}
                                {:id (random-uuid) :fn-id root :scope-path [] :target-path [(random-uuid)]
                                 :expression-kind "value" :value "key" :value-present true :resolver-fn-id other}]}
        edges (refs/edges graph)
        uses (filter #(= target (:target-id %)) edges)]
    (doseq [id [target root other parent (random-uuid)]]
      (let [links (refs/usage-edges graph id)]
        (is (= (filterv #(or (refs/execution-link? %) (= id (:target-id %))) edges) links))
        (is (= (refs/shortest-path graph [root] id edges) (refs/shortest-path graph [root] id links)))))
    (is (= (filterv refs/execution-link? edges)
           (refs/execution-edges (assoc graph :fn-slots (lazy-seq (throw (ex-info "Unexpected declaration walk" {})))))))
    (is (= #{[root :ref-of] [root :slot-of] [other :slot-of]
             [root :base-of] [root :return-of] [root :element-of]
             [root :binding-of]}
           (set (map (juxt :fn-id :kind) uses))))
    (is (= 7 (count uses)) "repeated references to the same field are one semantic use")
    (is (= (reduce (fn [m {:keys [fn-id target-id]}]
                     (update m fn-id (fnil conj #{}) target-id)) {} (refs/edges graph))
           (refs/by-source graph)))
    (is (= #{parent target other} (get (refs/by-source graph) root)))
    (is (nil? (get (refs/by-source
                     (update graph :fns
                             #(filterv (fn [row] (not= root (:id row))) %)))
                   root))
        "an owner absent from the visible graph cannot expose its references")))


(deftest nested-input-links-use-leaf-names-and-the-owning-function
  (let [[owner descriptor target resolver override branch field] (repeatedly 7 random-uuid)
        graph {:fns [{:id owner :input-type-fn-id descriptor}
                     {:id descriptor} {:id target} {:id resolver} {:id override}]
               :slots [{:id branch :name "settings" :type-fn-id target}
                       {:id field :name "handler"}]
               :fn-slots [{:fn-id descriptor :slot-id branch :position 0}]
               :input-bindings [{:id (random-uuid) :fn-id owner :scope-path [] :target-path [branch field]
                                 :expression-kind "ref" :ref-fn-id target}
                                {:id (random-uuid) :fn-id owner :scope-path [] :target-path [branch field]
                                 :type-override-fn-id override}
                                {:id (random-uuid) :fn-id owner :scope-path [] :target-path [branch]
                                 :expression-kind "value" :value "key" :value-present true :resolver-fn-id resolver}]}
        links (filter #(= owner (:fn-id %)) (refs/edges graph))]
    (is (= #{[:slot-of target "settings"] [:ref-of target "handler"]
             [:binding-of override "handler"] [:resolver-of resolver "settings"]}
           (into #{} (comp (filter #(#{:slot-of :ref-of :binding-of :resolver-of} (:kind %)))
                           (map (juxt :kind :target-id :slot-name))) links)))))


(deftest shortest-path-is-cycle-safe-and-stays-within-visible-fns
  (let [root (random-uuid)
        nearer (random-uuid)
        middle (random-uuid)
        target (random-uuid)
        graph {:fns [{:id root :parent-ids [middle]}
                     {:id nearer :parent-ids [target]}
                     {:id middle :parent-ids [root target]}
                     {:id target :parent-ids []}]}
        path (refs/shortest-path graph [root] target)
        nearest (refs/shortest-path graph [root nearer] target)]
    (is (= [root middle target] (mapv :fn-id path)))
    (is (= [nearer target] (mapv :fn-id nearest)))
    (is (= :parent-of (:kind (last nearest))))
    (is (nil? (refs/shortest-path
                {:fns [{:id root :return-type-fn-id target}
                       {:id target}]}
                [root] target))
        "a type annotation does not make a function executable from a root")
    (is (nil? (refs/shortest-path
                (update graph :fns
                        #(filterv (fn [row] (not= middle (:id row))) %))
                [root] target)))))
