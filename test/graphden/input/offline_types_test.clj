(ns graphden.input.offline-types-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-types :as types]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as record-types]))


(deftest branched-inline-records-require-the-original-field-event
  (let [[root child module] (repeatedly 3 random-uuid)
        owner (ids/fn-id "sample" :reader)
        slot (ids/slot-id owner "item")
        type {:package-name :text}
        type-id (record-types/resolve-type-ref type {})
        row {:id slot :name "item" :type-fn-id type-id}
        membership {:id (ids/fn-slot-id owner slot) :fn-id owner :slot-id slot :position 0}
        fields {:names {} :fields {slot {:type type :type-id type-id :canonical? true :module "sample"
                                         :row row :membership membership}}}
        recover #(types/missing-inline-records fields %)]
    (doseq [revision [{} {:change-id (random-uuid) :change-revision 7}]]
      (let [stamp (merge revision {:branch-id root :author-label "test" :created-at #inst "2026-01-02"})
            birth (merge stamp membership {:id (random-uuid) :fn-slot-id (:id membership)})
            event (assoc stamp :id (random-uuid) :fn-id owner :created-at #inst "2026-01-01")
            source {:branch [{:id child :base-branch-id root} {:id root}]
                    :ns [{:id module :name "sample"}]
                    :fn [{:id owner :namespace-id module} {:id (ids/primitive-fn-id :text)}]
                    :slot [row] :fn-slot [membership] :fn-version [event] :fn-slot-version [birth]}
            result (recover source)]
        (is (= [type-id] (mapv :id (:fn result))))
        (is (= ["package-name"] (mapv :name (:slot result))))
        (is (= [stamp stamp] (mapv #(select-keys % (keys stamp)) (concat (:fn-version result) (:fn-slot-version result)))))
        (is (= result (recover (assoc-in source [:fn-version 0 :created-at] (:created-at birth)))))
        (doseq [bad [(assoc source :branch-merge [{}])
                     (update source :fn-version conj (assoc event :fn-id type-id :deleted-at (:created-at birth)))
                     (update source :fn-slot-version conj (assoc (first (:fn-slot-version result)) :deleted-at (:created-at birth)))
                     (update source :fn-slot-version conj (assoc birth :id (random-uuid) :created-at #inst "2026-01-04"))
                     (assoc-in source [:fn-version 0 :created-at] #inst "2026-01-03")
                     (assoc-in source [:fn-version 0 :branch-id] child)]]
          (is (empty? (recover bad))))
        (doseq [[k v] [[:author-label "other"] [:change-id (random-uuid)] [:deleted-at #inst "2026-01-03"]
                       [:position 1] [:branch-id child] [:slot-id (random-uuid)] [:input-default false]]]
          (is (empty? (recover (assoc-in source [:fn-slot-version 0 k] v))) k))))))


(deftest published-rename-at-one-installation
  (let [[root fork app module] (repeatedly 4 random-uuid)
        owner (ids/fn-id "app.inheritance" :_inheritance-wire-field)
        parent (ids/fn-id "core.logic" :const)
        port (ids/slot-id parent :value)
        field (ids/slot-id owner :wire-field)
        keyword-id (ids/primitive-fn-id :keyword)
        row {:id field :name "wire-field" :source-slot-id port :required false :type-fn-id keyword-id}
        membership {:id (ids/fn-slot-id owner field) :fn-id owner :slot-id field :position 0}
        binding {:id (ids/binding-id owner port) :fn-id owner :slot-id port :value-present false :type-override-fn-id keyword-id}
        stamp {:branch-id root :change-id (random-uuid) :change-revision 7 :author-label "Installer"}
        source {:branch [{:id fork :base-branch-id root} {:id root}]
                :ns [{:id app :name "app"} {:id module :parent-id app :name "inheritance"}]
                :fn [{:id owner :namespace-id module :name "_inheritance-wire-field" :parent-ids [parent]}]
                :fn-version [(assoc stamp :id (random-uuid) :fn-id owner :name "_inheritance-wire-field" :created-at #inst "2026-01-02")]
                :fn-slot [membership]
                :fn-slot-version [{:id (random-uuid) :branch-id root :fn-slot-id (ids/fn-slot-id parent port)
                                   :fn-id parent :slot-id port :created-at #inst "2026-01-01"}
                                  (merge stamp membership {:id (random-uuid) :fn-slot-id (:id membership) :created-at #inst "2026-01-03"})]
                :binding [binding]
                :binding-version [(merge stamp binding {:id (random-uuid) :binding-id (:id binding) :created-at #inst "2026-01-04"})]}
        domains {:names {} :native-ids #{parent}
                 :fields {field {:row row :membership membership :type :keyword :type-id keyword-id :module "app.inheritance"}}}
        recover #(get (types/structural-aliases domains %) field)
        policy (recover source)]
    (is (= keyword-id (:physical policy)))
    (is (= (:id binding) (:binding-id policy)))
    (is (= (ids/primitive-fn-id :any) (:binding-physical policy)))
    (doseq [changed [(assoc source :branch-merge [{}])
                     (assoc-in source [:fn-version 0 :branch-id] fork)
                     (assoc-in source [:fn-slot-version 1 :author-label] "Editor")
                     (assoc-in source [:binding-version 0 :change-id] (random-uuid))
                     (assoc-in source [:binding 0 :type-override-fn-id] (random-uuid))
                     (update source :binding-version conj (first (:binding-version source)))]]
      (is (nil? (recover changed))))))
