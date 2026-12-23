(ns graphden.input.offline-borrowed-types-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.migration :as migration]
    [graphden.input.offline-borrowed-types :as borrowed]
    [graphden.input.offline-public-bindings :as public]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-types :as offline-types]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(deftest late-field-types-preserve-existing-field-and-binding-receipts
  (let [owner (random-uuid)
        input (random-uuid)
        field (random-uuid)
        member {:id (random-uuid) :fn-id input :slot-id field :position 1}
        physical (ids/primitive-fn-id :any)
        original-field [(str (random-uuid)) (str physical) (str (random-uuid)) 0 [:union :text :null]]
        original-binding [(str owner) (str (random-uuid)) [] [(str field)] (str physical) [:union :text :null] "existing"]
        record {:id input :constraint [receipt/binding-tag [original-field] [original-binding]]}
        projection {:id (random-uuid) :fn-id owner :expression-kind "projection"
                    :projection-path [field] :type-override-fn-id physical}
        plan {:additions {:fn [record]
                          :fn-version [(assoc record :fn-id input)]
                          :fn-slot [member]
                          :fn-slot-version [(assoc member :fn-slot-id (:id member))]
                          :input-binding [projection]}}
        type [:union :null [:map :any :any]]
        aliases {field {:type type :physical physical :default-nil? true}}
        adjusted (:additions (offline-types/attach-aliases plan aliases {:fields-only? true}))
        expected [receipt/binding-tag
                  [original-field [(str field) (str physical) (str (:id member)) 1 type]]
                  [original-binding]]]
    (is (= expected (get-in adjusted [:fn 0 :constraint]) (get-in adjusted [:fn-version 0 :constraint])))
    (is (= {:value nil} (get-in adjusted [:fn-slot 0 :input-default]) (get-in adjusted [:fn-slot-version 0 :input-default])))
    (is (= [projection] (:input-binding adjusted)))))


(deftest archived-record-membership-copies-retain-the-precise-domain
  (let [record-id (random-uuid)
        owner (random-uuid)
        branch (random-uuid)
        field (random-uuid)
        physical (ids/primitive-fn-id :sequence)
        member {:id (random-uuid) :fn-id record-id :slot-id field :position 0}
        record {:id record-id :parent-ids []}
        child {:id owner :parent-ids [record-id]}
        stamp (fn [id-key revision row]
                (assoc row id-key (:id row) :id (random-uuid) :branch-id branch
                       :change-id (random-uuid) :change-revision revision))
        record-version (stamp :fn-id 3 record)
        member-version (stamp :fn-slot-id 3 member)
        source {:branch [{:id branch}]
                :fn [record child]
                :slot [{:id field :name "rows" :type-fn-id physical}]
                :fn-slot [member]
                :fn-slot-version [member-version]
                :fn-version [record-version (stamp :fn-id 5 child)]}
        type [:list :jsonb]
        constraint [receipt/tag [[(str field) (str physical) (str (:id member)) 0 type]]]
        authored (-> (migration/plan source)
                     (update-in [:changes :fn] conj (assoc record :constraint constraint))
                     (update-in [:changes :fn-version] conj (assoc record-version :constraint constraint)))
        revised (offline-types/attach-record-field-copies source authored)
        copy-id (migration/derived-id :membership owner (:id member))
        expected [{:field-id field :type-id physical :membership-id copy-id :position 0 :type type}]]
    (doseq [kind [:fn :fn-version]]
      (is (= expected (receipt/entries (get-in revised [:additions kind 0 :constraint])))))
    (is (= revised (offline-types/attach-record-field-copies source revised)))
    (is (= authored
           (offline-types/attach-record-field-copies
             (assoc-in source [:fn-slot-version 0 :change-revision] 6) authored)))
    (let [changed (assoc-in authored [:additions :fn-slot-version 0 :id] (random-uuid))]
      (is (= changed (offline-types/attach-record-field-copies source changed))))))


(deftest borrowed-domain-retains-the-original-fk-and-stamped-membership
  (let [owner (random-uuid) field (random-uuid) physical (ids/primitive-fn-id :any)
        branch (random-uuid) type [:union :jsonb :uuid]
        member {:id (random-uuid) :fn-id owner :slot-id field :position 2}
        version (assoc member :id (random-uuid) :fn-slot-id (:id member)
                       :branch-id branch :change-id (random-uuid) :change-revision 8)
        source {:branch [{:id branch}] :fn-slot-version [version]}
        domains {field {:row {:source-slot-id (random-uuid)} :membership member
                        :type type :type-id physical :canonical? true}}
        copy (migration/input-membership-record {:id owner} member)
        constraint [receipt/tag [[(str field) (str physical) (str (:id copy)) 2 type]]]
        input {:id (:fn-id copy) :constraint constraint}
        target (random-uuid)
        plan {:additions {:fn [input {:id target}]
                          :fn-version [(assoc input :fn-id (:id input)) {:fn-id target}]
                          :fn-slot [copy]}}
        proof (borrowed/verified source plan domains)
        shadow (assoc copy :id (random-uuid) :fn-id target :position 4)
        after (borrowed/attach plan [shadow] proof)
        expected [{:field-id field :type-id physical :membership-id (:id shadow) :position 4 :type type}]]
    (is (= {field {:type type :birth 8}} proof))
    (doseq [kind [:fn :fn-version]]
      (is (= expected (receipt/entries (:constraint (second (get-in after [:additions kind])))))))
    (is (empty? (borrowed/verified (update-in source [:fn-slot-version 0 :position] inc) plan domains)))
    (is (empty? (borrowed/verified source (assoc-in plan [:additions :fn-version 0 :constraint] nil) domains)))))


(deftest borrowed-published-nullable-domain-keeps-its-physical-type-and-default
  (let [owner (ids/fn-id "app.ui-components" :_ui-failure-type)
        field (ids/slot-id owner :result)
        port (ids/slot-id (ids/fn-id "core.collections" :get) :coll)
        physical (ids/fn-id "core.refinements" :keyword-map)
        type [history/tag (str field)]
        branch (random-uuid)
        member {:id (ids/fn-slot-id owner field) :fn-id owner :slot-id field :position 0}
        version (assoc member :id (random-uuid) :fn-slot-id (:id member)
                       :branch-id branch :change-id (random-uuid) :change-revision 8)
        source {:branch [{:id branch}] :fn-slot-version [version]}
        domains {field {:row {:id field :source-slot-id port :required false}
                        :membership member :type :keyword-map :type-id physical :canonical? true}}
        copy (assoc (migration/input-membership-record {:id owner} member) :input-default {:value nil})
        constraint [receipt/tag [[(str field) (str physical) (str (:id copy)) 0 type]]]
        input {:id (:fn-id copy) :constraint constraint}
        target (random-uuid)
        plan {:additions {:fn [input {:id target}]
                          :fn-version [(assoc input :fn-id (:id input)) {:fn-id target}]
                          :fn-slot [copy]}}
        proof (borrowed/verified source plan domains)
        shadow (assoc copy :id (random-uuid) :fn-id target :position 2)
        after (borrowed/attach plan [shadow] proof)]
    (is (= {field {:type type :birth 8 :physical physical :input-default {:value nil}}} proof))
    (is (= [{:field-id field :type-id physical :membership-id (:id shadow) :position 2 :type type}]
           (receipt/entries (:constraint (second (get-in after [:additions :fn]))))))
    (is (empty? (borrowed/verified source (update-in plan [:additions :fn-slot 0] dissoc :input-default) domains)))
    (is (empty? (borrowed/verified source plan (assoc-in domains [field :row :source-slot-id] (random-uuid)))))))


(deftest nested-capture-needs-the-complete-unique-uuid-suffix
  (let [outer (random-uuid) edge (random-uuid) inner (random-uuid)
        reader (random-uuid) source reader
        capture {:source source :address [[inner] [reader]]}
        found {inner {:implicit #{source} :public #{capture}}}
        address [[outer edge inner] [reader]]]
    (let [projected (#'scoped/projected-read found {} (random-uuid) outer source address)]
      (is (= (migration/derived-id :lexical-read outer (first address) (second address)) (:id projected)))
      (is (= [[outer edge] [source]] ((juxt :scope-path :target-path) projected))))
    (is (= [[inner] [reader]] (public/capture-address found [[inner] [reader]])))
    (doseq [invalid [(assoc-in found [inner :public] #{(assoc capture :source (random-uuid))})
                     (assoc-in found [inner :implicit] #{})
                     (update-in found [inner :public] conj (assoc capture :address [[inner] [(random-uuid)]]))
                     (assoc-in found [inner :public] #{(assoc capture :address [[(random-uuid)] [reader]])})]]
      (is (= address (public/capture-address invalid address))))))


(deftest shared-public-projections-keep-one-matching-reader-and-history
  (let [first-writer (random-uuid) second-writer (random-uuid)
        owner (random-uuid) field (random-uuid) reader (random-uuid)
        address [[first-writer] [reader]]
        original {:source field :address address}
        first-claim {:public #{original}}
        second-claim {:shared-public #{original}}
        candidates {first-writer first-claim second-writer second-claim}
        bindings {first-writer {:fn-id owner} second-writer {:fn-id owner}}
        stamp {:branch-id (random-uuid) :change-id (random-uuid) :change-revision 8}
        versions {first-writer [(assoc stamp :id (random-uuid))]
                  second-writer [(assoc stamp :id (random-uuid))]}
        context {:bindings-by-id bindings :versions versions}
        prove (fn [context occupied candidates]
                (#'scoped/complete-public-claims candidates (set (keys candidates)) context occupied))]
    (is (= candidates (prove context [] candidates)))
    (is (= {first-writer [original]} (#'scoped/emitted-public-reads bindings candidates)))
    (doseq [[context occupied candidates]
            [[context [{:fn-id owner :scope-path [first-writer] :target-path [reader]}] candidates]
             [(update-in context [:versions second-writer 0 :change-revision] inc) [] candidates]
             [context [] (assoc-in candidates [second-writer :shared-public] #{(assoc original :source (random-uuid))})]]]
      (is (= {first-writer first-claim} (prove context occupied candidates))))))


(deftest shared-writer-emits-one-projection-for-a-common-capture-port
  (let [writer (random-uuid)
        owner (random-uuid)
        outer (random-uuid)
        edge (random-uuid)
        inner [(random-uuid) (random-uuid)]
        field (random-uuid)
        paths (mapv (fn [id] [[outer edge id] [field]]) inner)
        found (into {} (map (fn [id]
                              [id {:implicit #{field}
                                   :public #{{:source field :address [[id] [field]]}}}])) inner)
        stamp {:id (random-uuid) :branch-id (random-uuid) :change-id (random-uuid) :change-revision 8}
        {:keys [additions]} (scoped/shared-writer found {} {:id writer :fn-id owner}
                                                  {:paths paths} (ids/primitive-fn-id :uuid) 0 [stamp])
        retained (migration/derived-id :lexical-read writer [outer edge (first inner)] [field])]
    (is (= [[retained [outer edge] [field]]] (mapv (juxt :id :scope-path :target-path) (:input-binding additions))))
    (is (= [[retained (:branch-id stamp) (:change-id stamp) (:change-revision stamp)]]
           (mapv (juxt :input-binding-id :branch-id :change-id :change-revision) (:input-binding-version additions))))))


(deftest query-request-stops-at-the-proved-wrapper-input
  (let [wrapper (random-uuid) wrapper-edge (random-uuid) query-edge (random-uuid)
        source (migration/derived-id :query-request-field wrapper)
        input (:id (migration/input-type-record {:id wrapper}))
        query-field (ids/slot-id (ids/fn-id "web.crud" :query-param) :request)
        member {:id (migration/derived-id :query-request-membership input source) :fn-id input
                :slot-id source :input-default {:value nil}}
        row {:id (migration/derived-id :query-projection wrapper [query-edge] [query-field])
             :fn-id wrapper :scope-path [query-edge] :target-path [query-field]
             :expression-kind "projection" :projection-scope-path [] :projection-path [source]}
        version (assoc row :id (random-uuid) :input-binding-id (:id row) :change-revision 7)
        plan {:additions {:fn-slot [member] :input-binding [row] :input-binding-version [version]}}
        graph (lookups/build-lookups {:fns [{:id wrapper}]})
        resolve-wrapper (fn [plan]
                          (#'scoped/query-wrapper-address graph (#'scoped/query-wrapper-projections plan query-field)
                                                          {wrapper-edge wrapper} {} [wrapper-edge query-edge] 2))]
    (is (= {:address [[wrapper-edge] [source] wrapper #{source}] :revision 7}
           (resolve-wrapper plan)))
    (is (nil? (resolve-wrapper (update-in plan [:additions :fn-slot 0] dissoc :input-default))))
    (is (nil? (resolve-wrapper (assoc-in plan [:additions :input-binding-version 0 :scope-path] [(random-uuid)]))))))


(deftest nullable-identity-list-history
  (let [owner (random-uuid) callee (random-uuid) branch (random-uuid)
        constant (ids/fn-id "core.logic" :const) value (ids/slot-id constant :value)
        alias-id (ids/binding-id callee value)
        sequence-id (ids/primitive-fn-id :sequence) slot (ids/slot-id callee :item)
        id (ids/binding-id owner slot) edge (random-uuid)
        field {:id slot :name "item" :type-fn-id sequence-id :required false :source-slot-id value}
        member {:id (ids/fn-slot-id callee slot) :fn-id callee :slot-id slot :position 0}
        writer {:id id :fn-id owner :slot-id slot :ref-fn-id callee}
        input-alias {:id alias-id :fn-id callee :slot-id value :type-override-fn-id sequence-id}
        native-member {:id (ids/fn-slot-id constant value) :fn-id constant :slot-id value :position 0}
        functions {owner {:id owner :lambda-params ["item"]} callee {:id callee :parent-ids [constant]}
                   constant {:id constant :name "const" :return-type-fn-id (ids/primitive-fn-id :any)}}
        hidden (migration/derived-id :lexical-field id) descriptor (:id (migration/input-type-record {:id owner}))
        generated {:writer id :additions {:fn-slot [{:fn-id descriptor :slot-id hidden}]
                                          :input-binding [{:fn-id owner :expression-kind "projection" :scope-path [edge] :target-path [slot]
                                                           :projection-scope-path [] :projection-path [hidden]}]}}
        argument {:id (migration/derived-id :lexical-read id [id] [slot]) :fn-id owner
                  :scope-path [id] :target-path [slot] :expression-kind "projection"
                  :projection-path [slot] :projection-scope-path [] :value-present false}
        stamp {:branch-id branch :change-id (random-uuid) :change-revision 7}
        versions #(vector (merge % stamp))
        context {:branch branch :functions functions :fn-versions (update-vals functions versions)
                 :bindings-by-owner {callee [input-alias]} :binding-versions {id (versions writer) alias-id (versions input-alias)}
                 :memberships {callee [member] constant [native-member]}
                 :member-versions {(:id member) (versions member) (:id native-member) (versions native-member)}
                 :descriptor-versions {descriptor [stamp]}
                 :emitted {edge {:ref-fn-id callee}
                           id {:fn-id owner :scope-path [] :target-path [slot] :expression-kind "ref" :ref-fn-id callee}
                           alias-id {:fn-id callee :scope-path [] :target-path [value] :expression-kind "projection"
                                     :projection-path [slot] :projection-scope-path [] :type-override-fn-id sequence-id}}}
        domains {slot {:type [:list :any] :canonical? true :membership member :row field}}
        check #(#'borrowed/nullable-list-proof %1 %2 {id writer} generated)]
    (is (= {:physical (ids/primitive-fn-id :any) :type [:union :null [:list :any]]} (check context domains)))
    (let [early (fn [event]
                  (-> event
                      (dissoc :change-id :change-revision)
                      (assoc :id (random-uuid) :created-at #inst "2025-01-01")))
          native [:fn-versions constant 0]
          input [:member-versions (:id native-member) 0]
          installed (-> context
                        (update-in native early)
                        (update-in input early)
                        (assoc-in [:binding-versions id 0 :created-at] #inst "2025-02-01"))]
      (is (= (check context domains) (check installed domains)))
      (doseq [path [native input]
              event [{:branch-id (random-uuid)} {:change-id (random-uuid)}
                     {:created-at #inst "2025-02-01"} {:created-at nil} {:deleted-at #inst "2025-01-02"}]]
        (is (nil? (check (update-in installed path merge event) domains)))))
    (let [with-rows #(#'borrowed/nullable-list-proof context domains {id writer}
                                                     (assoc-in generated [:additions :input-binding] %))
          consumers (get-in generated [:additions :input-binding])]
      (is (= (check context domains) (with-rows (conj consumers argument))))
      (is (nil? (with-rows [argument])))
      (is (nil? (with-rows (conj consumers (assoc argument :projection-path [hidden])))))
      (is (nil? (with-rows (conj consumers (assoc argument :scope-path [edge]))))))
    (is (nil? (check (update-in context [:binding-versions alias-id] conj (assoc stamp :change-revision 9)) domains)))
    (is (nil? (check (assoc-in context [:emitted edge :ref-fn-id] (random-uuid)) domains)))
    (is (nil? (check context (assoc-in domains [slot :row :required] true))))
    (is (nil? (check context (assoc-in domains [slot :canonical?] false))))))


(deftest a-hidden-dictionary-borrows-only-a-unique-checked-consumer
  (let [[owner input writer constant dictionary edge reader record slot membership] (repeatedly 10 random-uuid)
        field (migration/derived-id :lexical-field writer)
        physical (ids/primitive-fn-id :jsonb)
        const-id (ids/fn-id "core.logic" :const)
        projection {:expression-kind "projection" :scope-path [edge] :target-path [slot]
                    :projection-scope-path [] :projection-path [field]}
        constraint [receipt/tag [[(str slot) (str physical) (str membership) 0 [:map :text :any]]]]
        index {:fns {owner {:input-type-fn-id input}
                     input {:id input}
                     reader {:input-type-fn-id record}
                     record {:constraint constraint}
                     constant {:parent-ids [const-id] :return-type-fn-id (ids/primitive-fn-id :any)}
                     dictionary {:parent-ids [(ids/fn-id "core.collections" :zipmap)]}}
               :by-id {edge {:ref-fn-id reader}}
               :fields {field {:type-fn-id physical} slot {:type-fn-id physical}}
               :members {input [{:slot-id field :id (migration/derived-id :lexical-member writer)}]
                         record [{:id membership :slot-id slot :position 0}]}
               :bindings {owner [{:id writer :expression-kind "ref" :scope-path [] :target-path [field] :ref-fn-id constant}
                                 projection]
                          constant [{:expression-kind "ref" :scope-path [] :target-path [(ids/slot-id const-id :value)]
                                     :ref-fn-id dictionary}]}}
        infer #(borrowed/closed-dictionaries % owner)]
    (is (= {field {:physical physical :type [:map :text :any]}} (infer index)))
    (is (empty? (infer (update-in index [:bindings owner] conj projection))))
    (is (empty? (infer (assoc-in index [:members record 0 :id] (random-uuid)))))
    (is (empty? (infer (assoc-in index [:fns record :constraint 1 0 4] [:map :keyword :any]))))
    (is (empty? (infer (assoc-in index [:fns dictionary :parent-ids] []))))))
