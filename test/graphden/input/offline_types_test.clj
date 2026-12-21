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
