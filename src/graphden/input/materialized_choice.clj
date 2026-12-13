(ns graphden.input.materialized-choice
  (:require [graphden.input.list-read-domain :as domain]
            [graphden.input.zipmap-abi :as zipmap]
            [graphden.packages.records.ids :as ids]
            [graphden.types.core :as types]))

(def ^:private natives
  (into {} (map (fn [[namespace name]] [(ids/fn-id namespace name) name]))
        [["core.logic" :if] ["core.logic" :const] ["core.logic" :cond] ["core.system" :try]
         ["core.system" :throw] ["core.collections" :assoc] ["core.collections" :vec]
         ["core.collections" :zipmap]]))

(defn result-type
  "Keep the normal union validator when every result constructs its list fields
   eagerly. Follow only checked value edges, closures and exact projections."
  [analysis expressions scopes address expected]
  (let [arms (types/union-members expected)
        heavy (set (mapcat #(for [[key type] % :when (= [:list :jsonb] type)] key) (filter map? arms)))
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
]
    (when (and (seq arms) (seq heavy) (types/union-type? expected) (every? types/record-type? arms)
               (every? #(every? (fn [[k t]] (if (heavy k) (= [:list :jsonb] t)
                                                (or (types/primitive? t) (= [:map :text :any] t)))) %) arms)
               (= expected (:type (expressions address))
                  (get-in analysis [:scopes (second (first address)) :bindings address :expected-type])
                  (get-in analysis [:scopes (second (first address)) :bindings address :reference :actual-type])
                  (get-in analysis [:scopes (second (source-scope address)) :signature :return]))
               (#{:if :try} (natives (:fn-id (native (source-scope address))))))
      (letfn [(eager? [addr]
                (or (vector? (:value (literal addr)))
                    (= :vec (natives (:fn-id (native (source-scope addr)))))))
              (known? [addr seen]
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
                          :const (next? (arg :value))
                          :throw true
                          :assoc (let [k (:value (literal (arg :key)))]
                                   (and (keyword? k) (next? (arg :map)) (or (not (heavy k)) (eager? (arg :value)))))
                          :zipmap (when-let [operands (zipmap/closed-record-operands analysis expressions scopes child output)]
                                    (every? #(or (not (contains? operands %)) (eager? (operands %))) heavy))
                          :cond (when-let [builder (source-scope (arg :clauses))]
                                  (let [receipt (get-in analysis [:scopes (second builder) :signature-source :generated-list])
                                        xs (mapv #(port builder %) (:operands receipt))]
                                    (and (seq xs) (even? (count xs))
                                         (= [] (:value (literal (port builder :tail))))
                                         (every? next? (take-nth 2 (rest xs))))))
                          false)))))]
        (when (known? address #{}) expected)))))
