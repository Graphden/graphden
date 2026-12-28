(ns graphden.crud.fn-execution.lookup
  "Read-only helpers for the /api/execute pipeline — resolve fn-id /
   fn-version-id and graph content from the request."
  (:require
    [graphden.crud.fn-execution.free-arg-cache :as fac]
    [graphden.crud.request :as request]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as res]))


(defn resolve-fn-version-id
  "Find the current `:fn-version-id` for logical `fn-id` on the active
   branch. Walks the branch chain (+ branch-merge records) via the
   versioned-storage resolver, so a fn inherited from a parent
   branch without an own override on the current branch correctly
   resolves to the parent's version. Returns nil when the fn has no
   version row visible on this branch (shouldn't happen for any
   loaded fn — every create goes through the versioned-storage
   decorator).

   Pre-fix this filtered by `:branch-id` direct-match only, so
   inherited-from-main fns on branch X returned nil — every
   fn-execution write on a non-creator branch then had a nil
   version-id, breaking history filtering."
  [ctx fn-id]
  (let [storage (request/require-storage ctx)]
    (when (vs/versioned-storage? storage)
      (let [base (vs/unwrap storage)
            branch-id (vs/current-branch-id storage)]
        ;; Chain cache is now process-wide (`global-chain-cache`);
        ;; no per-call binding needed.
        (:id (res/resolve-version base :fn fn-id branch-id))))))


(defn resolve-fn-version-ids
  "Batch `resolve-fn-version-id`: `{fn-id → current fn-version-id}` for
   the `fn-ids` visible on the active branch, from ONE merge-aware version
   load (the per-fn form costs a handful of queries per id). Fns with no
   live version here are absent; `{}` on a non-versioned storage."
  [ctx fn-ids]
  (let [storage (request/require-storage ctx)]
    (if (and (seq fn-ids) (vs/versioned-storage? storage))
      (res/resolve-version-ids (vs/unwrap storage) :fn (vec (distinct fn-ids))
                               (vs/current-branch-id storage))
      {})))


(defn query-fn-by-name
  "Storage schemas vary on whether `fn.name` is stored as text or as
   an enum (the package-loader codec roundtrip is sometimes one,
   sometimes the other). Try both shapes; swallow the
   validation-error/type-mismatch from the side that doesn't fit.
   Qualified `namespace/name` (including root `/name` and materialized
   namespaces) pins the namespace and never falls back to another owner.

   `swallow-all?` — when true, swallow ANY ExceptionInfo (used by
   seeder paths that just want to try a name and skip on any
   failure). Defaults to swallowing only `:validation-error/type-
   mismatch` — re-raise other errors so genuine storage failures
   don't get silently dropped."
  ([storage fn-name] (query-fn-by-name storage fn-name false))
  ([storage fn-name swallow-all?]
   (try
     (let [ref (keyword fn-name)
           nsp (some-> ref namespace)
           ns-id (when (seq nsp)
                   (some (fn [[id path]] (when (= nsp path) id))
                         (ns-path/path-map (sp/query-entities storage :ns {}))))]
       (letfn [(try-one
                 [v]
                 (try (first (sp/query-entities storage :fn
                                                (cond-> {:name v}
                                                  (some? nsp) (assoc :namespace-id ns-id))))
                      (catch clojure.lang.ExceptionInfo e
                        (when-not (= :validation-error/type-mismatch (:type (ex-data e)))
                          (throw e))
                        nil)))]
         (when (or (nil? nsp) (empty? nsp) ns-id)
           (let [bare (if (some? nsp) (name ref) fn-name)]
             (or (try-one bare) (try-one (keyword bare)))))))
     (catch clojure.lang.ExceptionInfo e
       (when-not swallow-all? (throw e))
       nil))))


(defn query-fn-id-by-name
  "Like `query-fn-by-name`, but returns just the fn `:id` (a UUID) or
   nil. Used by seeder / branch-router paths that only need the id."
  ([storage fn-name] (query-fn-id-by-name storage fn-name false))
  ([storage fn-name swallow-all?]
   (some-> (query-fn-by-name storage fn-name swallow-all?) :id)))


(defn resolve-fn-id
  "Translate `{:fn-id … OR :fn-name …}` request shape into a fn-id.
   Returns the UUID or nil."
  [storage parsed]
  (cond
    (:fn-id parsed)   (:fn-id parsed)
    (:fn-name parsed) (some-> (query-fn-by-name storage (:fn-name parsed)) :id)
    :else nil))


(defn resolve-fn
  "Like `resolve-fn-id` but returns the full :fn row in a single
   storage round-trip. Use this when the caller needs both `:id` AND
   `:name` (or other columns) — saves the extra `read-entity` you'd
   otherwise chain after `resolve-fn-id`. Returns nil if neither
   identifier resolves."
  [storage parsed]
  (cond
    (:fn-id parsed)   (sp/read-entity storage :fn (:fn-id parsed))
    (:fn-name parsed) (query-fn-by-name storage (:fn-name parsed))
    :else nil))


(def ^:private volatile-row-keys
  "What a resolved row may carry that is not WHAT RUNS: bookkeeping
   that says when / where it was written (so the same content on two
   branches — a merge copies version rows — hashes the same), and
   documentation (`:description` on a fn, slot or binding) — an edit to
   prose must not split a fn's run history into two anchors."
  [:created-at :updated-at :deleted-at :deleted? :org-id :description])


(defn graph-hash
  "SHA-256 over the RESOLVED execution graph of `fn-id` on the ctx's
   branch — every fn, slot, fn-slot, structured input the run can
   reach, as the branch sees them now. Two runs with the same hash ran
   the same code; a binding edit anywhere below the root changes it
   (the root's `:fn-version-id` alone does not). Pure function of the
   graph state — content only, no version ids, no timestamps."
  [ctx fn-id]
  (let [storage (request/require-storage ctx)
        g (sp/resolve-execution-graph storage fn-id)
        rows (concat (vals (:fns g)) (:slots g) (:fn-slots g)
                     (:input-bindings g))
        canon (->> rows
                   (map #(into (sorted-map) (apply dissoc % volatile-row-keys)))
                   (sort-by (comp str :id))
                   pr-str)]
    (ids/digest-hex "SHA-256" canon)))


(defn graph-hash-cached
  "Memoize the content hash until the next graph mutation so
   the resolve is paid once per (branch, fn) per graph epoch, not once
   per run."
  [ctx fn-id]
  (let [storage (request/require-storage ctx)
        base (if (vs/versioned-storage? storage) (vs/unwrap storage) storage)
        branch-id (when (vs/versioned-storage? storage)
                    (vs/current-branch-id storage))
        k [::graph-hash (System/identityHashCode base) branch-id fn-id]]
    (fac/get-or-compute k (fn [] (graph-hash ctx fn-id)))))
