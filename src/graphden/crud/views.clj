(ns graphden.crud.views
  "Atomic Save view, with validation under the writer guard and publication
   only after the owned transaction commits."
  (:require
    [clojure.tools.logging :as log]
    [graphden.crud.entities :as entities]
    [graphden.crud.request :as request]
    [graphden.crud.type-check :as type-check]
    [graphden.crud.views.write :as write]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.tx :as tx]
    [graphden.util.abort-shield :as shield]
    [graphden.versioning.storage.resolution :as resolution]
    [graphden.web.errors :as errors]))


(defn- transact!
  [ctx storage command]
  (tx/assert-owns-commit! storage)
  (write/assert-create-id-available! storage (:create-id command))
  (let [proposed (cond-> (select-keys command [:id :namespace-id])
                   (:create-id command) (assoc :id (:create-id command)))
        mutation (cond-> {:entity :fn :rows [proposed]}
                   (:id command) (assoc :ids [(:id command)]))]
    (writer/with-write [storage mutation]
                       (resolution/call-with-fresh-memos
                         #(write/apply-command! (assoc ctx :storage storage) command)))))


(defn- refresh-warning
  [row]
  {:fn-id (:id row) :reason "The view committed; refresh to reload derived state"})


(defn- publish!
  [ctx storage {:keys [view publication-rows]}]
  (let [warnings (into []
                       (keep (fn [row]
                               (try
                                 (entities/publish-write! ctx storage :fn row)
                                 nil
                                 (catch Exception error
                                   (log/warn error "View saved; publication failed" {:fn-id (:id row)})
                                   (refresh-warning row)))))
                       publication-rows)]
    (cond-> {:ok true :committed true :view view}
      (seq warnings) (assoc :publication-warnings warnings))))


(defn save-operation!
  "Protect the write and cache invalidation together. A slow type refresh
   after publication cannot change a successful commit into a rollback."
  [ctx command]
  (let [storage (request/require-storage ctx)
        result (shield/run!
                 (fn []
                   (let [written (try (transact! ctx storage command)
                                      (catch clojure.lang.ExceptionInfo error
                                        (throw (if (and (:create-id command)
                                                        (= :unique-violation (:type (ex-data error))))
                                                 (ex-info "The proposed view identity is unavailable"
                                                          {:type :constraint-violation/unique})
                                                 error))))]
                     (publish! ctx storage written))))
        row (:view result)]
    (try
      (shield/run! #(type-check/type-check-fn-and-dependents! ctx storage (:id row)))
      result
      (catch Exception error
        (log/warn error "View saved; derived state needs refresh" {:fn-id (:id row)})
        (assoc result :publication-warnings [(refresh-warning row)])))))


(defn safe-save-error
  "Canonical redaction/status boundary; raw exception details never enter the
   caller's response model. Internal failures are correlated only in the log."
  [error]
  (let [body (errors/safe-error-body (:type (ex-data error)) (ex-message error))]
    (when (:ref body) (log/error error "Save view failed" {:ref (:ref body)}))
    (assoc body :http-status (errors/status-for-ex-data (ex-data error)))))


(defn save!
  "Native compatibility facade over the same owned operation and safe error."
  [ctx command]
  (try (save-operation! ctx command)
       (catch clojure.lang.ExceptionInfo error
         (assoc (safe-save-error error) :committed false))))
