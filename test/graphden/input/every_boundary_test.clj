(ns ^:serial graphden.input.every-boundary-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.callback-input :as callbacks]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(deftest every-boundaries-keep-all-checked-readers-of-a-record-parameter
  (let [[owner binding target pred first-port second-port field] (repeatedly 7 random-uuid)
        scope [owner [binding]]
        callback [[owner []] [pred]]
        element {:name :text}
        addresses (mapv #(vector scope [%]) [first-port second-port])
        leaves (mapv #(vector scope [(first (second %)) field]) addresses)
        nodes (mapv (fn [address leaf]
                      {:name :item :type element :address address
                       :fields [{:name :name :type :text :address leaf}]})
                    addresses leaves)
        record-cells (into {} (map (fn [address leaf]
                                     [address {:op :record :type element
                                               :fields [[:name leaf]] :required-fields #{leaf}}])
                                   addresses leaves))
        expressions (into (assoc record-cells callback {:op :closure :scope scope :target-id target})
                          (map #(vector % {:op :supplied :type :text})) leaves)
        closure {:parameters [:item] :scope scope :type [:fn {:item element} :bool #{} :unknown]
                 :call-sites (mapv #(hash-map :address %) leaves)
                 :parameter-surface {:root {:fields nodes}}}
        analysis {:scopes {[binding] {:fn-id target}}}
        checked? (fn [expr closure]
                   (#'callbacks/guarded-callback? analysis expr {callback closure} callback element true))]
    (is (checked? expressions closure))
    (is (not (checked? (assoc-in expressions [(second leaves) :type] :any) closure)))
    (is (not (checked? expressions (update closure :call-sites pop))))))
