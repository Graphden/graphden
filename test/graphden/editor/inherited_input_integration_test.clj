(ns ^:integration ^:serial graphden.editor.inherited-input-integration-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.editor.cohort-preparation :as cohort]
    [graphden.editor.config-preparation :as preparation]
    [graphden.editor.config-templates :as templates]
    [graphden.executor.browser-source :as source]
    [graphden.executor.source-contract :as contract]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.seams :as seams]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (setup/create-container-fixture))
(use-fixtures :each seams/isolated-seams-fixture)


(defn- exercise-inheritance!
  [storage]
  (let [home (sp/create-entity storage :ns {:name "personal"})
        parsed (templates/parse "editor-config.test" nil nil)
        row (assoc (first (:records parsed)) :namespace-id (:id home))
        parent (first (:parent-ids row))
        base (setup/create-base-fn! storage "configuration-base")
        input (:id (sp/create-entity storage :fn {:name "configuration-input"}))
        _ (binding [access/*package-input-types* {parent input}]
            (sp/create-entity storage :fn {:id parent :name "editor-defaults"
                                           :parent-ids [(:id base)] :input-type-fn-id input}))
        functions (sp/read-entities storage :fn [(:id base) (:return-type-fn-id base) parent input])
        fingerprint (get (contract/fingerprints {:fns [(functions parent)]}) parent)
        installed {:fns functions :members {} :bindings {}
                   :browser-inputs {parent {:fingerprint fingerprint}}}
        ctx {:stock-source installed}]
    (binding [source/*installed-inputs* installed]
      (writer/with-write [storage :graph]
                         (let [[child :as records] (cohort/inherit-input [row] {:fns [(functions parent)]})]
                           (cohort/with-creation storage :check child
                                                 #(writer/assert-creation-authorized! storage (dissoc child :kind)
                                                                                      (vs/current-branch-id storage)))
                           (is (= [(:id row)] (preparation/create-records! storage records))))))
    (source/with-context-snapshot
      ctx storage
      (fn [fixed authorize!]
        (let [graph (source/collect-manifest fixed (:id row) authorize!)
              child (first (filter #(= (:id row) (:id %)) (:fns graph)))]
          (is (= input (:input-type-fn-id child)))
          (is (= [parent] (:parent-ids child)))
          (is (empty? (sp/query-entities fixed :binding {:fn-id (:id row)}))))))
    (let [other (:id (sp/create-entity storage :fn {:name "other-input"}))]
      (binding [access/*package-input-types* {(:id row) other}]
        (sp/update-entity storage :fn (:id row) {:input-type-fn-id other}))
      (is (= :type-source-mismatch
             (try
               (source/with-context-snapshot ctx storage #(source/collect-manifest %1 (:id row) %2))
               nil
               (catch clojure.lang.ExceptionInfo error (:reason (ex-data error)))))))))


(deftest personal-input-survives-a-fresh-branch-snapshot
  (let [storage (setup/create-versioned-test-storage)]
    (try
      (exercise-inheritance! storage)
      (finally (sp/close storage)))))
