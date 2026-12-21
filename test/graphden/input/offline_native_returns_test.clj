(ns graphden.input.offline-native-returns-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-native-returns :as returns]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]))


(deftest erased-polymorphic-return-needs-an-unchanged-native-and-both-pins
  (let [[root input version] (repeatedly 3 random-uuid)
        id (ids/fn-id "sample" :unique)
        sequence-id (ids/primitive-fn-id :sequence)
        slot (ids/slot-id id :values)
        field {:id slot :name "values" :type-fn-id sequence-id :required true}
        owner {:id id :name "unique" :parent-ids [] :return-type-fn-id sequence-id}
        birth (assoc owner :id version :fn-id id :branch-id root :created-at #inst "2026-01-03")
        return '[:set x]
        descriptor (dissoc (first (records/inline-fn-type-rows-from-form return)) :kind)
        result (:id descriptor)
        signature {:args {:values '[:list x]} :return return :name :unique :namespace "sample" :fn-id id
                   :physical-abi {:arguments {:values {:field-id slot :type-id sequence-id :required true}}
                                  :return-type-id result}}
        local [(assoc owner :namespace-id "sample") [{:slot-id slot}] [field] [] []]
        ctx {:root root :target {:fns {id {:input-type-fn-id input}}}
             :installed {id local} :original {id (assoc-in local [0 :return-type-fn-id] result)}
             :histories {:fn {id [birth]}}}
        source {:fn [owner] :fn-version [birth]}
        before {:changes {:fn [(assoc owner :input-type-fn-id input)]
                          :fn-version [(assoc birth :input-type-fn-id input)]}}
        check (fn [s c plan sig verify] (returns/replay s c plan {id {:signature sig}} verify))
        verify #(and (= id %1) (= descriptor %2))
        after (check source ctx before signature verify)]
    (is (= [descriptor] (get-in after [:additions :fn])))
    (is (= result (get-in after [:changes :fn 0 :return-type-fn-id])))
    (is (= (assoc (get-in before [:changes :fn-version 0]) :return-type-fn-id result)
           (get-in after [:changes :fn-version 0])))
    (is (= (:created-at birth) (get-in after [:additions :fn-version 0 :created-at])))
    (is (= {version sequence-id} (get-in after [:mapping :return-type-origins id :source-versions])))
    (is (= after (check source ctx after signature verify)))
    (is (= before (check source ctx before signature (constantly false))))
    (doseq [changed [(assoc-in ctx [:installed id 0 :name] "edited")
                     (assoc-in ctx [:original id 1] [])
                     (assoc-in ctx [:histories :fn id] [birth birth])
                     (assoc-in ctx [:histories :fn id 0 :author-id] (random-uuid))]]
      (is (= before (check source changed before signature verify))))
    (let [edited (assoc birth :name "local")
          plan (assoc-in before [:changes :fn-version 0 :name] "local")]
      (is (= plan (check (assoc source :fn-version [edited]) (assoc-in ctx [:histories :fn id] [edited])
                         plan signature verify))))
    (doseq [changed [(dissoc signature :name)
                     (assoc signature :args {:values '[:list y]})
                     (assoc signature :return [:set :text])
                     (assoc-in signature [:physical-abi :return-type-id] sequence-id)
                     (assoc-in signature [:physical-abi :arguments :values :required] false)]]
      (is (= before (check source ctx before changed verify))))
    (doseq [collision [{:id result} {:id (random-uuid) :anonymous-hash (:anonymous-hash descriptor)}]]
      (is (= before (check (update source :fn conj collision) ctx before signature verify))))))
