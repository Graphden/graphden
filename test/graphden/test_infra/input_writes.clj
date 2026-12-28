(ns graphden.test-infra.input-writes
  "Construct declared inputs in low-level storage tests."
  (:require
    [graphden.input.access :as access]
    [graphden.storage.protocol.core :as sp]))


(defn declare!
  [storage owner slots]
  (let [input (:id (sp/create-entity storage :fn {:name (str "contract-" owner)}))]
    (doseq [[position slot] (map-indexed vector slots)]
      (sp/create-entity storage :fn-slot {:fn-id input :slot-id slot :position position}))
    (binding [access/*package-input-types* {owner input}]
      (sp/update-entity storage :fn owner {:input-type-fn-id input}))))


(defn literal
  [owner slot value]
  {:id (random-uuid) :fn-id owner :scope-path [] :target-path [slot]
   :expression-kind "value" :value-present true :value value})


(defn insert!
  [storage {:keys [fn-id id] :as row}]
  (access/with-binding-write fn-id id #(sp/create-entity storage :input-binding row)))


(defn update!
  [storage {:keys [fn-id id]} changes]
  (access/with-binding-write fn-id id #(sp/update-entity storage :input-binding id changes)))
