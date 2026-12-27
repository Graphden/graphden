(ns graphden.versioning.graph-rows
  "Read declarations separately from execution data."
  (:require
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs])
  (:import
    (graphden.versioning.storage.core
      VersionedStorage)))


(defn read-declarations
  "Shared UI caches never contain binding values."
  [storage]
  {:fns (vec (sp/query-entities storage :fn {}))
   :slots (vec (sp/query-entities storage :slot {}))
   :fn-slots (vec (sp/query-entities storage :fn-slot {}))})


(defn read-all
  "Include execution data only for visible owners in the caller's snapshot."
  [storage]
  (if (instance? VersionedStorage storage)
    (vs/query-all-graph-entities storage)
    (let [graph (read-declarations storage)
          owners (into #{} (map :id) (:fns graph))]
      (assoc graph :input-bindings
             (filterv #(contains? owners (:fn-id %)) (sp/query-entities storage :input-binding {}))))))
