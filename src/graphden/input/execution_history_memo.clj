(ns graphden.input.execution-history-memo
  "Keep the two history panel readers on one checked, request-local result."
  (:require
    [clojure.walk :as walk]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]))


(def ^:private history (ids/fn-id "app.editor" :_partial-exec-hist-rows))
(def ^:private call (ids/fn-id "core.system" :call))
(def ^:private assoc-id (ids/fn-id "core.collections" :assoc))
(def ^:private read-effects
  #{(ids/fn-id "app.execution" :resolve-fn-version-id)
    (ids/fn-id "app.execution" :viewer-path-trace)
    (ids/fn-id "storage.pg" :decode-row)})


(defn- inside?
  [[root prefix] [owner path]]
  (and (= owner root) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- query-map-source
  [analysis {:keys [expressions scopes]} address key]
  (when-let [scope (domain/value-scope analysis expressions address)]
    (let [paths (get-in scopes [scope :argument-paths])
          key-expr (expressions [scope (:key paths)])]
      (when (and (= [:literal key] ((juxt :op :value) key-expr))
                 (domain/native? analysis scopes scope assoc-id
                                 '{:map [:union :null [:map a :any]] :key :any :value :any} :any #{}))
        [scope (:map paths)]))))


(defn- history-query?
  [analysis {:keys [expressions scopes] :as plan} scope]
  (when (and (= "_list-exec-by-version-raw" (get-in scopes [scope :name]))
             (domain/native? analysis scopes scope call '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{}))
    (let [argument [scope (get-in scopes [scope :argument-paths :arg])]
          limit (query-map-source analysis plan argument :limit)
          base (when limit (query-map-source analysis plan limit :where))]
      (= [:literal {:select [:*] :from :fn-execution :order-by [[:started-at :desc]]}]
         ((juxt :op :value) (expressions base))))))


(defn- read-only?
  [analysis {:keys [scopes] :as plan} local]
  (every? (fn [scope]
            (let [{:keys [base-fn-id root-entry]} (scopes scope)]
              (if (= call base-fn-id)
                (history-query? analysis plan scope)
                (or (= #{} (:effects root-entry))
                    (and (= #{:db} (:effects root-entry)) (read-effects base-fn-id))))))
          local))


(defn- coordinates
  [root local creators]
  (reduce (fn [paths scope]
            (if (= root scope)
              (assoc paths scope [])
              (let [[[parent port] & other] (creators scope)]
                (if-let [prefix (and (empty? other) (paths parent))]
                  (assoc paths scope (conj prefix port))
                  (reduced nil)))))
          {} (sort-by (comp count second) local)))


(defn- program
  [analysis {:keys [expressions scopes closures frame-layouts] :as plan} root request creators]
  (let [local (filterv (partial inside? root) (keys scopes))
        nodes (into {} (filter (comp (partial inside? root) first key)) expressions)
        outside (sequence (comp (mapcat (juxt :source :default-source)) (filter some?)
                                (remove (comp (partial inside? root) first))) (vals nodes))]
    (when (and (= #{request} (set outside)) (read-only? analysis plan local)
               (not-any? :resolver-call? (vals nodes))
               (not-any? #(and (= :input-field (:kind %)) (inside? root (first (:address %))))
                         (vals (get-in analysis [:public-input :routes]))))
      (when-let [paths (coordinates root local creators)]
        (let [address (fn [[scope fields]] (when-let [path (paths scope)] [path fields]))
              normalize (fn [value]
                          (walk/postwalk (fn [value]
                                           (cond
                                             (= request value) ::request
                                             (paths value) [::scope (paths value)]
                                             :else value))
                                         value))
              table (fn [rows transform]
                      (into {} (keep (fn [[key row]] (when-let [key (address key)] [key (transform row)]))) rows))
              code (fn [{:keys [op] :as expr}]
                     (let [data (select-keys expr [:value :default])
                           expr (dissoc expr :binding-id :memo-type :memo-read-checks :value :default)]
                       (merge (normalize (cond-> expr (not= :supplied op) (dissoc :type))) data)))
              native (fn [scope]
                       (let [entry (select-keys (scopes scope) [:impl :base-fn-id :name :argument-paths :delayed-list?
                                                               :root-entry :resolver-id :record-constructor? :generated-list])]
                         (cond-> entry (and (:delayed-list? entry) (:generated-list entry)) (dissoc :impl))))
              layout (fn [frame]
                       (-> frame (update :scopes set) normalize
                           (update :presence-program #(sort-by pr-str %))))]
          {:code (table nodes code)
           :native (into {} (map #(vector (paths %) (native %))) local)
           :closures (table closures #(normalize (dissoc % :type)))
           :frames (into {} (keep (fn [scope] (when-let [frame (get frame-layouts scope)]
                                               [(paths scope) (layout frame)]))) local)
           :checks (table (:value-obligations plan) normalize)
           :containers (table (:container-obligations plan) normalize)
           :whole-inputs (table (:whole-record-inputs plan) normalize)
           :host-inputs (table (:host-input-domains plan) normalize)})))))


(defn reads
  "Use the request cell only when both archived readers have the same closed
   program, callback frames, validations and read-only native operations."
  [{:keys [expressions] :as plan} analysis request]
  (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
        scopes (into [] (keep (fn [[_ {:keys [op target-id scope]}]]
                                (when (= [:invoke history] [op target-id]) scope))) calls)
        [first-scope second-scope] scopes]
    (when (= 2 (count scopes))
      (let [left (program analysis plan first-scope request creators)
            right (when left (program analysis plan second-scope request creators))]
        (when (and left (= left right))
          {first-scope request second-scope request})))))
