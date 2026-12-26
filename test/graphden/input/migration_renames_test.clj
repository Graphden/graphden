(ns graphden.input.migration-renames-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.migration-renames :as renames]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as record-types]))


(defn- fixture
  []
  (let [defs [{:namespace "fixture" :name :encode :args {:value :text} :return-type :text}
              {:namespace "fixture" :name :alias :parent :encode :args {:value {:as :body :type :text}}}]
        prepared (parse/prepare-module defs {} {})
        source (update-vals (group-by :kind (parse/parse-prepared-module prepared))
                            #(mapv (fn [row] (dissoc row :kind)) %))
        owner (ids/fn-id "fixture" :alias)
        alias-id (ids/slot-id owner :body)
        member (some #(when (= alias-id (:slot-id %)) %) (:fn-slot source))
        binding (first (:binding source))
        stamps {:branch-id (random-uuid) :change-revision 3 :change-id (random-uuid)
                :created-at #inst "2026-11-21T00:00:00"}
        member-version (merge stamps member {:id (random-uuid) :fn-slot-id (:id member)})
        binding-version (merge stamps binding {:id (random-uuid) :binding-id (:id binding)})]
    (assoc source :fn-slot-version [member-version] :binding-version [binding-version])))


(deftest pure-scalar-rename-keeps-its-original-binding-and-historical-stamps
  (let [source (fixture)
        old (first (:binding source))
        old-version (first (:binding-version source))
        {:keys [exceptions additions] :as plan} (migration/plan source)
        [row] (:input-binding additions)
        [version] (:input-binding-version additions)
        alias-id (ids/slot-id (:fn-id old) :body)
        path-keys [:scope-path :target-path :projection-scope-path :projection-path :expression-kind]]
    (is (empty? exceptions) (pr-str exceptions))
    (is (= {:scope-path [] :target-path [(:slot-id old)]
            :projection-scope-path [] :projection-path [alias-id] :expression-kind "projection"}
           (select-keys row path-keys) (select-keys version path-keys)))
    (is (= (:id old) (:id row) (:input-binding-id version)
           (migration/binding-origin plan [(:fn-id old) []] [(:slot-id old)])))
    (is (= (select-keys old-version [:id :branch-id :change-revision :change-id :created-at])
           (select-keys version [:id :branch-id :change-revision :change-id :created-at])))))


(deftest published-alias-retains-a-fresh-binding-type-pin
  (let [source (fixture)
        binding (first (:binding source))
        input-alias (ids/slot-id (:fn-id binding) :body)
        operand (:slot-id binding)
        previous-type (ids/primitive-fn-id :text)
        current-pin (ids/primitive-fn-id :any)
        fresh (-> source
                  (update :slot #(mapv (fn [row]
                                         (cond-> row (= operand (:id row)) (assoc :type-fn-id current-pin))) %))
                  (assoc-in [:binding 0 :type-override-fn-id] current-pin)
                  (assoc-in [:binding-version 0 :type-override-fn-id] current-pin))
        receipt {input-alias {:physical previous-type :binding-id (:id binding) :binding-physical current-pin}}
        plan (migration/plan fresh receipt)
        changed (assoc-in fresh [:binding-version 0 :type-override-fn-id] previous-type)
        other-binding (assoc-in receipt [input-alias :binding-id] (random-uuid))
        projection (juxt :expression-kind :target-path :projection-path :type-override-fn-id)]
    (is (empty? (:exceptions plan)))
    (is (= ["projection" [operand] [input-alias] current-pin]
           (projection (first (get-in plan [:additions :input-binding])))
           (projection (first (get-in plan [:additions :input-binding-version])))))
    (is (some #(= :rename-binding-history-changed (:code %))
              (:exceptions (migration/plan changed receipt))))
    (is (some #(= :rename-projection-required (:code %))
              (:exceptions (migration/plan fresh other-binding))))))


(deftest archived-dissoc-map-rename-retains-the-nominal-map-projection
  (let [native (ids/fn-id "core.collections" :dissoc)
        input (ids/slot-id native :map)
        owner (ids/fn-id "fixture" :scrub)
        input-alias (ids/slot-id owner :result)
        type-id (ids/fn-id "core.refinements" :keyword-map)
        native-member {:id (ids/fn-slot-id native input) :fn-id native :slot-id input :position 0}
        member {:id (ids/fn-slot-id owner input-alias) :fn-id owner :slot-id input-alias :position 0}
        binding {:id (ids/binding-id owner input) :fn-id owner :slot-id input
                 :value-present false :type-override-fn-id type-id}
        branch (random-uuid)
        stamp {:branch-id branch :change-id (random-uuid) :change-revision 3
               :created-at #inst "2026-11-21T00:00:00"}
        history (merge stamp binding {:id (random-uuid) :binding-id (:id binding)})
        source {:branch [{:id branch}]
                :fn [{:id native :parent-ids [] :return-type-fn-id (ids/primitive-fn-id :jsonb)}
                     {:id owner :parent-ids [native]}
                     {:id type-id :parent-ids [] :constraint [:map :keyword :any]}]
                :slot [{:id input :name "map" :required true :type-fn-id (ids/primitive-fn-id :jsonb)}
                       {:id input-alias :name "result" :required false :type-fn-id type-id :source-slot-id input}]
                :fn-slot [native-member member]
                :fn-slot-version [(merge stamp member {:id (random-uuid) :fn-slot-id (:id member)})]
                :binding [binding] :binding-version [history]}
        projection (juxt :expression-kind :scope-path :target-path :projection-scope-path :projection-path
                         :type-override-fn-id)
        {:keys [exceptions additions]} (migration/plan source)
        [current] (:input-binding additions)
        [version] (:input-binding-version additions)]
    (is (empty? exceptions))
    (is (= ["projection" [] [input] [] [input-alias] type-id] (projection current) (projection version)))
    (is (= [(:id binding) (:id history)] [(:id current) (:id version)]))
    (let [other-domain (assoc-in source [:fn 2 :constraint] [:map :text :int])]
      (is (nil? (get-in (migration/plan other-domain) [:additions :input-binding 0 :projection-path]))))))


(deftest nominal-refinement-follows-the-original-rename-through-composed-parents
  (let [ns-label "fixture"
        definitions [{:name :encode :args {:value :text} :return-type :text}
                     {:name :body :parent :encode :args {:value {:as :body :type :text}}}
                     {:name :header :args {:header :text} :return-type :text}
                     {:name :response :parents [:body :header]}
                     {:name :source-text :refine {:base :text}}
                     {:name :stylesheet :parent :response :args {:body {:as :source :type :source-text}}}]
        records (->> definitions (mapv #(assoc % :namespace ns-label))
                     (#(parse/prepare-module % {} {})) parse/parse-prepared-module (group-by :kind))
        owner (ids/fn-id ns-label :stylesheet)
        type-id (ids/fn-id ns-label :source-text)
        public-slot (ids/slot-id owner :source)
        body-slot (ids/slot-id (ids/fn-id ns-label :body) :body)
        binding-id (ids/binding-id owner body-slot)
        branch (random-uuid)
        stamps {:branch-id branch :change-id (random-uuid) :change-revision 3
                :created-at #inst "2026-11-21T00:00:00"}
        versions (fn [kind foreign-key]
                   (mapv #(merge % stamps {:id (random-uuid) foreign-key (:id %)}) (records kind)))
        source (assoc records :branch [{:id branch}]
                      :fn-version (versions :fn :fn-id)
                      :fn-slot-version (versions :fn-slot :fn-slot-id)
                      :binding-version (versions :binding :binding-id))
        output (fn [source]
                 (let [plan (migration/plan source)]
                   [(some #(when (= binding-id (:id %)) %) (get-in plan [:additions :input-binding]))
                    (some #(when (= binding-id (:input-binding-id %)) %)
                          (get-in plan [:additions :input-binding-version]))]))
        [current historical] (output source)
        projection (juxt :expression-kind :scope-path :target-path :projection-scope-path :projection-path
                         :type-override-fn-id)]
    (is (= ["projection" [] [body-slot] [] [public-slot] type-id]
           (projection current) (projection historical)))
    (is (= (:id historical) (some #(when (= binding-id (:binding-id %)) (:id %)) (:binding-version source))))
    (is (nil? (:projection-path (first (output (update source :fn (fn [rows]
                                                                    (mapv #(cond-> % (= type-id (:id %))
                                                                                   (assoc :constraint [:eq "only"])) rows))))))))))


(deftest projection-does-not-guess-on-ambiguous-history-or-a-value-expression
  (let [source (fixture)
        different-branch (assoc-in source [:binding-version 0 :branch-id] (random-uuid))
        value-form (update-in source [:binding-version 0] assoc :value-present true :value nil)
        type-change (assoc-in source [:binding-version 0 :type-override-fn-id] (ids/primitive-fn-id :int))
        removed-membership (assoc-in source [:fn-slot-version 0 :deleted-at] #inst "2026-11-21T00:01:00")]
    (doseq [blocked [different-branch value-form type-change removed-membership]]
      (let [{:keys [exceptions additions]} (migration/plan blocked)]
        (is (some #(= :rename-projection-required (:code %)) exceptions))
        (is (nil? (get-in additions [:input-binding 0 :projection-path])))))))


(deftest position-changes-require-an-atomic-live-origin-and-comparable-branch-history
  (let [source (fixture)
        binding-id (:id (first (:binding source)))
        [birth] (:fn-slot-version source)
        root (:branch-id birth)
        child (random-uuid)
        edit (assoc birth :id (random-uuid) :branch-id child :created-at #inst "2026-11-21T00:02:00"
                    :change-revision 4 :change-id (random-uuid) :position 1)
        base (-> source
                 (assoc :branch [{:id root} {:id child :base-branch-id root}])
                 (assoc-in [:binding-version 0 :created-at] #inst "2026-11-21T00:00:01")
                 (update :fn-slot-version conj edit))
        {:keys [exceptions additions]} (migration/plan base)]
    (is (empty? exceptions))
    (is (= [(:id (first (:binding-version base)))] (mapv :id (:input-binding-version additions))))
    (is (empty? (:exceptions (migration/plan (assoc base :branch-merge [{:source-branch-id (random-uuid)
                                                                         :target-branch-id (random-uuid)}])))))
    (doseq [[code changed] [[:rename-atomic-origin-required (assoc-in base [:binding-version 0 :change-id] (random-uuid))]
                            [:rename-atomic-origin-required (assoc-in base [:binding-version 0 :change-revision] nil)]
                            [:rename-atomic-origin-required (assoc-in base [:binding-version 0 :author-id] "other")]
                            [:rename-atomic-origin-required (assoc-in base [:binding-version 0 :deleted-at] (:created-at edit))]
                            [:rename-position-history-required (assoc-in base [:fn-slot-version 1 :deleted-at] (:created-at edit))]
                            [:rename-position-history-required (assoc-in base [:fn-slot-version 1 :change-revision] 3)]
                            [:rename-position-history-required (assoc-in base [:fn-slot-version 1 :created-at] (:created-at birth))]
                            [:rename-branch-origin-required (assoc-in base [:branch 1 :base-branch-id] (random-uuid))]
                            [:rename-merge-cutoff-required (assoc base :branch-merge [{:source-branch-id child :target-branch-id root}])]
                            [:rename-binding-history-changed (assoc-in base [:binding-version 0 :value-present] true)]]]
      (let [{:keys [exceptions additions]} (migration/plan changed)
            expected {:code code :entity :binding :id binding-id}]
        (is (some #{expected} exceptions))
        (is (nil? (get-in additions [:input-binding 0 :projection-path])))))))


(deftest unrevisioned-root-alias-precedes-every-use-of-its-projection
  (let [raw (fixture)
        [writer] (:binding-version raw)
        root (:branch-id writer)
        owner (:fn-id writer)
        birth #inst "2026-08-01T00:00:00"
        field #inst "2026-08-01T00:00:01"
        bound-at #inst "2026-08-01T00:00:02"
        stamp #(assoc %1 :created-at %2 :change-id nil :change-revision nil)
        source (-> raw
                   (assoc :branch [{:id root}]
                          :fn-version [(stamp {:id (random-uuid) :branch-id root :fn-id owner} birth)])
                   (update-in [:fn-slot-version 0] stamp field)
                   (update-in [:binding-version 0] stamp bound-at))
        {:keys [exceptions additions]} (migration/plan source)
        [projection] (:input-binding-version additions)]
    (is (empty? exceptions) (pr-str exceptions))
    (is (= [(ids/slot-id owner :body)] (:projection-path projection)))
    (is (= [(:id writer) root bound-at nil nil]
           ((juxt :id :branch-id :created-at :change-id :change-revision) projection)))
    (is (= field (get-in additions [:fn-slot-version 0 :created-at])))
    (let [change (random-uuid)
          stamped (reduce #(assoc-in %1 [%2 0 :change-id] change)
                          source [:fn-version :fn-slot-version :binding-version])
          plan (migration/plan stamped)]
      (is (empty? (:exceptions plan)))
      (is (= (assoc projection :change-id change) (get-in plan [:additions :input-binding-version 0])))
      (is (some #(= :rename-atomic-origin-required (:code %))
                (:exceptions (migration/plan (assoc-in stamped [:fn-version 0 :change-id] (random-uuid)))))))
    (let [base (random-uuid)
          fork (assoc source :branch [{:id root :base-branch-id base} {:id base}])
          edit (assoc (first (:fn-version source)) :description "updated" :id (random-uuid)
                      :created-at #inst "2026-08-01T00:00:03")
          changed #(update fork :fn-version conj %)]
      (let [output (assoc edit :return-type-fn-id (record-types/resolve-type-ref :text {}))
            snapshot (changed output)
            plan (migration/plan snapshot)
            versions (:fn-version (migration/target-snapshot snapshot plan))
            stored (first (filter #(= (:id output) (:id %)) versions))]
        (is (empty? (:exceptions plan)))
        (is (= [projection] (get-in plan [:additions :input-binding-version])))
        (is (= output (select-keys stored (keys output)))))
      (doseq [snapshot [fork (changed edit)]]
        (let [plan (migration/plan snapshot)]
          (is (empty? (:exceptions plan)))
          (is (= [projection] (get-in plan [:additions :input-binding-version])))))
      (doseq [snapshot [(changed (assoc edit :parent-ids [(random-uuid)]))
                        (changed (assoc edit :input-type-fn-id (random-uuid)))
                        (changed (assoc edit :lambda-params ["body"]))
                        (changed (assoc edit :created-at field))
                        (changed (assoc edit :branch-id base))
                        (assoc-in fork [:branch 1 :base-branch-id] root)
                        (assoc-in fork [:binding-version 0 :branch-id] base)]]
        (is (some #(= :rename-atomic-origin-required (:code %)) (:exceptions (migration/plan snapshot))))))
    (doseq [changed [(assoc-in source [:fn-slot-version 0 :created-at] birth)
                     (assoc-in source [:binding-version 0 :created-at] birth)
                     (assoc-in source [:binding-version 0 :change-id] (random-uuid))
                     (assoc-in source [:fn-version 0 :change-revision] 1)
                     (assoc-in source [:fn-version 0 :deleted-at] field)
                     (assoc-in source [:fn-slot-version 0 :author-label] "other")
                     (assoc-in source [:fn-slot-version 0 :branch-id] (random-uuid))
                     (assoc-in source [:branch 0 :base-branch-id] (random-uuid))
                     (assoc source :branch-merge [{:target-branch-id root}])
                     (update source :fn-version into (:fn-version source))
                     (update source :fn-slot-version into (:fn-slot-version source))
                     (update source :binding-version into (:binding-version source))]]
      (let [plan (migration/plan changed)]
        (is (some #(= :rename-atomic-origin-required (:code %)) (:exceptions plan)))
        (is (nil? (get-in plan [:additions :input-binding-version 0 :projection-path])))))))


(deftest historical-callable-pins-preserve-independent-binders
  (let [[branch owner slot edge] (repeatedly 4 random-uuid)
        type-row (fn [t] {:id (record-types/resolve-type-ref t {}) :constraint t})
        old (type-row '[:fn {:arg a} b])
        current (type-row '[:fn {:arg b} c])
        pin {:id edge :fn-id owner :slot-id slot :type-override-fn-id (:id old)}
        birth {:id (random-uuid) :branch-id branch :created-at #inst "2026-01-01"}
        start (assoc (merge birth pin) :id (random-uuid) :binding-id edge)
        end (assoc start :id (random-uuid) :created-at #inst "2026-01-02" :type-override-fn-id (:id current))
        proof (fn [row events]
                (#'renames/historical-callable-pin?
                 {:branches {branch nil} :fns {(:id old) old (:id row) row}}
                 pin birth events (:id row) (constantly true)))]
    (is (proof current [end start]))
    (doseq [changed [(assoc end :branch-id (random-uuid))
                     (assoc end :created-at (:created-at birth))
                     (assoc end :ref-fn-id (random-uuid))
                     (assoc end :deleted-at (:created-at end))
                     (assoc end :slot-id (random-uuid))
                     (assoc end :change-revision 1)
                     (assoc end :id (:id start))]]
      (is (not (proof current [start changed]))))
    (doseq [t '[[:fn {:arg b} b] [:fn {:other b} c] [:fn {:arg :text} c] [:fn {:arg b} c #{}]]]
      (let [row (type-row t)]
        (is (not (proof row [start (assoc end :type-override-fn-id (:id row))])))))))


(deftest a-later-root-edit-can-bind-an-existing-input-without-backdating-it
  (let [raw (fixture)
        [writer] (:binding-version raw)
        [member] (:fn-slot-version raw)
        root (:branch-id writer)
        owner (:fn-id writer)
        first-edit {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-08-01"}
        next-edit (merge first-edit (select-keys writer [:change-id :change-revision])
                         {:id (random-uuid) :created-at #inst "2026-11-20" :description "updated"})
        field (assoc member :change-id nil :change-revision nil :created-at #inst "2026-08-02")
        moved (assoc member :id (random-uuid) :position 2 :created-at #inst "2026-11-20T01:00:00")
        base (assoc raw :branch [{:id root}] :fn-version [next-edit first-edit] :fn-slot-version [field])
        changed (update base :fn-slot-version conj moved)]
    (doseq [snapshot [base changed]]
      (let [plan (migration/plan snapshot)
            projection (first (get-in plan [:additions :input-binding-version]))]
        (is (empty? (:exceptions plan)))
        (is (= (:id writer) (:id projection)))
        (is (= (:created-at writer) (:created-at projection)))
        (is (= [(ids/slot-id owner :body)] (:projection-path projection)))
        (is (= (set (map (juxt :created-at :position) (:fn-slot-version snapshot)))
               (set (map (juxt :created-at :position) (get-in plan [:additions :fn-slot-version])))))))
    (doseq [snapshot [(assoc-in base [:fn-version 0 :lambda-params] ["body"])
                      (assoc-in base [:fn-version 0 :change-id] (random-uuid))
                      (assoc-in base [:fn-version 0 :created-at] (:created-at writer))
                      (assoc-in base [:fn-slot-version 0 :created-at] #inst "2026-12-01")
                      (assoc-in base [:fn-slot-version 0 :deleted-at] #inst "2026-11-19")
                      (assoc-in base [:binding-version 0 :author-label] "other")
                      (assoc-in base [:fn-slot-version 0 :branch-id] (random-uuid))
                      (assoc base :branch-merge [{:target-branch-id root}])]]
      (is (some #(= :rename-atomic-origin-required (:code %)) (:exceptions (migration/plan snapshot)))))))


(deftest staged-owner-edits-keep-the-first-projection-at-its-own-stamp
  (let [raw (fixture)
        [writer] (:binding-version raw)
        [member] (:fn-slot-version raw)
        root (:branch-id writer)
        owner (:fn-id writer)
        initial {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-08-01"
                 :change-revision 1 :change-id (random-uuid)}
        edit (merge initial (select-keys writer [:change-id :change-revision])
                    {:id (random-uuid) :created-at #inst "2026-11-20" :lambda-params ["body"]})
        field (merge member (select-keys initial [:change-id :change-revision]) {:created-at #inst "2026-08-02"})
        named (assoc raw :branch [{:id root}] :fn-version [edit initial] :fn-slot-version [field])
        clear-stamp #(dissoc % :change-id :change-revision)
        retired (-> named
                    (update-in [:fn-version 1] assoc :return-type-fn-id (:type-override-fn-id writer))
                    (update-in [:fn-version 0] dissoc :lambda-params)
                    (update :fn-version #(mapv clear-stamp %))
                    (update :fn-slot-version #(mapv clear-stamp %))
                    (update :binding-version #(mapv clear-stamp %)))]
    (doseq [snapshot [named retired]]
      (let [plan (migration/plan snapshot)
            versions (get-in plan [:additions :input-binding-version])]
        (is (empty? (:exceptions plan)))
        (is (= [[(:id writer) (:created-at writer) [(ids/slot-id owner :body)]]]
               (mapv (juxt :id :created-at :projection-path) versions)))))
    (doseq [snapshot [(assoc-in named [:fn-version 0 :lambda-params] ["outside"])
                      (assoc-in named [:fn-version 0 :lambda-params] ["body" "other"])
                      (assoc-in named [:fn-version 0 :expects-effects] #{:db})
                      (assoc-in named [:fn-version 0 :created-at] #inst "2026-11-22")
                      (assoc-in named [:fn-version 1 :change-id] (random-uuid))
                      (assoc-in retired [:fn-version 1 :return-type-fn-id] (random-uuid))
                      (assoc-in retired [:fn-version 0 :return-type-fn-id] (random-uuid))
                      (assoc-in retired [:fn-version 0 :lambda-params] ["body"])]]
      (is (some #(= :rename-atomic-origin-required (:code %)) (:exceptions (migration/plan snapshot)))))))


(defn- editor-rename
  []
  (let [source (fixture)
        binding (-> (first (:binding source))
                    (assoc :id (random-uuid))
                    (dissoc :type-override-fn-id))
        owner (:fn-id binding)
        alias-id (ids/slot-id owner :body)]
    (-> source
        (dissoc :binding-version :fn-slot-version)
        (assoc :binding [binding])
        (update :slot #(mapv (fn [s]
                               (cond-> (assoc s :required true)
                                 (= alias-id (:id s)) (dissoc :description))) %)))))


(deftest editor-rename-retains-the-required-native-field
  (let [source (editor-rename)
        binding (first (:binding source))
        alias-id (ids/slot-id (:fn-id binding) :body)
        result (migration/plan source)
        [row] (get-in result [:additions :input-binding])]
    (is (empty? (:exceptions result)))
    (is (= (:id binding) (:id row)))
    (is (= [alias-id] (:projection-path row)))
    (is (= [(:slot-id binding)] (:target-path row)))
    (is (empty? (get-in result [:additions :input-binding-version])))
    (doseq [changed [(update source :slot #(mapv (fn [s] (cond-> s (= (:slot-id binding) (:id s)) (assoc :required false))) %))
                     (assoc-in source [:binding 0 :type-override-fn-id] (ids/primitive-fn-id :text))
                     (update source :binding conj (assoc binding :id (random-uuid)))]]
      (is (some #(= :rename-projection-required (:code %)) (:exceptions (migration/plan changed)))))))


(deftest editor-rename-on-a-fork-starts-when-the-name-appears
  (let [source (editor-rename)
        binding (first (:binding source))
        owner (:fn-id binding)
        alias-id (ids/slot-id owner :body)
        member (first (filter #(= alias-id (:slot-id %)) (:fn-slot source)))
        root (random-uuid)
        fork (random-uuid)
        stamp (fn [at] {:id (random-uuid) :branch-id fork :created-at at :author-label "editor"})
        writer (merge binding (stamp #inst "2026-01-02") {:binding-id (:id binding)})
        field (merge member (stamp #inst "2026-01-03") {:fn-slot-id (:id member)})
        snapshot (assoc source :branch [{:id root} {:id fork :base-branch-id root}]
                        :fn-version [(assoc (stamp #inst "2026-01-01") :fn-id owner)]
                        :binding-version [writer] :fn-slot-version [field])
        result (migration/plan snapshot)
        [before after] (get-in result [:additions :input-binding-version])]
    (is (empty? (:exceptions result)))
    (is (= (migration/path-binding {} writer true) before))
    (is (= [alias-id] (:projection-path after)))
    (is (= (:created-at field) (:created-at after)))
    (is (= fork (:branch-id after)))
    (is (= (:id binding) (:input-binding-id before) (:input-binding-id after)))
    (is (= (migration/derived-id :rename-projection (:id writer) (:id field)) (:id after)))
    (doseq [changed [(assoc-in snapshot [:fn-slot-version 0 :branch-id] root)
                     (assoc-in snapshot [:binding-version 0 :deleted-at] (:created-at field))
                     (assoc-in snapshot [:fn-slot-version 0 :author-label] "other")
                     (assoc-in snapshot [:fn-slot-version 0 :created-at] (:created-at writer))
                     (assoc snapshot :branch-merge [{:source-branch-id fork :target-branch-id root}])
                     (update snapshot :binding-version conj (assoc writer :id (random-uuid)))]]
      (is (some #(= :rename-projection-required (:code %)) (:exceptions (migration/plan changed)))))))


(deftest branch-local-record-lookup-keeps-the-pin-on-each-version
  (let [[parent fork owner slot port base narrow] (repeatedly 7 random-uuid)
        event (fn [instant] {:id (random-uuid) :branch-id fork :created-at instant :fn-id owner})
        membership {:id (random-uuid) :fn-id owner :slot-id port}
        member (assoc (event #inst "2026-10-02") :fn-slot-id (:id membership) :slot-id port)
        binding {:id (random-uuid) :fn-id owner :slot-id slot :type-override-fn-id base :value-present false}
        pin (fn [instant type]
              (assoc (event instant) :binding-id (:id binding) :slot-id slot
                     :type-override-fn-id type :value-present false))
        topology {:branches {parent nil fork parent} :merge-branches #{}
                  :fn-versions {owner [(event #inst "2026-10-01")]} :by-owner {owner [membership]}}
        shapes {base {:field :any} narrow {:field :text}}
        versions [(pin #inst "2026-10-03" base) (pin #inst "2026-10-04" narrow) (pin #inst "2026-10-05" base)]
        prove (fn [ctx types rows]
                (#'renames/refined-record-pins ctx types membership binding [member] rows))
        proof (prove topology shapes versions)
        result (#'migration/alias-pin (assoc proof :alias-id port))
        pins (:versions result)]
    (is (= [base narrow base] (mapv :type-override-fn-id pins)))
    (is (= (mapv :created-at versions) (mapv :created-at pins)))
    (is (= 3 (count (set (map :id pins)))))
    (is (every? #(= [fork [port] (:id (:row result))] (mapv % [:branch-id :target-path :input-binding-id])) pins))
    (is (nil? (prove (assoc topology :merge-branches #{fork}) shapes versions)))
    (is (nil? (prove topology (assoc shapes base {:field :int}) versions)))
    (doseq [mutation [{:branch-id parent} {:slot-id (random-uuid)} {:value-present true}
                      {:created-at #inst "2026-10-03"} {:created-at #inst "2026-09-11"} {:change-revision 1}]]
      (is (nil? (prove topology shapes (update versions 1 merge mutation)))))))
