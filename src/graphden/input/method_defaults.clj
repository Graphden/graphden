(ns graphden.input.method-defaults
  "Optional native switches on generated request envelopes."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]))


(defn switches
  "Read defaults from the linked native declarations. A matching name on a
   user-defined field does not confer the native field's default."
  [definitions]
  (into {}
        (for [[name definition] definitions
              [port {:keys [required type value]}] (:args definition)
              :when (and (false? required) (= :bool type) (boolean? value))]
          [[(ids/fn-id (:namespace definition) name) port] value])))


(defn- selected-switch
  [defaults scopes carrier port [[owner path] [field :as target]] binding]
  (let [source (get-in scopes [path :signature-source])
        native (:base-fn-id source)
        selected [owner (conj path (:binding-id binding))]
        node (get scopes (second selected))
        selector-id (get-in binding [:expression :fn-id])
        operand (fn [key]
                  (get-in node [:bindings [selected [(ids/slot-id selector-id key)]] :expression]))]
    (when (and (domain/collection-op? (:signature-source node) :select-envelope)
               (= selector-id (get-in node [:signature-source :base-fn-id]))
               (= {:kind :projection :scope (first carrier) :path (second carrier)} (operand :envelope))
               (or (= port (:value (operand :preferred))) (= port (:value (operand :secondary)))))
      (if (and (= {:kind :value :value port} (operand :preferred))
               (:host-selector? binding) (= :bool (:expected-type binding))
               (= target (get-in source [:argument-paths port]) [(ids/slot-id native port)])
               (= {:kind :value :value field} (operand :secondary))
               (= {:kind :value :value nil} (operand :fallback)))
        (get defaults [native port] ::unproved)
        ::unproved))))


(defn envelope
  "Supply an omitted switch only if every selector for this callback key
   reads the same native default. Callers with an explicit argument bypass
   the HTTP mount and retain their original selection semantics."
  [defaults scopes {:keys [raw-envelope-parameters call-sites]}]
  (let [[port & other] (remove #{:request} raw-envelope-parameters)
        [{:keys [target]} & more] call-sites]
    (when (and target (empty? more) (empty? other) (= #{:request port} (set raw-envelope-parameters))
               (some #(= port (second %)) (keys defaults)))
      (let [values (into #{}
                         (keep (fn [[address binding]]
                                 (when (= :ref (get-in binding [:expression :kind]))
                                   (selected-switch defaults scopes target port address binding))))
                         (mapcat (comp :bindings val) scopes))
            value (first values)]
        (when (and (= 1 (count values)) (boolean? value))
          {port value})))))
