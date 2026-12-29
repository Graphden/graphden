(ns graphden.test-infra.editor-inputs
  "Verify the editor handler's structured references on a fresh golden clone."
  (:require
    [graphden.input.access :as access]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.golden-app :as ga]))


(def ^:private handler (ids/fn-id "app.editor" :_editor-handler))


(defn fixture
  [run]
  (let [storage (:storage ga/*bootstrap*)
        owner (sp/read-entity storage :fn handler)]
    (when-not (and (:input-type-fn-id owner)
                   (seq (sp/query-entities storage :input-binding {:fn-id handler})))
      (throw (ex-info "Editor handler has no installed inputs" {:fn-id handler}))))
  (run))


(defn edge
  [storage slot]
  (first (filter #(= [slot] (:target-path %))
                 (map rows/normalize (sp/query-entities storage :input-binding {:fn-id handler})))))


(defn update-edge!
  [storage row changes]
  (binding [access/*offline?* true]
    (sp/update-entity storage :input-binding (:id row) changes)))
