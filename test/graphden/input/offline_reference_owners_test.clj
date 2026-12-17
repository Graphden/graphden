(ns graphden.input.offline-reference-owners-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reference-owners :as owners]
    [graphden.packages.records.ids :as ids]))


(deftest inherited-name-requires-the-actual-physical-reader
  (let [[child field source type-id writer use-id leaf] (repeatedly 7 random-uuid)
        parent (ids/fn-id "web.crud" :ref-owner-bindings)
        input-alias {:id (random-uuid) :fn-id child :slot-id field}
        original {:fn-map {child {:parent-ids [parent]} parent {}}
                  :slot-map {field {:source-slot-id source}}
                  :fn-slots-by-fn {child [input-alias]}
                  :binding-by-fn-slot {[child source] {:id writer :type-override-fn-id type-id}}}
        index {:fields {field {:source-slot-id source :name "fn-id" :type-fn-id type-id}
                        source {:name "target-fn-id"}}
               :bindings {parent [{:scope-path [use-id] :target-path [leaf] :expression-kind "projection"
                                   :projection-scope-path [] :projection-path [source]}]}
               :by-id {writer {:fn-id child :type-override-fn-id type-id :scope-path [] :target-path [source]
                               :value-present false}}}
        claim (fn [idx]
                (#'owners/inherited-target {:index idx :original original
                                            :history {:graph (constantly original) :cuts (sorted-set 1 2) :latest 2}}
                                           child))]
    (with-redefs-fn {#'ordinary/archived-writer-stamp (fn [_ _] {:change-revision 1})
                     #'owners/target-readers (fn [_ _] #{{:uses [use-id] :slot-id leaf}})}
      (fn []
        (is (= [[field] [source]]
               ((juxt :target-path :projection-path) (:projection (claim index)))))
        (is (nil? (claim (assoc-in index [:bindings parent 0 :scope-path] [(random-uuid)]))))
        (is (nil? (claim (assoc-in index [:by-id writer :type-override-fn-id] (random-uuid)))))
        (is (nil? (claim (assoc-in index [:by-id writer :expression-kind] "value"))))))))
