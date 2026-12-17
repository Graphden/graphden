(ns graphden.system.init.packages
  "Integrant init-keys for package loading + graph bootstrap: load the
   package definitions (`:app/packages`), register base-fn impls +
   type-aliases + base-fn rows (`:exec/base-fns`), and sync composed
   fn-defs + run the type-check sweep (`:exec/fn-entities`).

   These are thin wiring shells over `graphden.packages.sync` (which owns
   the actual sync logic)."
  (:require
    [clojure.java.io :as io]
    [clojure.tools.logging :as log]
    [graphden.input.ambient-method :as ambient]
    [graphden.input.artifact-edn :as artifact-edn]
    [graphden.input.stock-catalog :as stock-catalog]
    [graphden.input.stored-route-scopes :as route-scopes]
    [graphden.packages.loaded :as loaded]
    [graphden.packages.loader :as pkg]
    [graphden.packages.manifest :as manifest]
    [graphden.packages.owned :as owned]
    [graphden.packages.structured-lessons :as lessons]
    [graphden.packages.sync :as sync]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig]))


(defn- load-package-set
  [names config opts]
  ;; Dev and prod always declare both keys. An unset environment value
  ;; must fail admission before any classpath package implementation runs.
  (cond
    (or (contains? config :structured-directory) (contains? config :structured-sha256))
    (pkg/load-structured-directory names config opts)
    (seq opts) (pkg/load-packages names opts)
    :else (pkg/load-packages names)))


(defmethod ig/init-key :app/packages [_ {:keys [package-names extra-package-names] :as config}]
  ;; `:extra-package-names` is the addon fns-channel seam (docs/TENANCY_SEAM.md
  ;; § Packages channel): the tenancy addon appends its own fns-package(s) — e.g.
  ;; the org-admin UI — via the manifest WITHOUT restating the core list,
  ;; so they load only when the addon is active.
  (let [declared (manifest/package-names (manifest/read-manifest))
        ;; A pinned addition extends the entire installed set. Its receipt
        ;; already includes the executor manifest in the stock prefix.
        names (vec (if (:structured-directory config)
                     (concat package-names declared extra-package-names)
                     (concat package-names extra-package-names declared)))
        opts (into {} (remove (comp nil? val)) (select-keys config [:primitive-input :primitive-inputs]))]
    (log/info "Loading packages:" names)
    (let [packages (load-package-set names config opts)]
      (log/info "Packages loaded:" (count (:packages packages)) "packages,"
                (count (:base-fn-defs packages)) "base-fns,"
                (count (:fn-defs packages)) "fn-defs")
      packages)))


(defmethod ig/halt-key! :app/packages [_ _]
  (loaded/clear!))


(defn- installed-inputs
  "Expose installed native roots to the same authoring checks as declared primitives.
   Child creation still checks the live fields, signature, effects and permissions."
  [base-fns catalog]
  (let [signatures (::owned/native-signatures (meta base-fns))
        types (into (or (::owned/primitive-input-types (meta base-fns)) {})
                    (keep (fn [{:keys [id name input-type-fn-id return-type-fn-id parent-ids]}]
                            (when (and (uuid? input-type-fn-id) return-type-fn-id (empty? parent-ids)
                                       (get signatures id) (owned/owned-impl? id (get base-fns (keyword name))))
                              [id input-type-fn-id])))
                    (:fn catalog))]
    (vary-meta base-fns assoc ::owned/primitive-input-types types)))


(defn- installed-base-fns
  [storage packages extra-base-fns path digest]
  (when-not (and (seq path) (seq digest) (map? (:structured-graph packages)) (empty? extra-base-fns))
    (throw (ex-info "Stock boot requires a pinned installation, a linked graph and unmodified implementations"
                    {:type :input/invalid-stock-catalog :code :stock-installation-mismatch})))
  (let [receipt (artifact-edn/read-one (io/reader (io/file path) :encoding "UTF-8"))
        catalog (stock-catalog/installed-catalog receipt digest (mapv :name (:packages packages))
                                                 (vs/current-branch-id storage))
        _ (when-not (= (:module-digest receipt) (lessons/module-digest packages))
            (throw (ex-info "Installed structured modules differ from loaded packages"
                            {:type :input/invalid-stock-catalog :code :stock-installation-mismatch})))
        _ (stock-catalog/verify-linked! catalog (:structured-graph packages))
        prepared (sync/prepare-base-fns-from-packages! packages)]
    ;; Anonymous functions and generated descriptors have no package name
    ;; entry. Their identities come from the verified installer receipt.
    (owned/record-owned-ids! (map :id (:fn catalog)))
    (-> prepared
        (update :base-fns installed-inputs catalog)
        (update :base-fns vary-meta assoc ::ambient/public-labels (ambient/public-labels (:input-binding catalog)))
        (update :base-fns vary-meta assoc ::route-scopes/fragments
                (route-scopes/installed-fragments (:structured-graph packages)))
        (assoc :stock-catalog (vary-meta catalog assoc :graphden.input.stock-source/browser-inputs
                                         (into {} (keep (fn [[id signature]]
                                                          (when-let [proof (:browser-input signature)]
                                                            [id proof])))
                                               (:structured-signatures packages)))))))


(defmethod ig/init-key :exec/base-fns
  [_ {:keys [storage packages extra-base-fns stock-receipt stock-digest] :as config}]
  (log/info "Registering base functions...")
  (let [result (if (or (contains? config :stock-receipt) (contains? config :stock-digest)
                       (contains? packages :structured-graph))
                 (installed-base-fns storage packages extra-base-fns stock-receipt stock-digest)
                 (sync/register-base-fns-from-packages! storage packages extra-base-fns))
        base-fn-defs (:base-fn-defs packages)]
    (log/info "Base functions registered:"
              (count base-fn-defs)
              (when (seq extra-base-fns)
                (str "(+ " (count extra-base-fns) " extras)")))
    (assoc result :status :registered)))


;; No halt needed - registry is global state


;; =============================================================================
;; Fn Entities
;; =============================================================================

(defmethod ig/init-key :exec/fn-entities
  [_ {:keys [storage packages base-fns skip-allowlist-gate?]}]
  (if-let [catalog (:stock-catalog base-fns)]
    ;; The installer already published the versioned graph. Replaying package
    ;; declarations here would replace the installed bindings on restart.
    (do
      (sync/register-linked-types! packages)
      (:fn catalog))
    (do
      (log/info "Creating fn entities...")
      (let [fns (sync/sync-fn-entities-from-packages!
                  storage packages base-fns
                  {:skip-allowlist-gate? skip-allowlist-gate?})]
        (log/info "Fn entities created:" (count fns))
        fns))))
