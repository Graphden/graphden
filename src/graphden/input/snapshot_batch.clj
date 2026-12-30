(ns graphden.input.snapshot-batch
  "Bounded row reuse inside one immutable input snapshot."
  (:require
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]))


(defn open-scope
  [storage]
  {:fixed storage :principal tenancy/*current-principal* :thread (Thread/currentThread)
   :batches (volatile! {}) :weight (volatile! 0)})


(defn read-through
  "Reuse complete owner groups only within one read transaction and principal.
   A bounded query with hidden candidates cannot be split into owner costs.
   Return those rows with their original charge and never cache that batch."
  [scope storage entity ids group-key fetch]
  (let [{:keys [fixed principal thread batches weight]} scope]
    (if (and (identical? storage fixed)
             (identical? thread (Thread/currentThread))
             (identical? principal tenancy/*current-principal*))
      (let [bucket [entity group-key]
            known (get @batches bucket)
            ids (distinct (seq ids))
            missing (into [] (remove #(contains? known %)) ids)
            fresh (if (seq missing) (fetch missing) [])
            extra (- (::sp/candidate-count (meta fresh) (count fresh)) (count fresh))
            cost (+ (count missing) (count fresh))]
        (when (and (seq missing) (zero? extra) (<= (+ @weight cost) 65536))
          (let [groups (group-by group-key fresh)]
            (vswap! weight + cost)
            (vswap! batches update bucket
                    #(reduce (fn [m id] (assoc m id (get groups id []))) % missing))))
        (let [rows (into (vec fresh) (mapcat #(get known %)) ids)]
          (with-meta rows {::sp/candidate-count (+ (count rows) extra)})))
      (fetch ids))))
