(ns graphden.input.scoped-program-memo
  "Compare scoped checked programs before sharing their original results."
  (:require
    [clojure.walk :as walk]
    [graphden.types.core :as types]))


(defn inside?
  "True for a checked scope at or below the root within one program."
  [[root prefix] [owner path]]
  (and (= owner root) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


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


(defn- supplied-value-binders
  "Give private supplied cells equivalent value binders at the same relative addresses."
  [code]
  (let [names (volatile! {})
        normalize (fn [ordering variable]
                    (if (= :value ordering)
                      (or (get @names variable)
                          (let [name (symbol (str "supplied-" (count @names)))]
                            (vswap! names assoc variable name)
                            name))
                      variable))]
    (reduce (fn [code [address {:keys [type]}]]
              (assoc-in code [address :type] (types/freshen-with type normalize)))
            code (sort-by (comp pr-str key)
                          (filter (fn [[_ {:keys [op type]}]]
                                    (and (= :supplied op) (types/type-any? types/type-var? type)))
                                  code)))))


(defn- ordered-presence
  "Render each normalized instruction once. Reprinting long scope paths
   at every comparator call dominates large nested lookups."
  [instructions]
  (->> instructions (map (juxt pr-str identity)) (sort-by first) (mapv second)))


(defn program
  "Compare checked programs using relative scopes and the same external input cells."
  [analysis {:keys [expressions scopes closures frame-layouts] :as plan} root expected-inputs creators approved?]
  (let [local (filterv (partial inside? root) (keys scopes))
        nodes (into {} (filter (comp (partial inside? root) first key)) expressions)
        outside (sequence (comp (mapcat (juxt :source :default-source)) (filter some?)
                                (remove (comp (partial inside? root) first))) (vals nodes))]
    (when (and (= expected-inputs (set outside)) (approved? local)
               (not-any? :resolver-call? (vals nodes))
               (not-any? #(and (= :input-field (:kind %)) (inside? root (first (:address %))))
                         (vals (get-in analysis [:public-input :routes]))))
      (when-let [paths (coordinates root local creators)]
        (let [address (fn [[scope fields]] (when-let [path (paths scope)] [path fields]))
              normalize (fn [value]
                          (walk/postwalk (fn [value]
                                           (cond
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
                           (update :presence-program ordered-presence)))]
          {:code (supplied-value-binders (table nodes code))
           :native (into {} (map #(vector (paths %) (native %))) local)
           :closures (table closures #(normalize (dissoc % :type)))
           :frames (into {} (keep (fn [scope]
                                    (when-let [frame (get frame-layouts scope)]
                                      [(paths scope) (layout frame)]))) local)
           :checks (table (:value-obligations plan) normalize)
           :containers (table (:container-obligations plan) normalize)
           :whole-inputs (table (:whole-record-inputs plan) normalize)
           :host-inputs (table (:host-input-domains plan) normalize)})))))


(defn canonical-plan
  "Rebase transparent reads and their presence tests for comparison only.
   The executable plan retains all original scopes and obligations."
  [plan aliases anchor]
  (let [canonical #(if (aliases %) anchor %)
        normalize (fn [expr]
                    (if (aliases (:source expr))
                      (-> expr (assoc :source anchor) (dissoc :enclosing-projection))
                      expr))
        presence #(cond-> % (:sources %) (update :sources (partial mapv canonical)))]
    (-> plan
        (update :expressions update-vals normalize)
        (update :frame-layouts update-vals #(update % :presence-program (partial mapv presence))))))
