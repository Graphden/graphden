(ns graphden.input.materialized-choice
  (:require
    [graphden.input.lazy-list-abi :as lazy-list]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def ^:private natives
  (into {} (map (fn [[ns-label name]] [(ids/fn-id ns-label name) name]))
        [["core.logic" :if] ["core.system" :try]
         ["core.system" :call] ["core.system" :throw]
         ["core.collections" :concat] ["core.collections" :distinct] ["core.collections" :sort]
         ["core.hof" :filter] ["core.hof" :map] ["core.hof" :reduce]]))


(defn- operation
  [entry]
  (cond
    (= :realize-vector (:collection-op entry)) :vec
    (= :pair-lists (:collection-op entry)) :zipmap
    (= :pairs (:lazy-list-mode entry)) :cond
    (= :key (:lookup-mode entry)) :lookup
    (domain/association? entry) :write
    (= :reference (:constructor-kind entry)) :identity
    :else (natives (:fn-id entry))))


(def ^:private fold-id (ids/fn-id "core.hof" :reduce))
(def ^:private fold-arguments '{:func [:fn {:pair [:list :any]} a #{} :unknown] :init a :coll [:list b]})
(def ^:private call-arguments '{:func [:fn {:arg a} b :any :unknown] :arg a})
(def ^:private lookup-arguments '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any})
(def ^:private concat-arguments {:colls [:list [:list :any]]})
(def ^:private vector-arguments '{:coll [:list a]})
(def ^:private map-arguments '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]})
(def ^:private filter-arguments '{:coll [:union :null [:list a]] :pred [:fn {:item a} :bool #{} :unknown]})


(defn- flat-record?
  [type]
  (and (types/record-type? type)
       (every? #(or (= :any %) (domain/shallow-element-type? %)) (vals type))))


(defn- checked-list-field?
  [type]
  (when (types/list-type? type)
    (let [element (types/list-elem type)]
      (or (#{:any :jsonb} element) (domain/shallow-element-type? element)
          (validator/shallow-type? element) (flat-record? element)))))


(defn- realized-field?
  [type]
  (or (= [:map :text :text] type) (checked-list-field? type)))


(defn- realized-literal?
  [value type]
  (cond
    (types/list-type? type) (vector? value)
    (= [:map :text :text] type) (map? value)
    (= :empty-map type) (and (map? value) (empty? value))
    :else false))


(defn- materialized-result-type
  [analysis expressions scopes address {:keys [expected read-kind carrier declared-result]}]
  (let [arms (if (types/record-type? expected) [expected] (types/union-members expected))
        heavy (set (mapcat #(for [[key type] % :when (realized-field? type)] key) (filter map? arms)))
        port (fn [scope k] [scope (get-in scopes [scope :argument-paths k])])
        src (fn [addr]
              (let [scope (first addr) node (get-in analysis [:scopes (second scope)]) e (expressions addr)
                    b (get-in node [:bindings addr]) from (:source e)]
                (when (and (= :read (:op e)) (= :projection (get-in b [:reference :mode]))
                           (= from (get-in b [:reference :source]))
                           (= {:kind :projection :scope (first from) :path (second from)} (:expression b)))
                  from)))
        source-scope (fn [addr]
                       (let [e (expressions addr) s (:scope e) [root path] (first addr)
                             b (get-in analysis [:scopes path :bindings addr])]
                         (or (domain/value-scope analysis expressions addr)
                             (when (and (= :closure (:op e)) (uuid? (:binding-id b))
                                        (= (:binding-id e) (:binding-id b))
                                        (= s [root (conj path (:binding-id b))])
                                        (= (:target-id e) (get-in analysis [:scopes (second s) :fn-id]))
                                        (= {:kind :ref :fn-id (:target-id e)} (:expression b))) s))))
        native (fn [scope]
                 (let [entry (get-in scopes [scope :root-entry]) id (:fn-id entry)]
                   (when (and id (domain/native? analysis scopes scope id (:args entry) (:return entry) (:effects entry))) entry)))
        literal (fn [addr] (let [e (expressions addr)] (when (= :literal (:op e)) e)))
        value-address (if (= :list read-kind)
                        (loop [at address seen #{}]
                          (when-not (seen at)
                            (if-let [from (src at)] (recur from (conj seen at)) at)))
                        address)
        producer (when (if (= :list read-kind) (checked-list-field? expected) (seq arms))
                   (source-scope value-address))
        construct (operation (native producer))
        result (get-in analysis [:scopes (second producer) :signature :return])]
    (when (and (if (= :list read-kind)
                 (contains? #{:distinct :filter :lookup :sort :vec} construct)
                 (and (seq arms) (or (seq heavy) (= :reduce construct)) (every? types/record-type? arms)
                      (every? #(every? (fn [[k t]]
                                         (if (heavy k) (realized-field? t)
                                             (or (types/primitive? t) (= [:map :text :any] t)
                                                 (and (types/refine-type? t) (types/primitive? (types/refine-base t))
                                                      (domain/shallow-element-type? (types/refine-base t)))))) %) arms)
                      (#{:if :try :call :reduce :zipmap :cond} construct)))
               (if (= address value-address)
                 (= declared-result result)
                 (let [source-binding (get-in analysis [:scopes (second (first value-address)) :bindings value-address])]
                   (and (= result (get-in source-binding [:reference :actual-type]))
                        (types/subtype? result expected)
                        (types/subtype? result declared-result))))
               (or (= :fold read-kind)
                   (let [binding (get-in analysis [:scopes (second (first address)) :bindings address])]
                     (and (= carrier (:type (expressions address)) (:expected-type binding))
                          (= declared-result (get-in binding [:reference :actual-type]))))))
      (letfn [(result
                [scope]
                (get-in analysis [:scopes (second scope) :signature :return]))
              (generated-elements
                [addr]
                (when-let [builder (source-scope addr)]
                  (let [receipt (get-in analysis [:scopes (second builder) :signature-source :generated-list])]
                    (when (and (seq (:operands receipt)) (= [] (:value (literal (port builder :tail)))))
                      (mapv #(port builder %) (:operands receipt))))))
              (producer-operand
                [addr seen]
                (when (and addr (not (seen addr)))
                  (if-let [from (src addr)]
                    (producer-operand from (conj seen addr))
                    (source-scope addr))))
              (lookup-field
                [getter expected seen]
                (let [entry (native getter)
                      key (:value (literal (port getter :key)))
                      collection (port getter :coll)
                      source (producer-operand collection seen)
                      reference (get-in analysis [:scopes (second getter) :bindings collection :reference])
                      record (result source)]
                  (when (and (= lookup-arguments (:args entry)) (= :any (:return entry)) (= #{} (:effects entry))
                             (keyword? key) (types/record-type? record)
                             (= record (:actual-type reference))
                             (= expected (record key)))
                    (get (zipmap/closed-record-operands analysis expressions scopes source record) key))))
              (constructed?
                ;; A flat record element must come from a checked constructor before
                ;; its fields can be inspected with the enclosing list guard.
                [addr type seen]
                (when (and addr (not (seen addr)))
                  (let [child (source-scope addr)
                        entry (native child)
                        visited (conj seen addr)
                        op (operation entry)]
                    (cond
                      (src addr) (constructed? (src addr) type visited)
                      (types/record-type? type)
                      (and (= :zipmap op) (seq (zipmap/closed-record-operands analysis expressions scopes child type)))
                      (types/list-type? type)
                      (or (= [] (:value (literal addr)))
                          (case op
                            :lookup (constructed? (lookup-field child type visited) type visited)
                            (:vec :distinct) (and (= vector-arguments (:args entry)) (= '[:list a] (:return entry)) (= #{} (:effects entry))
                                                  (constructed? (port child :coll) type visited))
                            :concat (when (and (= concat-arguments (:args entry)) (= [:list :any] (:return entry))
                                               (= #{} (:effects entry)))
                                      (let [input (port child :colls)]
                                        (if-let [elements (generated-elements input)]
                                          (every? #(constructed? % type visited) elements)
                                          (constructed? input [:list type] visited))))
                            :map (let [mapper (port child :func)
                                       element (types/list-elem type)]
                                   (and (= map-arguments (:args entry))
                                        (= '[:list b] (:return entry)) (= #{} (:effects entry))
                                        (= :closure (:op (expressions mapper)))
                                        (= element (result (source-scope mapper)))
                                        (constructed? mapper element visited)))
                            false))))))
              (eager?
                [addr type seen]
                (when (and addr (not (seen addr)))
                  (let [child (source-scope addr)
                        next? #(eager? % type (conj seen addr))
                        entry (native child)]
                    (or (realized-literal? (:value (literal addr)) type)
                        (when-let [from (src addr)] (next? from))
                        (case (operation entry)
                          :lookup (next? (lookup-field child type (conj seen addr)))
                          (:vec :distinct)
                          (and (types/list-type? type) (= vector-arguments (:args entry))
                               (= '[:list a] (:return entry)) (= #{} (:effects entry))
                               (or (not (flat-record? (types/list-elem type)))
                                   (constructed? (port child :coll) type (conj seen addr))))
                          :sort (and (= '{:coll [:union [:list a] [:set a]]} (:args entry))
                                     (= '[:list a] (:return entry)) (= #{} (:effects entry))
                                     (domain/shallow-element-type? (types/list-elem type)))
                          ;; core.hof/map realizes every callback before returning.
                          :map (and (= map-arguments (:args entry)) (= '[:list b] (:return entry))
                                    (= #{} (:effects entry)) (types/list-type? type)
                                    (= :closure (:op (expressions (port child :func))))
                                    (validator/shallow-type? (types/list-elem type)))
                          :filter (and (= filter-arguments (:args entry)) (= '[:list a] (:return entry))
                                       (= #{} (:effects entry)) (validator/shallow-type? (types/list-elem type)))
                          :identity (when-let [operand (domain/identity-path analysis scopes child)]
                                      (next? [child operand]))
                          :if (every? #(next? (port child %)) [:then :else])
                          false)))))
              (known?
                [addr seen]
                (when (and addr (not (seen addr)))
                  (let [e (expressions addr) child (source-scope addr) entry (native child)
                        op (operation entry) output (result child)
                        next? #(known? % (conj seen addr))
                        arg #(port child %)]
                    (cond
                      (literal addr) (let [v (:value e)]
                                       (or (not (map? v))
                                           (every? (fn [key]
                                                     (or (not (contains? v key))
                                                         (some #(realized-literal? (get v key) (get % key)) arms))) heavy)))
                      (src addr) (next? (src addr))
                      (not entry) false
                      (:materialized-result? entry)
                      (and (types/record-type? output) (= output (types/resolve-alias (:return entry)))
                           (or (= output (zipmap heavy (repeat [:list :jsonb])))
                               (every? #(= [:map :text :text] (get output %)) heavy)))
                      :else
                      (case op
                        :if (every? #(next? (arg %)) [:then :else])
                        :try (every? #(next? (arg %)) [:body :on-throw])
                        :call (and (= call-arguments (:args entry)) (= 'b (:return entry)) (= #{} (:effects entry))
                                   (= :closure (:op (expressions (arg :func))))
                                   (= output (result (source-scope (arg :func))))
                                   (next? (arg :func)))
                        ;; A fold can return its unchanged seed or the value
                        ;; constructed by its authenticated reducer.
                        :reduce (and (= fold-arguments (:args entry))
                                     (= 'a (:return entry)) (= #{} (:effects entry))
                                     (= :closure (:op (expressions (arg :func))))
                                     (every? #(next? (arg %)) [:init :func]))
                        :identity (when-let [operand (domain/identity-path analysis scopes child)]
                                    (next? [child operand]))
                        :throw true
                        :write (let [k (:value (literal (arg :key)))]
                                 (and (keyword? k) (next? (arg :map))
                                      (or (not (heavy k)) (eager? (arg :value) (get output k) #{}))))
                        :zipmap (when-let [operands (zipmap/closed-record-operands analysis expressions scopes child output)]
                                  (every? #(or (not (contains? operands %)) (eager? (operands %) (get output %) #{})) heavy))
                        :cond (when-let [clauses (some-> (lazy-list/pair-argument (get scopes child)) arg generated-elements)]
                                (and (even? (count clauses)) (every? next? (take-nth 2 (rest clauses)))))
                        false)))))]
        (when (if (= :list read-kind) (eager? address expected #{}) (known? address #{}))
          expected)))))


(defn result-type
  "Keep the normal record or union validator when its collection fields have
   already been realized. Follow checked value edges and exact projections."
  [analysis expressions scopes address expected]
  (materialized-result-type analysis expressions scopes address
                            {:expected expected :read-kind :record :carrier expected :declared-result expected}))


(defn realized-list-type
  "Keep the exact list guard when a native producer or record lookup has
   already realized the values that the validator will inspect."
  [analysis expressions scopes [scope :as address] carrier]
  (let [result (get-in analysis [:scopes (second scope) :bindings address :reference :actual-type])
        choices (filter types/list-type? (or (types/union-members carrier) [carrier]))
        [list-type & others] choices]
    (when (and (empty? others) (types/list-type? result) (checked-list-field? list-type)
               (or (types/subtype? result list-type) (= [:list :any] result)))
      (materialized-result-type analysis expressions scopes address
                                {:expected list-type :read-kind :list :carrier carrier :declared-result result}))))


(defn fold-seed-type
  "Validate a materialized fold seed against its own record. The accumulator
   binder can carry the reducer's record type at the seed read, even when the
   checked result explicitly includes both records."
  [analysis expressions scopes [scope :as address] expected]
  (when (domain/native? analysis scopes scope fold-id fold-arguments 'a #{})
    (let [node (get-in analysis [:scopes (second scope)])
          init [scope [(ids/slot-id fold-id :init)]]
          {:keys [op source nil-when-absent?]} (expressions init)
          projection (get-in node [:bindings init])
          reducer [scope [(ids/slot-id fold-id :func)]]
          step-type (get-in analysis [:scopes (second (:scope (expressions reducer))) :signature :return])
          returned (get-in node [:signature :return])
          arms (set (types/union-members returned))]
      (when (and (contains? #{init source} address) (= scope (first source))
                 (= :read op) (not nil-when-absent?)
                 (= {:kind :projection :scope scope :path (second source)} (:expression projection))
                 (= [:projection source] ((juxt :mode :source) (:reference projection)))
                 (= expected step-type (:expected-type projection) (:type (expressions init))))
        (when-let [producer (domain/value-scope analysis expressions source)]
          (let [seed (get-in analysis [:scopes (second producer) :signature :return])
                [edge & more] (filter #(= [:value scope] ((juxt :mode :to) %)) (:dependencies analysis))]
            (when (and (types/record-type? seed) (types/record-type? step-type) (not= seed step-type)
                       (= #{seed step-type} arms) edge (empty? more)
                       (= scope (domain/value-scope analysis expressions (:from edge)))
                       (= returned (materialized-result-type analysis expressions scopes (:from edge)
                                                             {:expected returned :read-kind :fold
                                                              :carrier returned :declared-result returned})))
              seed)))))))
