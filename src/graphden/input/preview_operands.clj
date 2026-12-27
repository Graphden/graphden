(ns graphden.input.preview-operands
  "Validate preview operands when demanded by the consuming native."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private coalesce-id (ids/fn-id "core.logic" :coalesce))
(def ^:private get-id (ids/fn-id "core.collections" :get))


(defn read-type
  [analysis expressions scopes address expected]
  (when (and (types/union-type? expected) (domain/native-input? analysis expressions scopes address expected))
    (when-let [child (domain/value-scope analysis expressions address)]
      (let [result (get-in analysis [:scopes (second child) :signature :return])
            arg #(get-in scopes [child :argument-paths %])
            operand #(expressions [child (arg %)])
            literal? #(= {:op :literal :value %2} (select-keys (operand %1) [:op :value]))]
        (cond
          (type-expression/nullable-type-expression? result expected)
          (when (and (domain/native? analysis scopes child coalesce-id '{:value [:union :null a] :default b} '[:union a b] #{})
                     (literal? :default :any)
                     (when-let [value (domain/value-scope analysis expressions [child (arg :value)])]
                       (= expected (get-in analysis [:scopes (second value) :signature :return]))))
            expected)

          (and (= :any result) (= 3 (count expected)) (= :null (second expected))
               (types/record-type? (last expected)) (seq (last expected)))
          (when (and (domain/native? analysis scopes child get-id
                                     '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
                                     :any #{})
                     (= :read (:op (operand :coll))) (= :literal (:op (operand :key)))
                     (keyword? (:value (operand :key))) (literal? :default nil))
            expected))))))
