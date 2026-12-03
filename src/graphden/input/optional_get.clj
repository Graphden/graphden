(ns graphden.input.optional-get
  "A fixed missing lookup returns its optional input value without invoking it."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- plain-input
  [graph [scope path :as address] seen]
  (when (and address (not (contains? seen address)) (< (count seen) 128))
    (let [node (get-in graph [:scopes (second scope)])
          field (descriptor/find-node (:configured-contract node) path)
          binding (get-in node [:bindings address])]
      (when (and field (false? (:required field))
                 (not (contains? field :default)) (nil? (:default-source field)))
        (if (nil? binding)
          field
          (when (= :projection (get-in binding [:reference :mode]))
            (when-let [source (plain-input graph (get-in binding [:reference :source]) (conj seen address))]
              (when (and (types/subtype? (:type source) (:type field))
                         (= (:type source) (get-in binding [:reference :actual-type]))) source))))))))


(defn input
  "Derive an optional value identity solely from checked ordinary V2 rows and
   the complete trusted GET ABI. Neither the implementation nor a thunk runs."
  [graph scope {:keys [base-fn-id root-entry argument-paths argument-declarations]} node declaration]
  (let [get-id (ids/fn-id "core.collections" :get)
        wanted (into {} (map #(vector % [(ids/slot-id get-id %)])) [:coll :key :default])
        bound #(get-in node [:bindings [scope (% argument-paths)]])
        collection (bound :coll)
        key (bound :key)
        default (bound :default)
        source (get-in default [:reference :source])
        [from path] source
        field (when (= from scope) (descriptor/find-node (:configured-contract node) path))
        supplied (plain-input graph source #{})
        type (:type supplied)
        literal? (fn [entry value]
                   (and (= :literal (get-in entry [:reference :mode]))
                        (= {:kind :value :value value} (:expression entry))))]
    (when (and (= get-id base-fn-id (:fn-id root-entry))
               (= [get-id] (:parent-ids declaration)) (nil? (:return-type-fn-id declaration))
               (= ["core.collections" :get] ((juxt :namespace :name) root-entry))
               (lookup-abi/collection-argument root-entry 'a) (= #{} (:effects root-entry))
               (= wanted argument-paths)
               (= (ids/slot-id get-id :default) (get-in argument-declarations [:default :id]))
               (false? (get-in argument-declarations [:default :required]))
               (literal? collection {}) (literal? key nil)
               (= :projection (get-in default [:reference :mode]))
               (= {:kind :projection :scope from :path path} (:expression default))
               (= from scope) (= 1 (count path)) supplied (types/subtype? type (:type field))
               (not (types/type-any? types/type-var? type))
               (not (types/subtype? :null type)))
      {:source source :type type :nullable-type (types/make-union [:null type]) :nullable-return? true})))
