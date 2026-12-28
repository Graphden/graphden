(ns graphden.input.preview-operands-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.preview-operands :as preview]
    [graphden.packages.records.ids :as ids]))


(defn- native
  [module name fields result effects]
  (let [id (ids/fn-id module name)]
    {:base-fn-id id
     :root-entry {:fn-id id :namespace module :name name :lookup-mode (when (= name :get) :key) :args fields :return result :effects effects}
     :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys fields))}))


(defn- check
  [host port child result args]
  (let [root [(:base-fn-id host) []]
        address [root (get-in host [:argument-paths port])]
        expected (get-in host [:root-entry :args port])
        edge (random-uuid)
        inner [(first root) [edge]]
        nested (random-uuid)
        target (:base-fn-id child)
        leaf (random-uuid)
        value [inner (get-in child [:argument-paths :value])]
        bound (fn [id fn-id] {:binding-id id :reference {:mode :value} :expression {:kind :ref :fn-id fn-id}})
        analysis {:scopes {[] {:signature-source host :bindings {address (assoc (bound edge target) :expected-type expected)}}
                           [edge] {:signature-source child :fn-id target :signature {:return result}
                                   :bindings {value (bound nested leaf)}}
                           [edge nested] {:fn-id leaf :signature {:return expected}}}}
        expressions (into {address {:op :invoke :type expected :scope inner :target-id target :binding-id edge}
                           value {:op :invoke :scope [(first root) [edge nested]] :target-id leaf :binding-id nested}}
                          (map (fn [[k v]] [[inner (get-in child [:argument-paths k])] v])) args)]
    (preview/read-type analysis expressions {root host inner child} address expected)))


(deftest nullable-inputs-follow-their-checked-producers
  (let [row [:union :null {:id :uuid}]
        host (native "sample" :consume {:parsed {:fn-id :uuid} :record row} [:map :keyword :any] #{:db})
        lookup (native "core.collections" :get
                       '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any #{})
        args {:coll {:op :read} :key {:op :literal :value :row} :default {:op :literal :value nil}}
        run #(check host :record %1 :any %2)]
    (is (= row (run lookup args)))
    (is (= row (run lookup (assoc-in args [:key :value] :other))))
    (is (nil? (run lookup (assoc-in args [:key :op] :read))))
    (is (nil? (run lookup (dissoc args :default))))
    (is (nil? (run (assoc-in lookup [:root-entry :effects] #{:db}) args))))
  (let [result [:union :keyword :text [:list :any] [:map :keyword :any]]
        candidate (conj result :null)
        host (native "sample" :accepts? {:domain candidate :expected result} :bool #{})
        choose (assoc-in (native "core.logic" :coalesce '{:value [:union :null a] :default b} '[:union a b] #{}) [:root-entry :nil-fallback?] true)
        run #(check host :domain choose result {:default {:op :literal :value %}})]
    (is (= candidate (run :any)))
    (is (nil? (run :text)))))
