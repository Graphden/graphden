(ns graphden.packages.web.crud-seq.impls
  "Implementations for the `web.crud` package guards and the tighten chain.

   Each `defbase` is a thin shim: its body delegates to a plain
   function under `src/graphden/crud/*`, passing the implicit `ctx`
   symbol through as an explicit argument. The heavy logic — request
   parsing, write-time validation, type checks, the `process-*`
   dispatchers and the type-API bodies — lives in those
   `src/` namespaces so each base-fn impl stays a minimal primitive."
  (:require
    [graphden.crud.entities :as entities]
    [graphden.crud.package-guard :as package-guard]
    [graphden.crud.request :as request]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.defbase :refer [defbase]]))


(defbase pkg-delete-guard-reason
  "Reason string when deleting `row` of `entity-type` would damage a
   package-synced fn (the fn row itself, or a structured input row it
   owns); nil when the delete is fine. §3.1 thin wrapper over
   `crud.package-guard/delete-rejection`."
  [entity-type row]
  (cr/record-effect! :db)
  (package-guard/delete-rejection (request/require-storage ctx)
                                  (keyword entity-type) row))


(defbase pkg-write-guard-reason
  "Reason string when a create/update of `row` (entity-data, or the
   pre-image for an update) of `entity-type` targets a package-synced
   fn; nil when the write is fine. §3.1 thin wrapper over
   `crud.package-guard/write-rejection` — the write twin of
   `pkg-delete-guard-reason`."
  [entity-type row]
  (cr/record-effect! :db)
  (package-guard/write-rejection (request/require-storage ctx)
                                 (keyword entity-type) row))


(defbase try-apply-tighten
  "§3.3 core of tighten-fn-effects: narrows a structured input's
   effective type. Returns `{:status :reason :result}` from
   `tighten-fn-type-impl!` — graph dispatches on `:status`."
  [parsed]
  (cr/record-effect! :db)
  (entities/apply-tighten-core parsed ctx))


;; === Pure Functions ===
;; Genuine minimal primitives — kept inline; no heavy logic to extract.


;; The package loader pairs each base-fn declared in this module's
;; `fns.edn` with its impl by looking up this map (keyword name -> impl).
(def impls
  {:pkg-delete-guard-reason {:impl pkg-delete-guard-reason :taint-propagate? true}
   :pkg-write-guard-reason {:impl pkg-write-guard-reason :taint-propagate? true}
   :try-apply-tighten {:impl try-apply-tighten :taint-propagate? true}})
