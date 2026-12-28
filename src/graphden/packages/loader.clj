(ns graphden.packages.loader
  "Package loader for graphden function packages.

   Loads packages from resources/packages/ directory structure:
   - package.edn: Package metadata (name, version, dependencies, modules)
   - module/fns.edn: Function definitions
   - module/impls.clj: Implementation functions (loaded as resources)

   ## Package Structure

   packages/
   ├── core/
   │   ├── package.edn
   │   ├── arithmetic/
   │   │   ├── fns.edn
   │   │   └── impls.clj
   │   └── logic/
   │       ├── fns.edn
   │       └── impls.clj
   └── web/
       ├── package.edn
       └── http/
           ├── fns.edn
           └── impls.clj

   ## Function Types

   1. Base functions: Have :input, :return-type, and implementation in impls.clj
   2. Fn-defs (compositions): Have :parent key, no implementation needed

   ## Usage

   ```clojure
   (require '[graphden.packages.loader :as pkg])

   ;; Load all packages
   (def result (pkg/load-packages [\"core\" \"web\" \"app\"]))

   ;; Get base function definitions for registry
   (:base-fn-defs result)  ; {fn-name -> {:args ... :return-type ... :impl fn}}

   ;; Get fn-defs for composition
   (:fn-defs result)  ; [{:name :foo :parent :bar :bind {...}} ...]
   ```"
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [clojure.tools.reader :as treader]
    [clojure.tools.reader.reader-types :as treader-types]
    [graphden.input.native-declaration :as native]
    [graphden.packages.arithmetic-input :as arithmetic]
    [graphden.packages.implementation :as impl]
    [graphden.packages.loaded :as loaded]
    [graphden.packages.primitive-input :as primitive]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.wire :as wire]
    [graphden.packages.semver :as semver]
    [graphden.packages.structured-layout :as layout]
    [graphden.packages.structured-types :as structured-types]
    [graphden.storage.protocol.core :as sp]))


;; =============================================================================
;; EDN Loading
;; =============================================================================

(defn- parse-edn
  "Parses EDN off an open reader, re-throwing a malformed-EDN failure
   carrying the resource `path` — the raw reader error names neither
   the file nor a line, so a stray brace in one of ~40 package files
   was previously an un-locatable boot crash.

   Split out from `read-resource-edn` so the failure path is testable
   from a string: stubbing `io/resource` to reach it would redefine a
   global every other test's package loading reads through."
  [path rdr]
  (try
    (edn/read {:readers wire/wire-readers} rdr)
    (catch Exception e
      (throw (ex-info (str "Failed to parse EDN in " path ": " (ex-message e))
                      {:type :package-error/edn-parse
                       :path path}
                      e)))))


(defn- read-resource-edn
  "Reads and parses EDN from a classpath resource. `#graphden/ref`
   wire refs (records.wire) decode back to their keywords."
  [path]
  (when-let [resource (io/resource path)]
    (with-open [rdr (java.io.PushbackReader. (io/reader resource))]
      (parse-edn path rdr))))


(defn- parse-edn-with-meta
  "Parses EDN from `source` with line/column metadata attached to every
   collection, re-throwing a malformed-EDN failure with the resource
   `path` — tools.reader tracks a line/col but not the file, so without
   it a bad `fns.edn` is an anonymous boot crash. Same string-testable
   split as `parse-edn`."
  [path source]
  (let [rdr (treader-types/source-logging-push-back-reader source)]
    (binding [treader/*data-readers* wire/wire-readers]
      (try
        (treader/read {:eof nil} rdr)
        (catch Exception e
          (throw (ex-info (str "Failed to parse EDN in " path ": " (ex-message e))
                          {:type :package-error/edn-parse
                           :path path}
                          e)))))))


(defn- read-resource-edn-with-meta
  "Reads EDN from a classpath resource with line/column metadata
   attached to every collection. Used for `fns.edn` so each fn-def
   knows where it was declared — that surfaces in type-error
   messages so users see `file:line` instead of just `:my-fn`.

   Slightly slower than `clojure.edn/read` because tools.reader
   tracks source positions; called only at startup so it's fine.
   `#graphden/ref` wire refs decode via `*data-readers*` — a
   re-imported whole-graph bundle dropped into a package tree reads
   the same as hand-authored EDN."
  [path]
  (when-let [resource (io/resource path)]
    (parse-edn-with-meta path (slurp resource))))


(defn- load-package-meta
  "Loads package.edn metadata for a package."
  [package-name]
  (let [path (str "packages/" package-name "/package.edn")]
    (if-let [pkg-meta (read-resource-edn path)]
      pkg-meta
      (throw (ex-info (str "Package not found: " package-name)
                      {:type :package-error/not-found
                       :package package-name
                       :path path})))))


(defn- attach-source-meta
  "Lift line metadata from each fn-def map onto the map itself as
   plain `:source-file` / `:source-line` keys. tools.reader puts the
   info on the metadata map; we copy it into the value so downstream
   consumers (sync, type-check) can read it without juggling
   metadata. fn-defs without metadata pass through unchanged."
  [fn-defs path]
  (mapv (fn [fd]
          (let [m (meta fd)]
            (cond-> fd
              (and (map? fd) (:line m))
              (assoc :source-file path
                     :source-line (:line m)))))
        fn-defs))


(defn- key-problems
  [record where]
  (for [k (keys record) :when (not (keyword? k))]
    {:where where :key k}))


(defn- fn-def-key-problems
  "Validate declaration keys without descending into opaque values or defaults."
  [definition where]
  (let [fields (:input definition)]
    (concat (key-problems definition where)
            (when (map? fields)
              (concat (key-problems fields (conj where :input))
                      (mapcat (fn [[field spec]]
                                (when (map? spec) (key-problems spec (conj where :input field))))
                              fields))))))


(defn validate-fn-def-keys!
  "Reject malformed declaration and field keys before loading implementations."
  [fn-defs path]
  (doseq [fd fn-defs
          :when (map? fd)
          :let [problems (seq (fn-def-key-problems fd [(:name fd)]))]
          :when problems]
    (throw (ex-info (str "Malformed fn-def " (:name fd) " in " path
                         (when-let [l (:line (meta fd))] (str ":" l))
                         ": non-keyword key(s) "
                         (pr-str (mapv :key problems))
                         " — an unescaped \" in a description ends the string early")
                    {:type :package-error/malformed-fn-def
                     :path path
                     :fn-name (:name fd)
                     :problems (vec problems)}))))


(defn type-row?
  "True iff `fn-def` is a type-row declaration (record / refinement /
   list / map / union / variant / fn-type / marker). Type-rows have no
   impl and live in `:fn-defs` alongside composed defs — the
   records-parser routes them by their role marker. `:fn-type`
   declarations don't actually produce a fn-row (they're pure
   type-aliases) but they still flow through this path so they get
   registered as aliases by system/core's `register-type-aliases!`.

   `:marker` (`{:name :pii :marker {:hide-result? true}}`) is a
   marker-type declaration — the records-parser stores it as a
   `[:marker-def flags]` fn-row and `sync/register-type-aliases!`
   registers the marker from `:fn-defs`. WITHOUT it here, a marker-def
   has no role marker AND no `:parent`, so `base-fn?` classified it as
   a base-fn, `process-module` then dropped it (\"No impl found\"), and
   the marker was silently never registered."
  [fn-def]
  (boolean (or (:type fn-def) (:refine fn-def) (:list fn-def)
               (:map fn-def) (:tuple fn-def) (:union fn-def)
               (:variant fn-def) (:fn-type fn-def) (:marker fn-def))))


(defn- validate-source-format!
  [source path]
  (when-not (= 2 (:input-format source))
    (throw (ex-info "Package declarations require input format 2"
                    {:type :package-error/input-format :code :unsupported-input-format :path path})))
  (when (some #(contains? % :args) (concat (:fns source) (:private-fns source)))
    (throw (ex-info "Unexpected argument declarations in structured module"
                    {:type :package-error/input-format :code :unsupported-input-format :path path}))))


(defn- load-module-fns
  "Loads fns.edn for a module. Expected shape:

     {:namespace \"core.arithmetic\"
      :description \"Arithmetic primitives — add/sub/mul/div/mod\"
      :fns [{:name :add :input {...}} ...]}

   Returns {:ns-path string :ns-description string-or-nil :fns [fn-defs]}.

   Every fn-def carries `:source-file` (the resource path) and
   `:source-line` (where the fn-def's opening `{` sat in the EDN).
   Type-check errors and other diagnostics include those so users see
   `file:line` instead of just `:my-fn`."
  [package-name module-name]
  (let [path (str "packages/" package-name "/" module-name "/fns.edn")]
    (if-let [raw (read-resource-edn-with-meta path)]
      (do
        (validate-source-format! raw path)
        (when-not (or (native/module? raw)
                      (and (string? (:namespace raw)) (vector? (:fns raw)) (nil? (:private-fns raw))
                           (every? type-row? (:fns raw))))
          (throw (ex-info "Package compositions require a linked release"
                          {:type :package-error/input-format :code :unsupported-input-format :path path})))
        {:ns-path (:namespace raw)
         :ns-description (:description raw)
         :fns (do (validate-fn-def-keys! (:fns raw) path)
                  (attach-source-meta (vec (:fns raw)) path))})
      (throw (ex-info (str "Module fns not found: " package-name "/" module-name)
                      {:type :package-error/module-not-found
                       :package package-name
                       :module module-name
                       :path path})))))


;; =============================================================================
;; Implementation Loading
;; =============================================================================

(defn- reuse-loaded-impls?
  "COVERAGE MODE — `-Dgraphden.impls.reuse-loaded=true` (the `:coverage`
   deps alias, set by `bb coverage`). An impls.clj is normally `eval`ed
   from the resource, which means cloverage never sees it: the package
   layer (every `defbase` body) reported 0 % for as long as coverage
   existed. Under the flag, an impls namespace that is ALREADY loaded —
   cloverage instruments and loads it up front from the
   `target/coverage-src` symlink tree (`scripts/coverage_src.clj`) — is
   reused instead of re-evaluated, so the instrumented vars stay in
   place and the executor's calls count. Off (the default) nothing
   changes: prod and `bb test` still eval from the resource."
  []
  (= "true" (System/getProperty "graphden.impls.reuse-loaded")))


(defn- load-impls-via-eval
  [package-name module-name]
  (when-let [resource (io/resource (str "packages/" package-name "/" module-name "/impls.clj"))]
    (impl/evaluate (slurp resource) (reuse-loaded-impls?))))


(defn- load-module-impls
  "Loads impls from a module. Returns nil if no impls.clj exists."
  [package-name module-name]
  (load-impls-via-eval package-name module-name))


;; =============================================================================
;; Argument Normalization
;; =============================================================================

(defn- normalize-arg-spec
  "Normalizes an argument spec to the full form.

   Handles:
   - :type -> {:type :type :required true}
   - {:type :type :required false} -> as-is
   - {:type :type} -> {:type :type :required true}"
  [arg-spec]
  (if (keyword? arg-spec)
    {:type arg-spec :required true}
    (merge {:required true} arg-spec)))


(defn- normalize-args
  "Normalizes the :args map to expanded form."
  [args]
  (when args
    (into {}
          (map (fn [[k v]] [k (normalize-arg-spec v)]))
          args)))


;; =============================================================================
;; Function Definition Processing
;; =============================================================================

(defn- base-fn?
  "Returns true if this is a base function — no role markers and no
   parent. Type-rows (`:type` / `:refine` / `:list` / `:union` /
   `:variant`) and composed defs (`:parent` / `:parents`) flow through
   `:fn-defs` instead."
  [fn-def]
  (and (not (contains? fn-def :parent))
       (not (contains? fn-def :parents))
       (not (type-row? fn-def))))


(defn- impl-entry->parts
  "An `impls`-map VALUE is either a bare impl fn (the common short
   form, no type-rule) or a map `{:impl … :return-type-rule …
   :slot-types-rule … :nav-types-rule …}` when the base-fn declares
   per-base-fn type-rules at the base-fn's registration site.
   Normalises both to a map with at least `:impl` (nil-safe — caller
   handles the missing-impl case)."
  [impl-entry]
  (if (map? impl-entry)
    impl-entry
    {:impl impl-entry}))


(defn- native-capabilities
  "Only implementation metadata can opt into executor and compiler behavior."
  [{:keys [share-read? once-per-input? eager-callbacks constructor-kind lookup-mode map-key-arg
           map-merge-arg lazy-list-mode forwards-arg control-op collection-op nil-fallback? boot-access
           request-body-reader? decodes-type? materialized-result?]}]
  (cond-> {}
    ;; Only native implementations can opt into sharing a read across
    ;; identical uses in the same invocation. The :db effect covers writes too.
    (true? share-read?) (assoc :share-read? true)
    (seq eager-callbacks) (assoc :eager-callbacks eager-callbacks)
    (#{:lists :reference :ring-handler :ring-middleware} constructor-kind) (assoc :constructor-kind constructor-kind)
    (#{:key :path} lookup-mode) (assoc :lookup-mode lookup-mode)
    (simple-keyword? map-key-arg) (assoc :map-key-arg map-key-arg)
    (#{:pairs :sequence} lazy-list-mode) (assoc :lazy-list-mode lazy-list-mode)
    (simple-keyword? map-merge-arg) (assoc :map-merge-arg map-merge-arg)
    (simple-keyword? forwards-arg) (assoc :forwards-arg forwards-arg)
    (true? once-per-input?) (assoc :once-per-input? true)
    (some? control-op) (assoc :control-op control-op)
    (some? collection-op) (assoc :collection-op collection-op)
    (true? nil-fallback?) (assoc :nil-fallback? true)
    (#{:listener :settings} boot-access) (assoc :boot-access boot-access)
    (true? request-body-reader?) (assoc :request-body-reader? true)
    (true? decodes-type?) (assoc :decodes-type? true)
    materialized-result?  (assoc :materialized-result? true)))


(defn- fn-def->base-fn-def
  "Converts a fns.edn entry + impl entry to registry format.

   Input:  {:name :add :input {:nums :jsonb} :return-type :numeric}
   Impl:   (defbase add [nums] (apply + nums))
   Output: {:args {:nums {:type :jsonb :required true}}
            :return-type :numeric
            :impl <fn>}

   The `impl-entry` is either a bare impl fn or a map
   `{:impl … :return-type-rule … :slot-types-rule … :nav-types-rule …}`
   — the optional `*-rule` fns are the base-fn-specific type-rules
   declared at the base-fn's own registration site. They flow into the
   base-fn-def map and `record-rich-types!` threads them into the
   rich-types-registry so the type-checker can look them up by base-fn
   identity (no name-dispatch).

   All registered impls are 2-arity `(fn [args ctx] …)` (produced by
   `defbase`). The executor always calls them with both args, so the
   loader simply hands impl-fn through."
  [fn-def impl-entry]
  (let [{:keys [impl return-type-rule slot-types-rule nav-types-rule local-type-rules local-type-rule-aliases
                taint-propagate? lazy-seq-args compile-time-value?] :as parts}
        (impl-entry->parts impl-entry)]
    (cond-> (assoc (native-capabilities parts) :args (normalize-args (native/abi-fields fn-def))
                   :return-type (:return-type fn-def)
                   :impl impl)
      (:description fn-def) (assoc :description (:description fn-def))
      ;; Forward `:effects` (set of category tags). Every effectful
      ;; base-fn names its specific category
      ;; (`:db` / `:env` / `:io` / `:network` / `:time` / `:random` /
      ;; `:process` / `:raw-sql`). `:process` = spawns supervised
      ;; background work (service-eligibility marker); `:raw-sql` = raw
      ;; SQL escape hatch, blocked for cloud/tenant graphs.
      (:effects fn-def)     (assoc :effects (set (:effects fn-def)))
      ;; Per-base-fn type-rules — only present when the impls.clj
      ;; declared them on the entry map.
      return-type-rule      (assoc :return-type-rule return-type-rule)
      slot-types-rule       (assoc :slot-types-rule slot-types-rule)
      nav-types-rule        (assoc :nav-types-rule nav-types-rule)
      (seq local-type-rules) (assoc :local-type-rules local-type-rules)
      (and (seq local-type-rules) (seq local-type-rule-aliases))
      (assoc :local-type-rule-aliases local-type-rule-aliases)
      ;; `:taint-propagate?` — marker-taint (`:secret` &c.) flows from
      ;; any tainted input into the return. Applied CENTRALLY by the
      ;; checker on top of the structural rule/signature result —
      ;; replaces the per-site `types/wrap-with-taint` wrapping.
      taint-propagate?      (assoc :taint-propagate? true)
      ;; `:lazy-seq-args` — seq slots whose ITEMS arrive as delays
      ;; (consumer steps past unforced items, see :cond).
      lazy-seq-args         (assoc :lazy-seq-args lazy-seq-args)
      ;; `:compile-time-value?` — evaluate this base-fn ONCE at compile
      ;; time and bake `(constantly result)` into the closure (see
      ;; compile_eager). Used by `:cell` for a registry-persistent atom.
      compile-time-value?   (assoc :compile-time-value? true)
      ;; `:tags` — declarative capability / shape markers; consumed by
      ;; policy callers (e.g. admin-only-vault gate) via
      ;; `registry/fn-ids-with-tag`. See `record-rich-types!`.
      (seq (:tags fn-def))  (assoc :tags (set (:tags fn-def)))
      ;; `:branch-local?` — identity-level monotonic flag. Pass
      ;; through so `records-parser/attach-fn-meta` can stamp it onto
      ;; the fn-row; the merge-resolution filter in
      ;; `versioning.storage.resolution` reads it directly.
      ;; Without this, the seed `:branch-local? true` on base-fns
      ;; (`:http-server`, `:secret-leaf`, `:schedule`, `:env`) is
      ;; silently stripped here and downstream sync writes nil.
      (contains? fn-def :branch-local?)
      (assoc :branch-local? (boolean (:branch-local? fn-def))))))


;; Type-rows are first-class fn-rows declared in `fns.edn` alongside
;; fn-defs:
;;
;;   {:name :ring-response-shape
;;    :type {:status :http-status :headers :jsonb :body :text}}
;;
;;   {:name :positive-int
;;    :refine {:base :int :constraint [:> 0]}}
;;
;;   {:name :int-list
;;    :list :int}
;;
;; Parsing flows through `type-row?` here and the records-parser in
;; `graphden.packages.records`.


(defn- process-module
  "Processes a single module, returning base-fn-defs and fn-defs.
   Each fn-def and base-fn-def receives a :namespace key from the
   module's fns.edn declaration (nil if no namespace declared).

   Type-rows (`:type` / `:refine` / `:list` / `:union` / `:variant`)
   ride along in the `fn-defs` slot — `composition/sync-fns-to-storage!`
   routes them to slot / fn-slot / binding rows by role marker."
  [package-name module-name module-source]
  (let [{ns-path :ns-path ns-description :ns-description fns :fns}
        module-source
        registration (some-> (:in-place module-source) arithmetic/register-module)
        impls (if registration (:impls registration) (load-module-impls package-name module-name))

        ;; Separate base functions from fn-defs
        {base-fns true fn-defs false} (group-by base-fn? fns)

        ;; Convert base functions to registry format. The `impls`-map
        ;; value is either a bare impl fn or a `{:impl … :*-rule …}`
        ;; map; `fn-def->base-fn-def` normalises both. The "no impl"
        ;; check inspects the normalised `:impl` so a rule-only entry
        ;; (missing `:impl`) is still rejected.
        base-fn-defs (into {}
                           (filter some?)
                           (for [fn-def base-fns
                                 :let [fn-name (:name fn-def)
                                       impl-entry (get impls fn-name)
                                       base-def (when impl-entry
                                                  (fn-def->base-fn-def fn-def impl-entry))]]
                             (if (:impl base-def)
                               [fn-name (cond-> (assoc base-def :namespace ns-path)
                                          (:primitive module-source) (vary-meta assoc ::primitive/source (:primitive module-source))
                                          registration ((:attest registration) fn-name))]
                               (if (or registration (:primitive module-source))
                                 (throw (ex-info "Package primitive implementation missing" {:type :package-error/primitive-admission}))
                                 (do
                                   (log/warn "No impl found for base fn:" fn-name
                                             "in" package-name "/" module-name)
                                   nil)))))

        ;; Attach namespace to fn-defs
        fn-defs-with-ns (mapv #(if ns-path
                                 (assoc % :namespace ns-path)
                                 %)
                              fn-defs)]

    {:base-fn-defs base-fn-defs
     :fn-defs fn-defs-with-ns
     ;; UNCOLLAPSED `[namespace name]` pairs for every base-fn DECLARED
     ;; in this module — including duplicates. `:base-fn-defs` is a map
     ;; keyed by bare name, so it silently drops a name declared twice;
     ;; the collision guard (`sync/validate-no-name-collisions!`) needs
     ;; the pre-collapse list to see a base-fn name reused across
     ;; namespaces (which would clobber the name-keyed impls registry).
     :base-fn-pairs (mapv (fn [b] [ns-path (:name b)]) base-fns)
     :ns-descriptions (if (and ns-path ns-description)
                        {ns-path ns-description}
                        {})}))


;; =============================================================================
;; Package Loading
;; =============================================================================

(defn- snapshot-package-source
  "Read and validate every module before any implementation is evaluated.
   The snapshot is local to one load call and is also the source consumed by
   processing, so a later resource change cannot bypass this format check."
  [package-name pkg-meta admissions]
  {:package-name package-name
   :meta pkg-meta
   :modules (mapv (fn [module-name]
                    [module-name (if-let [admission (get admissions [package-name module-name])]
                                   (if (contains? admission :in-place-abi)
                                     (arithmetic/read-module package-name module-name admission)
                                     (primitive/read-module package-name module-name admission))
                                   (load-module-fns package-name module-name))])
                  (:modules pkg-meta))})


(defn- load-single-package
  "Loads a single package and returns its functions.

   The package's top-level namespace (the bare package name, e.g. `core`)
   inherits its description from `package.edn`'s `:description`. Module
   namespaces (`core.arithmetic`, …) get theirs from each module's
   `fns.edn` `:description`."
  [{:keys [package-name modules] pkg-meta :meta}]
  (log/info "Loading package:" package-name)
  (let [seed-ns-descriptions (cond-> {}
                               (:description pkg-meta)
                               (assoc package-name (:description pkg-meta)))]

    (reduce
      (fn [acc [module-name module-source]]
        (let [{:keys [base-fn-defs fn-defs base-fn-pairs ns-descriptions]}
              (process-module package-name module-name module-source)]
          (-> acc
              (update :base-fn-defs merge base-fn-defs)
              (update :fn-defs into fn-defs)
              (update :base-fn-pairs into base-fn-pairs)
              (update :ns-descriptions merge ns-descriptions))))
      {:base-fn-defs {}
       :fn-defs []
       :base-fn-pairs []
       :ns-descriptions seed-ns-descriptions
       :meta pkg-meta}
      modules)))


(defn- normalize-deps
  "Normalise `package.edn` `:dependencies` into a seq of
   `{:name \"core\" :constraint \">=1.5.0\"|nil}`.

   Accepted shapes:
   - bare name list      `[\"core\" \"web\"]`         → no constraints
   - map name→constraint `{\"core\" \">=1.5.0\"}`     → constraints (canonical)
   - mixed list entry    `[\"core\" [\"web\" \">=2.0\"]]` → per-entry pair ok

   A flat two-string vector `[\"a\" \"b\"]` is TWO bare names, never a
   name+constraint pair — constraints must use the map form (or a nested
   `[name constraint]` vector) to stay unambiguous."
  [deps]
  (cond
    (nil? deps) []
    (map? deps) (mapv (fn [[n c]] {:name (name n) :constraint c}) deps)
    (sequential? deps)
    (mapv (fn [d]
            (cond
              (string? d)     {:name d :constraint nil}
              (keyword? d)    {:name (name d) :constraint nil}
              (sequential? d) {:name (name (first d)) :constraint (second d)}
              :else (throw (ex-info "Bad :dependencies entry"
                                    {:type :packages/bad-dependencies :entry d}))))
          deps)
    :else (throw (ex-info "Bad :dependencies"
                          {:type :packages/bad-dependencies :dependencies deps}))))


(defn- validate-dep-constraints!
  "Given `{package-name -> package.edn-meta}` for every loaded package,
   throw `:packages/version-conflict` if a declared version constraint is
   not satisfied by the version PRESENT on the classpath. Constraint-free
   deps (bare names) are skipped. Pure over its argument so it is
   unit-testable without classpath fixtures."
  [metas]
  (doseq [[pkg pkg-meta] metas
          dep (normalize-deps (:dependencies pkg-meta))
          :when (:constraint dep)
          :let [present (get-in metas [(:name dep) :version])]]
    (when-not (semver/satisfies-constraint? present (:constraint dep))
      (throw (ex-info (format "Package %s requires %s %s, but version %s is present"
                              pkg (:name dep) (:constraint dep) (or present "?"))
                      {:type :packages/version-conflict
                       :package pkg
                       :dependency (:name dep)
                       :required (:constraint dep)
                       :present present})))))


(defn- resolve-package-set
  "Resolve the closure and retain its metadata for this load call."
  [package-names]
  (let [metas (atom {})
        load-meta! (fn [pkg]
                     (or (@metas pkg)
                         (let [m (load-package-meta pkg)]
                           (swap! metas assoc pkg m)
                           m)))
        sorted (atom [])
        visited (atom #{})
        visit (fn visit
                [pkg]
                (when-not (@visited pkg)
                  (swap! visited conj pkg)
                  (doseq [dep (normalize-deps (get (load-meta! pkg) :dependencies []))]
                    (visit (:name dep)))
                  (swap! sorted conj pkg)))]
    (doseq [pkg package-names]
      (visit pkg))
    (validate-dep-constraints! @metas)
    {:ordered @sorted :metas @metas}))


(defn resolve-dependencies
  "Returns packages in dependency order (topological sort).

   Public because the order is the package set's IDENTITY: two name lists
   that resolve alike (`[core web app]` and `[core storage web app-base
   app]`) load the same packages in the same order and boot the same graph
   — the test fixtures key their golden DB and type-check sweep on it.

   Pulls TRANSITIVE deps — if `app` declares `:dependencies [\"core\"
   \"web\" \"storage\"]` and the caller passes just `[\"app\"]`, all
   three are loaded ahead of `app`. Silently dropping a transitive dep
   was a real bug: the missing primitive surfaced as `Unknown parent`
   at sync time, far from the misconfiguration.

   Validates version constraints (`{\"core\" \">=1.5.0\"}` form) against
   the classpath versions once the graph is resolved — a mismatch throws
   `:packages/version-conflict` at boot, not `Unknown parent` at sync.

   Simple DFS topological sort, no cycle detection (a cycle in the
   dep graph would loop here; package.edn dep graphs are tiny and
   reviewed)."
  [package-names]
  (:ordered (resolve-package-set package-names)))


(defn- authored-module
  [package module]
  (let [path (str "packages/" package "/" module "/fns.edn")
        source (read-resource-edn-with-meta path)
        definitions (:fns source)
        helpers (:private-fns source)]
    (when-not (and (map? source) (vector? definitions) (or (nil? helpers) (vector? helpers)))
      (throw (ex-info "Invalid package declarations" {:type :package-error/invalid-module :path path})))
    (validate-source-format! source path)
    (validate-fn-def-keys! (concat definitions helpers) path)
    (mapv #(assoc % :namespace (:namespace source)) (concat definitions (map #(vary-meta % assoc :graphden.packages/private true) helpers)))))


(defn read-declarations
  "Read package data for static analysis, including generated private
   helpers. No implementation evaluation, registration or graph admission."
  [package-names]
  (let [{:keys [ordered metas]} (resolve-package-set package-names)
        definitions (for [package ordered module (:modules (metas package))
                          definition (authored-module package module)]
                      definition)
        {base-rows true others false} (group-by base-fn? definitions)]
    {:base-fn-defs (into {} (map (juxt :name identity)) base-rows)
     :fn-defs (vec others)}))


(defn compiler-declarations
  "Offline build metadata for the fixed UI compiler. Read all declarations
   before evaluating native type rules. Never return implementations or
   register a package. Compositions retain their authored input format."
  [package-names]
  (let [{:keys [ordered metas]} (resolve-package-set package-names)
        sources (mapv (fn [[package module]]
                        (let [rows (authored-module package module)
                              {native true others false} (group-by base-fn? rows)]
                          (when (some #(or (contains? % :bind) (contains? % :configure)) native)
                            (throw (ex-info "Unexpected bound native declaration"
                                            {:package package :module module})))
                          [package module native (attach-source-meta others (str "packages/" package "/" module "/fns.edn"))]))
                      (for [package ordered module (:modules (metas package))] [package module]))]
    (reduce (fn [acc [package module native others]]
              (let [source {:ns-path (:namespace (first native)) :fns native}
                    primitives (when (seq native) (:base-fn-defs (process-module package module source)))]
                (-> acc
                    (update :base-fn-defs merge (update-vals primitives #(dissoc % :impl)))
                    (update :fn-defs into others))))
            {:base-fn-defs {} :fn-defs []} sources)))


(defn- primitive-admissions
  [{:keys [primitive-input primitive-inputs]}]
  (when (or (and (some? primitive-input) (some? primitive-inputs))
            (and (some? primitive-inputs) (not (vector? primitive-inputs))))
    (throw (ex-info "Invalid native primitive module selection" {:type :package-error/primitive-admission})))
  (reduce (fn [admissions {:keys [module] :as admission}]
            (when-not (and (map? admission) (vector? module) (= 2 (count module))
                           (every? string? module) (not (contains? admissions module)))
              (throw (ex-info "Invalid native primitive module selection" {:type :package-error/primitive-admission})))
            (assoc admissions module admission))
          {}
          (if (some? primitive-input) [primitive-input] primitive-inputs)))


(defn- admitted-native-source
  "An extra native module may implement only ABI identities pinned by the
   same package's primitive admissions. Never consult a legacy declaration."
  [package module admissions]
  (let [permitted (into #{} (keep (fn [[[owner _] pin]] (when (= package owner) (:abi-fn-id pin)))) admissions)
        path (str "packages/" package "/" module "/")
        resource (str path "fns.edn")
        raw (when (seq permitted) (read-resource-edn-with-meta resource))
        definitions (:fns raw)
        ns-path (:namespace raw)]
    (when-not (and (seq definitions) (native/module? raw)
                   (io/resource (str path "impls.clj"))
                   (every? #(permitted (ids/fn-id ns-path (:name %))) definitions))
      (throw (ex-info "Native module lacks a matching primitive admission" {:type :package-error/structured-modules})))
    (validate-fn-def-keys! definitions resource)
    {:ns-path ns-path :ns-description (:description raw)
     :fns (attach-source-meta (vec definitions) resource)}))


(defn- structured-sources
  [ordered metas modules admissions]
  (let [by-pair (into {} (for [[path source] modules
                               :let [[_ package module] (re-matches #"(?:external-packages/[^/]+/)?resources/packages/([^/]+)/([^/]+(?:/[^/]+)*)/fns\.edn" path)]]
                           [[package module] {:ns-path (:namespace source) :ns-description (:description source)
                                              :fns (:fns source)}]))
        required (for [package ordered module (:modules (metas package))] [package module])]
    (when-not (and (= (count modules) (count by-pair))
                   (= (count required) (count (set required)))
                   (every? (set required) (concat (keys by-pair) (keys admissions)))
                   (not-any? by-pair (keys admissions))
                   (not-any? #(contains? % :in-place-abi) (vals admissions)))
      (throw (ex-info "Structured source set differs from package manifests" {:type :package-error/structured-modules})))
    (mapv (fn [package]
            {:package-name package :meta (metas package)
             :modules (mapv (fn [module]
                              [module (or (by-pair [package module])
                                          (if-let [pin (admissions [package module])]
                                            (primitive/read-module package module pin)
                                            (admitted-native-source package module admissions)))]) (:modules (metas package)))}) ordered)))


(defn verify-linked-declarations!
  "Check the signatures of the linked module set without loading any
   implementations or mutating the package registry. Native declarations
   have their own ABI checks at startup."
  [{:keys [graph modules signatures]}]
  (structured-types/verify!
    graph
    (for [{ns-path :namespace :keys [fns]} (vals modules)
          definition fns :when (not (base-fn? definition))]
      (assoc definition :namespace ns-path))
    (or signatures {})))


(defn- assemble-packages
  "Evaluate implementations and assemble preflighted module sources.
   Registration and graph admission belong to load-packages*."
  [sources]
  (let [results (mapv load-single-package sources)
        ;; Single pass over results to build all aggregations
        combined (reduce (fn [acc result]
                           (let [pkg-name (get-in result [:meta :name])
                                 pkg-services (get-in result [:meta :services])]
                             (cond-> (-> acc
                                         (update :base-fn-defs merge (:base-fn-defs result))
                                         (update :fn-defs into (:fn-defs result))
                                         (update :base-fn-pairs into (:base-fn-pairs result))
                                         (update :ns-descriptions merge (:ns-descriptions result))
                                         (update :packages conj (:meta result))
                                         ;; per-package impl count — the loaded-package
                                         ;; roster (packages.loaded) reads it to tell an
                                         ;; impl+fns package from a fns-only one
                                         (update :base-fn-counts assoc pkg-name
                                                 (count (:base-fn-defs result))))
                               (seq pkg-services)
                               (update :seeded-services into
                                       (mapv (fn [svc]
                                               (assoc svc :package-name pkg-name))
                                             pkg-services)))))
                         {:base-fn-defs {} :fn-defs [] :base-fn-pairs []
                          :ns-descriptions {} :base-fn-counts {}
                          :packages [] :seeded-services []}
                         results)
        ;; Collect all namespace paths declared in modules.
        ;; A path like "core.arithmetic" also implies "core" as a parent ns.
        all-ns-paths (into #{}
                           (comp
                             (mapcat (fn [result]
                                       (keep (fn [[_fn-name fn-def]]
                                               (:namespace fn-def))
                                             (:base-fn-defs result))))
                             (remove nil?))
                           results)
        fn-def-ns    (into #{} (keep :namespace) (:fn-defs combined))
        ;; Expand parent ns paths: "core.arithmetic" → #{"core" "core.arithmetic"}
        expand-ns    (fn [ns-path]
                       (let [segments (str/split ns-path #"\.")
                             paths (map (fn [n]
                                          (str/join "." (take (inc n) segments)))
                                        (range (count segments)))]
                         (set paths)))
        all-namespaces (reduce into #{} (map expand-ns (into all-ns-paths fn-def-ns)))
        in-place (for [package sources [_ source] (:modules package) :when (:in-place source)] (:in-place source))
        combined (cond-> (assoc combined :namespaces all-namespaces)
                   (seq in-place) (vary-meta assoc ::arithmetic/modules (vec in-place)))]
    combined))


(defn- load-packages*
  [package-names admissions structured]
  (let [{:keys [ordered metas]} (resolve-package-set package-names)
        _ (log/info "Loading packages in order:" ordered)
        ;; Eager preflight of the complete resolved closure. In particular a
        ;; late v2/unknown-format module cannot follow an earlier impl effect.
        sources (if structured
                  (structured-sources ordered metas (:modules structured) admissions)
                  (mapv #(snapshot-package-source % (get metas %) admissions) ordered))
        _ (when-not structured
            (doseq [{:keys [package-name modules]} sources
                    [module source] modules
                    :when (and (not (contains? admissions [package-name module]))
                               (some base-fn? (:fns source)))]
              (when-not (io/resource (str "packages/" package-name "/" module "/impls.clj"))
                (throw (ex-info "Native implementation resource missing"
                                {:type :package-error/input-format :code :unsupported-input-format
                                 :package package-name :module module})))))
        _ (when (seq admissions)
            (let [admitted-modules (set (for [{:keys [package-name modules]} sources
                                              [module source] modules
                                              :when (or (:primitive source) (:in-place source))]
                                          [package-name module]))]
              (when-not (= (set (keys admissions)) admitted-modules)
                (throw (ex-info "Admitted primitive module missing" {:type :package-error/primitive-admission})))))
        _ (when structured (verify-linked-declarations! structured))
        combined (assemble-packages sources)]
    ;; the loaded-package roster (packages.loaded) — recorded HERE, not in
    ;; the init-key, so every loader use (boot, the test golden bootstrap)
    ;; leaves the same read model behind
    (arithmetic/assert-ledgers! combined)
    (when (seq admissions)
      (let [definitions (:base-fn-defs combined)]
        (primitive/check-implementations! (primitive/declarations definitions) definitions {})))
    (loaded/install! combined)
    (log/info "Loaded" (count (:base-fn-defs combined)) "base functions,"
              (count (:fn-defs combined)) "fn-defs")
    (cond-> combined
      structured (assoc :structured-graph (:graph structured)
                        :structured-modules (:modules structured)
                        :private-fn-ids (into #{} (mapcat :generated-ids) (vals (:admissions structured))))
      (:signatures structured) (assoc :structured-signatures (:signatures structured)))))


(defn load-structured-packages
  "Link and validate the resolved V2 closure before evaluating implementations.
   Only public definitions enter the package registry. Private compositions
   remain available through graph identities."
  ([package-names payload expected-sha256 files]
   (load-structured-packages package-names payload expected-sha256 files {}))
  ([package-names payload expected-sha256 files opts]
   (load-packages* package-names (primitive-admissions opts) (layout/load-sources payload expected-sha256 files))))


(defn load-structured-directory
  "Read and link only the independently pinned package layout."
  [names {:keys [structured-directory structured-sha256]} opts]
  (when-not (and (string? structured-directory) (seq structured-directory)
                 (string? structured-sha256) (re-matches #"[0-9a-f]{64}" structured-sha256)
                 (or (empty? opts) (seq (:primitive-inputs opts)) (:primitive-input opts)))
    (throw (ex-info "Structured packages require a directory and an independent layout pin"
                    {:type :package-error/structured-modules})))
  (let [{:keys [payload files]} (layout/read-directory structured-directory)]
    (load-structured-packages names payload structured-sha256 files opts)))


(defn load-packages
  "Loads multiple packages in dependency order.

   Arguments:
   - package-names: seq of package names to load (e.g., [\"core\" \"web\" \"app\"])

   The optional internal :primitive-input selects one [package module], or
   :primitive-inputs selects a vector of distinct modules. Each admission has
   a pinned :sha256, :fn-id and independent :abi-fn-id, or the exact
   :in-place-abi :core.arithmetic registration. The complete package
   closure is preflighted before evaluating any implementation.

   Returns:
   {:base-fn-defs {fn-name -> {:args ... :return-type ... :impl fn}}
    :fn-defs [{:name :foo :parent :bar :bind {...}} ...]
    :packages [{:name \"core\" :version \"1.0.0\" ...} ...]
    :base-fn-counts {\"core\" 120 ...}
    :seeded-services [{:package-name \"app\"
                       :service-name :default
                       :fn-name :web-server
                       :enabled? true
                       :restart-policy :always
                       :cardinality :per-pod
                       :description \"…\"} …]}"
  ([package-names] (load-packages* package-names {} nil))
  ([package-names opts]
   (load-packages* package-names (primitive-admissions opts) nil)))


;; =============================================================================
;; Namespace Sync
;; =============================================================================

(defn sync-namespaces!
  "Creates namespace entities in storage for all declared namespace paths.
   Builds the parent-child hierarchy (e.g. 'core.arithmetic' creates both
   'core' and 'core.arithmetic' with parent link). Optional
   `descriptions` map (`{ns-path → string}`) seeds and updates the
   `:description` field on matching namespace entities; undeclared
   intermediate parents (`core` when only `core.arithmetic` is in the
   map) keep `nil`.

   Returns a map {ns-path-string → ns-entity-id} for downstream use. Metadata
   :created-namespaces contains only rows this call actually created, for
   installer receipts; an existing/public namespace is never claimed.
   A disposable stock capture may supply an ID function for new paths only."
  ([storage namespace-paths]
   (sync-namespaces! storage namespace-paths {}))
  ([storage namespace-paths descriptions]
   (sync-namespaces! storage namespace-paths descriptions nil))
  ([storage namespace-paths descriptions new-id]
   (if (empty? namespace-paths)
     {}
     (let [;; Expand each path to all its prefixes so the parent chain
           ;; is always present — `"a.b.c"` ⇒ `#{"a" "a.b" "a.b.c"}`.
           ;; Honours the docstring's "creates both core and
           ;; core.arithmetic" promise even when the caller passes only
           ;; leaf paths (e.g. package install). Idempotent for callers
           ;; that already pre-expand (the package loader).
           expanded (into #{}
                          (mapcat (fn [p]
                                    (let [segs (str/split p #"\.")]
                                      (map #(str/join "." (take (inc %) segs))
                                           (range (count segs))))))
                          namespace-paths)
           sorted (sort-by #(count (str/split % #"\.")) expanded)
           existing (into {}
                          (map (fn [ns-entity]
                                 [(str (:parent-id ns-entity) ":" (:name ns-entity))
                                  ns-entity]))
                          (sp/query-entities storage :ns {}))
           result (atom {})
           created (atom [])]
       (doseq [ns-path sorted]
         (let [segments (str/split ns-path #"\.")
               parent-path (when (> (count segments) 1)
                             (str/join "." (butlast segments)))
               parent-id (when parent-path (get @result parent-path))
               seg-name (last segments)
               lookup-key (str parent-id ":" seg-name)
               existing-entity (get existing lookup-key)
               description (get descriptions ns-path)]
           (if existing-entity
             (do
               (when (and description
                          (not= description (:description existing-entity)))
                 (sp/update-entity storage :ns (:id existing-entity)
                                   {:description description}))
               (swap! result assoc ns-path (:id existing-entity)))
             (let [new-entity (sp/create-entity storage :ns
                                                (cond-> {:name seg-name
                                                         :parent-id parent-id}
                                                  new-id (assoc :id (new-id ns-path))
                                                  description (assoc :description description)))]
               (swap! created conj (select-keys new-entity [:id :name :parent-id]))
               (swap! result assoc ns-path (:id new-entity))))))
       (log/info "Synced" (count @result) "namespaces:" (keys @result))
       (with-meta @result {:created-namespaces @created})))))


;; =============================================================================
;; Convenience Functions
;; =============================================================================

(defn get-seeded-services
  "Returns the vector of `:services` entries aggregated across all
   loaded packages — each entry is the original package map plus
   `:package-name` so the seeder can compute deterministic ids."
  [loaded-packages]
  (vec (:seeded-services loaded-packages)))
