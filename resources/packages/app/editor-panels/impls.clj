(ns graphden.packages.app.editor-panels.impls
  "Storage boundaries for sidebar panels. Rendering is composed in fns.edn."
  (:require
    [graphden.crud.inspector-lint-store :as lint-store]
    [graphden.crud.inspector-lint-values :as lint-values]
    [graphden.crud.request :as request]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.lint.graph :as lint-graph]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tc]
    [graphden.types.diagnostics :as diag]
    [graphden.versioning.storage.core :as vs]))


(defbase branch-diagnostics-flat
  ;; Error-tolerance Phase 3 — the CURRENT branch's recorded type
  ;; diagnostics joined with fn names, one entry per diagnostic:
  ;; `{:fn-id <str> :fn-name <str-or-nil> :diag <d>}`. The store is
  ;; derived in-memory state ({fn-id [diagnostic …]} per branch,
  ;; re-recorded by every post-write check), so the only storage
  ;; round-trip is the batched fn-name join. Branch comes from the
  ;; request's versioned storage (nil = default branch), same as the
  ;; post-write recorder. The DISPLAY reshape (row keys, arg
  ;; coalescing, uuid-name fallback, sort) is graph composition —
  ;; `:type-diagnostics-list` in fns.edn.
  []
  (cr/record-effect! :db)
  (let [storage (request/require-storage ctx)
        errs (diag/branch-errors (vs/current-branch-id storage))
        fn-ids (vec (keys errs))
        fn-rows (when (seq fn-ids) (sp/read-entities storage :fn fn-ids))]
    (->> errs
         ;; DROP diagnostics whose fn the org-scoped read didn't return.
         ;; The store is keyed branch×fn with no org dimension, and on a
         ;; multi-tenant pod every org shares the default branch — so a
         ;; foreign org's fn-ids land in the same bucket. Emitting them
         ;; (even UUID-named) leaks the diagnostic body (expected/actual
         ;; types, source file/line) across orgs. An own-org fn ALWAYS
         ;; joins (the recorder ran under this same scoped storage), so
         ;; nothing legitimate is lost. An anonymous own fn joins too —
         ;; its `:fn-name` is nil; the uuid label is graph composition.
         ;; This drop is a SECURITY boundary — it stays impl-side,
         ;; adjacent to the join, never graph-reachable to skip.
         (keep (fn [[fn-id diags]]
                 (when-let [row (get fn-rows fn-id)]
                   [fn-id (:name row) diags])))
         (mapcat (fn [[fn-id fn-name diags]]
                   (map (fn [d]
                          {:fn-id (str fn-id)
                           :fn-name fn-name
                           :diag d})
                        diags)))
         vec)))


(defbase request-capabilities
  ;; The tenancy addon's per-request capability list (the same strings it
  ;; stamps into `X-Graphden-Capabilities`), read off the core seam and
  ;; coerced to a membership map (`{"write" true …}`) so graph composition
  ;; can `:get` individual capabilities. nil = no addon / single-tenant —
  ;; the Settings access card renders its single-tenant copy on that.
  []
  (when-let [caps (tc/current-capabilities)]
    (zipmap caps (repeat true))))


(defbase branch-lint-raw-findings
  ;; The native analyzer owns snapshot/visibility policy and incremental
  ;; caching. Suppression-key normalization and wire rows live in fns.edn.
  [suppression-keys]
  (cr/record-effect! :db)
  (lint-graph/lint-branch ctx suppression-keys))


(defbase lint-suppression-entries
  []
  (cr/record-effect! :db)
  (lint-values/entries ctx))


(defbase structured-lint-store?
  []
  (cr/record-effect! :db)
  (lint-store/structured-store? ctx))


(defbase lint-suppression-change
  [action rule fn-ids]
  (cr/record-effect! :db)
  (lint-store/change! ctx action {:rule rule :fn-ids fn-ids}))


(def impls
  {:branch-diagnostics-flat branch-diagnostics-flat
   :branch-lint-raw-findings {:impl branch-lint-raw-findings :taint-propagate? true}
   :_plint-suppressed lint-suppression-entries
   :_plint-structured-store? structured-lint-store?
   :_plint-change-suppressions {:impl lint-suppression-change :taint-propagate? true}
   :request-capabilities request-capabilities})
