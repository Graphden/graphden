(ns ^:integration ^:serial graphden.input.precise-field-branch-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.composition.core :as composition]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.read-view :as read-view]
    [graphden.input.stored-named-types-test :as fixture]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as th]
    [graphden.test-infra.schemas :as schemas]
    [graphden.types.core :as types]
    [graphden.versioning.storage.core :as vs]))


(def ^:dynamic *container* nil)


(use-fixtures :once (th/create-container-fixture #'*container*))
(use-fixtures :each (th/create-clean-db-fixture #'*container*))


(defn- observed-input
  [invoke supplied]
  (try
    (let [items (:items (invoke supplied {}))]
      {:items (when (some? items) (vec items))})
    (catch clojure.lang.ExceptionInfo error
      (:type (ex-data error)))))


(defn- branch-state
  [storage owner field]
  (let [ctx (read-view/collect storage owner (constantly nil))
        {:keys [invoke]} (compile/compile-stored ctx owner {})]
    {:field (get-in ctx [:fields field :type-fn-id])
     :members (mapv #(select-keys % [:id :fn-id :slot-id :position]) (get-in ctx [:members owner]))
     :type (:type (descriptor/resolve-descriptor ctx owner))
     :valid (observed-input invoke {:items ["good"]})
     :non-text (observed-input invoke {:items [false]})
     :omitted (observed-input invoke {})}))


(deftest migrating-a-child-preserves-the-global-slot-and-the-parent-reader
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})]
    (let [{:keys [owner prepared records]} (fixture/fixture [{:name :box :type {:items [:list :text]}}] :box)
          field (ids/slot-id owner :items)
          base (-> (pg/create-storage (th/get-container-config *container*))
                   (sp/initialize-with-cleanup! (schemas/full-schema)))]
      (try
        (let [main (vs/wrap-with-versioning base)
              _ (composition/sync-primitives! main)
              _ (composition/write-records! main (parse/parse-prepared-module prepared) {})
              before (branch-state main owner field)
              child (vs/switch-branch main (:id (vs/create-branch! main "precise")))
              _ (composition/write-records! child records {})
              migrated (branch-state child owner field)]
          (is (= before (branch-state main owner field)))
          (is (= (ids/primitive-fn-id :sequence) (:field before) (:field migrated)))
          (is (= (:members before) (:members migrated)))
          (is (= {:items :sequence} (:type before)))
          (is (= {:items [:list :text]} (:type migrated)))
          (is (= {:items ["good"]} (:valid before) (:valid migrated)))
          (is (= {:items [false]} (:non-text before)))
          (is (= :execution-error/type-mismatch (:non-text migrated)))
          (is (= {:items nil} (:omitted before) (:omitted migrated))))
        (finally (sp/close base))))))
