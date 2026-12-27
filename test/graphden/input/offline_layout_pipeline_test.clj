(ns graphden.input.offline-layout-pipeline-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-layout-pipeline :as pipeline]))


(deftest a-new-stage-never-delays-the-original-read-or-backdates-a-new-one
  (let [[edge via child extra field] (repeatedly 5 random-uuid)
        stamp (fn [ms] {:id (random-uuid) :created-at (java.util.Date. ms)})
        start (stamp 10)
        change (stamp 30)
        steps {via (stamp 20) child start extra (stamp 40)}
        row {:id (random-uuid) :scope-path [edge via child] :target-path [field]
             :projection-scope-path [edge via] :projection-path [field]}
        added (assoc row :id (random-uuid) :scope-path [edge extra])
        replay #(#'pipeline/stage-history % edge via start change [row added])
        {:keys [adapter-stamps prior-readers]} (replay steps)
        [prior] prior-readers]
    (is (= 1 (count prior-readers)))
    (is (= (:id row) (:input-binding-id prior)))
    (is (= (:created-at start) (:created-at prior)))
    (is (= [edge child] (:scope-path prior)))
    (is (= [edge] (:projection-scope-path prior)))
    (is (= change (adapter-stamps (:id row))))
    (is (= (steps extra) (adapter-stamps (:id added))))
    (is (thrown? clojure.lang.ExceptionInfo (replay (dissoc steps child))))))
