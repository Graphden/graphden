(ns graphden.input.arguments
  "Invocation routing through a checked residual input surface. Values remain
   opaque at leaves; only declared record and reference-input groups are walked."
  (:require
    [graphden.input.ir :as ir]
    [graphden.input.runtime :as input]))


(defn route-values
  "Translate named residual inputs to the compiler's exact scoped addresses.
   This is invocation, not binding: no expression grammar or implicit deref.
   Unknown/occupied names fail before execution. Nil and false remain present.
   A callback adapter may route existing field cells without reading them."
  ([surface supplied]
   (route-values surface supplied (fn [record {:keys [name]}] (get record name))))
  ([{:keys [whole-record-inputs] :as surface} supplied leaf-value]
   (letfn [(route
             [out {:keys [fields address kind]} value path]
             (when-not (map? value)
               (ir/reject! :record-input-required {:path path}))
             (let [accepted (into #{} (map :name) fields)
                   cells (when (input/record-view? value) (input/cache-token value))
                   extras (remove accepted (keys (or cells value)))
                   key-type (get whole-record-inputs address)]
               (when (and (seq extras) (or (nil? key-type) (and (= :keyword key-type) (not-every? keyword? extras))))
                 (ir/reject! :unknown-input-field {:path path}))
               (reduce (fn [acc {:keys [name address] :as field}]
                         (cond
                           (not (contains? value name)) acc
                           (contains? field :fields) (route acc field (get value name) (conj path name))
                           :else (assoc! acc address (leaf-value value field))))
                       (if (= :input-field kind)
                         (assoc! out address (if cells
                                               (input/dictionary-view (select-keys cells extras))
                                               (select-keys value extras)))
                         out)
                       fields)))]
     (persistent! (route (transient {}) (:root surface) supplied [])))))


(defn route-sources
  "Route explicit record cells without forcing them. Ordinary map leaves
   are opaque supplied values, including functions, atoms and delays."
  [surface args]
  (let [sources (volatile! {})
        supplied (route-values surface args
                               (fn [record {:keys [address name]}]
                                 (if (input/record-view? record)
                                   (do (vswap! sources assoc address (get (input/cache-token record) name))
                                       nil)
                                   (get record name))))]
    [supplied @sources]))


(defn with-resolver-values
  "Route stored literal records through their checked fields. Each invocation
   constructs its own record view and validates only the leaves actually read."
  [plan]
  (update plan :frame-layouts
          (fn [layouts]
            (update-vals layouts
                         (fn [{:keys [resolver-records] :as layout}]
                           (if (seq resolver-records)
                             (let [supplied (into {} (mapcat (fn [{:keys [field value]}]
                                                               (route-values {:root {:fields [field]}
                                                                              :whole-record-inputs (:whole-record-inputs plan)}
                                                                             {(:name field) value}))) resolver-records)]
                               (-> layout (dissoc :resolver-records) (assoc :resolver-values supplied)))
                             layout))))))
