(ns graphden.editor.template-source
  "Read fixed editor declarations from the authenticated package installation."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [graphden.executor.browser-source :as source]))


(defn module
  "An installed context must use the exact linked module, including private
   helpers. A missing pin never falls through to the offline classpath."
  [path]
  (let [resource (str "packages/" path "/fns.edn")]
    (if-let [installed source/*installed-inputs*]
      (let [declaration (get-in installed [:template-modules (str "resources/" resource)])]
        (when-not (and (= 2 (:input-format declaration))
                       (= (str/replace path "/" ".") (:namespace declaration))
                       (vector? (:fns declaration)))
          (throw (ex-info "Installed editor template is unavailable"
                          {:type :browser-plan/unsupported :reason :invalid-configuration})))
        declaration)
      (edn/read-string (slurp (io/resource resource))))))
