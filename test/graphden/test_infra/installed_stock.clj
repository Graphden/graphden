(ns graphden.test-infra.installed-stock
  "Install a pinned V2 release once per golden database. Each clone binds
   the authorized catalog to its own versioned storage handle."
  (:require
    [clojure.java.io :as io]
    [clojure.set :as set]
    [graphden.crud.fn-execution.lookup :as lookup]
    [graphden.executor.browser-source :as source]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.compile :as compiled]
    [graphden.input.fresh-stock :as fresh]
    [graphden.input.read-view :as view]
    [graphden.input.stock-catalog :as catalog]
    [graphden.input.stock-source :as stock]
    [graphden.packages.linked-runtime :as linked]
    [graphden.packages.loader :as loader]
    [graphden.packages.primitive-input :as primitive]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-layout :as layout]
    [graphden.packages.sync :as sync]
    [graphden.system.init.packages]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.core :as types]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig])
  (:import
    (java.io
      InputStream)
    (java.util
      Arrays)))


(defn- read-edn
  [file]
  (artifact/read-one (io/reader file :encoding "UTF-8")))


(def ^:private releases
  (delay
    (when-let [file (System/getenv "GRAPHDEN_TEST_RELEASES")]
      (let [data (read-edn file)]
        (when-not (map? data) (throw (ex-info "Invalid test release manifest" {})))
        data))))


(defn select-release
  [manifest packages]
  (let [{:keys [directory sha256 image-fingerprint installation-digest] :as entry} (get manifest packages)]
    (when-not (and (map? manifest) (string? directory) (java.io.File/.isAbsolute (io/file directory))
                   (every? #(and (string? %) (re-matches #"[0-9a-f]{64}" %))
                           [sha256 image-fingerprint installation-digest]))
      (throw (ex-info "Missing or incomplete test release" {:packages packages})))
    entry))


(defn release
  [packages]
  (when (some? @releases)
    (select-release @releases packages)))


(defn require-release
  [packages]
  (or (release packages)
      (throw (ex-info "Set GRAPHDEN_TEST_RELEASES to a verified release manifest"
                      {:packages packages}))))


(defn- verify-sources!
  [files]
  (doseq [[file content] files]
    (let [[_ path] (re-matches #"(?:external-packages/[^/]+/)?resources/(packages/.+/fns\.edn)" file)
          resource (when path (io/resource path))]
      (when-not (and resource
                     (with-open [stream (io/input-stream resource)]
                       (Arrays/equals ^bytes content (InputStream/.readAllBytes stream))))
        (throw (ex-info "Test release differs from the package on the classpath" {:file file}))))))


(defn- package-aliases
  [definitions]
  (let [names (for [{label :name path :namespace :as row} definitions
                    :when (and label (sync/type-row-alias-body row))
                    key [label (keyword (or path "") (name label))]]
                key)]
    (select-keys (types/aliases-snapshot) names)))


(defn load-verified-packages
  "Match every release source to the classpath before linking its pinned
   graph, checking signatures and loading native implementations."
  [names {:keys [directory sha256]}]
  (let [{:keys [payload files]} (layout/read-directory (io/file directory "modules"))]
    (verify-sources! files)
    (loader/load-structured-packages names payload sha256 files)))


(defn install!
  [db names {:keys [directory image-fingerprint installation-digest] :as manifest-entry}]
  (let [packages (load-verified-packages names manifest-entry)
        image (read-edn (io/file directory "image.edn"))
        _ (fresh/install! db image image-fingerprint)
        storage (vs/wrap-with-versioning db "main")
        opts {:storage storage :packages packages
              :stock-receipt (str (io/file directory "receipt.edn")) :stock-digest installation-digest}
        info (ig/init-key :exec/base-fns opts)
        rows (ig/init-key :exec/fn-entities (assoc opts :base-fns info))]
    (assoc info :fn-rows rows :ns-id-map (set/map-invert (ns-path/path-map (:ns image)))
           ::type-aliases (package-aliases (:fn-defs packages))
           ::factory-programs (atom {})
           ::rich-types @(registry/active-rich-types-atom))))


(defn bind-context
  [ctx storage bootstrap]
  ;; Kaocha isolates aliases per namespace. The thread that created the
  ;; golden database is the only one that ran native registration.
  (when (and types/*type-aliases-override* (seq (::type-aliases bootstrap)))
    (swap! types/*type-aliases-override* merge (::type-aliases bootstrap)))
  ;; Each clone authenticates its own snapshot. route-mounts/factory-program
  ;; checks both the exact frozen source and native implementation identity
  ;; before reusing code. Request handlers and storage remain clone-local.
  (let [source (stock/bind-installation storage (:stock-catalog bootstrap) bootstrap)]
    (assoc ctx :stock-source (vary-meta source assoc ::stock/factories (::factory-programs bootstrap)))))


(defn install-extensions!
  "Link native test extensions with the same pinned application as the clone.
   Publish only the admitted declarations and their checked ABI dependencies."
  [{:keys [storage stock-catalog] :as bootstrap} packages pins]
  (let [names (loader/resolve-dependencies packages)
        {:keys [directory sha256]} (require-release names)
        extras (distinct (map (comp first :module) pins))
        config {:structured-directory (str (io/file directory "modules")) :structured-sha256 sha256}
        linked (loader/load-structured-directory (into names extras) config {:primitive-inputs pins})
        _ (catalog/verify-linked! stock-catalog (:structured-graph linked))
        selected (into #{} (mapcat (juxt :fn-id :abi-fn-id)) pins)
        pairs (filterv #(selected (apply ids/fn-id %)) (:base-fn-pairs linked))
        namespaces (into #{} (map first) pairs)
        addition {:namespaces namespaces
                  :ns-descriptions (select-keys (:ns-descriptions linked) namespaces)
                  :base-fn-pairs pairs
                  :base-fn-defs (select-keys (:base-fn-defs linked) (map second pairs))
                  :fn-defs (filterv #(and (contains? namespaces (:namespace %)) (primitive/literal-descendant? %)) (:fn-defs linked))}
        prepared (linked/prepare! linked)
        publish! #(sync/publish-addition! storage addition)]
    (when-not (= selected (into #{} (map #(apply ids/fn-id %)) pairs))
      (throw (ex-info "Missing native test declaration" {})))
    (publish!)
    (assoc (merge bootstrap prepared) :publish! publish!)))


(defn ring-request
  "Supply the nullable Ring fields normally provided by the HTTP listener
   when a test invokes a handler directly. Keep request data and extensions."
  [request]
  (merge {:headers {} :query-string nil :body nil :async-channel nil} request))


(defn- prepare-root
  [ctx root storage authorize!]
  (let [frozen (view/collect storage root authorize!)
        {:keys [invoke analysis]} (compiled/compile-boot-stored (:base-fns ctx) frozen root)]
    (assoc ctx ::runtime/named-root [root invoke] ::routes (get-in analysis [:public-input :routes])
           ::signature (get-in analysis [:scopes [] :signature]))))


(defn prepare
  "Prepare the authorized root so input discovery and execution share a snapshot."
  [ctx root]
  (if (:stock-source ctx)
    ;; Registry requests can run under a tenant or a signed-in principal.
    ;; Only server boot may use the sealed platform catalog policy.
    (if (and (nil? tenancy/*current-principal*) (tenancy/current-platform-tier?))
      (stock/with-snapshot ctx (partial prepare-root ctx root))
      (source/with-context-snapshot ctx (:storage ctx) (partial prepare-root ctx root)))
    ctx))


(defn- repeated-input
  "Supply the same test value at each explicitly counted occurrence of
   a field. Reject a changed interface or partially bound destination."
  [prepared counts args]
  (let [paths (for [[path route] (::routes prepared)
                    :when (and (= :input-field (:kind route)) (:whole-bindable? route)
                               (contains? counts (peek path)))]
                path)]
    (when-not (and (= counts (frequencies (map peek paths)))
                   (every? #(contains? args %) (keys counts)))
      (throw (ex-info "Unexpected repeated fixture inputs" {:expected counts :paths paths})))
    (reduce #(assoc-in %1 %2 (get args (peek %2))) (apply dissoc args (keys counts)) paths)))


(defn prepare-repeated
  "Prepare a runner for repeated inputs under one fixed source policy."
  [ctx root counts]
  (let [prepared (if (:stock-source ctx)
                   (source/with-context-snapshot ctx (:storage ctx) (partial prepare-root ctx root))
                   ctx)]
    (fn [args]
      (exec/execute prepared root (if (:stock-source ctx) (repeated-input prepared counts args) args)))))


(defn execute-repeated
  "Run an isolated composition under the caller's policy with a fixed set
   of repeated test inputs. Each distinct route is still checked at runtime."
  [ctx root counts args]
  ((prepare-repeated ctx root counts) args))


(defn prepare-branch-local
  "Prepare a local definition with the caller's live source policy."
  [ctx root]
  (if (source/installed-catalog ctx)
    (source/with-context-snapshot ctx (:storage ctx) (partial prepare-root ctx root))
    ctx))


(defn execute-branch-local
  "A branch-local primitive must use the caller's live policy, outside shared Ring preparation."
  [ctx root args]
  (exec/execute-with-named-args (prepare-branch-local ctx root) root args))


(defn execute
  [ctx root args]
  (exec/execute (prepare ctx root) root args))


(defn execute-with-named-args
  [ctx root args]
  (exec/execute-with-named-args (prepare ctx root) root args))


(defn execute-by-name
  "Resolve against this branch before preparing a named installed function."
  [ctx label args]
  (if (:stock-source ctx)
    (if-let [root (:id (lookup/query-fn-by-name (:storage ctx) label))]
      (execute ctx root args)
      (throw (ex-info "Missing installed function" {:type :execution-error/fn-not-found :fn-name label})))
    (exec/execute-by-name ctx label args)))
