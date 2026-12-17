(ns graphden.storage.remote.core
  "RemoteStorage — a READ-ONLY, in-memory storage leaf for an external / BYO
   executor (docs/SCALING.md § external executor).

   A customer runs the executor on their OWN hardware, but the graph lives in
   the platform's Postgres. This storage bootstraps the whole graph over HTTP
   (`GET /api/export/graph-rows`, authenticated as the org → org + public
   rows) into memory, and answers the executor's compile + execute reads from
   there — NO Postgres connection, NO per-read network round-trip on the hot
   path (matching the `compiled-registry` model where every pod holds its
   whole shard).

   Read surface (what the executor actually calls): `query-entities` (with
   `{}` / `{:name v}` / `{:id [ids]}` / `{:fn-id [ids]}` shapes), `read-entity`,
   `read-entities`. Writes THROW — this is a serve-the-graph executor, not an
   authoring one. The FaaS app path (`app_router` → `cr/execute`) is read-only
   and works; the `/api/execute` persistence path (`:fn-execution` rows) is a
   hosted-editor concern and is NOT supported here (see SCALING.md).

   Freshness: `refresh!` re-fetches the bundle; the SSE invalidation source
   (docs/SCALING.md § SSE) calls it when the hub signals a graph change.

   Branch: a RemoteStorage is pinned to ONE branch (nil ⇒ main), sent as the
   `X-Graphden-Branch` header on every fetch — so a BYO executor can serve
   prod or dev. Multiple branches on one BYO executor = multiple RemoteStorages
   (out of scope for the single-org serve case)."
  (:require
    [clojure.edn :as edn]
    [clojure.tools.logging :as log]
    [graphden.packages.records.wire :as wire]
    [graphden.storage.bounded-query :as bounded]
    [graphden.storage.protocol.core :as sp]
    [org.httpkit.client :as http]))


;; =============================================================================
;; Bundle fetch — GET /api/export/graph-rows
;; =============================================================================

(def ^:private org-selector-cookie
  "The hub's org-SELECTOR cookie (docs/ACCOUNTS.md — `POST /api/switch-org`
   sets it for a browser). A BYO token belongs to an ACCOUNT, and an account
   is a member of several orgs (every account has its personal org), so
   without a selector the hub resolves the request to the account's
   sorted-first membership — not necessarily the org this executor serves.
   Selection only: the hub validates it against the memberships."
  "gd_org")


(defn hub-headers
  "Request headers for a hub call as `org` (nil ⇒ no selector — the hub
   picks): the bearer, plus the org-selector cookie."
  [token org]
  (cond-> {"Authorization" (str "Bearer " token)}
    (seq (str org)) (assoc "Cookie" (str org-selector-cookie "=" org))))


(def ^:private bundle-key->entity
  "The export bundle's plural keys → entity-name keywords used in queries."
  {:fns :fn
   :slots :slot
   :fn-slots :fn-slot
   :bindings :binding
   :list-items :binding-list-item
   :input-bindings :input-binding})


(defn fetch-graph-rows
  "GET the raw graph bundle from `hub-url` (authenticated with `token`)
   and return it keyed by ENTITY NAME: `{:fn [...] :slot [...] :fn-slot [...]
   :binding [...] :binding-list-item [...] :input-binding [...]}`. Throws on a transport error or
   non-200. `edn/read-string` (not `read`) parses the body — safe, no eval;
   `#uuid` / `#inst` are native edn tags, `#graphden/ref` decodes via
   `records.wire`.

   `branch` (nil ⇒ the org's main branch) pins the bootstrap to one branch via
   the same `X-Graphden-Branch` header the editor uses — so a BYO executor can
   serve prod or dev, not only main. `org` selects which of the token
   account's orgs the bundle is for (`hub-headers`)."
  ([hub-url token] (fetch-graph-rows hub-url token nil nil))
  ([hub-url token branch] (fetch-graph-rows hub-url token branch nil))
  ([hub-url token branch org]
   (let [url (str hub-url "/api/export/graph-rows")
         headers (cond-> (hub-headers token org)
                   branch (assoc "X-Graphden-Branch" branch))
         resp @(http/get url {:headers headers :timeout 30000 :as :text})]
     (when-let [err (:error resp)]
       (throw (ex-info (str "RemoteStorage bootstrap GET failed: " (Throwable/.getMessage err))
                       {:type :remote-storage/fetch-failed :url url})))
     (when (not= 200 (:status resp))
       (throw (ex-info (str "RemoteStorage bootstrap GET returned " (:status resp))
                       {:type :remote-storage/fetch-failed :url url :status (:status resp)})))
     (let [bundle (edn/read-string {:readers wire/wire-readers} (:body resp))]
       (reduce-kv (fn [m bkey entity] (assoc m entity (vec (get bundle bkey))))
                  {}
                  bundle-key->entity)))))


;; =============================================================================
;; In-memory query matching
;; =============================================================================

(def ^:private indexed-fields
  #{:id :fn-id :binding-id :slot-id :namespace-id :name})


(defn- field-index
  [rows field]
  (reduce-kv (fn [index position row]
               (update index (get row field) (fnil conj []) position))
             {} rows))


(defn- indexed-snapshot
  "Attach bounded, lazy indexes to this immutable bundle, retaining its shape.
   Table identities detect callers replacing rows while inheriting old metadata."
  [rows]
  (let [indexes (::indexes (meta rows))]
    (if (and indexes (= (count rows) (count indexes))
             (every? (fn [[entity table]] (identical? table (:source (get indexes entity)))) rows))
      rows
      (with-meta (or rows {})
        (assoc (meta rows) ::indexes
               (into {}
                     (map (fn [[entity table]]
                            (let [ordered (vec table)]
                              [entity {:source table :ordered ordered
                                       :fields (into {} (map (fn [field]
                                                               [field (delay (field-index ordered field))]))
                                                     indexed-fields)}])))
                     rows))))))


(defn- snapshot-rows
  "Read one generation. Also support the public constructor and direct rows resets."
  [rows]
  (loop []
    (let [current @rows
          indexed (indexed-snapshot current)]
      (if (or (identical? current indexed) (compare-and-set! rows current indexed))
        indexed
        (recur)))))


(defn- compile-where
  [where]
  (mapv (fn [[k v]] [k (if (vector? v) (set v) v)]) where))


(defn- matches?
  "Match a row against a query whose vector membership values were compiled
   to sets once before scanning rows."
  [where row]
  (every? (fn [[k v]]
            (if (set? v)
              (contains? v (get row k))
              (= v (get row k))))
          where))


(defn- candidate-rows
  [rows entity compiled]
  (let [{:keys [ordered fields]} (get (::indexes (meta rows)) entity)
        choices (keep (fn [[field value]]
                        (when-let [index (get fields field)]
                          (let [index @index
                                buckets (if (set? value)
                                          (keep index value)
                                          [(get index value [])])]
                            {:size (reduce + 0 (map count buckets)) :buckets buckets})))
                      compiled)]
    (if (seq choices)
      (let [{:keys [buckets]} (apply min-key :size choices)
            ;; Each row has one field value, so distinct membership buckets
            ;; are disjoint. Positions preserve duplicates and bundle order.
            positions (if (= 1 (count buckets)) (first buckets) (sort (mapcat identity buckets)))]
        (map #(nth ordered %) positions))
      (get rows entity))))


(defn- matching-rows
  [rows entity compiled]
  (filter #(matches? compiled %) (candidate-rows rows entity compiled)))


(defn- query-rows
  [rows entity where]
  (vec (matching-rows rows entity (compile-where where))))


(defn- identity-candidates
  [rows entity where max-candidates]
  (let [compiled (compile-where (bounded/candidate-where entity where max-candidates))
        candidates (into [] (comp (filter #(matches? compiled %)) (take (inc max-candidates)))
                         (candidate-rows rows entity compiled))]
    (bounded/check-candidate-count! candidates max-candidates)
    (with-meta (mapv #(select-keys % [:id :org-id]) candidates)
      {::sp/candidate-count (count candidates)})))


(defn- read-only!
  [op]
  (throw (ex-info (str "RemoteStorage is read-only — " op " is not supported. "
                       "A BYO executor serves the graph; authoring stays on the hub.")
                  {:type :remote-storage/read-only :op op})))


;; =============================================================================
;; The storage leaf
;;
;; `rows` is an atom of `{entity-name → [row …]}` so `refresh!` can swap in a
;; fresh bundle without rebuilding the record. Reads deref it per call.
;; =============================================================================

(defrecord RemoteStorage
  [rows hub-url token branch]

  sp/StorageCRUD

  (create-entity [_ _ _] (read-only! "create-entity"))


  (read-entity [_ entity id] (first (query-rows (snapshot-rows rows) entity {:id id})))


  (update-entity [_ _ _ _] (read-only! "update-entity"))


  (delete-entity [_ _ _] (read-only! "delete-entity"))


  (query-entities [_ entity where] (query-rows (snapshot-rows rows) entity where))


  (query-entities
    [this entity where opts]
    ;; RemoteStorage holds only the compile-time graph tables, all
    ;; non-versioned; `:limit` is the only opt the executor uses. Order/offset
    ;; aren't emitted against these tables, so limit-after-filter is exact.
    (let [res (sp/query-entities this entity where)]
      (if-let [lim (:limit opts)] (vec (take lim res)) res)))


  (query-latest-per-group
    [_ entity where group-cols]
    ;; In-memory grouping (the protocol says the contract is the result, not
    ;; the mechanism). Latest per group-cols tuple by :created-at. `:created-at`
    ;; is a `#inst` (java.util.Date), so compare by `inst-ms` — `max-key` over
    ;; a raw Date-vs-0 mix would throw ClassCastException.
    (->> (query-rows (snapshot-rows rows) entity where)
         (group-by (apply juxt group-cols))
         (vals)
         (mapv (fn [group]
                 (apply max-key #(if-let [c (:created-at %)] (inst-ms c) 0) group)))))


  sp/StorageBoundedQuery

  (query-identity-candidates
    [_ entity where version-source max-candidates]
    ;; The bundle is already resolved for one branch. It cannot answer a
    ;; version-history candidate scan or silently fall back to the hub.
    (when version-source
      (throw (ex-info "Snapshot has no version-history candidate source"
                      {:type :storage-error/bounded-query-unsupported :entity-name entity})))
    (identity-candidates (snapshot-rows rows) entity where max-candidates))


  (query-bounded-entities
    [_ entity where max-candidates]
    (let [snapshot (snapshot-rows rows)
          candidates (identity-candidates snapshot entity where max-candidates)
          ids (set (map :id candidates))
          ;; Candidate budget and resolved rows must come from the SAME refresh
          ;; generation; organization predicates remain after candidate counting.
          compiled (compile-where where)]
      (with-meta (filterv #(matches? compiled %) (candidate-rows snapshot entity [[:id ids]]))
        (meta candidates))))


  sp/StorageBatchCRUD

  (create-entities [_ _ _] (read-only! "create-entities"))


  ;; Contract (matches postgres crud/read-entities): return `{id → record}`
  ;; for found rows, `{}` for none. Callers deref via `(vals …)` — a bare
  ;; vector here would blow up `vals` in `executor.context`.
  (read-entities
    [_ entity ids]
    (into {} (map (juxt :id identity)) (query-rows (snapshot-rows rows) entity {:id (vec ids)})))


  (update-entities [_ _ _] (read-only! "update-entities"))


  (upsert-entities [_ _ _] (read-only! "upsert-entities"))


  (delete-entities [_ _ _] (read-only! "delete-entities"))


  (query-ref-many-owners [_ _ _ _] (read-only! "query-ref-many-owners"))


  sp/ExecutionGraph

  ;; Declared to satisfy `executor.context/validate-context-options!`
  ;; (`satisfies? ExecutionGraph`). The compiled-registry path never calls it
  ;; — it reads the tables via `query-entities` and does the BFS in-process.
  (resolve-execution-graph
    [_ _]
    (throw (ex-info "RemoteStorage does not resolve-execution-graph — the compiled executor reads the tables directly"
                    {:type :remote-storage/unsupported}))))


;; =============================================================================
;; Redacted printing (B4)
;;
;; The `token` field is a bearer credential. The default record printer dumps
;; every field, so a bare `(println storage)` / REPL inspection / structured
;; log line that includes a RemoteStorage would leak the token verbatim. Print
;; it redacted, and summarise the `rows` atom (it otherwise dumps the whole
;; in-memory graph bundle).
;; =============================================================================

(defn- print-remote-storage
  [^RemoteStorage rs ^java.io.Writer w]
  (java.io.Writer/.write w (str "#RemoteStorage"
                                {:hub-url (:hub-url rs)
                                 :branch (:branch rs)
                                 :token (when (:token rs) "[REDACTED]")
                                 :rows :<graph-atom>})))


(defmethod print-method RemoteStorage [rs w] (print-remote-storage rs w))


(defmethod print-dup RemoteStorage [rs w] (print-remote-storage rs w))


;; =============================================================================
;; Construction + refresh
;; =============================================================================

(defn from-bundle
  "Build a RemoteStorage from an already-fetched raw-rows `bundle` (the plural-
   keyed export shape `{:fns … :slots … :fn-slots … :bindings … :list-items … :input-bindings …}`
   OR the entity-keyed shape). No HTTP — used by tests and by
   `create-remote-storage` after the fetch. `hub-url`/`token` are kept so
   `refresh!` can re-fetch (nil ⇒ refresh is a no-op-able snapshot)."
  ([bundle] (from-bundle bundle nil nil nil))
  ([bundle hub-url token] (from-bundle bundle hub-url token nil))
  ([bundle hub-url token branch]
   (let [rows (if (contains? bundle :fns)
                (reduce-kv (fn [m bkey entity] (assoc m entity (vec (get bundle bkey))))
                           {}
                           bundle-key->entity)
                bundle)]
     (->RemoteStorage (atom (indexed-snapshot rows)) hub-url token branch))))


(defn create-remote-storage
  "Bootstrap a RemoteStorage: fetch the whole graph from `hub-url` (org +
   public, authenticated with `token`) into memory. `hub-url` is the platform
   base URL, e.g. \"https://acme.graphden.app\". `branch` (nil ⇒ main) pins it
   to one branch — `refresh!` re-fetches the same branch. `org` (nil ⇒ the
   hub picks) selects which of the token account's orgs it serves, and is
   kept on the storage for `refresh!`."
  ([hub-url token] (create-remote-storage hub-url token nil nil))
  ([hub-url token branch] (create-remote-storage hub-url token branch nil))
  ([hub-url token branch org]
   (let [rows (fetch-graph-rows hub-url token branch org)]
     (log/info "RemoteStorage bootstrapped"
               {:hub hub-url :branch branch :org org
                :counts (into {} (map (fn [[k v]] [k (count v)])) rows)})
     (cond-> (->RemoteStorage (atom (indexed-snapshot rows)) hub-url token branch)
       org (assoc :org org)))))


(defn refresh!
  "Re-fetch the whole graph (same branch) and swap it in. Called by the SSE
   invalidation source when the hub signals a change. Best-effort: on a fetch
   error the previous snapshot is kept and the error logged, so a transient
   blip doesn't blank the executor's graph."
  [{:keys [rows hub-url token branch org]}]
  (try
    (reset! rows (indexed-snapshot (fetch-graph-rows hub-url token branch org)))
    (log/info "RemoteStorage refreshed" {:hub hub-url :branch branch})
    true
    (catch Exception e
      (log/warn e "RemoteStorage refresh failed — keeping the previous snapshot"
                {:hub hub-url})
      false)))
