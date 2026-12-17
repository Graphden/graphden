(ns graphden.versioning.read-snapshot
  "One read-only graph view with transaction-local version and storage caches."
  (:require
    [graphden.storage.grouped-read :as grouped]
    [graphden.storage.tx :as tx]
    [graphden.versioning.branch-local :as branch-local]
    [graphden.versioning.storage.resolution :as resolution]
    [next.jdbc :as jdbc]
    [next.jdbc.transaction :as jdbc-tx]))


(defn call-with-snapshot
  "Read all rows through the original storage decorators on a single connection."
  [storage timeout-ms check! f]
  (let [datasource (tx/datasource storage)]
    (binding [jdbc-tx/*nested-tx* :prohibit
              resolution/*branch-chain-cache* (atom {})
              resolution/*merges-memo* (atom {})
              resolution/*graph-load-memo* (atom {})
              branch-local/*storage-caches-override* (atom {})]
      (jdbc/with-transaction [connection datasource {:isolation :repeatable-read :read-only true}]
                             (when timeout-ms
                               ;; PostgreSQL configuration RPC; value remains a parameter.
                               (jdbc/execute! connection
                                              ["select set_config('statement_timeout', ?, true)"
                                               (str timeout-ms)]))
                             (check!)
                             (grouped/call-with-snapshot-cache
                               connection #(f (tx/with-connection storage connection)))))))
