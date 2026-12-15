(ns graphden.input.hof-memo
  "Compare checked callback programs at native collection readers without realizing their captures."
  (:require
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private operators
  (into {}
        (map (fn [[name argument args result]]
               (let [id (ids/fn-id "core.hof" name)]
                 [id {:path [(ids/slot-id id argument)] :args args :result result}])))
        [[:map :func '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b]]
         [:filter :pred '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]} '[:list a]]
         [:sort-by :key-fn '{:key-fn [:fn {:item a} b #{} :unknown] :coll [:union :null [:list a]]} '[:list a]]]))


(defn- relative-scope
  [[owner prefix] [root scope]]
  (when (and (= owner root) (<= (count prefix) (count scope)) (= prefix (subvec scope 0 (count prefix))))
    (subvec scope (count prefix))))


(defn- callback-expression
  [expression relative address normalize-type]
  (cond-> expression
    (:type expression) (update :type normalize-type)
    (:memo-type expression) (update :memo-type normalize-type)
    (:source expression) (update :source address)
    (:default-source expression) (update :default-source address)
    (:scope expression) (update :scope relative)
    (:enclosing-projection expression) (update :enclosing-projection relative)
    (:memo-value-owner expression) (update :memo-value-owner relative)
    (:fields expression) (update :fields #(mapv (fn [[name field]] [name (address field)]) %))
    (:required-fields expression) (update :required-fields #(mapv address %))))


(defn- callback-program
  [{:keys [scopes by-scope value-obligations container-obligations]} {:keys [scope call-sites type] :as closure} expression local required]
  (let [relative (partial relative-scope scope)
        local-address (fn [[at fields]] [(relative at) fields])
        outside (volatile! [])
        address (fn [[at _ :as source]]
                  (if (local at)
                    (local-address source)
                    (let [index (count @outside)]
                      (vswap! outside conj source)
                      [:external index])))
        entries (sort-by (comp local-address key) (mapcat by-scope local))
        methods (into {} (map (fn [at]
                                [(relative at) (select-keys (scopes at) [:base-fn-id :target-id :argument-paths :root-entry
                                                                         :record-constructor? :delayed-list?])])) local)]
    (when (and (every? #(= #{} (get-in % [:root-entry :effects])) (vals methods))
               (not-any? (fn [[_ {:keys [op resolver-call?]}]] (or (= :closure op) resolver-call?)) entries))
      (let [names (volatile! {})
            normalize-type (fn [value]
                             (types/freshen-with value
                                                 (fn [kind name]
                                                   (if (= :value kind)
                                                     (or (get @names name)
                                                         (let [id (symbol (str "binder" (count @names)))]
                                                           (vswap! names assoc name id)
                                                           id))
                                                     name))))
            body (mapv (fn [[at node]]
                         [(local-address at) (callback-expression node relative address normalize-type)
                          (value-obligations at) (container-obligations at)]) entries)]
        {:body [(:target-id expression) type (mapv #(update % :address local-address) call-sites)
                (select-keys closure [:detachable? :invocation-local-memo? :original-mapped-callback?])
                (into #{} (map local-address) required) methods body]
         :external @outside}))))


(defn- checked-program
  [plan analysis [[creator path :as address] {:keys [scope] :as closure}]]
  (let [{:keys [scopes expressions frame-layouts routed]} plan
        id (get-in scopes [creator :base-fn-id])
        operator (operators id)
        expression (expressions address)
        layout (frame-layouts scope)
        local (set (:scopes layout))]
    (when (and operator (= path (:path operator)) (not (routed address)) (= :closure (:op expression))
               (list-domain/native? analysis (:scopes plan) creator id (:args operator) (:result operator) #{})
               (seq local) (every? (partial relative-scope scope) local)
               (not (:recursive-parameters? closure)) (empty? (:raw-envelope-parameters closure))
               (empty? (:enclosing-inputs closure)) (empty? (:literal-addresses closure)) (empty? (:record-addresses closure)))
      (when-let [program (callback-program plan closure expression local (:required-addresses layout))]
        [address program]))))


(defn profiles
  "Intern equal pure callback bodies only at native slots that invoke them as collection operands."
  [{:keys [closures expressions] :as plan} analysis]
  (let [reads (into #{} (mapcat (juxt :source :default-source)) (vals expressions))
        routed (into (disj reads nil)
                     (mapcat (fn [[address {:keys [fields]}]]
                               (when (or (seq (second address)) (reads address)) (map second fields))))
                     expressions)
        prepared (assoc plan :by-scope (group-by (comp first key) expressions) :routed routed)
        body-key (memoize (fn [_] (Object.)))]
    (into {} (map (fn [[address program]] [address (update program :body body-key)]))
          (keep (partial checked-program prepared analysis) closures))))


(defn capture-key
  "Normalize scope-local value binders on the symbolic path to a capture."
  [value]
  (let [normalize variables/canonical-value-binders]
    (case (first value)
      :computation (-> value (update 3 normalize) (update 4 #(update-vals % capture-key)))
      :read (-> value (update 1 normalize) (update 2 capture-key))
      :record (update value 1 #(update-vals % capture-key))
      (:value :cell :closure :record-input :graphden.input.memo/writer-cell) (update value 1 normalize)
      value)))
