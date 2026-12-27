(ns structured-input-release
  "Verify, provision or derive a subset of a pinned structured release.")


(defn -main
  [& args]
  (let [stdout System/out]
    (try
      (let [result (try
                     (System/setOut System/err)
                     (binding [*out* *err*]
                       (case (first args)
                         "verify-release" ((requiring-resolve 'graphden.input.provision/verify-release-command!) (next args))
                         "provision-empty" ((requiring-resolve 'graphden.input.provision/provision-command!) (next args))
                         "public-contracts" ((requiring-resolve 'structured-input-contracts/stage!) (next args))
                         "stage-tests" ((requiring-resolve 'structured-input-subset/stage-tests!) (next args))
                         "stage-subset" ((requiring-resolve 'structured-input-subset/stage!) (next args))
                         (throw (ex-info "Unknown release operation" {:code :invalid-command}))))
                     (finally (System/setOut stdout)))]
        (prn result)
        (flush)
        (System/exit (:exit-code result)))
      (catch Exception error
        (binding [*out* *err*] (prn {:status :failed :code (or (:code (ex-data error)) :release-failed)}))
        (System/exit 2)))))
