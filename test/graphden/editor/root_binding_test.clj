(ns graphden.editor.root-binding-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.editor.config-resolution :as resolution]
    [graphden.editor.root-binding :as binding]
    [graphden.input.read-view :as view]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]))


(defn- handler-store
  [row]
  (reify sp/StorageCRUD
    (read-entity [_ entity id] (when (= [entity id] [:fn (:id row)]) row))

    (create-entity [_ _ _] (throw (AssertionError.)))

    (update-entity [_ _ _ _] (throw (AssertionError.)))

    (delete-entity [_ _ _] (throw (AssertionError.)))

    (query-entities [_ _ _] (throw (AssertionError.)))

    (query-entities [_ _ _ _] (throw (AssertionError.)))

    (query-latest-per-group [_ _ _ _] (throw (AssertionError.)))))


(deftest structured-editor-binds-authorized-handler-edges-only
  (let [handler (ids/fn-id "app.editor" :_editor-handler)
        carrier (ids/fn-id "app.editor" :client-handler)
        owner {:id handler :parent-ids [carrier] :input-type-fn-id (random-uuid)}
        db (handler-store owner)
        edge (fn [field target]
               {:id (random-uuid) :fn-id handler :expression-kind "ref" :scope-path []
                :target-path [(ids/slot-id carrier field)] :ref-fn-id target})
        root (edge :root resolution/default-root-id)
        selector-edge (edge :root-selector resolution/root-resolver-id)
        rows (atom [root selector-edge])
        authorize! (fn [_] nil)]
    (with-redefs [owned/owned-fn-id? #{handler}
                  view/owner-bindings (fn [storage id guard]
                                        (is (= [db handler authorize!] [storage id guard]))
                                        @rows)]
      (is (= {:root resolution/default-root-id :root-row root :selector-row selector-edge}
             (binding/capture! db authorize!)))
      (let [undeclared (handler-store (dissoc owner :input-type-fn-id))]
        (is (thrown? clojure.lang.ExceptionInfo (binding/capture! undeclared authorize!))))
      (doseq [changed [[root] [root selector-edge selector-edge]
                       [(assoc root :resolver-fn-id (random-uuid)) selector-edge]
                       [(assoc root :value-present true) selector-edge]
                       [root (assoc selector-edge :value-present true)]
                       [(assoc root :terminal true) selector-edge]
                       [(assoc root :type-override-fn-id (random-uuid)) selector-edge] [(assoc root :scope-path [(random-uuid)]) selector-edge]
                       [root (assoc selector-edge :ref-fn-id (random-uuid))]]]
        (reset! rows changed)
        (is (thrown? clojure.lang.ExceptionInfo (binding/capture! db authorize!)))))))
