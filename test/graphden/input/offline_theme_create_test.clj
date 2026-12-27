(ns graphden.input.offline-theme-create-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-theme-create :as theme]
    [graphden.packages.records.ids :as ids]))


(deftest only-generated-namespace-omissions-can-be-forwarded
  (let [[owner input] (repeatedly 2 random-uuid)
        base (ids/fn-id "app.lookups" :fn-ns-path)
        field (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        paths (repeatedly 8 #(vector (random-uuid)))
        rows (mapv (fn [via]
                     {:id (migration/derived-id :archived-ns-path-default base via field)
                      :fn-id base :scope-path via :target-path [field]
                      :expression-kind "value" :value-present true :value nil}) paths)
        t {:fns {owner {:parent-ids [base] :input-type-fn-id input}}
           :members {input [{:slot-id (random-uuid) :position 2}]}
           :bindings {base rows}}
        recover #(#'theme/path-defaults % owner {:id owner})
        frame (recover t)]
    (is (= [[field 3]] (mapv (juxt :slot-id :position) (:members frame))))
    (is (= (sort paths) (map :scope-path (:routes frame))))
    (is (every? #(= ["projection" [] [field] [field]]
                    (mapv % [:expression-kind :projection-scope-path :projection-path :target-path])) (:routes frame)))
    (doseq [changed [(assoc-in t [:bindings base 0 :id] (random-uuid))
                     (assoc-in t [:bindings base 0 :value] false)
                     (assoc-in t [:bindings base 0 :value-present] false)
                     (update-in t [:bindings base] pop)
                     (assoc-in t [:members input 0 :slot-id] field)
                     (assoc-in t [:fns owner :parent-ids] [(random-uuid)])]]
      (is (thrown? clojure.lang.ExceptionInfo (recover changed))))))
