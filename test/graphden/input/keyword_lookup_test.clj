(ns graphden.input.keyword-lookup-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.keyword-lookup :as lookup]
    [graphden.input.package-identity :as package-identity]
    [graphden.packages.records.ids :as ids]))


(deftest scalar-keyword-misses-keep-collection-inputs-intact
  (doseq [v ["" 1 false :id 'id (random-uuid) \a]]
    (is (nil? (lookup/collection-value v))))
  (doseq [v [nil {:id false} [:id] #{:id} (delay :private)]]
    (is (identical? v (lookup/collection-value v)))))


(deftest only-an-optional-package-alias-can-materialize-a-keyword-miss
  (let [id (ids/fn-id "sample" :lookup)
        native (ids/fn-id "core.collections" :get)
        scope [id []]
        field (ids/slot-id id :data)
        arg (fn [k] [(ids/slot-id native k)])
        port (fn [k] [scope (arg k)])
        source [scope [field]]
        target (port :coll)
        signature {:base-fn-id native :argument-paths (into {} (map (juxt identity arg)) [:coll :key :default])
                   :root-entry {:fn-id native :name :get :lookup-mode :key :namespace "core.collections" :return :any :effects #{}
                                :args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}}}
        scopes {scope (assoc signature :target-id id)}
        node {:signature-source signature
              :declared-contract {:fields [{:name :data :id field :required false :type :any :type-id (ids/primitive-fn-id :any)}]}
              :bindings {target {:binding-id (ids/binding-id id (first (arg :coll))) :origin-fn-id id
                                 :reference {:mode :projection :source source :actual-type :any}}}}
        expressions {source {:op :supplied :type :any}
                     target {:op :read :source source :nil-when-absent? true}
                     (port :key) {:op :literal :value :id}
                     (port :default) {:op :literal :value nil}}
        check (fn [node exprs] (lookup/operands {:scopes {[] node}} exprs scopes))]
    (package-identity/verify-with-packages
      {:declarations [{:fn-id id}]}
      (fn []
        (is (= #{target} (check node expressions)))
        (doseq [changed [(assoc-in expressions [source :type] :text)
                         (assoc-in expressions [source :op] :invoke)
                         (assoc-in expressions [target :nil-when-absent?] false)
                         (assoc-in expressions [(port :key) :value] 0)
                         (assoc-in expressions [(port :default) :value] false)
                         (assoc expressions :other {:op :read :source target})]]
          (is (empty? (check node changed))))
        (doseq [changed [(assoc-in node [:declared-contract :fields 0 :required] true)
                         (assoc-in node [:bindings target :binding-id] (random-uuid))
                         (assoc-in node [:signature-source :root-entry :effects] #{:db})]]
          (is (empty? (check changed expressions))))))
    (package-identity/verify-with-packages {} #(is (empty? (check node expressions))))))
