(ns graphden.test-infra.input-seals
  "Check the installed declarations, including functions outside browser scenarios."
  (:require
    [graphden.input.inheritance :as inheritance]
    [graphden.input.metadata :as metadata]
    [graphden.input.rows :as rows]))


(defn violations
  [{functions :fn inputs :input-binding}]
  (let [ctx {:fns (into {} (map (juxt :id identity)) functions)}
        owners (group-by :fn-id (map rows/normalize inputs))
        sealed (set (keep #(when (:terminal %) (:fn-id %)) inputs))]
    (into []
          (keep (fn [id]
                  (let [order (inheritance/declaration-order ctx id)]
                    (when (some sealed (butlast order))
                      (try
                        (doseq [scope (vals (group-by :scope-path (mapcat owners order)))]
                          (#'metadata/validate-seals! ctx (mapv #(assoc % :origin-fn-id (:fn-id %)) scope)))
                        nil
                        (catch clojure.lang.ExceptionInfo e
                          (if (= :terminal-seal (:code (ex-data e)))
                            (assoc (select-keys (ex-data e) [:binding-id :seal-id]) :owner id)
                            (throw e))))))))
          (keys owners))))
