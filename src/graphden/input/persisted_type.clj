(ns graphden.input.persisted-type
  "Encode prepared type-name origins only at the V2 declaration boundary.
   Original authored row UUIDs and anonymous hashes are never recomputed."
  (:require
    [graphden.input.context :as context]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]
    [graphden.types.nominal :as nominal]))


(defn encode-rows
  "Called only at V2 declaration emission with the original prepared names."
  [rows names module-name]
  (mapv (fn [row]
          (if (nominal/structural-body? row)
            (update row :constraint
                    #(nominal/walk-type %
                                        (fn [leaf]
                                          (if (or (nominal/nominal-id leaf) (nominal/variable-symbol leaf)
                                                  (types/type-var? leaf) (types/primitive? leaf) (= :never leaf))
                                            leaf
                                            (let [direct (get names leaf)
                                                  ref (when-not (uuid? direct) (parse/normalize-ref leaf names module-name))
                                                  id (if (uuid? direct) direct (get names ref))]
                                              (when-not (uuid? id) (context/reject! :missing-nominal-type-origin {}))
                                              [nominal/tag (str id)])))
                                        (constantly nil) 0))
            row)) rows))


(def references nominal/references)
