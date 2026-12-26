(ns graphden.input.offline-inherited-writers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-inherited-writers :as writers]
    [graphden.input.source-env-routes :as routes]))


(deftest child-label-follows-one-existing-inherited-reader
  (let [[child parent target root id field edge label] (repeatedly 8 random-uuid)
        row {:id id :fn-id child :target-path [field] :scope-path [] :value-present false}
        event {:id (random-uuid) :branch-id root :created-at (java.util.Date. 2000)
               :fn-id child :slot-id field :binding-id id :value-present false}
        prior {:id (random-uuid) :branch-id root :created-at (java.util.Date. 1000)}
        entry {:slot-id field :ext-name :parsed}
        reader {:slot-id field :uses [edge] :callbacks [] :fn-id target}
        origin {:id label :fn-id parent :public-name "parsed" :public-root true
                :scope-path [edge] :target-path [field]}
        ctx {:root root :timeline (delay {:reader-isolated? #{child parent}})
             :origins {[[child []] [field]] id} :histories {:binding {id [event]}}
             :projected {id [(migration/path-binding {} event true)] label [prior]}
             :target {:bindings {parent [origin]} :fields {field {:name "parsed"}}
                      :fns {child {:parent-ids [parent]}}
                      :by-id {edge {:expression-kind "ref" :ref-fn-id target}}}}
        check (fn [c r sites]
                (with-redefs [surface/public-free-entries (constantly [entry])
                              routes/supplied-reader-ownership (constantly {:readers sites})]
                  (#'writers/inherited-label c r)))]
    (is (= {:owner child :edits {id {:public-name "parsed" :public-root true :scope-path [edge]}}}
           (check ctx row [reader])))
    (is (nil? (check ctx row [reader reader])))
    (is (nil? (check ctx (assoc row :required true) [reader])))
    (is (nil? (check (assoc-in ctx [:origins [[child [edge]] [field]]] label) row [reader])))
    (is (nil? (check (assoc-in ctx [:projected label 0 :created-at] (java.util.Date. 3000)) row [reader])))
    (is (nil? (check ctx row [(assoc reader :fn-id (random-uuid))])))))
