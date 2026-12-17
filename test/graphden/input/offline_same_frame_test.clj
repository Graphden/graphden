(ns graphden.input.offline-same-frame-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- snapshot
  [forms rewrite]
  (let [rows (->> (parse/parse-prepared-module (parse/prepare-module forms {} {}))
                  (group-by :kind)
                  rewrite)
        branch (random-uuid)
        stamp {:branch-id branch :change-id (random-uuid) :change-revision 1 :created-at (java.util.Date. 1)}]
    (reduce (fn [local-snapshot kind]
              (let [fk (keyword (str (name kind) "-id")) versions (keyword (str (name kind) "-version"))]
                (assoc local-snapshot versions (mapv #(assoc (merge % stamp) fk (:id %) :id (random-uuid)) (rows kind)))))
            (assoc rows :branch [{:id branch}]) [:fn :fn-slot :binding])))


(deftest inherited-callback-compares-the-physical-allocation
  (let [[parent child target callback-field value-field] (repeatedly 5 random-uuid)
        callback-id (ids/binding-id parent callback-field)
        callback {:id callback-id :fn-id parent :slot-id callback-field :ref-fn-id target}
        value {:id (ids/binding-id parent value-field) :fn-id parent :slot-id value-field}
        original {:fn-map {parent {:id parent} child {:id child :parent-ids [parent]}}
                  :binding-by-fn-slot {[parent callback-field] callback [parent value-field] value}}
        trace (fn [graph caller _]
                (let [{:keys [id ref-fn-id]} (or (get-in graph [:binding-by-fn-slot [caller callback-field]]) callback)]
                  #{{:uses [id] :callbacks [[caller callback-field ref-fn-id id]]}}))
        observed (partial #'ordinary/inherited-reader-trace trace)
        replaced (assoc-in original [:binding-by-fn-slot [child callback-field]]
                           (assoc callback :id (ids/binding-id child callback-field) :fn-id child))
        overridden (assoc-in original [:binding-by-fn-slot [child value-field]]
                             (assoc value :id (ids/binding-id child value-field) :fn-id child))]
    (is (= #{{:uses [callback-id] :callbacks [[parent callback-field target callback-id]]}}
           (observed original parent value) (observed original child value)))
    (is (not= (observed original child value) (observed replaced child value)))
    (is (nil? (observed overridden child value)))))


(deftest original-same-frame-writer-keeps-the-physical-native-reader
  (let [module "test.local-source"
        id (partial ids/fn-id module)
        owner (id :configured)
        foreign (ids/slot-id (id :foreign) :value)
        native (ids/slot-id (id :consume) :value)
        writer (random-uuid)
        forms [{:name :foreign :args {:value {:type :text}} :return-type :text}
               {:name :consume :args {:value {:type :text}} :return-type :text}
               {:name :produce :return-type :text}
               {:name :configured :parent :consume :args {:value :produce}}
               {:name :inherited :parent :configured}]
        source (snapshot (mapv #(assoc % :namespace module) forms)
                         #(update % :binding (fn [rows]
                                               (mapv (fn [row]
                                                       (if (= owner (:fn-id row))
                                                         (assoc row :id writer :slot-id foreign)
                                                         row)) rows))))
        plan (:plan (offline/artifact source))
        bindings (get-in plan [:additions :input-binding])
        original (first (filter #(= writer (:id %)) bindings))
        reads (filter #(= [owner [] [native]] ((juxt :fn-id :scope-path :target-path) %)) bindings)
        stamps [:branch-id :change-id :change-revision :created-at]
        version (first (filter #(= writer (:binding-id %)) (:binding-version source)))
        competing (-> version (assoc :id (random-uuid) :binding-id (random-uuid) :slot-id native))
        invalid (:plan (offline/artifact (update source :binding-version conj competing)))]
    (is (empty? (:exceptions plan)) (pr-str (:exceptions plan)))
    (is (= [owner [] (id :produce)] (mapv original [:fn-id :scope-path :ref-fn-id])))
    (is (= 1 (count reads)))
    (is (= (:target-path original) (:projection-path (first reads))))
    (is (= (select-keys version stamps)
           (select-keys (first (filter #(= (:id (first reads)) (:input-binding-id %))
                                       (get-in plan [:additions :input-binding-version]))) stamps)))
    (is (some #(= [:cross-reference-input writer] ((juxt :code :id) %)) (:exceptions invalid)))
    (is (not-any? #(= [owner [] [native]] ((juxt :fn-id :scope-path :target-path) %))
                  (get-in invalid [:additions :input-binding])))))


(defn- local-initializer
  []
  (let [module "test.local-initializer"
        id (partial ids/fn-id module)
        natives {:outer :payload :inner :data :decode :request}
        forms (into (mapv (fn [[name field]] {:name name :args {field {:type :text}} :return-type :text}) natives)
                    [{:name :template :parent :outer :args {:payload :inner}}
                     {:name :configured :parent :template :args {:data :decode}}])
        trusted (into {} (for [[name field] natives]
                           [(id name) {:signature {:fn-id (id name) :name name :args {field :text} :return :text :effects #{}}
                                       :impl (fn [args _] (runtime/resolve-arg args field))}]))]
    {:source (update (snapshot (mapv #(assoc % :namespace module) forms) identity)
                     :fn conj {:id (ids/primitive-fn-id :text) :name "text"})
     :owner (id :configured) :trusted trusted :request (ids/slot-id (id :decode) :request)}))


(deftest local-writer-keeps-the-public-input-of-its-initializer
  (let [{:keys [source owner trusted request]} (local-initializer)
        history (revisions/reader-history source #{})
        plan (migration/plan source)
        after (ordinary/replay source plan history trusted)
        target (migration/target-snapshot source after)
        index #(into {} (map (juxt :id identity)) (target %))
        frozen (view/collect-frozen owner {:fns (index :fn) :fields (index :slot)
                                           :members (group-by :fn-id (:fn-slot target))
                                           :bindings (group-by :fn-id (:input-binding target))})
        rows (filterv #(and (= owner (:fn-id %)) (= "projection" (:expression-kind %))) (:input-binding target))
        versions (group-by :input-binding-id (:input-binding-version target))
        [writer] (filter #(= owner (:fn-id %)) (:binding source))]
    (is (= [:cross-reference-input] (mapv :code (:exceptions plan))))
    (is (empty? (:exceptions after)))
    (is (= 2 (count rows)))
    (testing "The request flows into the initializer while the local value stays private"
      (let [{:keys [invoke analysis]} (compile/compile-stored frozen owner trusted)]
        (is (= [:request] (mapv :name (get-in analysis [:public-input :root :fields]))))
        (is (= "payload" (invoke {:request "payload"} {})))))
    (testing "Both projections are versioned and stable across retries"
      (is (= #{[request] [(:slot-id writer)]} (set (map :projection-path rows))))
      (doseq [row rows]
        (is (= [1] (mapv :change-revision (versions (:id row))))))
      (is (= after (ordinary/replay source after history trusted)))
      (is (= after (ordinary/replay source plan history trusted))))))


(deftest changed-initializer-or-occupied-projection-keeps-the-diagnostic
  (let [{:keys [source owner trusted request]} (local-initializer)
        [writer] (filter #(= owner (:fn-id %)) (:binding source))
        decoder (:ref-fn-id writer)
        old {:id (ids/binding-id decoder request) :fn-id decoder :slot-id request
             :value-present true :value "previously closed"}
        closed (revisions/reader-history (update source :binding conj old) #{})
        current (revisions/reader-history source #{})
        history (assoc current :graph {1 ((:graph closed) 1) 2 ((:graph current) 1)}
                       :cuts (sorted-set 1 2) :latest 2)
        plan (migration/plan source)
        occupied (update-in plan [:additions :input-binding] conj
                            {:id (random-uuid) :fn-id owner :scope-path [(:id writer)] :target-path [request]
                             :expression-kind "value" :value-present true :value "claimed"})]
    (is (= plan (ordinary/replay source plan history trusted)))
    (is (= occupied (ordinary/replay source occupied current trusted)))))
