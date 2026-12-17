(ns graphden.input.offline-inspector-return-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.input.offline-inspector-return :as inspector]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]))


(defn- archived-source
  []
  (let [[app editor web crud branch change] (repeatedly 6 random-uuid)
        stamp {:branch-id branch :change-id change :change-revision 100 :created-at #inst "2026-03-01"}
        owner @#'inspector/owner
        entry @#'inspector/entry
        selection @#'inspector/selector
        get-id @#'inspector/legacy-get
        lookup @#'inspector/read-entry
        any-id (ids/primitive-fn-id :any)
        nullable @#'inspector/nullable-uuid
        fields @#'inspector/fields
        lookup-field (ids/slot-id lookup :fn-id)
        functions [{:id owner :namespace-id editor :name "_insp-return" :parent-ids [get-id]}
                   {:id entry :namespace-id editor :name "_insp-entry" :parent-ids [lookup]}
                   {:id selection :namespace-id editor :name "_insp-fn-id" :parent-ids [] :return-type-fn-id nullable}
                   {:id get-id :name "get" :parent-ids [] :return-type-fn-id any-id}
                   {:id lookup :namespace-id crud :name "rich-type-of-id" :parent-ids [] :return-type-fn-id any-id}]
        member (fn [id position field] {:id (ids/fn-slot-id id field) :fn-id id :slot-id field :position position})
        members (conj (mapv (partial member get-id) (range) fields) (member lookup 0 lookup-field))
        bind #(merge {:id (ids/binding-id %1 %2) :fn-id %1 :slot-id %2} %3)
        writers (conj (mapv (partial bind owner) fields
                            [{:ref-fn-id entry :value-present false} {:value :return :value-present true} {:value-present true}])
                      (bind entry lookup-field {:ref-fn-id selection :type-override-fn-id nullable :value-present false}))
        version (fn [fk row] (assoc (merge stamp (dissoc row :namespace-id :parent-ids)) fk (:id row) :id (random-uuid)))]
    {:ns [{:id app :name "app"} {:id editor :name "editor" :parent-id app}
          {:id web :name "web"} {:id crud :name "crud" :parent-id web}]
     :branch [{:id branch :name "main"}]
     :fn (into functions [{:id any-id :name "any"} {:id nullable :name "nullable-uuid"}])
     :fn-version (mapv (partial version :fn-id) functions)
     :slot (conj (mapv (fn [id name] {:id id :name name :type-fn-id any-id}) fields ["coll" "key" "default"])
                 {:id lookup-field :name "fn-id" :type-fn-id nullable})
     :fn-slot members :fn-slot-version (mapv (partial version :fn-slot-id) members)
     :binding writers :binding-version (mapv (partial version :binding-id) writers)}))


(deftest retires-archived-get-positions-without-losing-binding-or-version-ids
  (let [source (archived-source)
        plan (migration/plan source)
        evidence (#'inspector/evidence source)
        candidate (#'inspector/install source plan evidence)
        owner @#'inspector/owner
        new-field @#'inspector/new-field
        reader @#'inspector/reader
        input (migration/derived-id :input-type owner)
        rows (fn [p kind] (filterv #(= owner (:fn-id %)) (get-in p [:additions kind])))
        at (revisions/structured-target-at source candidate)
        target (migration/target-snapshot source candidate)]
    (is (= owner (inspector/verified-parent source candidate)))
    (is (= [reader] (:parent-ids (first (filter #(= owner (:id %)) (:fn target))))))
    (doseq [kind [:input-binding :input-binding-version]]
      (is (= (mapv :id (rows plan kind)) (mapv :id (rows candidate kind)))))
    (let [retired (filter :deleted-at (rows candidate :input-binding-version))]
      (is (= 2 (count retired)))
      (is (every? #(= (:created-at %) (:deleted-at %)) retired)))
    (let [retired (filter #(and (= input (:fn-id %)) (:deleted-at %)) (get-in candidate [:additions :fn-slot-version]))]
      (is (= 2 (count retired)))
      (is (every? #(= (:created-at %) (:deleted-at %)) retired)))
    (doseq [cut [100 101 110]]
      (is (= [[new-field]] (mapv :target-path (filter #(= owner (:fn-id %)) (:input-binding (at cut))))))
      (is (= [new-field] (mapv :slot-id (filter #(= input (:fn-id %)) (:fn-slot (at cut)))))))
    (is (= (:binding source) (:binding target)))
    (is (= (:binding-version source) (:binding-version target)))
    (is (thrown? clojure.lang.ExceptionInfo
          (inspector/verified-parent (assoc-in source [:binding 1 :value] :different) candidate)))
    (is (thrown? clojure.lang.ExceptionInfo
          (inspector/verified-parent source (assoc-in candidate [:mapping :inspector-return] (random-uuid)))))
    (let [edits (filter :parent-ids (#'offline/editable-function-fields candidate :fn (get-in candidate [:changes :fn]) source))]
      (is (= [[owner [reader]]] (mapv (juxt :id :parent-ids) edits))))))


(deftest refuses-to-drop-unrecognized-type-or-scoped-input-evidence
  (let [source (archived-source)
        plan (migration/plan source)
        proof (#'inspector/evidence source)
        input (migration/derived-id :input-type @#'inspector/owner)
        unrelated [:refine :text [:not= "unknown constraint"]]
        change (fn [id-key rows]
                 (mapv #(cond-> % (= input (id-key %)) (assoc :constraint unrelated)) rows))
        foreign-type (-> plan (update-in [:additions :fn] (partial change :id))
                         (update-in [:additions :fn-version] (partial change :fn-id)))
        scoped (update-in plan [:additions :input-binding] conj {:id (random-uuid)
                                                                 :scope-path [(first @#'inspector/binding-ids)]})]
    (is (nil? (#'inspector/install source foreign-type proof)))
    (is (nil? (#'inspector/install source scoped proof)))))
