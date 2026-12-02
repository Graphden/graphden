(ns graphden.input.source-context-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-context :as context]
    [graphden.packages.records.ids :as ids]))


(deftest declaration-index-replays-current-local-and-imported-definitions
  (let [id (ids/fn-id "example" :value)
        imported {:namespace "example" :name :value :return-type :text}
        local (assoc imported :return-type :int)
        prepared {:defs-by-name {:value imported} :name->id {:value id} :fn-defs [local]}
        indexed (context/with-declaration-index prepared {id imported})
        declarations #(get (context/environment %) :definition-by-id)]
    (is (= {id local} (declarations prepared) (declarations indexed)))
    (let [changed (assoc indexed :fn-defs [(assoc local :return-type :bool)])]
      (is (= {id (assoc local :return-type :bool)} (declarations changed))))
    (let [changed (assoc indexed :defs-by-name {} :fn-defs [])]
      (is (= {} (declarations changed))))))


(deftest a-named-ancestor-replays-only-its-certified-original-binding
  (let [[owner binding-id slot target edge snapshot] (repeatedly 6 random-uuid)
        source {:kind :binding :id binding-id :fn-id owner :ref-fn-id target :slot-id slot :value-present false}
        row {:id binding-id :fn-id owner :ref-fn-id target :scope-path [edge] :target-path [slot] :expression-kind "ref"}
        route [:fragment :handler]
        certificate {:public-path route :address [[owner [edge]] [slot]] :row row :snapshot-id snapshot :edges [{:binding-id edge}]}
        entry {:identity owner :verification :authored-source-equivalent
               :legacy {:records [source] :arguments [{:scope-certificate certificate}]}
               :v2 {:scoped-inputs {route {:row row}}}}
        replay (fn [baseline current]
                 (#'context/dependency-scoped-reference
                  {:context (context/with-scoped-references {} baseline)
                   :definition-by-id {owner {:name :route}}
                   :records-of (fn [_] [current])} owner binding-id))]
    (is (= (dissoc certificate :public-path) (replay entry source)))
    (doseq [stale [(assoc source :ref-fn-id (random-uuid)) (assoc source :slot-id (random-uuid))
                   (assoc source :value-present true) (assoc source :fn-id (random-uuid))]]
      (is (nil? (replay entry stale))))
    (doseq [unverified [(assoc entry :verification :blocked)
                        (assoc-in entry [:v2 :scoped-inputs route :row :target-path] [(random-uuid)])
                        (assoc-in entry [:legacy :arguments 0 :scope-certificate :address 0 1] [])]]
      (is (nil? (replay unverified source))))))
