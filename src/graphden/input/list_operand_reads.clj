(ns graphden.input.list-operand-reads
  "Checked projected cells used as operands of a polymorphic list constructor."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defn data-domain?
  "An exact data validator that never walks the elements of a sequence."
  [type]
  (and (some? type) (not= :any type) (not (types/type-any? types/type-var? type))
       (not (types/contains-marker? type))
       (not (types/type-any? #(and (types/element-collection? %) (not= :any (second %))) type))
       (try
         (= type (validator/checked-type type))
         (catch clojure.lang.ExceptionInfo e
           (when-not (= :types/unsupported-validator (:type (ex-data e))) (throw e))
           false))))


(defn- operand-read
  [graph [root path :as scope] {:keys [base-fn-id generated-list argument-paths]} facts i argument]
  (let [node (get-in graph [:scopes path])
        operand-path (argument-paths argument)
        bound (get-in node [:bindings [scope operand-path]])
        source (get-in bound [:reference :source])
        [source-scope field-path] source
        parent (get-in graph [:scopes (second source-scope)])
        entry (get-in parent [:bindings source])
        expected (:expected-type entry)]
    (when (and (= :any (get-in facts [:bindings-info argument :type]))
               (= base-fn-id (:fn-id node)) (= argument (keyword (str "item-" i)))
               (= operand-path [(ids/slot-id base-fn-id argument)])
               (seq path) (= (:binding-id bound) (ids/binding-list-item-id (peek path) i))
               (= (:owner-id generated-list) (:origin-fn-id bound))
               (= source-scope [root (pop path)])
               (= {:kind :projection :scope source-scope :path field-path} (:expression bound))
               (= :projection (get-in bound [:reference :mode]))
               (= :ref (get-in entry [:expression :kind])) (= :value (get-in entry [:reference :mode]))
               (= :any (get-in entry [:reference :actual-type]))
               (= expected (get-in bound [:reference :actual-type])
                  (:type (descriptor/node-at (:configured-contract parent) field-path)))
               (data-domain? expected))
      [argument {:address source :type expected}])))


(defn checked-operands
  "Use the declared type of the projected source cell at its original list
   position. Inference returns the checked cell address so lowering retains
   that validation before the constructor can observe its value."
  [graph scope implementation facts]
  (when (get-in implementation [:generated-list :infer-return?])
    (into {} (keep-indexed (partial operand-read graph scope implementation facts))
          (get-in implementation [:generated-list :operands]))))


(defn uses-checked-read?
  [graph address type]
  (= type (get (:list-operand-read-types graph) address ::missing)))
