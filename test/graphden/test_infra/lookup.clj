(ns graphden.test-infra.lookup
  "Pure lookup fixtures with real physical ports and independent identities."
  (:require
    [graphden.packages.records.ids :as ids]))


(defn implementation
  [mode]
  (let [[name args] (case mode
                      :key [:find-value '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}]
                      :path [:find-path '{:map [:union :null [:map a :any]] :path [:list [:union :int :keyword :text]] :default :any}])
        id (ids/fn-id "sample.readers" name)]
    {:base-fn-id id
     :root-entry {:fn-id id :namespace "sample.readers" :name name :lookup-mode mode
                  :args args :return :any :effects #{}}
     :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))}))


(defn writer
  []
  (let [id (ids/fn-id "sample.writers" :set-entry)
        args '{:map [:union :null [:map a :any]] :key :any :value :any}]
    {:base-fn-id id
     :root-entry {:fn-id id :namespace "sample.writers" :name :set-entry :map-key-arg :key
                  :args args :return :any :effects #{}}
     :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))}))
