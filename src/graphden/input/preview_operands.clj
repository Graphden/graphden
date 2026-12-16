(ns graphden.input.preview-operands
  "Validate preview operands when demanded by the consuming native."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private subtype-id (ids/fn-id "web.crud" :subtype?))
(def ^:private execute-id (ids/fn-id "app.execution" :_execute-apply))
(def ^:private coalesce-id (ids/fn-id "core.logic" :coalesce))
(def ^:private get-id (ids/fn-id "core.collections" :get))


(defn read-type
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (= expected (:type (expressions address))) (types/union-type? expected))
    (when-let [child (domain/value-scope analysis expressions address)]
      (let [result (get-in analysis [:scopes (second child) :signature :return])
            arg #(get-in scopes [child :argument-paths %])
            operand #(expressions [child (arg %)])
            literal? #(= {:op :literal :value %2} (select-keys (operand %1) [:op :value]))]
        (cond
          (= path [(ids/slot-id subtype-id :candidate)])
          (when (and (type-expression/nullable-type-expression? result expected)
                     (domain/native? analysis scopes scope subtype-id {:candidate expected :expected result} :bool #{})
                     (domain/native? analysis scopes child coalesce-id '{:value [:union :null a] :default b} '[:union a b] #{})
                     (literal? :default :any)
                     (when-let [value (domain/value-scope analysis expressions [child (arg :value)])]
                       (= expected (get-in analysis [:scopes (second value) :signature :return]))))
            expected)

          (= path [(ids/slot-id execute-id :fn-row)])
          (let [parsed (get-in scopes [scope :root-entry :args :parsed])]
            (when (and (= :any result) (= 3 (count expected)) (= :null (second expected))
                       (types/record-type? (last expected)) (= :uuid (:id (last expected)))
                       (types/record-type? parsed)
                       (domain/native? analysis scopes scope execute-id {:fn-row expected :parsed parsed} [:map :keyword :any] #{:db})
                       (domain/native? analysis scopes child get-id
                                       '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
                                       :any #{})
                       (= :read (:op (operand :coll))) (literal? :key :row) (literal? :default nil))
              expected)))))))
