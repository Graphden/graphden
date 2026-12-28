(ns graphden.editor.entrypoints
  "The application declares its editor entry points. Resolver dependencies,
   personal selection names and defaults come from the packaged V2 bindings."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [graphden.packages.records.ids :as ids]))


(defn- resource
  [path]
  (edn/read-string (slurp (io/resource path))))


(defn- reject!
  []
  (throw (ex-info "Invalid editor entry point" {:type :editor/invalid-entrypoint})))


(defn- identity-of
  [label]
  (when-not (qualified-keyword? label) (reject!))
  (ids/fn-id (namespace label) (keyword (name label))))


(defn- operand
  [definition port expected]
  (let [expression (get-in definition [:bind port])]
    (when-not (and (vector? expression) (= 2 (count expression)) (= expected (first expression)))
      (reject!))
    (second expression)))


(defn resolver
  "Read the discovery and fallback dependencies of a packaged lookup.
   Only the installed package may grant the discovery capability."
  [{:keys [input-format fns] path :namespace} entry]
  (when-not (and (= 2 input-format) (string? path) (simple-keyword? entry)) (reject!))
  (let [definitions (group-by :name fns)
        local (fn [label]
                (when-not (and (qualified-keyword? label) (= path (namespace label))) (reject!))
                (let [[row & more] (definitions (keyword (name label)))]
                  (when (or (nil? row) (seq more)) (reject!))
                  row))
        root (keyword path (name entry))
        lookup (local root)
        discovery (operand lookup :coll :ref)
        fallback (operand lookup :default :ref)
        selection (operand (local discovery) :name :value)
        default (operand (local fallback) :value :ref)
        protected (into #{} (map identity-of) [root discovery fallback])]
    (when-not (and (= :fn-id (operand lookup :key :value)) (= 3 (count protected))
                   (string? selection) (not (str/blank? selection)))
      (reject!))
    {:resolver (identity-of root) :default (identity-of default)
     :path path :protected protected :selection selection}))


(def ^:private application
  (let [roles (resource "graphden/editor-entrypoints.edn")
        module (resource (:module roles))]
    {:configuration (resolver module (:configuration roles))
     :root (resolver module (:root roles))
     :handler (identity-of (:handler roles))
     :carrier (identity-of (:carrier roles))
     :component-root (identity-of (:component-root roles))}))


(def configuration (:configuration application))
(def root (:root application))
(def handler-id (:handler application))
(def carrier-id (:carrier application))
(def component-root-id (:component-root application))
