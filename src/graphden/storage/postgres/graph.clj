(ns graphden.storage.postgres.graph
  "Resolve function, field-type and input references in one recursive CTE,
   then bulk-load each entity type through the normal storage codecs."
  (:require
    [graphden.storage.postgres.util :as util]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.generic-graph :as generic]
    [graphden.storage.protocol.graph :as graph]))


(def ^:private reachable-fns-sql
  "Recursive CTE that, given a seed fn-id, returns every fn-id
   reachable through the execution-graph edges. The recursive term
   uses a `LATERAL` subquery so each iteration of the recursion
   evaluates ALL outgoing-edge sources for the row it expanded —
   the alternative (one UNION arm per source, each rejoining
   `reachable`) is harder to read and Postgres plans it the same.

   `?::uuid` is the seed parameter. `DISTINCT` at the end collapses
   the multi-source duplicates the recursion produces (e.g. the
   same fn reached via parent and via a ref binding)."
  (str
    "WITH RECURSIVE reachable(fn_id) AS ("
    "  SELECT ?::uuid"
    "  UNION"
    "  SELECT child.fn_id"
    "  FROM reachable r"
    "  CROSS JOIN LATERAL ("
    ;;     parent-ids junction
    "    SELECT j.target_id AS fn_id"
    "      FROM fn_parent_ids j WHERE j.owner_id = r.fn_id"
    "    UNION ALL"
    ;;     fn-row scalar FKs
    "    SELECT f.base_fn_id"
    "      FROM fn f WHERE f.id = r.fn_id AND f.base_fn_id IS NOT NULL"
    "    UNION ALL"
    "    SELECT f.element_fn_id"
    "      FROM fn f WHERE f.id = r.fn_id AND f.element_fn_id IS NOT NULL"
    "    UNION ALL"
    "    SELECT f.return_type_fn_id"
    "      FROM fn f WHERE f.id = r.fn_id AND f.return_type_fn_id IS NOT NULL"
    "    UNION ALL"
    "    SELECT f.input_type_fn_id FROM fn f WHERE f.id = r.fn_id"
    "    UNION ALL"
    "    SELECT s.type_fn_id FROM fn_slot fs JOIN slot s ON s.id = fs.slot_id"
    "      WHERE fs.fn_id = r.fn_id"
    "    UNION ALL"
    "    SELECT b.ref_fn_id"
    "      FROM input_binding b"
    "      WHERE b.fn_id = r.fn_id AND b.ref_fn_id IS NOT NULL"
    "    UNION ALL"
    "    SELECT b.type_override_fn_id"
    "      FROM input_binding b"
    "      WHERE b.fn_id = r.fn_id AND b.type_override_fn_id IS NOT NULL"
    "    UNION ALL"
    ;;     binding resolver refs — a `:resolved-value` binding references its
    ;;     resolver fn ONLY through resolver_fn_id (its ref_fn_id is nil), so
    ;;     without this arm the resolver's closure is dropped from the returned
    ;;     execution graph → fn-not-found when the arg first forces (matches the
    ;;     invalidation closure in executor.compile.deps).
    "    SELECT b.resolver_fn_id"
    "      FROM input_binding b"
    "      WHERE b.fn_id = r.fn_id AND b.resolver_fn_id IS NOT NULL"
    "  ) child"
    "  WHERE child.fn_id IS NOT NULL"
    ")"
    " SELECT DISTINCT fn_id FROM reachable"))


(defn- reachable-fn-ids
  "Run the recursive CTE and return the set of UUIDs reachable from
   `seed-id`. `seed-id` is required to exist in the `fn` table —
   the caller guards via `read-entity` first to keep the not-found
   error path identical to `generic/resolve-execution-graph`."
  [ds seed-id]
  (let [rows (util/with-sql-error-handling
               "Database error" :resolve-execution-graph
               {:fn-id seed-id}
               (util/exec! ds [reachable-fns-sql seed-id]))]
    (into #{} (keep :fn_id) rows)))


(defn resolve-execution-graph
  "Load a bounded, reachable structured input graph."
  [ds storage fn-id]
  (when-not (sp/read-entity storage :fn fn-id)
    (throw (ex-info "Function not found"
                    {:type :not-found
                     :fn-id fn-id})))
  (let [fn-ids (reachable-fn-ids ds fn-id)]
    ;; Same guard the generic BFS enforces (`check-graph-iteration-limit!`)
    ;; — bound the closure size so a runaway / data-corruption graph throws
    ;; a clean `:execution-error/graph-too-large` instead of silently
    ;; bulk-loading an unbounded set into memory. The CTE dedups via UNION
    ;; so a cycle can't spin forever, but a pathologically wide closure can
    ;; still be huge; cap it at `*max-graph-iterations*` reachable fns.
    (when (> (count fn-ids) sp/*max-graph-iterations*)
      (throw (ex-info "Execution graph resolution exceeded maximum iterations"
                      {:type :execution-error/graph-too-large
                       :fn-id fn-id
                       :max-iterations sp/*max-graph-iterations*
                       :iteration-count (count fn-ids)})))
    (if (empty? fn-ids)
      ;; Defensive — the CTE always emits at least the seed; an
      ;; empty result implies the seed row vanished between the
      ;; existence check above and the CTE run. Fall through to the
      ;; generic resolver so the user sees the same not-found error
      ;; shape rather than an empty graph.
      (generic/resolve-execution-graph storage fn-id)
      (let [fns          (sp/query-entities storage :fn        {:id fn-ids})
            fn-slots     (sp/query-entities storage :fn-slot   {:fn-id fn-ids})
            inputs (sp/query-entities storage :input-binding {:fn-id fn-ids})
            ;; Slot rows the closure can REACH = those named by the
            ;; loaded fn-slots' :slot-id. Every downstream consumer
            ;; (lookups/build-lookups, executor/composition) looks
            ;; slots up only via `(get slot-map (:slot-id fs))` —
            ;; nothing reaches a slot outside the fn-slot junction
            ;; set, so the narrower query is sufficient. Pre-fix this
            ;; loaded EVERY slot on every recursive-CTE resolve.
            slot-ids     (into #{} (keep :slot-id) fn-slots)
            slots        (if (seq slot-ids)
                           (sp/query-entities storage :slot {:id (vec slot-ids)})
                           [])
            fns-map      (into {} (map (juxt :id identity)) fns)]
        (graph/->execution-graph
          {:fns fns-map
           :slots slots
           :fn-slots fn-slots
           :input-bindings inputs})))))
