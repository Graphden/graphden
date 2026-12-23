(ns graphden.input.offline-constant-readers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-constant-readers :as readers]
    [graphden.input.source-env-routes :as env]))


(deftest insert-before-an-existing-generated-pair-only
  (let [[input id slot other peer root] (repeatedly 6 random-uuid)
        hidden (migration/derived-id :lexical-field other)
        writer {:id id :slot-id slot}
        sibling {:id other :slot-id peer}
        members (mapv (fn [s n] {:id (random-uuid) :fn-id input :slot-id s :position n}) [hidden peer] [3 4])
        ctx {:root root :target {:members {input members}} :memberships {}
             :member-events (into {} (map #(vector (:id %) [{:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}])) members)}
        layout (fn [c order] (#'readers/layout c input writer sibling order))
        before (layout ctx [slot peer])
        after (layout ctx [peer slot])]
    (is (= [3 4] (mapv :position (:members before))))
    (is (= [5 6] (mapv #(get-in before [:defaults (:id %) :position]) members)))
    (is (= [5 6] (mapv :position (:members after))))
    (is (nil? (:defaults after)))
    (is (nil? (layout (assoc-in ctx [:memberships (:id (first members))] {:fn-id input}) [slot peer])))
    (is (nil? (layout (assoc ctx :member-events {}) [slot peer])))))


(deftest a-reference-must-own-every-read
  (let [[owner writer slot target edge] (repeatedly 5 random-uuid)
        row {:id writer :slot-id slot :ref-fn-id target}
        reader {:slot-id slot :fn-id target :uses [edge]}
        paths (fn [origin site]
                (with-redefs [env/reference-reader-index
                              (fn [& _] {:complete? true :reads [{:origin {:binding-id origin} :reader site}]})]
                  (#'readers/paths {} owner row {})))]
    (is (= [[edge]] (paths writer reader)))
    (is (nil? (paths (random-uuid) reader)))
    (is (nil? (paths writer (assoc reader :fn-id (random-uuid)))))
    (is (nil? (paths writer (assoc reader :callbacks [[owner slot target edge]]))))))
