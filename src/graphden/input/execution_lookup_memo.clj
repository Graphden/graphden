(ns graphden.input.execution-lookup-memo
  "Keep execute validation's read-only lookups on their original parsed request cell."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.packages.records.ids :as ids]))


(def ^:private resolve-fn-id (ids/fn-id "app.execution" :resolve-fn))
(def ^:private free-args-id (ids/fn-id "web.crud" :free-arg-slot-map))
(def ^:private get-id (ids/fn-id "core.collections" :get))
(def ^:private zipmap-id (ids/fn-id "core.collections" :zipmap))
(def ^:private selector-id (ids/fn-id "core.collections" :_callback-envelope-value))


(def ^:private parsed-ids
  #{(ids/fn-id "app.execution" :_execute-parsed)
    (ids/fn-id "app.mcp" :_mcp-exec-parsed)})


(def ^:private owners
  #{(ids/fn-id "app.routes" :api-execute)
    (ids/fn-id "app.execution" :_execute-validation-http)
    (ids/fn-id "app.execution" :execute)
    (ids/fn-id "app.execution" :execute-handler)
    (ids/fn-id "app.mcp" :_mcp-tool-execute)
    (ids/fn-id "app.mcp" :_mcp-exec-validation)})


(defn- native?
  [{:keys [analysis scopes]} scope id ports effects]
  (let [{:keys [fn-id args return] declared :effects} (get-in scopes [scope :root-entry])]
    (and (= id fn-id) (= effects declared) (= ports (set (keys args)))
         (domain/native? analysis scopes scope id args return effects))))


(defn- argument
  [{:keys [scopes]} scope name]
  [scope (get-in scopes [scope :argument-paths name])])


(defn- value-checks
  [{:keys [value-obligations]} address]
  (remove #{:any} (get value-obligations address)))


(defn- projection-source
  [{:keys [analysis expressions inputs container-obligations] :as ctx} address]
  (loop [at address seen #{} checks []]
    (when (and at (not (seen at)))
      (let [{:keys [op source nil-when-absent?]} (expressions at)]
        (if (= :read op)
          (let [[scope] at
                {:keys [expression reference]} (get-in analysis [:scopes (second scope) :bindings at])]
            (when (and (not nil-when-absent?) (nil? (get container-obligations at))
                       (or (and (= [:projection source] ((juxt :mode :source) reference))
                                (= {:kind :projection :scope (first source) :path (second source)} expression))
                           (inputs [at source :dependency-input (peek (second scope))])))
              (recur source (conj seen at) (into checks (value-checks ctx at)))))
          {:address at :checks checks})))))


(defn- parsed-source
  [{:keys [analysis expressions] :as ctx} address]
  (when (and (parsed-ids (:target-id (expressions address)))
             (package/known? (:target-id (expressions address))))
    (when-let [scope (domain/value-scope analysis expressions address)]
      (when (native? ctx scope zipmap-id #{:keys :vals} #{}) address))))


(defn- parsed-receipt
  [{:keys [analysis expressions selections container-obligations] :as ctx} address]
  (let [{source :address checks :checks} (projection-source ctx address)]
    (if (selections source)
      (when-let [scope (domain/value-scope analysis expressions source)]
        (when (and (= selector-id (:target-id (expressions source)))
                   (native? ctx scope selector-id #{:envelope :preferred :secondary :fallback} #{})
                   (nil? (get container-obligations source)))
          (let [preferred (expressions (argument ctx scope :preferred))
                secondary (expressions (argument ctx scope :secondary))
                {envelope :address envelope-checks :checks} (projection-source ctx (argument ctx scope :envelope))
                {fallback :address fallback-checks :checks} (projection-source ctx (argument ctx scope :fallback))]
            (when (and fallback (= :supplied (:op (expressions envelope)))
                       (= :literal (:op preferred) (:op secondary))
                       (uuid? (:value preferred)) (nil? (:value secondary)) (parsed-source ctx fallback))
              {:anchor fallback :envelope envelope :selected-key (:value preferred)
               :checks (into checks cat [(value-checks ctx source) envelope-checks fallback-checks])}))))
      (when-let [anchor (parsed-source ctx source)] {:anchor anchor :checks checks}))))


(defn- args-receipt
  [{:keys [analysis expressions container-obligations] :as ctx} resolves scope]
  (when (native? ctx scope free-args-id #{:fn-id} #{:db})
    (let [id (argument ctx scope :fn-id)]
      (when-let [lookup (domain/value-scope analysis expressions id)]
        (let [row (argument ctx lookup :coll)]
          (when (and (native? ctx lookup get-id #{:coll :key :default} #{})
                     (= [:literal :id] ((juxt :op :value) (expressions (argument ctx lookup :key))))
                     (= [:literal nil] ((juxt :op :value) (expressions (argument ctx lookup :default))))
                     (not-any? #(get container-obligations %) [id row]))
            (when-let [receipt (resolves (domain/value-scope analysis expressions row))]
              (update receipt :checks into (concat (value-checks ctx id) (value-checks ctx row))))))))))


(defn attach
  "Memoize only the checked SQL reads that share a captured parsed request."
  [{:keys [scopes] ::raw-ring/keys [dictionary-selections] :as plan} analysis]
  (let [owner (:fn-id analysis)]
    (if (and (owners owner) (package/known? owner))
      (let [ctx (assoc plan :analysis analysis :selections (or dictionary-selections #{})
                       :inputs (into #{} (map (juxt :from :source :role :via)) (:input-routes analysis)))
            resolves (into {} (keep (fn [scope]
                                      (when (native? ctx scope resolve-fn-id #{:parsed} #{:db})
                                        (when-let [receipt (parsed-receipt ctx (argument ctx scope :parsed))]
                                          [scope receipt])))) (keys scopes))
            args (into {} (keep (fn [scope]
                                  (when-let [receipt (args-receipt ctx resolves scope)] [scope receipt])))
                       (keys scopes))]
        (if (seq resolves) (assoc plan ::reads (merge resolves args)) plan))
      plan)))


(defn input-key
  "Use cell identity without forcing the lookup's inputs or its fallback."
  [{:keys [ir cells supplied]} scope]
  (when-let [{:keys [anchor envelope selected-key checks]} (get-in ir [::reads scope])]
    (when-let [cell (cells anchor)]
      (let [raw (get supplied envelope)]
        (when (or (nil? envelope) (and (map? raw) (cells envelope) (not (contains? raw selected-key))))
          [::read cell (cells envelope) checks])))))
