(ns graphden.input.registry-bundle-reads
  "Keep list validation on materialized Registry imports at the writer read."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private definitions [:list [:map :keyword :any]])
(def ^:private nullable-definitions [:union :null definitions])


(def ^:private definition-paths
  ;; The archived and verified import frames inherit different physical
  ;; fields for the same filtered definitions. Neither is the raw bundle.
  #{[(ids/slot-id (registry :adopt-bundle-identities!) :fn-defs)]
    [(ids/slot-id (registry :_adopt-verified-bundle-identities!) :fn-defs)]})


(def ^:private lookup (ids/fn-id "core.collections" :get))
(def ^:private decoder (registry :parse-graph-edn))


(defn- argument
  [scope native field]
  [scope [(ids/slot-id native field)]])


(defn- literal?
  [expressions address value]
  (= [:literal value] ((juxt :op :value) (expressions address))))


(defn- lookup-fns?
  [analysis expressions scopes lookup-scope]
  (and (domain/native? analysis scopes lookup-scope lookup '{:coll [:union :null [:list :any] [:map a :any] [:set :any]]
                                                             :key :any :default :any} :any #{})
       (literal? expressions (argument lookup-scope lookup :key) :fns)
       (literal? expressions (argument lookup-scope lookup :default) nil)))


(defn- decoder?
  [analysis scopes scope owner]
  (and (= owner (get-in scopes [scope :target-id]))
       (domain/native? analysis scopes scope decoder {:string :text} :any #{})))


(defn- parsed-graph?
  [analysis expressions scopes selected]
  (let [branch (ids/fn-id "core.logic" :if)
        is-a (ids/fn-id "core.logic" :is-a?)
        invoke (partial domain/value-scope analysis expressions)
        native? (partial domain/native? analysis scopes)
        predicate (invoke (argument selected branch :test))
        envelope (invoke (argument selected branch :then))
        parsed? (fn [scope]
                  (decoder? analysis scopes scope (registry :_import-parsed)))]
    (and (= (registry :_import-fns) (get-in scopes [selected :target-id]))
         (native? selected branch '{:test :any :then a :else b} '[:union a b] #{})
         (native? predicate is-a {:value :any :type :keyword} :bool #{})
         (literal? expressions (argument predicate is-a :type) :map)
         (lookup-fns? analysis expressions scopes envelope)
         (parsed? (invoke (argument predicate is-a :value)))
         (parsed? (invoke (argument envelope lookup :coll)))
         (parsed? (invoke (argument selected branch :else))))))


(defn- fetched-graph?
  [analysis expressions scopes selected]
  (let [cond-id (ids/fn-id "core.logic" :cond)
        invoke (partial domain/value-scope analysis expressions)
        fetched (invoke (argument selected lookup :coll))
        clauses (invoke (argument fetched cond-id :clauses))
        builder (get-in analysis [:scopes (second clauses) :signature-source :generated-list])
        arm (fn [name] [clauses (get-in scopes [clauses :argument-paths name])])
        fixed-error? (fn [name type]
                       (when-let [producer (invoke (arm name))]
                         (and (= type (get-in analysis [:scopes (second producer) :signature :return]))
                              (seq (zipmap/closed-record-operands analysis expressions scopes producer type)))))]
    (and (lookup-fns? analysis expressions scopes selected)
         (= (registry :_sync-pull-fetched) (get-in scopes [fetched :target-id]))
         (domain/native? analysis scopes fetched cond-id {:clauses [:list :any]} :any #{})
         (= (registry :hub-fetch-bundle) (:owner-id builder))
         (= builder (get-in scopes [clauses :generated-list]))
         (= [:item-0 :item-1 :item-2 :item-3 :item-4 :item-5 :item-6 :item-7] (:operands builder))
         (literal? expressions (arm :tail) [])
         (fixed-error? :item-1 {:error :text :detail :text})
         (fixed-error? :item-3 {:error :text :status :int})
         (literal? expressions (arm :item-5) {:error "hub-bundle-unreadable"})
         (literal? expressions (arm :item-6) true)
         (decoder? analysis scopes (invoke (arm :item-7)) (registry :_hub-fetch-read)))))


(defn- projection-source
  [analysis expressions [scope :as address] expected]
  (let [{:keys [op type source]} (expressions address)
        {:keys [expression reference expected-type]} (get-in analysis [:scopes (second scope) :bindings address])]
    (when (and (= :read op) (= expected type expected-type)
               (= :projection (:mode reference)) (= source (:source reference))
               (= {:kind :projection :scope (first source) :path (second source)} expression))
      source)))


(defn- normalized-definitions?
  [analysis expressions scopes [scope :as address]]
  (let [normalize (ids/fn-id "core.logic" :coalesce)
        owned (registry :_imp-defs)
        pull (registry :_sync-pull-applied)
        upload (registry :_import-applied)
        value (argument scope normalize :value)
        named (argument scope owned :fn-defs)
        [producer-scope producer-path :as producer] (projection-source analysis expressions named nullable-definitions)
        owner (get-in scopes [producer-scope :target-id])]
    (and (contains? #{value named} address)
         (= owned (get-in scopes [scope :target-id]))
         (= named (projection-source analysis expressions value nullable-definitions))
         (contains? #{pull upload} owner)
         (or (and (= pull owner) (contains? definition-paths producer-path))
             (= [(ids/slot-id owner :fn-defs)] producer-path))
         (domain/native? analysis scopes scope normalize '{:value [:union :null a] :default b} '[:union a b] #{})
         (literal? expressions (argument scope normalize :default) [])
         (let [source (domain/value-scope analysis expressions producer)]
           (if (= pull owner)
             (fetched-graph? analysis expressions scopes source)
             (parsed-graph? analysis expressions scopes source))))))


(defn read-type
  "Retain the typed definitions check at the exact import or adoption use.
   Raw EDN and the earlier malformed-body predicates keep their own domains."
  [analysis expressions scopes [scope path :as address] expected]
  (cond
    (and (contains? definition-paths path) (= definitions expected (get-in expressions [address :type])))
    (let [binding (get-in analysis [:scopes (second scope) :bindings address])
          owner (get-in scopes [scope :target-id])
          producer (domain/value-scope analysis expressions address)]
      (when (and (= owner (:origin-fn-id binding)) (= expected (:expected-type binding)))
        (condp = owner
          (registry :_import-applied)
          (when (parsed-graph? analysis expressions scopes producer) expected)

          (registry :_imp-adopted)
          (when (and (= (registry :_imp-wanted) (get-in scopes [producer :target-id]))
                     (domain/native? analysis scopes producer (registry :drop-orphan-anon-defs)
                                     {:fn-defs [:union :null definitions]} definitions #{}))
            expected)

          (registry :_sync-pull-applied)
          ;; The import normalizes an omitted :fns before calling its writers.
          (when (fetched-graph? analysis expressions scopes producer)
            nullable-definitions)
          nil)))

    (= nullable-definitions expected)
    (when (normalized-definitions? analysis expressions scopes address) expected)))
