(ns graphden.packages.app.secrets.impls
  "Native secret write, compensation, ownership and redacted audit boundaries.
   Parsing, safe receipts and history ordering/cap live in app.secrets fn-defs.
   Secret values and raw Vault error payloads stay inside the native boundary."
  (:require
    [graphden.crud.request :as request]
    [graphden.crud.secrets :as secrets]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-secret :as structured]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.input.read-view :as view]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.core :as types]))


(defn- installed-leaf
  [ctx]
  (let [storage (request/require-storage ctx)
        signatures (:graphden.packages.owned/native-signatures (meta (:base-fns ctx)))
        [leaf & others] (for [[id {:keys [tags]}] signatures
                              :when (contains? tags :secret-shape)
                              :let [field (authoring/secret-field ctx id)]
                              :when (and field (:input-type-fn-id (sp/read-entity storage :fn id)))]
                          {:id id :field field})]
    (when (or (nil? leaf) (seq others))
      (throw (ex-info "A unique installed Vault leaf is required"
                      {:type :vault/unavailable})))
    leaf))


(defbase _secret-leaf-fn-id
  []
  (cr/record-effect! :db)
  (:id (installed-leaf ctx)))


(defbase _list-secrets-path-slot-id
  []
  (cr/record-effect! :db)
  (:field (installed-leaf ctx)))


(defn- occupied-input
  "Expose only identity for occupied non-Vault fields, so guards can reject
   duplicate bindings and rotations without granting access to the value."
  [storage owner matches?]
  (when owner
    (some (fn [row]
            (when (and (:expression-kind row) (matches? row))
              (select-keys row [:id :fn-id])))
          (view/owner-bindings storage owner (tenancy/browser-source-policy storage)))))


(defbase _secret-input-at
  [owner-id slot-id]
  (cr/record-effect! :db)
  (or (structured/binding-at ctx owner-id slot-id)
      (when slot-id
        (occupied-input (request/require-storage ctx) owner-id
                        #(and (empty? (:scope-path %)) (= [slot-id] (:target-path %)))))))


(defbase _secret-input-by-id
  [binding-id]
  (cr/record-effect! :db)
  (or (structured/binding-by-id ctx binding-id)
      (when binding-id
        (let [storage (request/require-storage ctx)
              owner (:fn-id (sp/read-entity storage :input-binding binding-id))]
          (occupied-input storage owner #(= binding-id (:id %)))))))


(defbase _delete-secret-input
  [owner-id binding-id]
  (cr/record-effect! :db)
  (structured/delete-secret! ctx owner-id binding-id))


(defbase _create-secret-facts
  [parsed leaf-id journal]
  (cr/record-effect! :db)
  (cr/record-effect! :network)
  (secrets/create-secret-facts! parsed leaf-id journal ctx))


;; --- create-inline-binding ---

(defbase _inline-secret-facts
  [parsed journal]
  (cr/record-effect! :db)
  (cr/record-effect! :network)
  (secrets/create-inline-binding-facts! parsed journal ctx))


(defbase _rollback-secret-failure
  "Shared on-throw branch for inline-bind + create-secret. Replays the
   journal in reverse (vault-delete / storage-delete by tag) and
   returns redacted failure facts for the graph rejection envelope."
  [journal exception]
  (cr/record-effect! :db)
  (cr/record-effect! :network)
  (secrets/rollback-secret-failure! journal exception ctx))


;; --- rotate-secret ---
;; Reuses `_delete-secret-fn-row` / `_delete-secret-leaf-id` /
;; the `_delete-secret-not-found?` / `_delete-secret-not-a-secret?`
;; guards by re-binding the `parsed` slot at the rotate cond — same
;; shape (both parsed values have `:fn-id` + `:fn-id-ref`).

(defbase _rotate-secret-not-owned?
  "Ownership guard for the rotate cond. Rotate writes vault DIRECTLY
   (no storage write), so it bypasses the tenant write-guard + RLS that
   `:delete` goes through — a tenant could otherwise rewrite a PUBLIC /
   shared secret's value (read-visible, own+public). Delegates to the
   single-sourced `crud.secrets/rotate-secret-not-owned?` predicate."
  [fn-row]
  (secrets/rotate-secret-not-owned? fn-row))


(defbase _rotate-secret-write
  "Vault rotation paired with a value-free audit event."
  [path value target-kind target-id]
  (cr/record-effect! :db)
  (cr/record-effect! :network)
  (secrets/rotate-secret-value! ctx {:path path :value value
                                     :target-kind target-kind :target-id target-id}))


(defbase _secret-rotation-rows
  "Scoped history read with a strict value-free projection. Ordering, cap and
   response envelope are graph policy; raw audit rows never cross this boundary."
  [target-kind target-id]
  (cr/record-effect! :db)
  (let [kind-str (if (keyword? target-kind) (name target-kind) (str target-kind))]
    (when-not (contains? #{"secret" "binding"} kind-str)
      (throw (ex-info "Invalid secret rotation target" {:type :secret-rotation/invalid-target})))
    (mapv #(select-keys % [:actor-id :actor-label :status :vault-version
                           :failure-type :occurred-at])
          (sp/query-entities (request/require-storage ctx) :secret-rotation
                             {:target-kind kind-str :target-id target-id}))))


(defn- committed-facts-type
  "The Vault payload is consumed, never returned. Preserve taint on the
   parsed envelope, receipt fields, journal and any other arguments."
  [inputs declared]
  (types/taint-with-secret-if-tainted
    (update-in inputs [:parsed :type]
               (fn [t] (if (types/record-type? t) (dissoc t :value) t)))
    declared))


(def impls
  {:_secret-leaf-fn-id _secret-leaf-fn-id
   :_list-secrets-path-slot-id _list-secrets-path-slot-id
   :_secret-input-at _secret-input-at
   :_secret-input-by-id _secret-input-by-id
   :_delete-secret-input _delete-secret-input
   :_create-secret-facts     {:impl _create-secret-facts
                              :return-type-rule committed-facts-type
                              :local-type-rules #{:return-type-rule}}
   :_inline-secret-facts       {:impl _inline-secret-facts
                                :return-type-rule committed-facts-type
                                :local-type-rules #{:return-type-rule}}
   :_rollback-secret-failure        {:impl _rollback-secret-failure :taint-propagate? true}
   :_rotate-secret-not-owned?     {:impl _rotate-secret-not-owned? :taint-propagate? true}
   :_rotate-secret-write          _rotate-secret-write
   :_secret-rotation-rows         {:impl _secret-rotation-rows :materialized-result? true}})
