(ns graphden.storage.postgres.test-setup
  "Shared test setup and helpers for postgres-storage tests.

   This namespace provides:
   - Testcontainer fixture functions
   - Dynamic var for container binding
   - Helper function for creating test storage
   - Production-shape graph schema (`make-graph-schema` returns the
     fn / slot / fn-slot / input-binding schema)
   - CRUD helpers (`create-base-fn!`, `create-composed-fn!`,
     `create-slot!`, `create-fn-slot!`, `create-binding!`)

   Usage in test namespaces:
   ```clojure
   (use-fixtures :once (setup/container-fixture))
   (use-fixtures :each (setup/clean-db-fixture))

   ;; In tests:
   (let [storage (setup/create-test-storage)]
     ...)
   ```"
  (:require
    [graphden.input.access :as access]
    [graphden.packages.records :as records]
    [graphden.schema.graph.schema :as graph-schema]
    [graphden.schema.malli.core :as mds]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as pth]))


(def primitive-fn-ids
  "Map keyword → uuid for the 14 primitive type-rows. Helpers accept
   primitive keywords as type-fn-id refs and look them up here."
  (records/primitive-fn-ids))


(defn seed-primitives!
  "Inserts the 14 primitive fn-rows so slot.type-fn-id refs resolve.
   Idempotent — uses upsert."
  [storage]
  (sp/upsert-entities storage :fn
                      (mapv #(dissoc % :kind) (records/boot-primitive-records)))
  storage)


(def ^:dynamic *container*
  "Dynamic var holding the testcontainer for PostgreSQL.
   Bound by container-fixture."
  nil)


(defn container-fixture
  "Creates a fixture that starts PostgreSQL testcontainer once per test namespace.
   Returns a function suitable for use with `use-fixtures :once`."
  []
  (pth/create-container-fixture #'*container*))


(defn clean-db-fixture
  "Creates a fixture that cleans the database before each test.
   Returns a function suitable for use with `use-fixtures :each`."
  []
  (pth/create-clean-db-fixture #'*container*))


(defn create-test-storage
  "Creates a test storage with a clean database.
   Cleans DB to ensure isolation when multiple storages created in one test."
  []
  (pth/clean-database-fast! *container*)
  (pg/create-storage (pth/get-container-config *container*)))


(defn get-container-config
  "Returns the connection config for the current testcontainer."
  []
  (pth/get-container-config *container*))


(defn make-graph-schema
  "Builds the production graph schema (fn / slot / fn-slot / input-binding) plus the namespace entity. Suitable for any
   integration test that needs the live storage shape."
  []
  (graph-schema/build-schema (mds/create-builder)))


(defn create-base-fn!
  "Creates a base fn (no parents, `return-type-fn-id` set — THE base-fn
   marker, defaulting to the `:any` primitive). Returns the row."
  [storage entity-name]
  (sp/create-entity storage :fn
                    {:name entity-name
                     :parent-ids []
                     :return-type-fn-id (records/primitive-fn-id :any)}))


(defn create-composed-fn!
  "Creates a composed fn (has parent-ids). Returns the row.

   Either pass a single parent uuid via the 3-arity or a vector via
   the 3-arity (vector form covers the MI case)."
  [storage entity-name parent-spec]
  (sp/create-entity storage :fn
                    {:name entity-name
                     :parent-ids (cond
                                   (sequential? parent-spec) (vec parent-spec)
                                   (some? parent-spec) [parent-spec]
                                   :else [])}))


(defn- resolve-type-ref
  "Coerces a type-ref (UUID or primitive keyword) into a fn-id UUID."
  [type-ref]
  (cond
    (uuid? type-ref) type-ref
    (keyword? type-ref) (or (get primitive-fn-ids type-ref)
                            (throw (ex-info (str "Unknown primitive type: " type-ref)
                                            {:type-ref type-ref
                                             :known (keys primitive-fn-ids)})))
    :else type-ref))


(defn create-slot!
  "Creates a slot row with the given name and type-fn-id. `type-ref`
   may be a UUID or a primitive keyword (`:int`, `:text`, …)."
  [storage slot-name type-ref & {:keys [required description]
                                 :or {required true}}]
  (sp/create-entity storage :slot
                    (cond-> {:name slot-name
                             :type-fn-id (resolve-type-ref type-ref)
                             :required required}
                      description (assoc :description description))))


(defn create-fn-slot!
  "Wires `slot-id` onto `fn-id` at `position` (0-based)."
  [storage fn-id slot-id position]
  (sp/create-entity storage :fn-slot
                    {:fn-id fn-id
                     :slot-id slot-id
                     :position position}))


(defn create-binding!
  "Connect a field to a referenced function in the raw storage fixture."
  [storage fn-id slot-id & {:keys [ref-fn-id]}]
  (let [id (random-uuid)]
    (access/with-binding-write fn-id id
                               #(sp/create-entity storage :input-binding
                                                  {:id id :fn-id fn-id :scope-path [] :target-path [slot-id]
                                                   :expression-kind "ref" :value-present false :ref-fn-id ref-fn-id}))))
