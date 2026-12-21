(ns graphden.input.offline-installed-parser-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-annotations :as annotations]
    [graphden.input.offline-installed-forms :as forms]
    [graphden.packages.records.ids :as ids]))


(deftest historical-reader-steps-need-one-unchanged-physical-reference
  (let [[owner root id target slot] (repeatedly 5 random-uuid)
        row {:id id :fn-id owner :ref-fn-id target :expression-kind "ref" :scope-path [] :target-path [slot]}
        event (assoc row :id (random-uuid) :branch-id root :input-binding-id id :created-at #inst "2026-01-03")
        check #(#'annotations/parser-step-stamp {:root root :projected {id %}} row)]
    (is (= event (check [event])))
    (is (nil? (check [])))
    (is (nil? (check [event event])))
    (doseq [[key value] [[:fn-id (random-uuid)] [:branch-id (random-uuid)] [:ref-fn-id (random-uuid)]
                         [:target-path [(random-uuid)]] [:scope-path [(random-uuid)]] [:expression-kind "value"]
                         [:deleted-at #inst "2026-01-04"] [:change-revision 1]]]
      (is (nil? (check [(assoc event key value)]))))))


(deftest installed-request-keeps-the-original-pin-and-its-event
  (let [[owner root version] (repeatedly 3 random-uuid)
        field @#'annotations/request-body-field
        id (ids/binding-id owner field)
        pin {:id id :fn-id owner :slot-id field :value-present false}
        stamp {:id version :branch-id root :created-at #inst "2026-01-02"}
        event (assoc (merge pin stamp) :binding-id id)
        stored {:id id :fn-id owner :scope-path [] :target-path [field] :value-present false}
        emitted (assoc (merge stored stamp) :input-binding-id id)
        ctx {:root root :versions {id [event]} :emitted {id stored} :projected {id [emitted]}}
        proof #(#'annotations/installed-pin % pin)]
    (is (= event (proof ctx)))
    (doseq [changed [(update-in ctx [:versions id] conj event)
                     (assoc-in ctx [:versions id 0 :value-present] true)
                     (assoc-in ctx [:projected id 0 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:projected id 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:projected id 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:emitted id :target-path] [(random-uuid)])
                     (assoc-in ctx [:emitted id :expression-kind] "value")]]
      (is (nil? (proof changed))))))


(deftest form-reader-uses-the-last-reference-at-its-original-address
  (let [[owner root id target slot field] (repeatedly 6 random-uuid)
        row {:id id :fn-id owner :ref-fn-id target :expression-kind "ref" :scope-path [] :target-path [slot]}
        edit (assoc row :id (random-uuid) :branch-id root :input-binding-id id :created-at #inst "2026-01-03")
        prior (assoc edit :id (random-uuid) :created-at #inst "2026-01-01" :ref-fn-id (random-uuid))
        birth {:id (random-uuid) :branch-id root :created-at #inst "2026-01-02"}
        ctx {:root root :versions {id [edit prior]}}
        check #(#'forms/step-event (assoc-in ctx [:versions id] %) row)
        [project event] (#'forms/projection ctx owner field birth [slot [row]])]
    (is (= edit (check [edit])))
    (is (= edit (check [prior edit])))
    (is (nil? (check [prior])))
    (is (= (:created-at edit) (:created-at event)))
    (is (= (:id project) (:input-binding-id event)))
    (is (= [[id] [slot] [field]] (mapv project [:scope-path :target-path :projection-path])))
    (doseq [[k v] [[:change-revision 1] [:branch-id (random-uuid)] [:id (:id edit)]
                   [:created-at (:created-at edit)] [:fn-id (random-uuid)] [:scope-path [id]]
                   [:input-binding-id (random-uuid)] [:target-path [field]] [:deleted-at #inst "2026-01-02"]
                   [:expression-kind "value"] [:ref-fn-id nil]]]
      (is (nil? (check [edit (assoc prior k v)])) k))))
