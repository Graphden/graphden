(ns graphden.input.pinned-declarations
  "Check the actual rows of a pinned module against its registered native implementations."
  (:require
    [graphden.input.analysis :as analysis]
    [graphden.input.context :as context]
    [graphden.input.stored-implementations :as stored]
    [graphden.types.check :as check]))


(defn verify!
  [records definitions root trusted]
  (let [by-kind (group-by :kind records)
        index #(into {} (map (juxt :id identity)) (get by-kind %))
        ctx (context/build-context {:fns (index :fn) :fields (index :slot) :bindings (index :input-binding)
                                    :members (group-by :fn-id (:fn-slot by-kind))})
        options {:implementations (stored/resolve-closure ctx root trusted)
                 :check-expression check/check-input-binding :infer-signature check/infer-input-signature}]
    (doseq [{:keys [fn-id]} definitions]
      (when-not (= :checked (:status (analysis/analyze-effective-input ctx fn-id options)))
        (context/reject! :unverified-declaration {:fn-id fn-id})))))
