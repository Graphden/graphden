(ns graphden.input.offline-inherited-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as compile]
    [graphden.input.offline-inherited-writers :as writers]
    [graphden.input.offline-native-links :as links]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(deftest narrowed-keyword-literal-must-match-the-physical-native-port
  (let [[owner local native] (repeatedly 3 random-uuid)
        type-id (ids/primitive-fn-id :keyword)
        graph {:fn-map {type-id {:id type-id :name "keyword" :parent-ids []}}
               :slot-map {native {:type-fn-id (ids/primitive-fn-id :any)} local {:type-fn-id type-id}}}
        check (fn [model value]
                (#'links/checked-native-literal? {:graph model} owner local native {:value value}))]
    (binding [registry/*rich-types-override* (atom {:by-id {}})]
      (is (check graph :status))
      (is (not (check graph "status")))
      (is (not (check (assoc-in graph [:slot-map native :type-fn-id] (ids/primitive-fn-id :text)) :status)))
      (is (not (check (assoc-in graph [:fn-map type-id :constraint] [:not= :status]) :status))))))


(deftest inherited-callback-writer-needs-one-reader-and-a-matching-parent-field
  (let [[owner parent via step item target reader-field] (repeatedly 7 random-uuid)
        row {:id (random-uuid) :fn-id owner :expression-kind "ref" :scope-path [] :target-path [target]}
        graph {:fn-map {owner {:parent-ids [parent]}}}
        reader {:slot-id reader-field :uses [via item] :callbacks [via]}
        uses {item {:path [step item]}}
        to [[parent [via]] [target]]
        analysis {:status :checked :public-input {:routes {[:body :fn] {:kind :input-field :address to}}}
                  :projections [{:from [[parent [via step item]] [reader-field]] :source to}]}
        moves (fn [model readers]
                (with-redefs [view/collect-frozen (constantly {})
                              compile/analyze-stored (constantly {:analysis analysis})
                              surface/surface-names (constantly {:accepted #{}})
                              paths/original-reads (constantly readers)]
                  (#'aliases/closed-child-moves {:bindings {owner [row]}} model uses (fn [f] (f)) {} owner)))]
    (is (= [[row (assoc row :scope-path [via])]] (moves graph [reader])))
    (doseq [readers [[] [reader reader] [(assoc reader :callbacks [])]
                     [(assoc reader :slot-id (random-uuid))]]]
      (is (thrown? clojure.lang.ExceptionInfo (moves graph readers))))
    (is (thrown? clojure.lang.ExceptionInfo (moves (assoc graph :children-by-fn {owner [(random-uuid)]}) [reader])))))


(deftest narrowed-boot-field-requires-one-unoccupied-installation
  (let [[root owner base local port] (repeatedly 5 random-uuid)
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        install (assoc event :id (random-uuid) :created-at #inst "2026-02-01"
                       :change-id (random-uuid) :change-revision 7)
        field (fn [id slot] {:id (ids/fn-slot-id id slot) :fn-id id :slot-id slot :position 0})
        version (fn [stamp id slot]
                  (merge (field id slot) stamp {:id (random-uuid) :fn-slot-id (ids/fn-slot-id id slot)}))
        graph {:fn-map {owner {:parent-ids [base]} base {}}
               :fn-slots-by-fn {owner [(field owner local)] base [(field base port)]}}
        index {:graph graph :root root :occupied #{}
               :functions {owner [(assoc install :fn-id owner)] base [(assoc event :fn-id base)]}
               :members {owner [(version install owner local)] base [(version event base port)]}}
        claim (fn [context]
                (with-redefs-fn {#'links/port-link (fn [_ _ _ _ [_ native]] [(ids/fn-slot-id owner local) native])}
                  #(#'links/installed-link context owner {local port})))]
    (is (= [owner {(ids/fn-slot-id owner local) port}] (claim index)))
    (doseq [changed [(assoc index :occupied #{owner})
                     (assoc index :occupied #{base})
                     (assoc-in index [:members owner 0 :change-id] (random-uuid))
                     (assoc-in index [:members owner 0 :slot-id] port)
                     (assoc-in index [:members base 0 :branch-id] (random-uuid))
                     (assoc-in index [:members base 0 :created-at] (:created-at install))
                     (update-in index [:functions owner] conj install)
                     (update-in index [:members owner] conj event)]]
      (is (nil? (claim changed))))))


(deftest direct-native-reads-require-stable-consumers
  (let [[root owner base slot field] (repeatedly 5 random-uuid)
        row {:id (random-uuid) :fn-id owner :slot-id slot :ref-fn-id (random-uuid)}
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01" :binding-id (:id row)}
        graph {:fn-map {owner {:parent-ids [base]} base {}}
               :binding-by-fn-slot {[owner slot] row} :bindings-by-fn {owner [row]}}
        proof {:root root :versions {(:id row) [event]} :current graph :fixed? (constantly true)}
        check (fn [g ctx]
                (with-redefs-fn {#'links/direct-native-reader (constantly field)}
                  #(#'links/fixed-native-reader? g ctx row field)))]
    (is (check graph proof))
    (is (not (check graph (assoc proof :current {}))))
    (is (not (check graph (assoc proof :fixed? (constantly false)))))
    (is (not (check (assoc-in graph [:bindings-by-fn base] [row]) proof)))
    (let [sibling (random-uuid)
          with-sibling (-> graph
                           (assoc-in [:fn-map sibling] {})
                           (update-in [:bindings-by-fn owner] conj {:ref-fn-id sibling}))]
      (is (check with-sibling proof))
      (is (not (check with-sibling (assoc proof :fixed? (fn [i _] (not= sibling i))))))
      (is (not (check (assoc-in with-sibling [:bindings-by-fn sibling] [{:ref-fn-id owner}]) proof))))
    (let [edge (random-uuid)]
      (is (not (check (-> graph
                          (update-in [:bindings-by-fn owner] conj {:id edge :list-append true})
                          (assoc-in [:items-by-binding edge] [{:ref-fn-id (random-uuid)}])) proof))))
    (doseq [other [{:ref-fn-id (random-uuid)} {:resolver-fn-id (random-uuid)}]]
      (is (not (check (update-in graph [:bindings-by-fn owner] conj other) proof))))))


(deftest a-local-port-can-predate-a-new-native-parent
  (let [[owner base root local physical domain] (repeatedly 6 random-uuid)
        field (fn [id slot] {:id (ids/fn-slot-id id slot) :fn-id id :slot-id slot :position 0})
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        install (assoc event :id (random-uuid) :created-at #inst "2026-02-01"
                       :change-id (random-uuid) :change-revision 7)
        version (fn [stamp id slot]
                  (merge (field id slot) stamp {:id (random-uuid) :fn-slot-id (ids/fn-slot-id id slot)}))
        graph {:fn-map {owner {:parent-ids [base]} base {}}
               :slot-map {physical {:type-fn-id domain :required true} local {:type-fn-id domain :required true}}
               :fn-slots-by-fn {owner [(field owner local)] base [(field base physical)]}}
        index {:graph graph :root root :versions {}
               :functions {owner [(assoc event :fn-id owner)] base [(assoc install :fn-id base)]}
               :members {owner [(version event owner local)] base [(version install base physical)]}}
        claim (fn [ctx]
                (with-redefs-fn {#'links/port-link (fn [_ _ _ _ [_ native]] [(ids/fn-slot-id owner local) native])}
                  #(#'links/earlier-local-link ctx owner {local physical})))]
    (is (= [owner {(ids/fn-slot-id owner local) physical}] (claim index)))
    (let [release (assoc install :fn-id owner :id (random-uuid) :created-at #inst "2026-03-01"
                         :change-id (random-uuid) :change-revision 8 :return-type-fn-id nil)
          inherited (-> index
                        (assoc-in [:graph :fn-map base :return-type-fn-id] domain)
                        (assoc-in [:graph :fn-map owner :return-type-fn-id] domain)
                        (assoc-in [:functions base 0 :return-type-fn-id] domain)
                        (assoc-in [:functions owner 0 :return-type-fn-id] domain)
                        (update-in [:functions owner] conj release))]
      (is (= (claim index) (claim inherited)))
      (is (= (claim index) (claim (update-in inherited [:functions owner] reverse))))
      (doseq [changed [(assoc-in inherited [:functions owner 1 :return-type-fn-id] (random-uuid))
                       (assoc-in inherited [:functions owner 1 :change-revision] 7)
                       (assoc-in inherited [:functions owner 1 :created-at] #inst "2026-01-15")
                       (assoc-in inherited [:functions owner 1 :expects-effects] #{:db})
                       (assoc-in inherited [:functions owner 1 :branch-id] (random-uuid))
                       (assoc-in inherited [:functions owner 1 :deleted-at] #inst "2026-04-01")
                       (update-in inherited [:functions owner] conj release)
                       (-> inherited
                           (assoc-in [:functions base 0 :return-type-fn-id] physical)
                           (assoc-in [:graph :fn-map base :return-type-fn-id] physical))]]
        (is (nil? (claim changed)))))
    (doseq [changed [(assoc-in index [:versions [owner local]] [event])
                     (assoc-in index [:versions [owner physical]] [event])
                     (assoc-in index [:versions [base physical]] [event])
                     (assoc-in index [:members base 0 :change-revision] 8)
                     (assoc-in index [:members owner 0 :created-at] #inst "2026-03-01")
                     (assoc-in index [:graph :slot-map physical :required] false)
                     (assoc-in index [:graph :slot-map local :type-fn-id] (random-uuid))
                     (update-in index [:members owner] conj (version install owner local))]]
      (is (nil? (claim changed))))))


(deftest historical-native-readers-check-intermediate-siblings
  (let [[root owner base slot field sibling other foreign] (repeatedly 8 random-uuid)
        row {:id (random-uuid) :fn-id owner :slot-id slot :ref-fn-id (random-uuid)}
        edge {:id (random-uuid) :fn-id owner :slot-id other :ref-fn-id sibling}
        member {:id (random-uuid) :fn-id base :slot-id field :position 0}
        start #inst "2026-01-01"
        middle #inst "2026-02-01"
        end #inst "2026-03-01"
        version (fn [id-key r at]
                  (assoc r id-key (:id r) :id (random-uuid) :branch-id root :created-at at))
        birth (version :binding-id row start)
        fns [{:id owner :parent-ids [base]} {:id base} {:id sibling :name "ok"}]
        source {:branch [{:id root} {:id foreign :base-branch-id root}]
                :fn fns :fn-version (into (mapv #(version :fn-id % start) fns)
                                          [(version :fn-id {:id sibling :name "edit"} middle)
                                           (version :fn-id {:id sibling :name "ok"} end)])
                :fn-slot [member] :fn-slot-version [(version :fn-slot-id member start)]
                :binding [row edge] :binding-version [birth (version :binding-id edge start)]}
        check (fn [s reader]
                (let [timeline (:timeline (#'links/local-reader-history s))]
                  (with-redefs-fn {#'links/direct-native-reader reader}
                    #(#'links/historical-native-reader? timeline birth row base field))))]
    (is (check source (constantly field)))
    (is (not (check source (fn [g _ _] (when (= "ok" (get-in g [:fn-map sibling :name])) field)))))
    (is (not (check (assoc-in source [:fn-version 3 :branch-id] foreign) (constantly field))))
    (is (not (check (assoc-in source [:fn-version 3 :deleted-at] middle) (constantly field))))
    (is (not (check (assoc-in source [:fn-version 3 :change-revision] 4) (constantly field))))))


(deftest only-an-older-local-writer-can-hide-a-later-native-copy
  (let [[root owner parent native local field] (repeatedly 6 random-uuid)
        birth {:branch-id root :id (random-uuid) :created-at #inst "2025-01-01"}
        writer (assoc birth :id (random-uuid) :created-at #inst "2025-02-01")
        install (assoc birth :id (random-uuid) :created-at #inst "2025-03-01"
                       :change-id (random-uuid) :change-revision 7)
        index {:root root :graph {:fn-map {owner {:parent-ids [parent]} parent {:parent-ids [native]}}
                                  :slot-map {local {:name "field"}}}
               :functions {owner [birth] native [install]}
               :versions {[owner local] [{} writer]}}
        claim (fn [ctx]
                (with-redefs-fn {#'links/earlier-local-link (constantly true)
                                 #'links/bound-native-port? (fn [proof caller slot target label]
                                                              (= [owner local field :field {owner nil}]
                                                                 [caller slot target label (:birth proof)]))}
                  #(links/inherited-writer? ctx owner parent local field)))]
    (is (claim index))
    (doseq [changed [(assoc-in index [:versions [owner field]] [writer])
                     (assoc-in index [:versions [owner local] 1 :created-at] #inst "2025-04-01")
                     (assoc-in index [:versions [owner local] 1 :branch-id] (random-uuid))
                     (assoc-in index [:graph :fn-slots-by-fn owner] [{:slot-id local}])
                     (update-in index [:functions owner] conj install)
                     (update-in index [:graph :fn-map owner :parent-ids] conj native)]]
      (is (not (claim changed))))))


(deftest removing-a-shadowed-copy-retains-the-source-and-other-children
  (let [[source child sibling] (repeatedly 3 random-uuid)
        rows (fn [k] (mapv #(hash-map k %) [source child sibling]))
        plan {:additions {:fn-slot (rows :id) :fn-slot-version (rows :fn-slot-id)}
              :mapping {:memberships {child source sibling source}}}
        result (writers/remove-copies plan [{:shadow {:id child}} {}])]
    (is (= [source sibling] (mapv :id (get-in result [:additions :fn-slot]))))
    (is (= [source sibling] (mapv :fn-slot-id (get-in result [:additions :fn-slot-version]))))
    (is (= {sibling source} (get-in result [:mapping :memberships])))))
