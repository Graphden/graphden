(ns graphden.input.materialized-choice
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private natives
  (into {} (map (fn [[namespace name]] [(ids/fn-id namespace name) name]))
        [["core.logic" :if] ["core.logic" :const] ["core.logic" :cond] ["core.system" :try]
         ["core.system" :throw] ["core.collections" :assoc] ["core.collections" :vec]
         ["core.collections" :zipmap] ["core.hof" :reduce]]))


(def ^:private fold-id (ids/fn-id "core.hof" :reduce))
(def ^:private fold-arguments '{:func [:fn {:pair [:list :any]} a #{} :unknown] :init a :coll [:list b]})


(defn- checked-list-field?
  [type]
  (and (types/list-type? type)
       (or (= [:list :jsonb] type) (domain/shallow-element-type? (types/list-elem type)))))


(defn- materialized-result-type
  [analysis expressions scopes address expected result-read?]
  (let [arms (types/union-members expected)
        heavy (set (mapcat #(for [[key type] % :when (checked-list-field? type)] key) (filter map? arms)))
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
        producer (when (seq arms) (source-scope address))
        construct (natives (:fn-id (native producer)))]
    (when (and (seq arms) (or (seq heavy) (= :reduce construct)) (types/union-type? expected) (every? types/record-type? arms)
               (every? #(every? (fn [[k t]]
                                  (if (heavy k) (checked-list-field? t)
                                      (or (types/primitive? t) (= [:map :text :any] t)))) %) arms)
               (= expected (get-in analysis [:scopes (second producer) :signature :return]))
               (or (not result-read?)
                   (= expected (:type (expressions address))
                      (get-in analysis [:scopes (second (first address)) :bindings address :expected-type])
                      (get-in analysis [:scopes (second (first address)) :bindings address :reference :actual-type])))
               (#{:if :try :reduce} construct))
      (letfn [(eager?
                [addr seen]
                (when (and addr (not (seen addr)))
                  (let [child (source-scope addr)
                        next? #(eager? % (conj seen addr))]
                    (or (vector? (:value (literal addr)))
                        (when-let [from (src addr)] (next? from))
                        (case (natives (:fn-id (native child)))
                          :vec true
                          :if (every? #(next? (port child %)) [:then :else])
                          false)))))
              (known?
                [addr seen]
                (when (and addr (not (seen addr)))
                  (let [e (expressions addr) child (source-scope addr) entry (native child)
                        op (natives (:fn-id entry)) output (get-in analysis [:scopes (second child) :signature :return])
                        next? #(known? % (conj seen addr))
                        arg #(port child %)]
                    (cond
                      (literal addr) (let [v (:value e)]
                                       (or (not (map? v)) (every? #(or (not (contains? v %)) (vector? (get v %))) heavy)))
                      (src addr) (next? (src addr))
                      (not entry) false
                      (:materialized-result? entry)
                      (and (= output (zipmap heavy (repeat [:list :jsonb])))
                           (= output (types/resolve-alias (:return entry))))
                      :else
                      (case op
                        :if (every? #(next? (arg %)) [:then :else])
                        :try (every? #(next? (arg %)) [:body :on-throw])
                        ;; A fold can return its unchanged seed or the value
                        ;; constructed by its authenticated reducer.
                        :reduce (and (= fold-arguments (:args entry))
                                     (= 'a (:return entry)) (= #{} (:effects entry))
                                     (= :closure (:op (expressions (arg :func))))
                                     (every? #(next? (arg %)) [:init :func]))
                        :const (next? (arg :value))
                        :throw true
                        :assoc (let [k (:value (literal (arg :key)))]
                                 (and (keyword? k) (next? (arg :map)) (or (not (heavy k)) (eager? (arg :value) #{}))))
                        :zipmap (when-let [operands (zipmap/closed-record-operands analysis expressions scopes child output)]
                                  (every? #(or (not (contains? operands %)) (eager? (operands %) #{})) heavy))
                        :cond (when-let [builder (source-scope (arg :clauses))]
                                (let [receipt (get-in analysis [:scopes (second builder) :signature-source :generated-list])
                                      xs (mapv #(port builder %) (:operands receipt))]
                                  (and (seq xs) (even? (count xs))
                                       (= [] (:value (literal (port builder :tail))))
                                       (every? next? (take-nth 2 (rest xs))))))
                        false)))))]
        (when (known? address #{}) expected)))))


(defn result-type
  "Keep the normal union validator when every result constructs its list fields
   eagerly. Follow only checked value edges, closures and exact projections."
  [analysis expressions scopes address expected]
  (materialized-result-type analysis expressions scopes address expected true))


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
                       (= returned (materialized-result-type analysis expressions scopes (:from edge) returned false)))
              seed)))))))
