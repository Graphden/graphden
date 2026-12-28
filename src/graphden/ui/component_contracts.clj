(ns graphden.ui.component-contracts
  "Fixed shipped component identities shared by editor selection and browser
   source authorization. These declarations never come from tenant graphs."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [graphden.packages.records.ids :as ids]))


(def templates
  "Ordered shipped templates. Each entry declares its role, implementation
   and, when exposed, the corresponding catalog field."
  (edn/read-string (slurp (io/resource "graphden/editor-components.edn"))))


(def component-contracts
  (into {}
        (for [{:keys [component entries optional]} templates
              :let [roles (into {} (map (fn [[role target]] [role target])) entries)
                    reference (:view roles)]]
          [component {:id (ids/fn-id (namespace reference) (keyword (name reference)))
                      :reference reference :roles (set (keys roles)) :optional optional}])))
