(ns graphden.input.source-callback-readers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-callback-readers :as proof]
    [graphden.input.source-package-fixtures :as packages]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(deftest positional-reader-proof-needs-each-original-use-of-the-physical-slot
  (let [n "positional-readers"
        id (partial ids/fn-id n)
        definitions (into (vec (packages/declarations "packages/core/hof/fns.edn" #{:map}))
                          (map #(assoc % :namespace n))
                          [{:name :observe :args {:item :any} :return-type :any}
                           {:name :combine :args {:item :any :left :any :right :any} :return-type :any}
                           {:name :callback :parent :combine :lambda-params [:item]
                            :args {:left :observe :right :observe}}
                           {:name :owner :parent :map :args {:func :callback :coll {:value [1 2]}}}])
        prepared (parse/prepare-module definitions {} {})
        roots (native/with-physical-abis {(ids/fn-id "core.hof" :map) (get @packages/web-base-definitions :map)}
                                         (parse/parse-prepared-module prepared))
        owner (id :owner)
        callback (id :callback)
        slot (ids/slot-id (ids/fn-id "core.hof" :map) :func)
        call-id (ids/binding-id owner slot)
        nested-slot (ids/slot-id (id :observe) :item)
        branches (mapv #(ids/binding-id callback (ids/slot-id (id :combine) %)) [:left :right])
        primary {:target [[owner [call-id]] [(ids/slot-id (id :combine) :item)]] :parameter :item :value-path []}
        external (mapv (fn [edge] {:target [[owner [call-id edge]] [nested-slot]] :value-path [:item]}) branches)
        row {:id call-id :fn-id owner :ref-fn-id callback :expression-kind "ref" :scope-path [] :target-path [slot]}
        address [[owner []] [slot]]
        context {:bindings {call-id row}}
        graph {:status :checked :fn-id owner
               :closures {address {:parameters [:item] :call-sites [primary] :external-captures external}}
               :dependencies (mapv (fn [edge] {:to [owner [call-id edge]] :binding-id edge :mode :value}) branches)
               :scopes (into {[] {:fn-id owner :bindings {address {:binding-id call-id :expression {:kind :ref :fn-id callback}
                                                                   :reference {:mode :graph-callable}}}}
                              [call-id] {:fn-id callback}}
                             (map (fn [edge] [[call-id edge] {:fn-id (id :observe)}])) branches)}
        check #(proof/correspondence prepared roots %1 %2 row)
        result (check context graph)]
    (is (= (set (map :target (conj external primary))) (:targets result)))
    (is (= #{[] [(first branches)] [(second branches)]} (set (map :uses (:witness result)))))
    (is (nil? (check context (update-in graph [:closures address :external-captures] pop))))
    (is (nil? (check context (update-in graph [:closures address :external-captures] conj (first external)))))
    (is (nil? (check context (assoc-in graph [:dependencies 0 :mode] :graph-callable))))
    (is (nil? (check context (assoc-in graph [:scopes [call-id (first branches)] :fn-id] (random-uuid)))))
    (is (nil? (check (assoc-in context [:bindings call-id :ref-fn-id] (random-uuid)) graph)))))
