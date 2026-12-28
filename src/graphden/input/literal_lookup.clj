(ns graphden.input.literal-lookup
  "Prove checked lookup results from a referenced constant map."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]))


(defn- value-use
  [graph [[root path] _ :as address] matches?]
  (let [binding (get-in graph [:scopes path :bindings address])
        target-path (conj path (:binding-id binding))
        target (get-in graph [:scopes target-path])
        expected {:from address :to [root target-path] :binding-id (:binding-id binding)
                  :target-fn-id (:fn-id target) :mode :value}]
    (when (and (= :ref (get-in binding [:expression :kind]))
               (= :value (get-in binding [:reference :mode]))
               (= (:fn-id target) (get-in binding [:expression :fn-id]))
               (matches? (:signature-source target))
               (some #{expected} (:dependencies graph)))
      [[root target-path] target])))


(defn- operand-address
  [[scope node] field]
  (let [abi (:signature-source node)
        path (get-in abi [:argument-paths field])]
    (when (and scope (= [(ids/slot-id (:base-fn-id abi) field)] path))
      [scope path])))


(defn- literal-expression
  [graph [[_ path] _ :as address]]
  (let [expr (get-in graph [:scopes path :bindings address :expression])]
    (when (and (= :value (:kind expr)) (= #{:kind :value} (set (keys expr))))
      expr)))


(defn- constant-map
  [graph address]
  (when-let [[scope node] (value-use graph address domain/identity-path)]
    (let [operand (domain/identity-path (:signature-source node))
          value (:value (literal-expression graph [scope operand]))]
      (when (map? value) value))))


(defn keyword-map-read-type
  "Ground the key variable of core get's map operand only for an exact
   keyword-keyed constant. The runtime validator still checks every key."
  [graph [[_ path :as scope] _ :as address] expected actual]
  (let [node (get-in graph [:scopes path])]
    (when (and (domain/key-lookup? (:signature-source node))
               (= address (operand-address [scope node] :coll))
               (types/record-type? actual))
      (let [value (constant-map graph address)]
        (when (and (seq value) (every? keyword? (keys value)) (= actual (literals/classify-literal value))
                   (some (fn [arm]
                           (when (types/map-type? arm)
                             (let [[_ key-type val-type] arm
                                   solved (types/resolve (:substitution graph) key-type)]
                               (and (types/type-var? key-type) (or (= key-type solved) (= :keyword solved))
                                    (= :any val-type)))))
                         (types/union-members expected)))
          [:map :keyword :any])))))
