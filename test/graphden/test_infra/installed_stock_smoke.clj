(ns graphden.test-infra.installed-stock-smoke
  "Standalone check of a pinned release against two real Postgres clones."
  (:require
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.test-infra.shared-bootstrap :as sb]
    [graphden.test-infra.shared-container :as sc]))


(defn- check!
  [condition message]
  (when-not condition
    (throw (ex-info message {}))))


(defn- verify-clone!
  [{:keys [ctx storage]} body]
  (check! (:stock-source ctx) "Clone has no authorized stock catalog")
  (doseq [[root args expected]
          [[(ids/fn-id "core.arithmetic" :floor) {:number 3.75} 3]
           [(ids/fn-id "core.system" :ring-response)
            {:status 200 :headers {} :body body}
            {:status 200 :headers {} :body body}]]]
    (check! (uuid? (:input-type-fn-id (sp/read-entity storage :fn root)))
            "Missing structured input type")
    (check! (= expected (setup/exec-with-storage ctx storage root args))
            (str "Unexpected execution result for " root))))


(defn- verify!
  [names resolved]
  (reset! registry/*rich-types-override* (sb/ensure-swept-rich-types! names))
  (let [a (setup/bootstrap-crud-graph-from-golden!* "installed-a" names)
        b (setup/bootstrap-crud-graph-from-golden!* "installed-b" resolved)]
    (check! (identical? (sb/ensure-golden! names) (sb/ensure-golden! resolved))
            "Equivalent dependency sets rebuilt the golden database")
    (check! (not= (:storage a) (:storage b)) "Clones share storage")
    (verify-clone! a "first")
    (verify-clone! b "second")))


(defn -main
  [& names]
  (let [resolved (loader/resolve-dependencies (vec names))]
    (check! (installed/release resolved) "Set GRAPHDEN_TEST_RELEASES to a pinned release manifest")
    (try
      ((setup/create-container-fixture)
       (fn [] (exec/with-isolated-rich-types #(verify! (vec names) resolved))))
      (println "Verified two installed clones for" resolved)
      (finally
        (sc/finish-suite! sb/drop-all-golden-databases!)
        (shutdown-agents)))))
