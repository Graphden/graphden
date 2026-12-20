(ns graphden.test-infra.editor-inputs
  "Install the editor handler's structured references on a fresh golden clone."
  (:require
    [graphden.editor.component-creation :as creation]
    [graphden.editor.config-preparation :as preparation]
    [graphden.executor.browser-source :as source]
    [graphden.executor.composition.core :as composition]
    [graphden.input.access :as access]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.test-infra.golden-app :as ga]
    [graphden.versioning.storage.core :as vs]))


(def ^:private handler (ids/fn-id "app.editor" :_editor-handler))


(defn- inherited-members
  [storage owner]
  (loop [pending [owner] seen #{} members []]
    (if-let [row (peek pending)]
      (let [id (:id row)]
        (if (seen id)
          (recur (pop pending) seen members)
          (recur (into (pop pending) (map #(sp/read-entity storage :fn %) (:parent-ids row)))
                 (conj seen id)
                 (into members (sp/query-entities storage :fn-slot {:fn-id id})))))
      members)))


(defn fixture
  [run]
  (let [storage (:storage ga/*bootstrap*)
        owner (sp/read-entity storage :fn handler)]
    (when-not (:input-type-fn-id owner)
      (binding [access/*offline?* true]
        (let [input (migration/input-type-record owner)
              members (inherited-members storage owner)
              edges (sp/query-entities storage :binding {:fn-id handler})]
          (sp/create-entity storage :fn input)
          (sp/create-entities storage :fn-slot
                              (mapv #(migration/input-membership-record owner (select-keys % [:id :slot-id :position])) members))
          (sp/update-entity storage :fn handler {:input-type-fn-id (:id input)})
          (sp/create-entities storage :input-binding
                              (mapv #(assoc (select-keys % [:id :fn-id :ref-fn-id])
                                            :scope-path [] :target-path [(:slot-id %)]
                                            :expression-kind "ref" :value-present false) edges))))))
  (run))


(defn edge
  [storage slot]
  (first (filter #(= [slot] (:target-path %))
                 (map rows/normalize (sp/query-entities storage :input-binding {:fn-id handler})))))


(defn update-edge!
  [storage row changes]
  (binding [access/*offline?* true]
    (sp/update-entity storage :input-binding (:id row) changes)))


(defn install!
  "Build fixed editor fixtures in the same format as their installed inputs."
  [{:keys [storage stock-source base-fns] :as ctx} definitions]
  (let [branch (vs/current-branch-id storage)]
    (if-not stock-source
      ((get base-fns :sync-fn-defs-branch!) {:branch-id branch :fn-defs definitions} ctx)
      (let [prepared (composition/prepare-sync storage definitions)
            ids (writer/with-write [storage :graph]
                                   (binding [source/*installed-inputs* stock-source]
                                     (composition/assert-prepared-current! storage prepared)
                                     (let [paths (loader/sync-namespaces! storage (mapv :namespace definitions))
                                           rows (mapv #(cond-> %
                                                         (= :fn (:kind %)) (update :namespace-id paths))
                                                      (:records prepared))
                                           parents (into #{} (mapcat :parent-ids) rows)
                                           external {:fns (vals (select-keys (:fns stock-source) parents))}
                                           declared (#'creation/declare-records rows external)]
                                       (preparation/create-records! storage declared))))]
        (recheck/record-imported-fn-types! ctx branch ids)))))
