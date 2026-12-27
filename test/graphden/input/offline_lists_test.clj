(ns graphden.input.offline-lists-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.list-records :as records]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.input.offline-list-permutations :as permutations]
    [graphden.input.offline-lists :as lists]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as types]))


(defn- fixture
  []
  (let [[root owner slot edge] (repeatedly 4 random-uuid)
        binding {:id edge :fn-id owner :slot-id slot :list-append true :list-closed true}
        items (mapv (fn [n] {:id (random-uuid) :position n :binding-id edge :value (str n)}) [0 1])
        fragment (builder/resolved-fragment binding items)
        field {:id slot :type [:list :text] :type-id (types/resolve-type-ref [:list :text] {})}
        stamp {:branch-id root :binding-id edge :created-at #inst "2026-01-01T00:00:00"}
        birth (assoc (merge binding stamp) :id (random-uuid))
        batch (mapv #(assoc (merge % stamp) :id (random-uuid) :item-id (:id %)
                            :created-at #inst "2026-01-01T00:00:01") items)]
    {:fields {slot field} :names {} :fragments {edge fragment}
     :root-branch root :binding-versions {edge [birth]} :item-versions (group-by :item-id batch)}))


(deftest historical-list-keeps-empty-and-populated-layouts
  (let [{:keys [fragments fields binding-versions item-versions] :as ctx} (fixture)
        [[edge {:keys [builder-id tail-id] :as fragment}]] (seq fragments)
        birth (first (binding-versions edge))
        batch (mapv #(first (item-versions (:id %))) (:items fragment))
        rows (#'lists/lower-chain ctx [edge])
        earlier (records/materialize-chain [(assoc fragment :items [])] (first (vals fields)) {})
        initial (records/replay-constructor-versions [(assoc fragment :items [])] earlier [birth])
        versions (filter #(= :fn-slot-version (:kind %)) rows)]
    (is (= (set initial) (set (filter #(and (= (:created-at birth) (:created-at %))
                                            (not= (:id birth) (:id %))) rows))))
    (is (= [0 2] (mapv :position (sort-by :created-at (filter #(= tail-id (:slot-id %)) versions)))))
    (is (= 4 (count versions)))
    (is (= 2 (count (filter #(and (= :fn-version (:kind %)) (= builder-id (:fn-id %))) rows))))
    (is (= (mapv :id batch)
           (mapv :id (filter #(some #{(:input-binding-id %)} (map :item-id batch)) rows))))
    (is (not-any? :change-revision rows))
    (is (= rows (#'lists/lower-chain ctx [edge])))))


(deftest old-list-rejects-ambiguous-operand-history
  (let [{:keys [fragments item-versions] :as ctx} (fixture)
        [edge] (keys fragments)
        item (:id (first (:items (fragments edge))))
        change #(update-in ctx [:item-versions item 0] merge %)]
    (doseq [changed [(change {:change-revision 1})
                     (change {:change-id (random-uuid)})
                     (change {:created-at #inst "2025-01-01T00:00:00"})
                     (change {:created-at #inst "2026-01-01T00:00:02"})
                     (change {:deleted-at #inst "2026-01-01T00:00:03"})
                     (change {:author-id "another"})
                     (change {:branch-id (random-uuid)})
                     (update-in ctx [:item-versions item] into (item-versions item))
                     (update ctx :item-versions dissoc item)]]
      (is (thrown? clojure.lang.ExceptionInfo (#'lists/lower-chain changed [edge]))))))


(deftest an-unresolved-sibling-keeps-its-issue-without-losing-proven-rows
  (let [{:keys [binding-versions item-versions fields] :as ctx} (fixture)
        [[edge [birth]]] (seq binding-versions)
        good (assoc birth :id edge)
        bad (assoc good :id (random-uuid) :fn-id (random-uuid))
        items (mapv #(assoc % :id (:item-id %)) (sort-by :position (map first (vals item-versions))))
        ports (fn [id]
                (if (= id (:fn-id good))
                  [{:list-binding-ids [edge] :items items}]
                  (throw (ex-info "Unknown callback" {:type :compile/invalid-lambda-params}))))
        result (#'lists/replay-chains [bad good] ports {edge items}
                                      (assoc ctx :definitions {} :owner-versions {})
                                      {:fields fields :names {}})]
    (is (= [{:code :compile/invalid-lambda-params :entity :binding :id (:id bad)}] (:issues result)))
    (is (= #{edge} (:bindings result)))
    (is (= (set (#'lists/lower-chain ctx [edge])) (set (:rows result))))))


(deftest successive-prefixes-retain-content-edits-without-extra-layout-versions
  (let [{:keys [fragments item-versions] :as ctx} (fixture)
        [[edge {:keys [tail-id builder-id items]}]] (seq fragments)
        [a b] (map :id items)
        edited (assoc (first (item-versions a)) :value "changed" :created-at #inst "2026-01-01T00:00:03"
                      :id (random-uuid))
        input (-> ctx
                  (assoc-in [:item-versions b 0 :created-at] #inst "2026-01-01T00:00:02")
                  (update-in [:item-versions a] #(into [edited] %)))
        rows (sort-by :created-at (#'lists/lower-chain input [edge]))
        versions (filter #(= :fn-slot-version (:kind %)) rows)
        signature (filter #(and (= :fn-version (:kind %)) (= builder-id (:fn-id %))) rows)
        writes (filter #(= a (:input-binding-id %)) rows)]
    (is (= [0 1 2] (mapv :position (filter #(= tail-id (:slot-id %)) versions))))
    (is (= [0 1 2] (mapv #(count (nth (:constraint %) 5)) signature)))
    (is (= ["0" "changed"] (mapv :value writes)))
    (is (= (:id edited) (:id (last writes))))
    (is (thrown? clojure.lang.ExceptionInfo
          (#'lists/lower-chain (assoc-in input [:item-versions a 0 :position] 1) [edge])))))


(deftest branch-local-constructors-never-create-a-root-version
  (let [{:keys [fragments] :as ctx} (fixture)
        [edge] (keys fragments)
        branch (random-uuid)
        move #(update-vals % (fn [versions] (mapv (fn [v] (assoc v :branch-id branch)) versions)))
        local (-> ctx (update :binding-versions move) (update :item-versions move))
        created (get-in local [:binding-versions edge 0 :created-at])
        together (update local :item-versions update-vals #(assoc-in % [0 :created-at] created))
        versions #(filter :branch-id (#'lists/lower-chain % [edge]))]
    (doseq [[source n] [[local 2] [together 1]]]
      (let [rows (versions source)]
        (is (= #{branch} (set (map :branch-id rows))))
        (is (= n (count (filter #(and (= :fn-version (:kind %)) (= (:builder-id (fragments edge)) (:fn-id %))) rows))))
        (is (every? (set (map :id rows)) (map :id (mapcat val (:item-versions source)))))))
    (is (thrown? clojure.lang.ExceptionInfo (versions (assoc local :item-versions (:item-versions ctx)))))))


(deftest historical-batches-retain-their-authors-across-later-versioned-edits
  (let [{:keys [fragments] :as ctx} (fixture)
        [[edge {:keys [builder-id items]}]] (seq fragments)
        [a b] (map :id items)
        late #inst "2026-01-01T00:00:02"
        ctx (-> ctx
                (assoc-in [:item-versions a 0 :author-label] "first")
                (assoc-in [:item-versions b 0 :author-label] "second")
                (assoc-in [:item-versions b 0 :created-at] late))
        edit (assoc (get-in ctx [:item-versions a 0]) :id (random-uuid) :author-label "third"
                    :created-at #inst "2026-01-01T00:00:03" :value "edited"
                    :change-id (random-uuid) :change-revision 7)
        replay #(#'lists/lower-chain (update-in ctx [:item-versions a] conj %) [edge])
        rows (replay edit)
        builders (filter #(and (= :fn-version (:kind %)) (= builder-id (:fn-id %))) rows)
        [actual & extra] (filter #(= (:id edit) (:id %)) rows)]
    (is (= [nil "first" "second"] (mapv :author-label (sort-by :created-at builders))))
    (is (empty? extra))
    (is (= ["third" "edited" (:change-id edit) 7] (mapv actual [:author-label :value :change-id :change-revision])))
    (doseq [changed [(assoc edit :created-at #inst "2025-12-31") (dissoc edit :change-id)
                     (assoc edit :position 4) (assoc edit :branch-id (random-uuid))]]
      (is (thrown? clojure.lang.ExceptionInfo (replay changed))))))


(deftest historical-close-preserves-the-open-prefix-and-stamps-only-the-seal
  (let [{:keys [fragments binding-versions] :as ctx} (fixture)
        [[edge {:keys [builder-id] :as fragment}]] (seq fragments)
        start (dissoc (first (binding-versions edge)) :list-closed)
        close (assoc start :id (random-uuid) :list-closed true :created-at #inst "2026-01-03")
        migrate (fn [versions]
                  (#'lists/lower-chain (assoc-in ctx [:binding-versions edge] versions) [edge]))
        rows (migrate [close start])
        seal (:id (builder/empty-tail-binding fragment))
        events (fn [key id] (sort-by :created-at (filter #(= id (key %)) rows)))
        states (events :fn-id builder-id)
        constructors (filter #(= :fn-version (:kind %)) states)]
    (is (= rows (migrate [start close])))
    (is (= [(:id start) (:id close)] (mapv :id (events :input-binding-id edge))))
    (is (= [(:created-at close)] (mapv :created-at (events :input-binding-id seal))))
    (is (= [true true false] (mapv #(boolean (receipt/append-only? (:constraint %))) constructors)))
    (is (= (:created-at close) (:created-at (last constructors))))
    (is (= [] (:value (first (events :input-binding-id seal)))))
    (doseq [changed [(assoc close :branch-id (random-uuid))
                     (assoc close :id (:id start))
                     (assoc close :slot-id (random-uuid))
                     (assoc close :created-at #inst "2026-01-01T00:00:00.500")
                     (assoc close :deleted-at (:created-at close))
                     (assoc close :change-revision 1 :change-id (random-uuid))]]
      (is (thrown? clojure.lang.ExceptionInfo (migrate [start changed]))))))


(deftest identity-only-lists-never-invent-version-history
  (let [{:keys [fragments] :as ctx} (fixture)
        [[edge {:keys [owner-id items]}]] (seq fragments)
        base (assoc ctx :identity-owners #{owner-id} :binding-versions {} :item-versions {})
        replay #(#'lists/lower-chain % [edge])
        rows (replay base)]
    (is (uuid? owner-id))
    (is (every? (set (map :id rows)) (cons edge (map :id items))))
    (is (not-any? #(or (:created-at %) (:branch-id %) (:change-revision %)) rows))
    (doseq [changed [(dissoc base :identity-owners)
                     (assoc-in base [:fragments edge :items 0]
                               {:id (:id (first items)) :kind :ref :fn-id (random-uuid)})
                     (assoc base :identity-owners #{(random-uuid)})
                     (assoc base :binding-versions (:binding-versions ctx))
                     (assoc base :item-versions (:item-versions ctx))]]
      (is (thrown? clojure.lang.ExceptionInfo (replay changed))))))


(deftest single-change-before-revisions-keeps-its-physical-batches
  (let [{:keys [fragments] :as ctx} (fixture)
        [[edge {:keys [items builder-id]}]] (seq fragments)
        change (random-uuid)
        stamp #(update-vals % (fn [vs] (mapv (fn [v] (assoc v :change-id change)) vs)))
        source (-> ctx (update :binding-versions stamp) (update :item-versions stamp))
        replay #(#'lists/lower-chain % [edge])
        states (filter #(and (= builder-id (:fn-id %)) (= :fn-version (:kind %))) (replay source))
        item (:id (first items))]
    (is (= 2 (count (set (map :created-at states)))))
    (is (= #{change} (set (map :change-id states))))
    (is (every? (comp nil? :change-revision) states))
    (doseq [changed [{:change-id nil} {:change-id (random-uuid)}
                     {:author-id "another"} {:change-revision 1}]]
      (is (thrown? clojure.lang.ExceptionInfo (replay (update-in source [:item-versions item 0] merge changed)))))))


(deftest historical-prefixes-can-cross-the-start-of-revision-tracking
  (let [{:keys [fragments] :as ctx} (fixture)
        [[edge {:keys [items builder-id]}]] (seq fragments)
        [a b] (map :id items)
        early {:change-id (random-uuid) :author-label "first"}
        late {:change-id (random-uuid) :change-revision 9 :author-label "second"
              :created-at #inst "2026-01-02"}
        replay (fn [x y]
                 (#'lists/lower-chain (-> ctx
                                          (update-in [:item-versions a 0] merge x)
                                          (update-in [:item-versions b 0] merge y)) [edge]))
        states (filter #(and (= builder-id (:fn-id %)) (= :fn-version (:kind %))) (replay early late))]
    (is (= [nil (:change-id early) (:change-id late)] (mapv :change-id (sort-by :created-at states))))
    (is (= [nil nil 9] (mapv :change-revision (sort-by :created-at states))))
    (doseq [[x y] [[early (dissoc late :change-id :change-revision)]
                   [early (assoc late :change-id (:change-id early))]
                   [(assoc early :change-revision 10) late]
                   [(assoc early :change-revision 9) late]]]
      (is (thrown? clojure.lang.ExceptionInfo (replay x y))))))


(deftest resolving-a-stale-lambda-keeps-the-original-operand-and-every-edit
  (let [[root owner edge slot item old new] (repeatedly 7 random-uuid)
        writer {:id edge :fn-id owner :slot-id slot :list-append true}
        operand {:id item :binding-id edge :position 0 :ref-fn-id old}
        current (assoc operand :ref-fn-id new)
        start (assoc writer :branch-id root :binding-id edge :id (random-uuid) :created-at #inst "2026-01-01")
        birth (assoc operand :branch-id root :item-id item :id (random-uuid) :created-at #inst "2026-01-02")
        edit (assoc birth :id (random-uuid) :ref-fn-id new :created-at #inst "2026-01-03")
        history {:root-branch root :binding-versions {edge [start]} :item-versions {item [edit birth]}}
        resolved {:list-binding-ids [edge] :items [current]}
        snapshot {:bindings {edge writer} :items {edge [current]} :resolve-ports (constantly [resolved])}
        attempt (fn [issue ctx view]
                  (#'lists/list-ports (fn [_] (throw (ex-info "Cannot resolve" {:type issue})))
                                      (assoc ctx :visible (delay view)) writer [operand]))
        run #(attempt :compile/invalid-lambda-params %1 %2)
        ports (run history snapshot)
        fragment (#'lists/fragment ports [operand] writer)
        field {:id slot :type [:list :text] :type-id (types/resolve-type-ref [:list :text] {})}
        rows (#'lists/lower-chain (assoc history :fields {slot field} :names {} :fragments {edge fragment}) [edge])
        versions (filter #(= item (:input-binding-id %)) rows)]
    (is (= old (get-in ports [0 :items 0 :ref-fn-id])))
    (is (= (mapv (juxt :id :ref-fn-id :created-at) [birth edit])
           (mapv (juxt :id :ref-fn-id :created-at) (sort-by :created-at versions))))
    (is (thrown? clojure.lang.ExceptionInfo (attempt :compile/other history snapshot)))
    (doseq [changed [(assoc-in history [:item-versions item 0 :position] 1)
                     (assoc-in history [:item-versions item 0 :branch-id] (random-uuid))
                     (assoc-in history [:item-versions item 1 :ref-fn-id] new)
                     (assoc-in history [:item-versions item 0 :deleted-at] #inst "2026-01-04")
                     (update-in history [:binding-versions edge] conj start)]]
      (is (thrown? clojure.lang.ExceptionInfo (run changed snapshot))))
    (doseq [changed [(assoc-in snapshot [:bindings edge :slot-id] (random-uuid))
                     (assoc-in snapshot [:items edge 0 :ref-fn-id] old)
                     (assoc snapshot :resolve-ports (constantly [resolved resolved]))
                     nil]]
      (is (thrown? clojure.lang.ExceptionInfo (run history changed))))))


(deftest replacing-an-empty-append-preserves-both-writers
  (let [{:keys [fragments binding-versions] :as ctx} (fixture)
        [[edge fragment]] (seq fragments)
        birth (first (binding-versions edge))
        reference (random-uuid)
        edit (assoc (dissoc birth :list-append :list-closed) :id (random-uuid)
                    :created-at #inst "2026-01-03" :ref-fn-id reference :value-present false)
        empty-chain (-> ctx
                        (assoc-in [:fragments edge :items] [])
                        (assoc-in [:binding-versions edge] [edit birth])
                        (assoc :item-versions {}))
        rows (#'lists/lower-chain empty-chain [edge])
        versions (sort-by :created-at (filter #(= edge (:input-binding-id %)) rows))]
    (is (= [(:id birth) (:id edit)] (mapv :id versions)))
    (is (= [(:builder-id fragment) reference] (mapv :ref-fn-id versions)))
    (is (= [[] []] (mapv :scope-path versions)))
    (is (= [(:created-at birth) (:created-at edit)] (mapv :created-at versions)))
    (is (not-any? #(and (= :fn-version (:kind %)) (= (:created-at edit) (:created-at %))) rows))
    (doseq [[key bad] [[:slot-id (random-uuid)] [:fn-id (random-uuid)] [:value false] [:deleted-at #inst "2026-01-04"]]]
      (is (thrown? clojure.lang.ExceptionInfo
            (doall (#'lists/lower-chain (assoc-in empty-chain [:binding-versions edge 0 key] bad) [edge])))))))


(deftest redundant-marker-type-needs-an-older-owned-domain
  (let [[owner root member] (repeatedly 3 random-uuid)
        field (ids/slot-id owner :path)
        text (types/resolve-type-ref :text {})
        membership {:id member :slot-id field :fn-id owner :position 0}
        event (assoc membership :id (random-uuid) :branch-id root :fn-slot-id member :created-at #inst "2026-01-01")
        ctx {:root-branch root :member-events {member [event]}
             :fields {field {:row {:id field :name "path" :required false :type-fn-id text}
                             :membership membership :canonical? true :type :text :type-id text}}}
        item {:source-id field :source-marker {:as :path}}
        birth {:id (random-uuid) :branch-id root :value {:as :path} :created-at #inst "2026-01-02"}
        edit (assoc birth :id (random-uuid) :value {:as :path :type :text} :created-at #inst "2026-01-03")
        history [edit birth]
        replay (fn [ctx history] (#'lists/annotated-versions ctx owner item history))]
    (is (= [(assoc edit :value (:value birth)) birth] (replay ctx history)))
    (doseq [[path value] [[[:member-events member 0 :created-at] (:created-at birth)]
                          [[:member-events member 0 :branch-id] (random-uuid)]
                          [[:member-events member] [event event]]
                          [[:fields field :canonical?] false]
                          [[:fields field :row :type-fn-id] (random-uuid)]]]
      (is (= history (replay (assoc-in ctx path value) history))))
    (doseq [marker [{:as :other :type :text} {:as :path :type :int} {:as :path :type :text :required false}]]
      (let [changed [(assoc edit :value marker) birth]]
        (is (= changed (replay ctx changed)))))))


(deftest positional-reader-and-reference-exchange-roles-at-one-stamp
  (let [{:keys [root-branch fragments] :as base} (fixture)
        [edge {:keys [owner-id target-id items]}] (first fragments)
        [a b] (map :id items)
        target (random-uuid)
        field (ids/slot-id owner-id :name)
        member (fn [owner label]
                 (let [slot (ids/slot-id owner label)]
                   {:id (ids/fn-slot-id owner slot) :fn-id owner :slot-id slot :position 0}))
        ports [(member owner-id :name) (member target :item)]
        graph {:slot-map (into {} (map (fn [{:keys [slot-id]} label]
                                         [slot-id {:id slot-id :name label :required false :type-fn-id (ids/primitive-fn-id :any)}])
                                       ports ["name" "item"]))
               :fn-slots-by-fn (group-by :fn-id ports)}
        events (into {} (map (fn [m]
                               [(:id m) [(assoc m :id (random-uuid) :branch-id root-branch
                                                :created-at #inst "2025-12-30")]]) ports))
        changes (fn [id start end]
                  (let [event (dissoc (first (get-in base [:item-versions id])) :value)]
                    [(merge event start) (merge event end {:id (random-uuid) :created-at #inst "2026-01-02"})]))
        marker {:value {:as :name}}
        reference {:ref-fn-id target}
        ctx (-> base
                (assoc :graph graph :member-events events :item-versions {a (changes a reference marker)
                                                                          b (changes b marker reference)})
                (assoc-in [:fields target-id :type] [:list :any])
                (assoc-in [:fields target-id :type-id] (types/resolve-type-ref [:list :any] {}))
                (assoc-in [:fragments edge :items]
                          [{:id a :position 0 :kind :ref :fn-id target}
                           {:id b :position 1 :kind :projection :source-id field :source-marker {:as :name}}]))
        replay #(#'lists/lower-chain % [edge])
        rows (replay ctx)
        versions (filter #(= :input-binding-version (:kind %)) rows)
        sorted #(sort-by :created-at (filter % versions))
        operands (sorted #(#{a b} (:input-binding-id %)))
        labels (sorted :public-name)]
    (is (= [[edge a] [edge b]] (mapv :scope-path labels)))
    (is (= ["item" "item"] (mapv :public-name labels)))
    (is (= (set (map (juxt :id :item-id :created-at) (mapcat val (:item-versions ctx))))
           (set (map (juxt :id :input-binding-id :created-at) operands))))
    (is (every? #(= [edge] (:scope-path %)) operands))
    (is (= ["ref" "projection" "projection" "ref"]
           (mapv :expression-kind (mapcat (fn [id] (sorted #(= id (:input-binding-id %)))) [a b]))))
    (is (every? :required (filter #(= "ref" (:expression-kind %)) operands)))
    (is (every? #(= [field] (:projection-path %)) (filter #(= "projection" (:expression-kind %)) operands)))
    (doseq [changed [(update-in ctx [:item-versions b] pop)
                     (assoc-in ctx [:item-versions b 1 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:item-versions a 1 :position] 1)
                     (assoc-in ctx [:item-versions b 1 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:item-versions a 1 :value] {:as :other})
                     (assoc-in ctx [:item-versions b 1 :author-label] "other")
                     (assoc-in ctx [:graph :slot-map field :required] true)
                     (assoc ctx :member-events {})]]
      (is (thrown? clojure.lang.ExceptionInfo (replay changed))))))


(deftest a-later-parent-append-moves-only-the-child-edge-at-the-parent-event
  (let [{:keys [fragments binding-versions root-branch] :as ctx} (fixture)
        [[child {:keys [owner-id target-id]}]] (seq fragments)
        parent-owner (random-uuid)
        parent (ids/binding-id parent-owner target-id)
        prefix {:fn-id parent-owner :slot-id target-id :list-append true :id parent}
        birth (assoc prefix :id (random-uuid) :branch-id root-branch :binding-id parent
                     :created-at (java.util.Date. 1800000000000) :author-label "install")
        parent-item {:id (random-uuid) :position 0 :binding-id parent :value "prefix"}
        operand (assoc parent-item :id (random-uuid) :item-id (:id parent-item) :branch-id root-branch
                       :created-at (java.util.Date. 1800000000001))
        first-edge (dissoc (first (binding-versions child)) :list-closed)
        next-edge (assoc first-edge :id (random-uuid) :created-at (java.util.Date. 1800000000002))
        items (mapv #(assoc (first %) :id (:item-id (first %))) (sort-by (comp :position first) (vals (:item-versions ctx))))
        prior (builder/resolved-fragment (assoc first-edge :id child) items)
        added (builder/resolved-fragment prefix [parent-item])
        source (-> ctx
                   (assoc :fragments {parent added child prior} :binding-versions {parent [birth] child [next-edge first-edge]})
                   (assoc-in [:graph :fn-map owner-id :parent-ids] [parent-owner])
                   (assoc-in [:item-versions (:id parent-item)] [operand]))
        replay #(#'lists/lower-chain % [parent child])
        rows (replay source)
        [a b c :as edits] (sort-by :created-at (filter #(= child (:input-binding-id %)) rows))
        path (juxt :scope-path :target-path)]
    (is (= 3 (count edits)))
    (is (= [(:id first-edge) (:id next-edge)] (mapv :id [a c])))
    (is (= [[] [target-id]] (path a)))
    (is (= [[parent] [(:tail-id added)]] (path b) (path c) (path (some #(when (= child (:id %)) %) rows))))
    (is (= (mapv birth [:created-at :author-label :branch-id]) (mapv b [:created-at :author-label :branch-id])))
    (is (not-any? :change-revision rows))
    (is (= rows (replay source)))
    (doseq [changed [(assoc-in source [:graph :fn-map owner-id :parent-ids] [])
                     (assoc-in source [:binding-versions parent 0 :branch-id] (random-uuid))
                     (assoc-in source [:binding-versions child 0 :created-at] (:created-at birth))]]
      (is (thrown? clojure.lang.ExceptionInfo (replay changed))))))


(deftest a-numbered-append-stays-empty-until-its-operands-exist
  (let [{:keys [fragments] :as ctx} (fixture)
        [[edge {:keys [builder-id tail-id items]}]] (seq fragments)
        stamp {:change-id (random-uuid) :change-revision 7 :author-label "install"}
        stamp-all #(update-vals % (fn [versions] (mapv (fn [row] (merge row stamp)) versions)))
        source (-> ctx (update :binding-versions stamp-all) (update :item-versions stamp-all))
        rows (#'lists/lower-chain source [edge])
        start (get-in source [:binding-versions edge 0])
        batch (mapv #(get-in source [:item-versions (:id %) 0]) items)
        states (sort-by :created-at (filter #(and (= builder-id (:fn-id %)) (= :fn-version (:kind %))) rows))
        tail (sort-by :created-at (filter #(= tail-id (:slot-id %)) rows))]
    (is (= (mapv :created-at [start (first batch)]) (mapv :created-at states)))
    (is (= [0 2] (mapv :position (filter :fn-slot-id tail))))
    (is (= 2 (count (set (map :id states)))))
    (is (every? #(= stamp (select-keys % (keys stamp))) states))
    (is (= (set (map :id batch)) (set (map :id (filter (comp (set (map :id items)) :input-binding-id) rows)))))
    (is (= rows (#'lists/lower-chain source [edge])))))


(deftest positional-name-remains-visible-only-until-the-explicit-reader-takes-over
  (let [{:keys [root-branch fragments binding-versions item-versions] :as ctx} (fixture)
        [[edge {:keys [owner-id]}]] (seq fragments)
        parent (random-uuid)
        before (ids/slot-id owner-id :before)
        after (ids/slot-id owner-id :after)
        slot (fn [id label] {:id id :name label :required false :type-fn-id (ids/primitive-fn-id :any)})
        member (ids/fn-slot-id owner-id after)
        link {:id member :fn-id owner-id :slot-id after :position 0}
        installed (assoc link :id (random-uuid) :branch-id root-branch :fn-slot-id member
                         :created-at #inst "2026-01-02")
        [a b] (sort-by :position (map first (vals item-versions)))
        start (assoc a :value {:as :before})
        end (assoc start :id (random-uuid) :created-at #inst "2026-01-03" :value {:as :after})
        operand (fn [e] (assoc (select-keys e [:binding-id :position :value]) :id (:item-id e)))
        raw [(operand start) (operand b)]
        ports [{:list-binding-ids [edge] :items (assoc-in raw [0 :read-key] [nil :before])}]
        writer (assoc (first (binding-versions edge)) :id edge)
        history (assoc ctx :graph {:fn-map {owner-id {:parent-ids [parent]}}
                                   :slot-map {before (slot before "before") after (slot after "after")}
                                   :fn-slots-by-fn {owner-id [link] parent [{:position 0}]}}
                       :member-events {member [installed]}
                       :item-versions (assoc item-versions (:item-id start) [end start]))
        fragment #(#'lists/fragment ports raw writer %)
        rows (#'lists/lower-chain (assoc-in history [:fragments edge] (fragment history)) [edge])
        reads (sort-by :created-at (filter #(= (:item-id start) (:input-binding-id %)) rows))
        events (sort-by :created-at (filter #(and (= before (:slot-id %)) (= :fn-slot-version (:kind %))) rows))]
    (is (= [(:id start) (:id end)] (mapv :id reads)))
    (is (= [[before] [after]] (mapv :projection-path reads)))
    (is (= (mapv :created-at reads) (mapv :created-at events)))
    (is (= [nil (:created-at end)] (mapv :deleted-at events)))
    (is (= [1 1] (mapv :position events)))
    (doseq [changed [(assoc history :member-events {})
                     (assoc-in history [:graph :slot-map before :required] true)
                     (assoc-in history [:member-events member 0 :created-at] #inst "2026-01-04")
                     (assoc-in history [:item-versions (:item-id start) 0 :branch-id] (random-uuid))
                     (assoc-in history [:item-versions (:item-id start) 0 :position] 1)]]
      (is (thrown? clojure.lang.ExceptionInfo (fragment changed))))))


(deftest direct-list-call-becomes-a-read-of-the-same-writer
  (let [{:keys [root-branch fragments binding-versions item-versions] :as ctx} (fixture)
        [[edge {:keys [owner-id target-id] :as fragment}]] (seq fragments)
        id (get-in fragment [:items 0 :id])
        ref-id (random-uuid)
        field (ids/slot-id owner-id :receipt)
        link (ids/fn-slot-id owner-id field)
        writer (ids/binding-id owner-id field)
        stamp {:branch-id root-branch :fn-id owner-id :slot-id field}
        port (assoc stamp :id (random-uuid) :fn-slot-id link :position 0 :created-at #inst "2026-01-02")
        row {:id writer :fn-id owner-id :slot-id field :ref-fn-id ref-id :value-present false}
        event (merge row stamp {:id (random-uuid) :binding-id writer :created-at #inst "2026-01-03"})
        first-call (assoc (first (item-versions id)) :ref-fn-id ref-id :value nil)
        read-back (assoc first-call :id (random-uuid) :ref-fn-id nil :value {:as :receipt} :created-at #inst "2026-01-04")
        sequence-type [:list :any]
        history (-> ctx
                    (assoc :member-events {link [port]} :binding-versions (assoc binding-versions writer [event])
                           :graph {:slot-map {field {:id field :name "receipt" :required false :type-fn-id (ids/primitive-fn-id :any)}}
                                   :binding-by-fn-slot {[owner-id field] row}})
                    (assoc-in [:fields target-id] {:id target-id :type sequence-type :type-id (types/resolve-type-ref sequence-type {})})
                    (assoc-in [:fragments edge :items 0] {:id id :position 0 :kind :ref :fn-id ref-id})
                    (assoc-in [:item-versions id] [read-back first-call]))
        replay #(filterv (fn [v] (= id (:input-binding-id v))) (#'lists/lower-chain % [edge]))
        [before after] (sort-by :created-at (replay history))]
    (is (= [(:id first-call) ref-id "ref" true] (mapv before [:id :ref-fn-id :expression-kind :required])))
    (is (= [(:id read-back) [field] "projection"] (mapv after [:id :projection-path :expression-kind])))
    (is (= [edge] (:scope-path before) (:scope-path after)))
    (doseq [changed [(assoc-in history [:binding-versions writer 0 :ref-fn-id] (random-uuid))
                     (assoc-in history [:binding-versions writer 0 :created-at] #inst "2026-01-05")
                     (assoc-in history [:member-events link 0 :position] 1)]]
      (is (thrown? clojure.lang.ExceptionInfo (replay changed))))))


(deftest promoted-sibling-does-not-retype-its-own-history
  (let [[root edge id target] (repeatedly 4 random-uuid)
        original {:id id :binding-id edge :position 4 :value false}
        start (assoc original :branch-id root :item-id id :id (random-uuid) :created-at #inst "2026-01-01")
        end (assoc start :id (random-uuid) :created-at #inst "2026-02-01" :value nil :ref-fn-id target)
        check #(#'lists/declaration-item root %1 %2 original)]
    (is (= original (check [start] {:value false})))
    (is (= (assoc original :value nil :ref-fn-id target) (check [end start] :trace?)))
    (is (nil? (check [start end] {:ref :trace? :type :jsonb})))
    (is (nil? (check [start start end] :trace?)))
    (doseq [[key value] [[:branch-id (random-uuid)] [:binding-id (random-uuid)] [:item-id (random-uuid)]
                         [:position 5] [:created-at (:created-at start)] [:deleted-at #inst "2026-03-01"]
                         [:change-revision 1] [:value false] [:literal true] [:ref-fn-id nil]]]
      (is (nil? (check [start (assoc end key value)] :trace?))))))


(deftest retired-reference-stays-on-its-original-version
  (let [[owner target root edge retired operand] (repeatedly 6 random-uuid)
        slot (ids/slot-id owner :item)
        member (ids/fn-slot-id owner slot)
        link {:id member :fn-id owner :slot-id slot :position 0}
        field {:id target :type [:list :any] :type-id (types/resolve-type-ref [:list :any] {})}
        binding {:id edge :fn-id owner :slot-id target :list-append true}
        item {:id operand :position 0 :binding-id edge :ref-fn-id retired}
        event (fn [t row] (assoc row :branch-id root :id (random-uuid) :created-at (java.util.Date. t)))
        start (event 3 (assoc item :item-id operand))
        end (event 4 (assoc start :ref-fn-id nil :value {:as :item} :change-id (random-uuid) :change-revision 1))
        ctx {:graph {:fn-slots-by-fn {owner [link]}
                     :slot-map {slot {:id slot :name "item" :type-fn-id (ids/primitive-fn-id :any) :required false}}}
             :root root
             :histories {:binding {edge [(event 2 (assoc binding :binding-id edge))]}
                         :item {operand [start end]}
                         :fn-slot {member [(event 1 (assoc link :fn-slot-id member))]}}}
        replay #(lists/restored-operand-rows % binding [item] field)
        rows (replay ctx)
        by-id (into {} (map (juxt :id identity)) rows)
        prior (by-id (:id start))
        current (by-id (:id end))]
    (is (= [operand retired true] (mapv prior [:input-binding-id :ref-fn-id :required])))
    (is (= [operand [slot] 1] (mapv current [:input-binding-id :projection-path :change-revision])))
    (is (= "projection" (:expression-kind (by-id operand))))
    (is (= [prior] (filter #(= retired (:ref-fn-id %)) rows)))
    (is (nil? (lists/restored-operand-rows ctx (assoc binding :value-present true) [item] field)))
    (doseq [changed [(assoc-in ctx [:graph :fn-map retired] {:id retired})
                     (assoc-in ctx [:histories :item operand 1 :branch-id] (random-uuid))
                     (assoc-in ctx [:histories :item operand 1 :position] 1)
                     (assoc-in ctx [:histories :item operand 1 :value] {:as :other})
                     (assoc-in ctx [:histories :item operand 1 :deleted-at] (:created-at end))]]
      (is (nil? (replay changed))))))


(deftest retired-open-list-keeps-each-item-at-its-original-cut
  (let [{:keys [fragments item-versions binding-versions] :as ctx} (fixture)
        [[edge {:keys [items builder-id tail-id]}]] (seq fragments)
        [a b] (map :id items)
        start (dissoc (first (binding-versions edge)) :list-closed)
        retire (fn [birth cut] (assoc birth :id (random-uuid) :deleted-at cut :created-at cut))
        first-end (retire (first (item-versions a)) #inst "2026-01-01T00:00:02")
        second-end (retire (first (item-versions b)) #inst "2026-01-01T00:00:03")
        end (retire start #inst "2026-01-01T00:00:04")
        history (-> ctx
                    (assoc-in [:fragments edge :tail] :append-only)
                    (assoc-in [:binding-versions edge] [end start])
                    (update-in [:item-versions a] conj first-end)
                    (update-in [:item-versions b] conj second-end))
        replay #(#'lists/lower-chain % [edge])
        rows (replay history)
        events (fn [k id] (sort-by :created-at (filter #(and (:created-at %) (= id (k %))) rows)))
        moved (events :input-binding-id b)
        [original shifted tombstone] moved]
    (is (= rows (replay history)))
    (is (= (count rows) (count (set (map :id rows)))))
    (is (= [0 2 1 0 0] (mapv :position (events :slot-id tail-id))))
    (is (= [(:id start) (:id end)] (mapv :id (events :input-binding-id edge))))
    (is (= [(:id first-end) (:id second-end) (:id end)]
           (mapv #(-> (events :input-binding-id %) last :id) [a b edge])))
    (is (= [(:created-at first-end) (:created-at second-end) (:created-at end)]
           (mapv #(-> (events :input-binding-id %) last :deleted-at) [a b edge])))
    (is (= 3 (count moved)))
    (is (= (:created-at first-end) (:created-at shifted)))
    (is (= (:target-path (first (events :input-binding-id a))) (:target-path shifted) (:target-path tombstone)))
    (is (not= (:target-path original) (:target-path shifted)))
    (is (= ["1" "1" "1"] (mapv :value moved)))
    (is (= (:created-at end) (:deleted-at (last (events :fn-id builder-id)))))
    (is (not-any? :change-revision rows))
    (doseq [changed [(assoc first-end :value "other") (assoc first-end :branch-id (random-uuid))
                     (assoc first-end :created-at (:created-at second-end) :deleted-at (:created-at second-end))
                     (assoc first-end :id (:id second-end)) (dissoc first-end :deleted-at)
                     (assoc first-end :change-id (random-uuid))]]
      (is (thrown? clojure.lang.ExceptionInfo (replay (assoc-in history [:item-versions a 1] changed)))))))


(deftest positional-reader-becomes-a-lookup-at-the-original-event
  (let [[owner edge operand branch reader replacement slot] (repeatedly 7 random-uuid)
        member {:id (random-uuid) :slot-id slot :fn-id (random-uuid) :position 3}
        start {:id (random-uuid) :created-at (java.util.Date. 1) :branch-id branch
               :item-id operand :binding-id edge :value {:as :item}}
        end (assoc start :id (random-uuid) :created-at (java.util.Date. 2) :ref-fn-id reader :value nil)
        history {:start start :end end :member member :replacement replacement}
        item {:fn-id owner :id operand :scope-path [edge] :target-path [(random-uuid)]
              :expression-kind "projection" :projection-scope-path [] :projection-path [slot]}
        rows (permutations/reader-history history [item])
        [_ birth retirement label label-version lookup] rows]
    (is (= rows (permutations/reader-history history [item])))
    (is (= (:created-at start) (:created-at birth)))
    (is (= (:created-at end) (:deleted-at retirement) (:created-at label-version) (:created-at lookup)))
    (is (= [owner [edge operand] [replacement] "item" true]
           (mapv label [:fn-id :scope-path :target-path :public-name :public-root])))
    (is (= (:id label) (:input-binding-id label-version)))
    (let [scope [owner [edge operand]]
          writer (random-uuid)
          moving (assoc label :id (migration/derived-id :list-reader-name owner edge reader)
                        :target-path [slot])
          replay (fn [origins]
                   (#'offline/list-plan {:mapping {:binding-origins origins}}
                                        {:bindings #{edge} :versions #{} :issues []
                                         :additions {:input-binding [label item moving]}}))]
      (is (nil? (migration/binding-origin (replay {}) scope [slot])))
      (is (= (:id label) (migration/binding-origin (replay {}) scope [replacement])))
      (is (= writer (migration/binding-origin (replay {[scope [replacement]] writer}) scope [replacement])))
      (is (nil? (migration/binding-origin (replay {}) [owner []] [replacement]))))
    (is (= [(:id end) operand "ref" reader] (mapv lookup [:id :input-binding-id :expression-kind :ref-fn-id])))
    (is (not-any? lookup [:projection-path :projection-scope-path :change-id :change-revision]))))
