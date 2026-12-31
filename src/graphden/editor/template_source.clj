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
  (let [resource (str "packages/" path "/fns.edn")
        declaration (if-let [installed source/*installed-inputs*]
                      (get-in installed [:template-modules (str "resources/" resource)])
                      (edn/read-string (slurp (io/resource resource))))]
    (when-not (and (= 2 (:input-format declaration))
                   (= (str/replace path "/" ".") (:namespace declaration))
                   (vector? (:fns declaration))
                   (or (nil? (:private-fns declaration)) (vector? (:private-fns declaration)))
                   (every? #(and (map? %) (not (contains? % :args)))
                           (concat (:fns declaration) (:private-fns declaration))))
      (throw (ex-info "Editor template is unavailable"
                      {:type :browser-plan/unsupported :reason :invalid-configuration})))
    declaration))


(defn items
  "Build an ordered sequence of input expressions."
  [forms]
  [:list-builder {:tail :append-only :items (vec forms)}])


(defn references
  "Preserve reference identity in each list position."
  [targets]
  (items (for [target targets] [:ref target])))


(defn pairs
  "Construct a record with ordered key and value expressions."
  [labels values]
  {:parent :core.collections/zipmap
   :input {:keys {:type [:list 'k]} :vals {:type [:list 'v]}}
   :bind {:keys (items labels) :vals (items values)}})


(defn identity-expression
  "Capture an explicitly typed reference without invoking the target."
  [target]
  {:parent :core.logic/const :input {:value {:type 'a}}
   :bind {:value [:ref target]} :configure {[:value] {:type :fn-ref}}})
