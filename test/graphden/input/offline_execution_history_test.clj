(ns graphden.input.offline-execution-history-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-execution-history :as history]
    [graphden.packages.records.ids :as ids]))


(deftest historical-parser-argument-follows-the-original-call
  (let [[owner ref relay helper writer root slot] (repeatedly 7 random-uuid)
        parser (ids/fn-id "app.lookups" :fn-id-param)
        request (migration/derived-id :query-request-field parser)
        row {:id (random-uuid) :fn-id owner :scope-path [ref] :target-path [request] :public-name "request"}
        stamp {:id (random-uuid) :created-at (java.util.Date. 20) :branch-id root}
        ctx {:root root :projected {writer [stamp]}
             :target {:fields {slot {:name "string"}}
                      :by-id {ref {:ref-fn-id helper} relay {:ref-fn-id parser}}
                      :bindings {helper [{:expression-kind "projection" :projection-scope-path []
                                          :projection-path [request] :scope-path [relay]}]
                                 parser [{:id writer :target-path [slot] :scope-path [] :expression-kind "ref"}]}}}
        earlier (assoc row :target-path [slot] :public-name "string")]
    (is (= [stamp (assoc earlier :scope-path [ref relay])]
           (#'history/parser-transition ctx row)))
    (is (= [stamp earlier]
           (#'history/parser-transition (assoc-in ctx [:target :by-id ref :ref-fn-id] parser) row)))
    (doseq [changed [(assoc-in ctx [:target :by-id relay :ref-fn-id] owner)
                     (assoc-in ctx [:target :fields slot :name] "other")
                     (assoc-in ctx [:projected writer] [stamp stamp])
                     (assoc-in ctx [:projected writer 0 :deleted-at] (:created-at stamp))
                     (assoc-in ctx [:target :bindings helper 0 :projection-path] [slot])]]
      (is (thrown? clojure.lang.ExceptionInfo (#'history/parser-transition changed row))))))


(deftest no-projection-before-the-last-operand
  (let [[root edge child] (repeatedly 3 random-uuid)
        event (fn [ms] {:id (random-uuid) :branch-id root :created-at (java.util.Date. ms)})
        start (event 1)
        end (event 3)
        ctx {:root root :projected {edge [start] child [end]}}
        row {:scope-path [edge child]}]
    (is (= end (#'history/activation ctx [(event 2)] row)))
    (is (thrown? clojure.lang.ExceptionInfo
          (#'history/activation (update ctx :projected dissoc child) [start] row)))))
