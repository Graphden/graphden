(ns graphden.packages.structured-types
  "Static package type information produced by the offline checker. These
   entries are editor and dispatch metadata. They are never source witnesses,
   executable rows or authority to bypass stored-input validation."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-graph-codec :as codec]))


(def ^:private signature-keys
  [:name :namespace :return :execution :effects :arg-effects :call-time-effects
   :expects-effects :lambda-params :branch-local?])


(defn- reject!
  []
  (throw (ex-info "Invalid structured package type information"
                  {:type :input/package-layout :code :invalid-package-signatures})))


(defn project
  "Drop binding syntax, resolved values, implementation functions and
   process-local checker witnesses. Preserve the inferred input domains."
  [entry]
  (assoc (select-keys entry signature-keys) :input-types (:args entry)))


(defn- valid-browser-input?
  [entry]
  (let [{:keys [fields fingerprint] :as proof} (:browser-input entry)]
    (or (not (contains? entry :browser-input))
        (and (map? proof) (every? #{:fields :fingerprint :resolver-fingerprint} (keys proof))
             (or (not (contains? proof :resolver-fingerprint))
                 (and (string? (:resolver-fingerprint proof))
                      (re-matches #"[0-9a-f]{64}" (:resolver-fingerprint proof))))
             (vector? fields) (every? uuid? fields) (= (count fields) (count (set fields)))
             (string? fingerprint) (re-matches #"[0-9a-f]{64}" fingerprint)))))


(defn verify!
  "Require all authored names, including type declarations. Extra signatures
   must belong to physical functions of the same approved graph."
  [graph definitions signatures]
  (let [required (into #{} (map #(ids/fn-id (:namespace %) (:name %))) definitions)
        generated (::codec/generated-labels graph)
        authored (into required (keep (fn [[id row]]
                                        (when (and (seq (:parent-ids row)) (not (contains? generated id))) id)))
                       (:fns graph))
        allowed (conj (set signature-keys) :input-types :browser-input)]
    (when-not (and (map? signatures)
                   (= (count required) (count definitions))
                   (= authored (set (keys signatures)))
                   (every? (fn [[id {label :name ns-name :namespace :keys [effects input-types] :as entry}]]
                             (and (map? entry) (every? allowed (keys entry)) (valid-browser-input? entry)
                                  (simple-keyword? label) (string? ns-name)
                                  (= id (ids/fn-id ns-name label))
                                  (= (name label) (get-in graph [:fns id :name]))
                                  (some? (:return entry)) (some? (:execution entry)) (map? input-types) (set? effects)))
                           signatures))
      (reject!))
    true))


(defn linked-signatures
  "Recover native rule ownership and marker propagation from the linked
   graph. A declaration cannot claim a native rule by matching its name."
  [{:keys [fns]} signatures native-definitions]
  (let [children (reduce-kv (fn [index id {:keys [parent-ids]}]
                              (reduce #(update %1 %2 (fnil conj []) id) index parent-ids))
                            {} fns)
        owners (reduce-kv
                 (fn [index label {ns-path :namespace :keys [taint-propagate?]}]
                   (let [root (ids/fn-id ns-path label)]
                     (loop [pending [root] seen #{} result index]
                       (if-let [id (peek pending)]
                         (if (seen id)
                           (recur (pop pending) seen result)
                           (recur (into (pop pending) (children id))
                                  (conj seen id)
                                  (cond-> result
                                    (not= id root) (update-in [id :roots] (fnil conj #{}) label)
                                    taint-propagate? (assoc-in [id :taint-propagate?] true))))
                         result))))
                 {} native-definitions)]
    (reduce-kv (fn [result id {:keys [roots taint-propagate?]}]
                 (if (contains? result id)
                   (cond-> result
                     (= 1 (count roots)) (assoc-in [id :primary-parent] (first roots))
                     taint-propagate? (assoc-in [id :taint-propagate?] true))
                   result))
               signatures owners)))
