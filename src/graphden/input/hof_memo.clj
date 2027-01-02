(ns graphden.input.hof-memo
  "Compare checked callback programs without realizing their captures."
  (:require
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.input.variables :as variables]
    [graphden.types.core :as types])
  (:import
    (java.util
      IdentityHashMap)))


(def ^:private callback-arguments
  {:transform-items :func :filter-items :pred :order-items :key-fn})


(defn- guarded-write
  [{:keys [fn-id effects share-guarded-write?]}]
  (when (and (= #{:db} effects) (true? share-guarded-write?)) fn-id))


(defn- comparable-effects?
  "A guarded body can perform one opted-in command with pure arguments.
   Network requests may also read registered environment values."
  [scopes local role]
  (let [entries (map #(get-in scopes [% :root-entry]) local)
        effects (remove #(= #{} (:effects %)) entries)
        request? #(and (= #{:network} (:effects %)) (true? (:once-per-input? %)))]
    (case role
      :body (or (and (= 1 (count effects)) (guarded-write (first effects)))
                (and (= 1 (count (filter request? effects)))
                     (every? #(or (request? %) (and (= #{:env} (:effects %)) (true? (:share-read? %)))) effects)))
      :on-throw (empty? effects)
      (every? #(and (= #{:db} (:effects %)) (true? (:share-read? %))) effects))))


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


(defn- write-coordinates
  [scope local by-scope]
  (let [creators (reduce (fn [m [at node]]
                           (if (= :invoke (:op node))
                             (update m (:scope node) (fnil conj []) at)
                             m))
                         {} (mapcat by-scope local))]
    (scoped/coordinates scope local creators)))


(defn- callback-program
  [{:keys [scopes by-scope value-obligations container-obligations]} {:keys [scope call-sites type] :as closure}
   expression local required role]
  (let [write (when (= role :body) (some #(guarded-write (:root-entry (scopes %))) local))
        paths (when write (write-coordinates scope local by-scope))
        relative (or paths (partial relative-scope scope))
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
    (when (and (or (not write) paths) (comparable-effects? scopes local role)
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
                         ;; Creator ports identify local calls independently of generated binding IDs.
                         (let [node (cond-> node (and write (= :invoke (:op node))) (dissoc :binding-id))]
                           [(local-address at) (callback-expression node relative address normalize-type)
                            (value-obligations at) (container-obligations at)])) entries)]
        {:body [(:target-id expression) type (mapv #(update % :address local-address) call-sites)
                (select-keys closure [:detachable? :invocation-local-memo? :original-mapped-callback?])
                (into #{} (map local-address) required) method-entries body]
         :external @outside :write write}))))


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
        paths (get-in scopes [creator :argument-paths])
        op (get-in scopes [creator :root-entry :collection-op])
        field (get callback-arguments op)
        role (when (and target (not= target id) (list-domain/control-op? analysis scopes creator :catch-error))
               (some #(when (= (get paths %) path) %) [:body :on-throw]))
        operator (and field (= path (get paths field)) (list-domain/collection-op? analysis scopes creator op))
        expression (expressions address)
        layout (frame-layouts scope)
        local (set (:scopes layout))
        record (when (and operator (seq (:record-addresses closure)))
                 (local-record expressions local closure))]
    (when (and (or role operator) (not (routed address)) (= :closure (:op expression))
               (seq local) (every? (partial relative-scope scope) local)
               (not (:recursive-parameters? closure)) (empty? (:raw-envelope-parameters closure))
               (empty? (:enclosing-inputs closure)) (empty? (:literal-addresses closure))
               (or (empty? (:record-addresses closure)) record))
      (when-let [program (callback-program plan closure expression local (:required-addresses layout) role)]
        [address (cond-> program
                   record (update :body conj [record (:required-parameters closure)])
                   role (assoc :role role)
                   role (update :body conj [target role]))]))))


(defn- uniform-writes
  "Never collapse write A across a different write B to the same operation.
   Every occurrence must belong to the same guarded program with the same captures."
  [scopes checked]
  (let [bodies (group-by :write (filter :write (vals checked)))]
    (when (seq bodies)
      (let [uses (frequencies (keep #(guarded-write (:root-entry %)) (vals scopes)))]
        (into #{} (keep (fn [[id programs]]
                          (when (and (= (uses id) (count programs)) (apply = programs)) id)))
              bodies)))))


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
        uniform (uniform-writes (:scopes plan) checked)
        paired? (fn [creator role]
                  (let [other (if (= role :body) :on-throw :body)]
                    (and (= other (:role (checked [creator (get-in plan [:scopes creator :argument-paths other])])))
                         (let [write (:write (checked [creator (get-in plan [:scopes creator :argument-paths :body])]))]
                           (or (nil? write) (contains? uniform write))))))]
    (into {} (keep (fn [[[creator :as address] {:keys [role] :as program}]]
                     (when (or (nil? role) (paired? creator role))
                       [address (update program :body body-key)]))) checked)))


(defn capture-normalizer
  "Share only checked plan types. Equal maps can visit binders in different
   orders, so index by identity. Publish a read-only table of thread-safe
   delays, never retaining values or types supplied by an invocation."
  [types]
  (let [index (IdentityHashMap.)]
    (doseq [t types
            :when (and (coll? t) (not (IdentityHashMap/.containsKey index t)))]
      (IdentityHashMap/.put index t (delay (variables/canonical-value-binders t))))
    (fn [t]
      (if (keyword? t)
        t
        (if-let [entry (IdentityHashMap/.get index t)]
          @entry
          (variables/canonical-value-binders t))))))


(defn capture-key
  "Normalize scope-local value binders on the symbolic path to a capture."
  [normalize value]
  (case (first value)
    :computation (-> value (update 3 normalize) (update 4 #(update-vals % (partial capture-key normalize))))
    :read (-> value (update 1 normalize) (update 2 (partial capture-key normalize)))
    :record (update value 1 #(update-vals % (partial capture-key normalize)))
    (:value :cell :closure :record-input :graphden.input.memo/writer-cell) (update value 1 normalize)
    value))
