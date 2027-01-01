(ns graphden.crud.input-display
  "Bounded, branch-local projections for read-only editor display."
  (:require
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy]))


(defn- generation
  [{:keys [storage input-display invalidation-count execute-guard]}]
  (when (and invalidation-count storage (identical? storage (:storage input-display))
             (nil? execute-guard) (nil? tx/*transaction-context*)
             (not (tx/external-transaction? storage)))
    (when-let [policy (tenancy/unrestricted-source-generation)]
      [policy @invalidation-count])))


(defn read-display
  "Reuse only display facts from the same execution context and graph
   generation. A different storage, transactional view or access guard
   always reads through. Do not retain source rows or execution authority."
  [ctx key load!]
  (if-let [stamp (generation ctx)]
    (let [entries (get-in ctx [:input-display :entries])
          [prior values :as before] @entries]
      (if (and (= stamp prior) (contains? values key))
        (get values key)
        (let [result (load!)]
          (when (and (seq result) (= stamp (generation ctx)))
            (let [base (if (and (= stamp prior) (< (count values) 64)) values {})]
              (compare-and-set! entries before [stamp (assoc base key result)])))
          result)))
    (load!)))
