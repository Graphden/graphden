(ns graphden.test-infra.migration-contract
  "Repeat the strict offline type sweep only on exact source pairs.
   No installed graph or V2 execution is reconstructed from checker fields."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [graphden.input.format :as format]
    [graphden.input.migration :as migration]
    [graphden.input.migration-fixture :as fixture]
    [graphden.input.native-declaration :as native]
    [graphden.input.staged-module :as staged]
    [graphden.packages.loader :as loader])
  (:import
    (java.io
      InputStream)))


(defn- archived
  [file]
  (edn/read-string (slurp (io/resource (str "fixtures/input-migration/" file ".edn")))))


(def ^:private pins (archived "checker-pairs"))


(def ^:private fields (delay (archived "checker-fields")))


(defn- checker-input
  [path source]
  (let [changes (get @fields path)]
    (mapv (fn [d]
            (let [label (:name d)]
              (merge (dissoc d :input :bind :configure :public-names :shared-order :alias-order
                             :alias-sources :callback-input :reader-policy :lambda-params)
                     (get changes label))))
          (:fns source))))


(defn- check-module
  [path {:keys [checker converted archived?]}]
  (let [source (with-open [stream (io/input-stream (io/resource path))]
                 (staged/read-pinned-package (InputStream/.readAllBytes stream) converted))
        _ (format/require-v2! source)
        defs (cond
               archived? (:fns (fixture/original-module path))
               (native/module? source) (:fns (native/migration-source source))
               :else (checker-input path source))]
    (when-not (and (= checker (migration/canonical-sha256 defs))
                   (= (mapv :name (:fns source)) (mapv :name defs)))
      (throw (ex-info "Offline type checker source pair differs" {:path path})))
    {:namespace (:namespace source) :description (:description source) :fns defs}))


(def module
  "Historical checker declarations validated against the converted bytes."
  (memoize #(check-module % (pins %))))


(defn packages
  "Verify all paired modules before evaluating any native implementation.
   The result is only for migration regression tests."
  [names]
  (let [{:keys [ordered metas]} (#'loader/resolve-package-set names)
        modules (into {} (for [package ordered m (:modules (metas package))
                               :let [path (str "packages/" package "/" m "/fns.edn")]]
                           [(str "resources/" path) (module path)]))]
    (#'loader/assemble-packages (#'loader/structured-sources ordered metas modules {}))))
