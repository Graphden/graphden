(ns graphden.input.offline-scoped-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-scoped :as scoped]))


(deftest shared-reader-follows-a-single-coinstalled-projection
  (let [[parent child edge writer inner field] (repeatedly 6 random-uuid)
        source [(migration/derived-id :lexical-field writer)]
        project (fn [id owner via from]
                  {:id (migration/derived-id :lexical-read id via [field]) :fn-id owner
                   :scope-path via :target-path [field] :expression-kind "projection"
                   :projection-path from :projection-scope-path [] :value-present false})
        rows [{:id writer :fn-id parent :scope-path [] :target-path source
               :expression-kind "value" :value-present true :value nil}
              {:id edge :fn-id parent :scope-path [] :target-path [(random-uuid)]
               :expression-kind "ref" :ref-fn-id child}
              (project inner child [inner] [field])
              (project writer parent [edge inner] source)]
        stamp {:change-id (random-uuid) :branch-id (random-uuid) :change-revision 1}
        history (mapv #(merge % stamp {:input-binding-id (:id %) :id (random-uuid)}) rows)
        plan {:additions {:input-binding rows :input-binding-version history
                          :fn-slot [{:id (migration/derived-id :implicit-input-member child field)}]}}
        moved (scoped/relay-shared-reads plan)]
    (is (= (assoc-in rows [3 :scope-path] [edge]) (get-in moved [:additions :input-binding])))
    (is (= (assoc-in history [3 :scope-path] [edge]) (get-in moved [:additions :input-binding-version])))
    (is (= moved (scoped/relay-shared-reads moved)))
    (doseq [changed [(assoc-in plan [:additions :input-binding-version 2 :change-revision] 2)
                     (assoc-in plan [:additions :input-binding-version 0 :deleted-at] java.time.Instant/EPOCH)
                     (assoc-in plan [:additions :fn-slot] [])
                     (assoc-in plan [:additions :input-binding 3 :id] (random-uuid))
                     (update-in plan [:additions :input-binding] conj
                                (assoc (last rows) :id (random-uuid) :scope-path [edge]))]]
      (is (= changed (scoped/relay-shared-reads changed))))))
