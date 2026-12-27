(ns graphden.input.hof-memo
  "Compare checked callback programs without realizing their captures."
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


(def ^:private try-id (ids/fn-id "core.system" :try))
(def ^:private try-arguments '{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]})


(defn- comparable-effects?
  "A request body performs exactly one opted-in operation. Its handler
   must be pure. Collection callbacks can only add registered reads."
  [scopes local role]
  (let [entries (map #(get-in scopes [% :root-entry]) local)
        request? #(and (= #{:network} (:effects %)) (true? (:once-per-input? %)))]
    (and (or (not= :body role) (= 1 (count (filter request? entries))))
         (every? (fn [{:keys [effects share-read?] :as entry}]
                   (or (= #{} effects)
                       (case role
                         :body (or (request? entry) (and (= #{:env} effects) (true? share-read?)))
                         :on-throw false
                         (and (= #{:db} effects) (true? share-read?)))))
                 entries))))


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
  [{:keys [scopes by-scope value-obligations container-obligations]} {:keys [scope call-sites type] :as closure}
   expression local required role]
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
        method-entries (into {} (map (fn [at]
                                       [(relative at) (select-keys (scopes at) [:base-fn-id :target-id :argument-paths :root-entry
                                                                                :record-constructor? :delayed-list?])])) local)]
    (when (and (comparable-effects? scopes local role)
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
                (into #{} (map local-address) required) method-entries body]
         :external @outside}))))


(defn- local-record
  "Only a single flat parameter supplied entirely by this callback frame
   can be compared by program. Keep caller-owned records cell-specific."
  [expressions local {:keys [scope parameters parameter-surface record-addresses record-parameter-leaves call-sites]}]
  (let [[field & more] (get-in parameter-surface [:root :fields])
        {:keys [address fields type]} field
        node (get expressions address)
        leaves (mapv :address fields)
        relative (fn [[at path]] [(relative-scope scope at) path])]
    (when (and (empty? more) (= parameters [(:name field)]) (= record-addresses #{address})
               (local (first address)) (= :record (:op node)) (types/record-type? type)
               (= type (:type node)) (seq fields) (not-any? :fields fields)
               (= (mapv (juxt :name :address) fields) (:fields node))
               (= (set leaves) (set record-parameter-leaves) (set (map :address call-sites)))
               (= (count leaves) (count record-parameter-leaves) (count call-sites) (count type))
               (every? (fn [{:keys [address name] field-type :type}]
                         (and (local (first address)) (= :supplied (:op (expressions address)))
                              (= field-type (get type name) (:type (expressions address))))) fields))
      (-> field
          (update :address relative)
          (update :fields #(mapv (fn [leaf] (update leaf :address relative)) %))))))


(defn- checked-program
  [plan analysis [[creator path :as address] {:keys [scope] :as closure}]]
  (let [{:keys [scopes expressions frame-layouts routed]} plan
        id (get-in scopes [creator :base-fn-id])
        target (get-in scopes [creator :target-id])
        role (when (and (= try-id id) target (not= target id))
               (some #(when (= [(ids/slot-id id %)] path) %) [:body :on-throw]))
        operator (if role {:path path :args try-arguments :result '[:union a b]} (operators id))
        expression (expressions address)
        layout (frame-layouts scope)
        local (set (:scopes layout))
        record (when (and (operators id) (seq (:record-addresses closure)))
                 (local-record expressions local closure))]
    (when (and operator (= path (:path operator)) (not (routed address)) (= :closure (:op expression))
               (list-domain/native? analysis (:scopes plan) creator id (:args operator) (:result operator) #{})
               (seq local) (every? (partial relative-scope scope) local)
               (not (:recursive-parameters? closure)) (empty? (:raw-envelope-parameters closure))
               (empty? (:enclosing-inputs closure)) (empty? (:literal-addresses closure))
               (or (empty? (:record-addresses closure)) record))
      (when-let [program (callback-program plan closure expression local (:required-addresses layout) role)]
        [address (cond-> program
                   record (update :body conj [record (:required-parameters closure)])
                   role (assoc :role role)
                   role (update :body conj [target role]))]))))


(defn profiles
  "Share equal callback bodies at checked collection slots and paired request callbacks."
  [{:keys [closures expressions] :as plan} analysis]
  (let [reads (into #{} (mapcat (juxt :source :default-source)) (vals expressions))
        routed (into (disj reads nil)
                     (mapcat (fn [[address {:keys [fields]}]]
                               (when (or (seq (second address)) (reads address)) (map second fields))))
                     expressions)
        prepared (assoc plan :by-scope (group-by (comp first key) expressions) :routed routed)
        body-key (memoize (fn [_] (Object.)))
        checked (into {} (keep (partial checked-program prepared analysis)) closures)
        paired? (fn [creator role]
                  (let [other (if (= role :body) :on-throw :body)]
                    (= other (:role (checked [creator [(ids/slot-id try-id other)]])))))]
    (into {} (keep (fn [[[creator :as address] {:keys [role] :as program}]]
                     (when (or (nil? role) (paired? creator role))
                       [address (update program :body body-key)]))) checked)))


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
