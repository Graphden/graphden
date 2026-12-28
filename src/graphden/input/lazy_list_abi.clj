(ns graphden.input.lazy-list-abi
  "Select native lazy element delivery for a checked generated list occurrence."
  (:require
    [graphden.executor.runtime :as runtime]
    [graphden.input.list-builder :as builder]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(defn list-consumer
  "Validate a native consumer of delayed list elements against its sole physical field."
  [{:keys [base-fn-id argument-paths root-entry]}]
  (let [{module-name :namespace :keys [fn-id name lazy-seq-args lazy-list-mode args effects return taint-propagate?]} root-entry
        argument (first lazy-seq-args)]
    (when (and (uuid? fn-id) (= base-fn-id fn-id)
               (string? module-name) (simple-keyword? name) (= fn-id (ids/fn-id module-name name))
               (simple-keyword? argument) (= #{argument} lazy-seq-args)
               (= {argument [:list :any]} args) (= :any return) (= #{} effects)
               (or (= :pairs lazy-list-mode) (and (= :sequence lazy-list-mode) (true? taint-propagate?))))
      (let [field (ids/slot-id fn-id argument)]
        (when (= {argument [field]} argument-paths)
          {:mode lazy-list-mode :argument argument :field field})))))


(defn pair-argument
  [native]
  (let [{:keys [mode argument]} (list-consumer native)]
    (when (= :pairs mode) argument)))


(defn declared-result-type
  "Use the checked final step to verify an explicit return declaration."
  [native bindings-info]
  (let [{:keys [argument mode]} (list-consumer native)
        {:keys [address list-elements]} (get bindings-info argument)]
    (when (and (= :sequence mode) address (vector? list-elements))
      (:type (peek list-elements)))))


(defn empty-append?
  "An installed append-only list can exist before its first item.
   A closed declaration or a caller-supplied tail is a different case."
  [{:keys [append-only? operands infer-return?]}]
  (and (true? append-only?) (false? infer-return?) (= [] operands)))


(defn- results-covered?
  [expressions edge producer tail return-type]
  (let [operands (get-in producer [:generated-list :operands])
        literal-test (fn [name]
                       (let [path (get-in producer [:argument-paths name])]
                         (= {:op :literal :value true}
                            (select-keys (get expressions [(:scope edge) path]) [:op :value]))))]
    ;; The cond rule infers branch returns from its checked prefix. A caller
    ;; can extend an open tail with arbitrary results, unless a test in that
    ;; prefix has already guaranteed a match or the checked result is :any.
    (if (empty-append? (:generated-list producer))
      (and (= :null return-type) (= {:op :literal :value []} (select-keys tail [:op :value])))
      (and (seq operands) (even? (count operands))
           (or (= {:op :literal :value []} (select-keys tail [:op :value]))
               (and (= :supplied (:op tail))
                    (or (= :any return-type) (some literal-test (take-nth 2 operands)))))))))


(defn- generated-operands?
  [field producer edge tail]
  (let [{:keys [base-fn-id root-entry argument-paths generated-list]} producer
        {:keys [owner-id operands infer-return?]} generated-list
        origin (when (uuid? owner-id) (builder/origin owner-id field))
        args (assoc (zipmap operands (repeat :any)) :tail [:list :any])]
    (and origin (vector? operands) (false? infer-return?)
         (= operands (mapv #(keyword (str "item-" %)) (range (count operands))))
         (= (:builder-id origin) (:target-id edge) base-fn-id (:fn-id root-entry))
         (= (:binding-id origin) (:binding-id edge))
         (= args (:args root-entry)) (= [:list :any] (:return root-entry))
         (= argument-paths (into {} (map (fn [name] [name [(ids/slot-id base-fn-id name)]])) (keys args)))
         (= [:list :any] (:type tail)))))


(defn- checked-scope?
  [analysis scope native]
  (let [abi [:base-fn-id :root-entry :argument-paths :generated-list]]
    (= (select-keys native abi)
       (select-keys (get-in analysis [:scopes (second scope) :signature-source]) abi))))


(defn- checked-operands?
  [analysis child {:keys [argument-paths]}]
  (let [facts (get-in analysis [:scopes (second child) :signature :resolved-bindings])]
    (and (= (set (keys argument-paths)) (set (keys facts)))
         (every? (fn [[operand {:keys [address] :as fact}]]
                   (and (= address [child (get argument-paths operand)])
                        (every? #(and (:type %) (not (types/contains-marker? (:type %))))
                                (tree-seq :list-elements :list-elements fact))))
                 facts))))


(defn- steps-covered?
  [analysis child {:keys [generated-list] :as producer} tail return-type]
  (let [facts (get-in analysis [:scopes (second child) :signature :resolved-bindings])
        last-step (peek (:operands generated-list))
        last-type (get-in facts [last-step :type])
        closed? (= {:op :literal :value []} (select-keys tail [:op :value]))]
    (and (checked-operands? analysis child producer)
         ;; A supplied tail can change the last value. A sealed sequence
         ;; returns the checked last operand after running all earlier steps.
         (or (and (= :any return-type) (or closed? (= :supplied (:op tail))))
             (and closed? last-type (not= :any last-type) (types/subtype? last-type return-type))))))


(defn- supplied-record?
  [expressions consumer child producer result]
  (let [last-step (peek (get-in producer [:generated-list :operands]))
        {:keys [op source type]} (get expressions [child (get-in producer [:argument-paths last-step])])]
    (and (= :read op) (= :any type) (= consumer (first source))
         (= {:op :supplied :type :any} (select-keys (expressions source) [:op :type]))
         (types/record-type? result) (seq result)
         (every? #(or (= :any %) (validator/shallow-type? %)
                      (and (types/refine-type? %) (= :int (types/refine-base %)))) (vals result)))))


(defn- delayed-step
  [value]
  (delay value))


(defn supplied-steps
  "A renamed, unbound list carries values like an open list tail. Wrap each
   once so forcing the step cannot execute a delay supplied as data."
  [analysis expressions scopes consumer]
  (let [native (get scopes consumer)
        {:keys [field mode argument]} (list-consumer native)
        {:keys [op source type]} (get expressions [consumer [field]])]
    (when (and (= :sequence mode) (checked-scope? analysis consumer native)
               (= :any (get-in analysis [:scopes (second consumer) :signature :return]))
               (= :read op) (= consumer (first source)) (= [:list :any] type)
               (= {:op :supplied :type type} (select-keys (get expressions source) [:op :type])))
      (fn [args ctx]
        ((:impl native) (assoc args argument (delay (map delayed-step (runtime/resolve-arg args argument)))) ctx)))))


(defn- producer
  "Return the checked producer scope only if delayed elements are private
   to this native consumer. Its optional or literal tail carries ordinary values."
  [analysis expressions scopes consumer reads check-map?]
  (let [native (get scopes consumer)
        {:keys [field mode]} (list-consumer native)
        address [consumer [field]]
        edge (get expressions address)
        child (:scope edge)
        local-producer (get scopes child)
        return-type (get-in analysis [:scopes (second consumer) :signature :return])
        tail (get expressions [child (get-in local-producer [:argument-paths :tail])])]
    (when (and field (checked-scope? analysis consumer native)
               (= :invoke (:op edge)) (= [:list :any] (:type edge))
               (not (contains? reads address)) (not (contains? reads [consumer []]))
               (fn? (:compile-delayed-list local-producer)) (checked-scope? analysis child local-producer)
               (generated-operands? field local-producer edge tail)
               (cond
                 check-map?
                 (let [last-step (peek (get-in local-producer [:generated-list :operands]))]
                   (and (= :sequence mode)
                        (let [actual (get-in analysis [:scopes (second child) :signature :resolved-bindings last-step :type])]
                          (or (and (= [:map :keyword :any] return-type) (= [:map :any :any] actual))
                              (and (= :any actual) (supplied-record? expressions consumer child local-producer return-type))))
                        (= {:op :literal :value []} (select-keys tail [:op :value]))
                        (steps-covered? analysis child local-producer tail :any)))
                 (= :sequence mode) (steps-covered? analysis child local-producer tail return-type)
                 :else (results-covered? expressions edge local-producer tail return-type)))
      child)))


(defn delayed-producer
  "Check the consumer and the delayed sequence including its return type."
  [analysis expressions scopes consumer reads]
  (producer analysis expressions scopes consumer reads false))


(defn checked-map-steps
  "A sealed do whose last value requires a map or record check on return."
  [analysis expressions scopes consumer reads]
  (producer analysis expressions scopes consumer reads true))


(defn delayed-continuations
  "Prove the inherited append chain, including a private field projection. Every fragment stays private
   to this consumer, and each continuation already returns delayed elements."
  [analysis expressions scopes consumer reads]
  (let [native (get scopes consumer)
        {:keys [field mode]} (list-consumer native)
        target [consumer [field]]
        {:keys [op source type]} (get expressions target)
        projected? (and (= :sequence mode) (= :read op) (= [:list :any] type)
                        (= consumer (first source)) (= 1 (count (second source)))
                        (uuid? (first (second source)))
                        (= 1 (count (filter #(= source (:source %)) (vals expressions)))))
        start (if projected? source target)
        origin-field (first (second start))
        return-type (get-in analysis [:scopes (second consumer) :signature :return])]
    (when (and (or (= :pairs mode) (= :sequence mode)) (checked-scope? analysis consumer native)
               (not (contains? reads target))
               (not (contains? reads [consumer []])))
      (loop [[scope :as address] start delayed []]
        (let [{child :scope :as edge} (get expressions address)
              local-producer (get scopes child)
              operands (get-in local-producer [:generated-list :operands])
              tail-address [child (get-in local-producer [:argument-paths :tail])]
              tail (get expressions tail-address)]
          (when (and (= :invoke (:op edge)) (= [:list :any] (:type edge))
                     (or (and projected? (= address start)) (not (contains? reads address)))
                     (not (contains? reads [child []]))
                     (= child [(first scope) (conj (second scope) (:binding-id edge))])
                     (fn? (:compile-delayed-list local-producer)) (checked-scope? analysis child local-producer)
                     (generated-operands? origin-field local-producer edge tail)
                     (seq operands)
                     (if (= :pairs mode)
                       (even? (count operands))
                       (if (= :invoke (:op tail))
                         (checked-operands? analysis child local-producer)
                         (steps-covered? analysis child local-producer tail return-type))))
            (if (= :invoke (:op tail))
              (recur tail-address (conj delayed [child true]))
              (when (or (= :sequence mode) (and (seq delayed) (results-covered? expressions edge local-producer tail return-type)))
                (conj delayed [child false])))))))))
