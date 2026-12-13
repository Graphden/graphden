(ns graphden.input.offline-positional-callbacks-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-positional-callbacks :as positional]))


(deftest record-callback-replays-one-whole-port-only-for-complete-matching-leaves
  (let [[owner callback nested primary captured type-id left right] (repeatedly 8 random-uuid)
        source [owner [callback]]
        target [owner [callback nested]]
        shape {:left :text :right :bool}
        record (fn [id domain]
                 {:id id :type domain :type-id type-id
                  :fields [{:id left :name :left :type (:left domain)}
                           {:id right :name :right :type (:right domain)}]})
        analysis {:fn-id owner
                  :scopes {[callback] {:configured-contract {:fields [(record primary shape)]}}
                           [callback nested] {:configured-contract {:fields [(record captured shape)]}}}}
        closure {:parameters [:item]
                 :call-sites [{:target [source [primary left]] :parameter :item :value-path [:left]}
                              {:target [source [primary right]] :parameter :item :value-path [:right]}]
                 :external-captures [{:target [target [captured left]] :value-path [:item :left]}
                                     {:target [target [captured right]] :value-path [:item :right]}]}
        proof #'positional/parameter-layout]
    (is (= {:primary [source [primary]] :ports #{[target [captured]]}
            :removed #{[target [captured left]] [target [captured right]]}}
           (proof analysis closure)))
    (is (nil? (proof analysis (update closure :external-captures pop))))
    (is (nil? (proof analysis (assoc-in closure [:external-captures 1 :value-path] [:other :right]))))
    (is (nil? (proof (assoc-in analysis [:scopes [callback nested] :configured-contract :fields 0]
                               (record captured {:left :text :right :int}))
                     closure)))))


(deftest positional-reader-follows-its-projection-to-a-port-inside-the-callback
  (let [[root callback nested callee fn-id item alias] (repeatedly 7 random-uuid)
        path [callback nested callee]
        reader [[root path] [item]]
        parent [[root [callback nested]] [item]]
        analysis {:scopes {path {:fn-id fn-id
                                 :bindings {reader {:expression {:kind :projection}
                                                    :reference {:source parent}}}}}}
        source {:reader {:fn-id fn-id :uses [nested callee]} :ports #{item}}
        prove (fn [from fields]
                (#'positional/scoped-reader
                 (assoc-in analysis [:scopes path :bindings reader :reference :source] from)
                 #{} {} [root [callback]] source fields))
        renamed [[root [callback nested]] [alias]]]
    (is (= #{reader parent} (prove parent {})))
    (is (= #{reader} (prove [[root []] [item]] {})))
    (is (= #{reader} (prove [[root [callback callee]] [item]] {})))
    (is (= #{reader renamed} (prove renamed {alias {:source-slot-id item}})))
    (is (= #{reader} (prove renamed {})))))
