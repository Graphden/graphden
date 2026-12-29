(ns graphden.editor.root-migration-slots-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.editor.root-migration-slots :as slots]
    [graphden.packages.records.ids :as ids]))


(deftest inherited-callback-slot-replaces-the-parser-placeholder
  (let [callback-id (random-uuid)
        ancestor-id (random-uuid)
        actual-slot-id (random-uuid)
        wrapper-id (ids/fn-id "migration-probe" :wrapper)
        placeholder (ids/slot-id callback-id :model)
        old-link (ids/binding-id wrapper-id placeholder)
        link (ids/binding-id wrapper-id actual-slot-id)
        records [{:kind :fn :id wrapper-id :parent-ids [callback-id]}
                 {:kind :binding :id old-link :fn-id wrapper-id :slot-id placeholder}
                 {:kind :binding-list-item :id (ids/binding-list-item-id old-link 0) :binding-id old-link :position 0}]
        definitions [{:namespace "migration-probe" :name :wrapper :args {:model {:value {}}}}]
        graph {:fns [{:id callback-id :parent-ids [ancestor-id]}
                     {:id ancestor-id :parent-ids []}]
               :slots [{:id actual-slot-id :name "model"}]
               :fn-slots [{:fn-id ancestor-id :slot-id actual-slot-id :position 0}]
               :bindings [] :list-items []}
        resolved (slots/resolve-bindings records definitions graph)]
    (is (not= placeholder actual-slot-id))
    (is (= actual-slot-id (:slot-id (second resolved))))
    (is (= link (:id (second resolved)) (:binding-id (last resolved))))
    (is (= (ids/binding-list-item-id link 0) (:id (last resolved))))
    (is (thrown? clojure.lang.ExceptionInfo
          (slots/resolve-bindings (assoc-in records [1 :id] (random-uuid)) definitions graph)))
    (is (= :legacy-callback-slots
           (try (slots/resolve-bindings records definitions (assoc graph :slots []))
                nil
                (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))))


(deftest unused-callback-input-is-removed-before-parsing
  (let [callback-id (random-uuid)
        slot-id (random-uuid)
        source-alias :migration/source
        bridge {:name :bridge :parent source-alias
                :args {:model {:ref :input-model} :theme {:ref :input-theme}}}
        ordinary {:name :ordinary :parent :core.collections/assoc
                  :args {:theme {:ref :input-theme}}}
        graph {:fns [{:id callback-id :parent-ids []}]
               :slots [{:id slot-id :name "model"}]
               :fn-slots [{:fn-id callback-id :slot-id slot-id :position 0}]
               :bindings [] :list-items []}]
    (is (= [(assoc bridge :args {:model {:ref :input-model}}) ordinary]
           (slots/prune-absent-callback-args [bridge ordinary] {source-alias callback-id} graph)))
    (is (= :legacy-callback-slots
           (try (slots/prune-absent-callback-args [bridge] {source-alias (random-uuid)} graph)
                nil
                (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))))
