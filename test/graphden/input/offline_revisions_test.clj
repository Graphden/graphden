(ns graphden.input.offline-revisions-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.offline-revisions :as revisions]))


(deftest original-reader-proof-checks-every-live-cutoff
  (let [root (random-uuid)
        owner (random-uuid)
        child (random-uuid)
        slot (random-uuid)
        writer {:id (random-uuid) :fn-id owner :slot-id slot :value-present true :value nil}
        row {:id child :name "before" :parent-ids [owner]}
        stamp (fn [revision created fields]
                (assoc fields :id (random-uuid) :branch-id root :change-id (random-uuid)
                       :change-revision revision :created-at created))
        writer-version (stamp 1 #inst "2026-01-01" (assoc writer :binding-id (:id writer)))
        child-birth (stamp 2 #inst "2026-01-02" {:fn-id child :name "before"})
        child-edit (stamp 3 #inst "2026-01-03" {:fn-id child :name "changed"})
        child-last (stamp 4 #inst "2026-01-04" {:fn-id child :name "before"})
        source {:branch [{:id root}] :fn [{:id owner} row] :binding [writer]
                :fn-version [child-last child-birth child-edit] :binding-version [writer-version]}
        history #(revisions/reader-history % #{})
        address #{[slot]}
        stable (fn [_ _ _] address)
        check (fn [data readers] (revisions/same-readers? (history data) child writer address readers))]
    (testing "a child inherits the writer only from its birth onward"
      (let [traced (atom [])]
        (is (check source (fn [graph id row]
                            (swap! traced conj [(get-in graph [:fn-map id :name])
                                                (:value-present row) (:value row)])
                            address)))
        (is (= [["before" true nil] ["before" true nil] ["changed" true nil]] @traced))))
    (testing "a changed reader at an intermediate cutoff prevents replay"
      (is (false? (check source (fn [graph id _]
                                  (when (= "before" (get-in graph [:fn-map id :name])) address))))))
    (testing "a writer edit or a tombstone prevents replay"
      (let [edit (stamp 3 #inst "2026-01-03" (assoc writer :binding-id (:id writer) :value false))
            cleared (assoc writer-version :id (random-uuid) :created-at #inst "2026-01-03"
                           :change-revision 3 :deleted-at #inst "2026-01-03")
            restored (stamp 4 #inst "2026-01-04" (assoc writer :binding-id (:id writer)))]
        (is (false? (check (update source :binding-version conj edit restored) stable)))
        (is (false? (check (update source :binding-version conj cleared restored) stable)))))
    (testing "unknown branch topology cannot prove a history"
      (is (nil? (check (update source :branch conj {:id (random-uuid) :base-branch-id root}) stable))))))


(deftest live-root-keeps-current-payload-without-inventing-cutoffs
  (let [[root fork owner foreign gone primitive] (repeatedly 6 random-uuid)
        event (fn [id branch name created]
                {:id (random-uuid) :branch-id branch :fn-id id :name name :created-at created})
        start #inst "2026-01-01"
        end #inst "2026-01-02"
        latest (event owner root "current" end)
        source {:branch [{:id fork :base-branch-id root} {:id root}]
                :fn [{:id owner :name "raw" :parent-ids [primitive]} {:id foreign} {:id gone} {:id primitive}]
                :fn-version [latest (event owner root "before" start) (event owner fork "fork" end)
                             (event foreign fork "local" start) (assoc (event gone root "deleted" end) :deleted-at end)]}]
    (is (= [{:id owner :name "current" :parent-ids [primitive]} {:id primitive}]
           (:fn (revisions/live-root source))))
    (is (nil? (revisions/reader-history source #{})))
    (doseq [changed [(update source :fn-version conj (event owner root "conflict" end))
                     (assoc-in source [:fn-version 0 :created-at] nil)
                     (assoc-in source [:fn-version 0 :created-at] "unknown")
                     (assoc-in source [:branch 0 :base-branch-id] fork)
                     (update source :branch conj {:id nil :base-branch-id root})
                     (assoc-in source [:fn-version 0 :branch-id] (random-uuid))
                     (assoc-in source [:fn-version 0 :merge-edge-id] (random-uuid))
                     (assoc source :branch-merge [{:source-branch-id fork :target-branch-id root}])
                     (update source :branch conj {:id (random-uuid)})]]
      (is (nil? (revisions/live-root changed))))))


(deftest immutable-readers-require-the-complete-graph-at-writer-birth
  (let [[root owner base child edge item port] (repeatedly 7 random-uuid)
        birth (java.util.Date. 1)
        cutoff (java.util.Date. 2)
        later (java.util.Date. 3)
        fns [{:id owner :parent-ids [base]} {:id base} {:id child}]
        member {:id (random-uuid) :fn-id child :slot-id port :position 0}
        binding {:id edge :fn-id base :slot-id port :list-append true}
        operand {:id item :binding-id edge :position 0 :ref-fn-id child}
        event (fn [fk row]
                (assoc row fk (:id row) :id (random-uuid) :branch-id root :created-at birth))
        source {:fn fns :fn-version (mapv #(event :fn-id %) fns)
                :fn-slot [member] :fn-slot-version [(event :fn-slot-id member)]
                :binding [binding] :binding-version [(event :binding-id binding)]
                :binding-list-item [operand] :binding-list-item-version [(event :item-id operand)]}
        stable? #((revisions/immutable-readers % root) owner cutoff)]
    (is (stable? source))
    (is (stable? (assoc-in source [:binding-list-item-version 0 :created-at] cutoff)))
    (doseq [changed [(assoc-in source [:binding-list-item-version 0 :created-at] later)
                     (assoc-in source [:binding-version 0 :branch-id] (random-uuid))
                     (assoc-in source [:binding-version 0 :fn-id] child)
                     (assoc-in source [:fn-slot-version 0 :position] 1)
                     (assoc-in source [:fn-version 2 :deleted-at] cutoff)
                     (assoc-in source [:fn-version 1 :change-revision] 4)
                     (update source :fn-version pop)
                     (update source :fn-slot-version into (:fn-slot-version source))
                     (update source :binding-version conj (event :binding-id (assoc binding :id (random-uuid))))
                     (assoc-in source [:fn 2 :org-id] (random-uuid))]]
      (is (not (stable? changed))))))


(deftest reader-birth-survives-description-edits-only
  (let [root (random-uuid)
        birth {:id (random-uuid) :branch-id root :fn-id (random-uuid) :name "example"
               :return-type-fn-id (random-uuid) :created-at #inst "2026-01-01"}
        edit (assoc birth :id (random-uuid) :description "Edited" :author-id (random-uuid)
                    :created-at #inst "2026-01-02" :change-revision 8 :change-id (random-uuid))
        original #(revisions/historical-function root [% birth])]
    (is (= birth (original edit)))
    (doseq [changed [(assoc edit :created-at (:created-at birth))
                     (assoc edit :id (:id birth))
                     (assoc edit :fn-id (random-uuid))
                     (assoc edit :branch-id (random-uuid))
                     (assoc edit :deleted-at (:created-at edit))
                     (assoc edit :return-type-fn-id (random-uuid))
                     (assoc edit :lambda-params [:x])
                     (assoc edit :name "other")
                     (dissoc edit :change-id)]]
      (is (nil? (original changed))))
    (let [middle (assoc birth :id (random-uuid) :created-at #inst "2026-01-01T12:00:00" :constraint [:list :text])]
      (is (nil? (revisions/historical-function root [birth middle edit]))))))


(deftest one-installation-can-span-several-physical-batches
  (let [[root owner child edge] (repeatedly 4 random-uuid)
        birth {:branch-id root :id (random-uuid) :fn-id owner :created-at #inst "2026-01-01"}
        stamp {:id (random-uuid) :branch-id root :change-id (random-uuid) :change-revision 7
               :created-at #inst "2026-01-03" :author-id (random-uuid)}
        binding {:id edge :fn-id owner :ref-fn-id child :slot-id (random-uuid)}
        source {:fn [{:id owner} {:id child}]
                :fn-version [birth (assoc stamp :id (random-uuid) :fn-id child :created-at #inst "2026-01-02")]
                :binding [binding] :binding-version [(assoc (merge binding stamp) :binding-id edge)]}
        verify #((revisions/fixed-reader-family % root) owner stamp)]
    (is (verify source))
    (let [index (revisions/fixed-reader-family source root)]
      (is (index owner stamp))
      (is (not (index owner (assoc stamp :change-id (random-uuid)))))
      (is (index owner stamp)))
    (is (verify (assoc-in source [:fn-version 1 :created-at] #inst "2026-01-04")))
    (doseq [changed [(assoc-in source [:fn-version 1 :change-id] (random-uuid))
                     (assoc-in source [:fn-version 1 :author-id] (random-uuid))
                     (assoc-in source [:fn-version 1 :change-revision] 8)
                     (assoc-in source [:fn-version 0 :created-at] #inst "2026-01-04")
                     (assoc-in source [:binding-version 0 :branch-id] (random-uuid))
                     (assoc-in source [:binding-version 0 :merge-edge-id] (random-uuid))
                     (assoc-in source [:binding-version 0 :ref-fn-id] (random-uuid))]]
      (is (not (verify changed))))))


(deftest retired-reader-evidence-never-shadows-an-identity-or-tombstone
  (let [records @@#'revisions/retired-readers
        root (random-uuid)
        names (distinct (map :namespace-id (:fn records)))
        source {:branch [{:id root} {:id (random-uuid) :base-branch-id root}]
                :ns (mapv #(hash-map :id (random-uuid) :name %) names)}
        {:keys [live original retired]} (revisions/retired-reader-graphs source)
        id (:id (first (:fn records)))]
    (is (seq retired))
    (is (= retired (set (keys (:fn-map original)))))
    (is (empty? (:fn-map live)))
    (doseq [[k rows] records :when (seq rows)]
      (is (nil? (revisions/retired-reader-graphs (assoc source k [(first rows)])))))
    (is (nil? (revisions/retired-reader-graphs (dissoc source :ns))))
    (is (nil? (revisions/retired-reader-graphs
                (assoc source :fn-version [{:id (random-uuid) :fn-id id :deleted-at #inst "2026-01-01"}]))))))


(deftest retired-reader-archives-are-independent-and-indivisible
  (let [base @@#'revisions/retired-readers
        feedback @@#'revisions/retired-feedback-readers
        root (random-uuid)
        names (distinct (map :namespace-id (concat (:fn base) (:fn feedback))))
        source {:branch [{:id root} {:id (random-uuid) :base-branch-id root}]
                :ns (mapv #(hash-map :id (random-uuid) :name %) names)}
        ids #(set (map :id (:fn %)))
        retired #(-> % revisions/retired-reader-graphs :retired)
        graphs (revisions/retired-reader-graphs source)]
    (is (= (into (ids base) (ids feedback)) (:retired graphs)))
    (is (empty? (get-in graphs [:live :fn-map])))
    (doseq [[archive remaining] [[base feedback] [feedback base]]
            [k rows] archive :when (seq rows)]
      (is (= (ids remaining) (retired (assoc source k [(first rows)])))))
    (is (= (ids base) (retired (update source :ns #(remove (comp #{"app.feedback"} :name) %)))))
    (is (= (ids base)
           (retired (assoc source :fn-version [{:id (random-uuid) :fn-id (first (ids feedback))
                                                :branch-id root :created-at #inst "2026-01-01"
                                                :deleted-at #inst "2026-01-01"}]))))))


(deftest historical-and-current-descendant-must-agree-on-the-same-literal
  (let [[owner parent field old-id] (repeatedly 4 random-uuid)
        row {:id (random-uuid) :fn-id parent :slot-id field :value-present true :value false}
        graph {:fn-map {owner {:id owner}} :binding-by-fn-slot {[parent field] row}}
        evidence {:retired #{old-id} :original (assoc graph :old true) :live graph}
        check (fn [pair]
                (revisions/matching-retired-readers?
                  pair owner row #{field}
                  (fn [g _ _ required]
                    (when (if (:old g) (contains? required old-id) (nil? required)) #{field}))))]
    (is (check evidence))
    (doseq [changed [(assoc evidence :retired #{})
                     (assoc-in evidence [:original :old] false)
                     (assoc-in evidence [:live :old] true)
                     (assoc-in evidence [:live :binding-by-fn-slot [parent field] :value] nil)
                     (assoc-in evidence [:original :fn-map owner :org-id] (random-uuid))
                     (assoc-in evidence [:live :fn-map] {})]]
      (is (not (check changed))))))


(deftest local-frames-require-the-original-shape-at-the-writer-cutoff
  (let [[root owner slot member] (repeatedly 4 random-uuid)
        birth {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"}
        stamp (assoc birth :change-id (random-uuid) :change-revision 3 :created-at #inst "2026-01-03")
        row {:id member :fn-id owner :slot-id slot :position 0}
        installed (assoc (merge row stamp) :id (random-uuid) :fn-slot-id member :created-at #inst "2026-01-04")
        check (fn [versions]
                ((revisions/fixed-frames {:fn [{:id owner}] :fn-version [birth]
                                          :fn-slot [row] :fn-slot-version versions} root) owner stamp))]
    (is (check [installed]))
    (is (check [(dissoc (assoc installed :created-at #inst "2026-01-02") :change-id :change-revision)]))
    (doseq [changed [[] [installed installed]
                     [(assoc installed :position 1)]
                     [(assoc installed :change-id (random-uuid))]
                     [(assoc installed :author-label "other")]
                     [(assoc installed :branch-id (random-uuid))]
                     [(assoc installed :fn-id (random-uuid))]
                     [(assoc installed :deleted-at (:created-at installed))]
                     [(dissoc installed :change-id :change-revision)]]]
      (is (not (check changed))))))


(deftest sparse-input-versions-replace-the-entire-expression
  (let [[root owner id field ref-id] (repeatedly 5 random-uuid)
        path {:fn-id owner :scope-path [] :target-path [field]}
        link (assoc path :expression-kind "ref" :ref-fn-id ref-id :value-present false)
        literal (assoc path :expression-kind "value" :value-present true :value false)
        version (fn [payload revision date]
                  (assoc payload :input-binding-id id :id (random-uuid) :branch-id root
                         :created-at date :change-id (random-uuid) :change-revision revision))
        events [(version link 1 #inst "2026-01-01") (version literal 2 #inst "2026-01-02")]]
    (doseq [base [link literal]]
      (let [at (revisions/structured-target-at {:input-binding [(assoc base :id id)]}
                                               {:additions {:input-binding-version events}})]
        (is (= [(assoc link :id id)] (:input-binding (at 1))))
        (is (= [(assoc literal :id id)] (:input-binding (at 2))))))))


(deftest structured-root-keeps-branch-payloads-separate
  (let [[root child id ref-id] (repeatedly 4 random-uuid)
        base {:id id :expression-kind "ref" :ref-fn-id ref-id}
        event {:id (random-uuid) :branch-id root :input-binding-id id :created-at #inst "2026-01-01"
               :expression-kind "value" :value-present true :value false}
        other (assoc event :id (random-uuid) :branch-id child :value true)
        resolve-rows #(revisions/structured-root {:input-binding [base]} {:additions {:input-binding-version %}} root)]
    (is (= [{:id id :expression-kind "value" :value-present true :value false}]
           (:input-binding (resolve-rows [event other]))))
    (is (empty? (:input-binding (resolve-rows [other]))))
    (is (nil? (resolve-rows [event (assoc other :branch-id root)])))
    (is (empty? (:input-binding (resolve-rows [(assoc event :deleted-at #inst "2026-01-02")]))))))


(deftest historical-index-matches-independent-snapshots
  (let [[branch parent child slot member a b item other] (repeatedly 9 random-uuid)
        event (fn [n fields]
                (merge {:id (random-uuid) :branch-id branch :change-id (random-uuid)
                        :change-revision n :created-at (java.util.Date. (long n))} fields))
        address {:fn-id parent :slot-id slot}
        source {:branch [{:id branch}]
                :fn [{:id parent} {:id child :parent-ids [parent]}]
                :fn-version [(event 1 {:fn-id child :constraint [:fn {} :int]})
                             (event 3 {:fn-id child :deleted-at #inst "2026"})
                             (event 4 {:fn-id child :constraint nil})
                             (event 5 {:fn-id child :name "latest"})]
                :slot [{:id slot :name "value"}]
                :fn-slot [{:id member}]
                :fn-slot-version [(event 2 (assoc address :fn-slot-id member :position 0))
                                  (event 3 (assoc address :fn-slot-id member :position 1 :fn-id child))]
                :binding [{:id a} (assoc address :id b)]
                :binding-version [(event 1 (assoc address :binding-id a :value 1))
                                  (event 2 (assoc address :binding-id a :fn-id child :value 2))
                                  (event 3 (assoc address :binding-id a :deleted-at #inst "2026"))
                                  (event 4 (assoc address :binding-id a :value 4))]
                :binding-list-item [{:id item} {:id other :binding-id b :position 0}]
                :binding-list-item-version [(event 1 {:item-id item :binding-id a :position 1})
                                            (event 2 {:item-id item :binding-id b :position 0})
                                            (event 3 {:item-id item :binding-id b :deleted-at #inst "2026"})]}
        graph (:graph (revisions/reader-history source #{}))
        without-caches #(apply dissoc % :namespace-paths (keys (lookups/per-fn-caches)))]
    (doseq [cut [4 1 3 2 5]]
      (let [rows (fn [kind id-key]
                   (let [events (group-by id-key (source (keyword (str (name kind) "-version"))))]
                     (#'revisions/rows-at source kind events cut)))
            rebuilt (lookups/build-lookups {:fns (rows :fn :fn-id)
                                            :slots (:slot source)
                                            :fn-slots (rows :fn-slot :fn-slot-id)
                                            :bindings (rows :binding :binding-id)
                                            :list-items (rows :binding-list-item :item-id)})]
        (is (= (without-caches rebuilt) (without-caches (graph cut))) (str "at revision " cut))))
    (is (identical? (graph 2) (graph 2)))
    (doseq [key (keys (lookups/per-fn-caches))]
      (is (not (identical? (key (graph 2)) (key (graph 3))))))))


(deftest branch-documentation-is-neutral-only-for-lexical-reader-comparisons
  (let [[root branch id edge] (repeatedly 4 random-uuid)
        birth {:id (random-uuid) :branch-id root :fn-id id :created-at #inst "2026-01-01" :name "sum"}
        doc (assoc birth :id (random-uuid) :branch-id branch :created-at #inst "2026-01-02" :description "Adds values")
        source {:branch [{:id root} {:id branch :base-branch-id root}] :fn [{:id id :name "sum"}]
                :fn-version [doc birth]}
        timeline #(revisions/root-reader-timeline % root)
        safe? #((:reader-isolated? (timeline %)) id)]
    (is (safe? source))
    (is (not ((:root-only? (timeline source)) id)))
    (is ((:root-only? (timeline (assoc source :fn-version [birth]))) id))
    (doseq [changed [(assoc doc :name "other") (assoc doc :input-type-fn-id (random-uuid))
                     (assoc doc :expects-effects true) (assoc doc :deleted-at #inst "2026-01-02")
                     (assoc doc :created-at #inst "2025-01-01") (assoc doc :merge-edge-id (random-uuid))]]
      (is (not (safe? (assoc source :fn-version [birth changed])))))
    (is (not (safe? (assoc source :binding [{:fn-id id :id edge}]
                           :binding-version [{:id (random-uuid) :fn-id id :binding-id edge
                                              :branch-id branch :created-at #inst "2026-01-02"}]))))))


(deftest repositioned-membership-is-visible-only-at-its-installation
  (let [[root owner slot member change] (repeatedly 5 random-uuid)
        row {:id member :fn-id owner :slot-id slot :position 0}
        first-event {:id (random-uuid) :branch-id root :fn-slot-id member :fn-id owner
                     :slot-id slot :position 0 :created-at #inst "2026-01-01"}
        installed (assoc first-event :id (random-uuid) :change-id change :change-revision 7
                         :created-at #inst "2026-01-03" :position 1)
        visible? (fn [identity-row versions cutoff]
                   ((revisions/fixed-frames {:fn-slot [identity-row] :fn-slot-version versions} root) owner cutoff))]
    (is (= installed (revisions/installed-position root [installed first-event])))
    (is (visible? row [installed first-event] (assoc installed :created-at #inst "2026-01-02")))
    (is (not (visible? row [installed first-event] first-event)))
    (is (not (visible? (assoc row :position 3) [installed first-event] installed)))
    (is (not (visible? row [installed first-event] (assoc installed :change-id (random-uuid)))))
    (doseq [changed [(assoc installed :slot-id (random-uuid))
                     (assoc installed :branch-id (random-uuid))
                     (assoc installed :fn-slot-id (random-uuid))
                     (assoc installed :position 0)
                     (assoc installed :deleted-at #inst "2026-01-04")
                     (assoc installed :input-default {:value nil})
                     (assoc installed :created-at (:created-at first-event))]]
      (is (nil? (revisions/installed-position root [first-event changed]))))))


(deftest numbered-readers-keep-the-unnumbered-prefix-out-of-births
  (let [[root branch old new sibling change] (repeatedly 6 random-uuid)
        [a b c d] [#inst "2025-01-01" #inst "2025-01-02" #inst "2025-01-03" #inst "2025-01-04"]
        timeline {:graph identity :cuts (sorted-set a b c d) :root-only? #{old new}}
        birth {:branch-id root :change-id change :change-revision 7 :created-at b}
        later (assoc birth :change-id (random-uuid) :change-revision 10 :created-at d)
        history {:fn {old [{:branch-id root :created-at a} later] new [birth]
                      sibling [(assoc birth :branch-id branch)]}
                 :binding {(random-uuid) [(assoc birth :created-at c)]}}
        read-history #(revisions/numbered-root-readers timeline % root)
        {:keys [graph cuts births latest]} (read-history history)]
    (is (= {new 7} births))
    (is (= births (:births (read-history (assoc-in history [:fn old 0 :change-id] (random-uuid))))))
    (is (= #{7 10} cuts))
    (is (= 10 latest))
    (is (= c (graph 7)))
    (is (= d (graph 10)))
    (doseq [changed [(assoc-in history [:fn new 0 :change-id] (random-uuid))
                     (assoc-in history [:fn old 1 :change-id] change)
                     (assoc-in history [:fn new 0 :change-id] nil)
                     (assoc-in history [:fn old 0 :change-id] change)
                     (assoc-in history [:fn new 0 :created-at] d)]]
      (is (nil? (read-history changed))))))


(deftest generated-projections-wait-for-every-item-in-the-same-import
  (let [[root change edge nested a b writer] (repeatedly 7 random-uuid)
        stamp {:branch-id root :change-id change :change-revision 12 :created-at #inst "2026-01-01"}
        item (fn [id parent at]
               (assoc stamp :id (random-uuid) :binding-id parent :item-id id :created-at at :ref-fn-id (random-uuid)))
        items [(item a edge #inst "2026-01-03") (item b nested #inst "2026-01-02")]
        source {:branch [{:id root}] :binding-list-item-version items}
        uses (mapv #(assoc % :expression-kind "ref" :input-binding-id (:item-id %)) items)
        projection (assoc stamp :id (random-uuid) :input-binding-id writer :expression-kind "projection"
                          :scope-path [edge a nested b])
        path [:additions :input-binding-version]
        plan (assoc-in {} path (conj uses projection))
        aligned (revisions/align-list-projections source plan)
        unchanged? (fn [s p] (= p (revisions/align-list-projections s p)))]
    (is (= (conj uses (assoc projection :created-at #inst "2026-01-03")) (get-in aligned path)))
    (is (unchanged? source aligned))
    (is (unchanged? (assoc source :binding [{:id writer}]) plan))
    (is (unchanged? (assoc source :binding-version [{:id (:id projection)}]) plan))
    (is (unchanged? source (update-in plan path conj (assoc projection :id (random-uuid)))))
    (is (unchanged? source (assoc-in plan (into path [2 :change-id]) (random-uuid))))
    (is (unchanged? source (assoc-in plan (into path [2 :author-label]) "other")))
    (is (unchanged? source (assoc-in plan (into path [2 :scope-path 2]) edge)))
    (is (unchanged? source (assoc-in plan (into path [1 :id]) (random-uuid))))
    (is (unchanged? source (assoc-in plan (into path [0 :ref-fn-id]) (random-uuid))))
    (is (unchanged? source (assoc-in plan (into path [2 :expression-kind]) "ref")))))


(deftest child-visibility-uses-branch-precedence-before-time
  (let [[root branch sibling inherited local deleted foreign] (repeatedly 7 random-uuid)
        source {:fn (mapv #(hash-map :id %) [inherited local deleted foreign])}
        parent {:id (random-uuid) :branch-id root :name "parent" :created-at #inst "2026-03-01"}
        own (assoc parent :id (random-uuid) :branch-id branch :name "local" :created-at #inst "2026-02-01")
        histories {:fn {inherited [parent] local [own parent]
                        deleted [(assoc own :deleted-at #inst "2026-02-01") parent]
                        foreign [(assoc own :branch-id sibling)]}}
        rows (#'revisions/child-rows source histories root branch)]
    (is (= {inherited "parent" local "local"} (into {} (map (juxt :id :name)) (:fn rows))))
    (is (nil? (revisions/child-views source {} root branch)))
    (is (nil? (revisions/child-views {:branch [{:id branch :base-branch-id root}] :branch-merge [{}]} {} root branch)))))
