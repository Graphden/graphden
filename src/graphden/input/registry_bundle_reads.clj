(ns graphden.input.registry-bundle-reads
  "Keep list validation on materialized Registry imports at the writer read."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private definitions [:list [:map :keyword :any]])
(def ^:private definitions-path [(ids/slot-id (registry :adopt-bundle-identities!) :fn-defs)])


(defn- argument
  [scope native field]
  [scope [(ids/slot-id native field)]])


(defn- parsed-graph?
  [analysis expressions scopes selected]
  (let [branch (ids/fn-id "core.logic" :if)
        is-a (ids/fn-id "core.logic" :is-a?)
        lookup (ids/fn-id "core.collections" :get)
        decoder (registry :parse-graph-edn)
        invoke (partial domain/value-scope analysis expressions)
        native? (partial domain/native? analysis scopes)
        predicate (invoke (argument selected branch :test))
        envelope (invoke (argument selected branch :then))
        parsed? (fn [scope]
                  (and (= (registry :_import-parsed) (get-in scopes [scope :target-id]))
                       (native? scope decoder {:string :text} :any #{})))
        literal? (fn [address value]
                   (= [:literal value] ((juxt :op :value) (expressions address))))]
    (and (= (registry :_import-fns) (get-in scopes [selected :target-id]))
         (native? selected branch '{:test :any :then a :else b} '[:union a b] #{})
         (native? predicate is-a {:value :any :type :keyword} :bool #{})
         (literal? (argument predicate is-a :type) :map)
         (native? envelope lookup '{:coll [:union :null [:list :any] [:map a :any] [:set :any]]
                                    :key :any :default :any} :any #{})
         (literal? (argument envelope lookup :key) :fns)
         (literal? (argument envelope lookup :default) nil)
         (parsed? (invoke (argument predicate is-a :value)))
         (parsed? (invoke (argument envelope lookup :coll)))
         (parsed? (invoke (argument selected branch :else))))))


(defn read-type
  "Retain the typed definitions check at the exact import or adoption use.
   Raw EDN and the earlier malformed-body predicates keep their own domains."
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (= definitions-path path) (= definitions expected (get-in expressions [address :type])))
    (let [binding (get-in analysis [:scopes (second scope) :bindings address])
          owner (get-in scopes [scope :target-id])
          producer (domain/value-scope analysis expressions address)]
      (when (and (= owner (:origin-fn-id binding)) (= expected (:expected-type binding))
                 (cond
                   (= (registry :_import-applied) owner)
                   (parsed-graph? analysis expressions scopes producer)

                   (= (registry :_imp-adopted) owner)
                   (and (= (registry :_imp-wanted) (get-in scopes [producer :target-id]))
                        (domain/native? analysis scopes producer (registry :drop-orphan-anon-defs)
                                        {:fn-defs [:union :null definitions]} definitions #{}))))
        expected))))
