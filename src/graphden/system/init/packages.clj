(ns graphden.system.init.packages
  "Load a pinned installation and register its verified implementations and types."
  (:require
    [clojure.java.io :as io]
    [clojure.tools.logging :as log]
    [graphden.input.artifact-edn :as artifact-edn]
    [graphden.input.stock-catalog :as stock-catalog]
    [graphden.packages.linked-runtime :as linked]
    [graphden.packages.loaded :as loaded]
    [graphden.packages.loader :as pkg]
    [graphden.packages.manifest :as manifest]
    [graphden.packages.structured-lessons :as lessons]
    [graphden.packages.sync :as sync]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig]))


(defmethod ig/init-key :app/packages [_ {:keys [package-names extra-package-names] :as config}]
  ;; `:extra-package-names` is the addon fns-channel seam (docs/TENANCY_SEAM.md
  ;; § Packages channel): the tenancy addon appends its own fns-package(s) — e.g.
  ;; the org-admin UI — via the manifest WITHOUT restating the core list,
  ;; so they load only when the addon is active.
  (let [declared (manifest/package-names (manifest/read-manifest))
        ;; A pinned addition extends the entire installed set. Its receipt
        ;; already includes the executor manifest in the stock prefix.
        names (vec (concat package-names declared extra-package-names))
        opts (into {} (remove (comp nil? val)) (select-keys config [:primitive-input :primitive-inputs]))]
    (log/info "Loading packages:" names)
    (let [packages (pkg/load-structured-directory names config opts)]
      (log/info "Packages loaded:" (count (:packages packages)) "packages,"
                (count (:base-fn-defs packages)) "base-fns,"
                (count (:fn-defs packages)) "fn-defs")
      packages)))


(defmethod ig/halt-key! :app/packages [_ _]
  (loaded/clear!))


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
        prepared (linked/prepare! packages)]
    (-> prepared
        (assoc :template-modules (:structured-modules packages)
               :stock-catalog (vary-meta catalog assoc :graphden.input.stock-source/browser-inputs
                                         (into {} (keep (fn [[id signature]]
                                                          (when-let [proof (:browser-input signature)]
                                                            [id proof])))
                                               (:structured-signatures packages)))))))


(defmethod ig/init-key :exec/base-fns
  [_ {:keys [storage packages extra-base-fns stock-receipt stock-digest]}]
  (let [result (installed-base-fns storage packages extra-base-fns stock-receipt stock-digest)]
    (log/info "Base functions registered:" (count (:base-fn-defs packages)))
    (assoc result :status :registered)))


(defmethod ig/init-key :exec/fn-entities
  [_ {:keys [packages base-fns]}]
  (let [catalog (:stock-catalog base-fns)]
    (when-not (and (map? catalog) (sequential? (:fn catalog)))
      (throw (ex-info "Missing installed function catalog"
                      {:type :input/invalid-stock-catalog :code :stock-installation-mismatch})))
    (sync/register-linked-types! packages)
    (:fn catalog)))
