(ns ^:integration ^:serial graphden.editor.inherited-input-integration-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.entities.delete-batch :as deletion]
    [graphden.crud.entities.input-references :as input-refs]
    [graphden.editor.cohort-preparation :as cohort]
    [graphden.editor.config-preparation :as preparation]
    [graphden.editor.config-templates :as templates]
    [graphden.executor.browser-input :as browser-input]
    [graphden.executor.browser-source :as source]
    [graphden.executor.source-contract :as contract]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.editor-constructors :as constructors]
    [graphden.input.editor-projections :as projections]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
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
        functions (sp/read-entities storage :fn [(:id base) (:return-type-fn-id base) (:input-type-fn-id base) parent input])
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
                           (is (= [(:id row)] (:functions (preparation/create-records! storage records)))))))
    (source/with-context-snapshot
      ctx storage
      (fn [fixed authorize!]
        (let [graph (source/collect-manifest fixed (:id row) authorize!)
              child (first (filter #(= (:id row) (:id %)) (:fns graph)))]
          (is (= input (:input-type-fn-id child)))
          (is (= [parent] (:parent-ids child)))
          (is (empty? (sp/query-entities fixed :input-binding {:fn-id (:id row)}))))))
    (let [fork (vs/create-branch! storage "input-edit")
          branch (vs/->VersionedStorage (vs/unwrap storage) (:id fork))
          fork-ctx {:stock-application-source installed}
          read! #(source/with-context-snapshot fork-ctx branch
                                               (fn [fixed authorize!]
                                                 (source/collect-manifest fixed (:id row) authorize!)))
          other (:id (sp/create-entity branch :fn {:name "fork-input"}))]
      (is (some #(and (= (:id row) (:id %)) (= input (:input-type-fn-id %))) (:fns (read!))))
      (binding [access/*package-input-types* {(:id row) other}]
        (sp/update-entity branch :fn (:id row) {:input-type-fn-id other}))
      (is (= :type-source-mismatch
             (try (read!)
                  (catch clojure.lang.ExceptionInfo error (:reason (ex-data error))))))
      (is (= input (:input-type-fn-id (sp/read-entity storage :fn (:id row))))))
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


(defn- exercise-projection!
  [storage catalog parent home field type-id]
  (let [id (random-uuid)
        alias-id (ids/slot-id id :values)
        records (projections/declare-inputs
                  [{:kind :fn :id id :name "local" :namespace-id home :parent-ids [parent]}
                   {:kind :slot :id alias-id :name "values" :type-fn-id type-id :required false :source-slot-id field}
                   {:kind :fn-slot :id (ids/fn-slot-id id alias-id) :fn-id id :slot-id alias-id :position 0}
                   {:kind :binding :id (ids/binding-id id field) :fn-id id :slot-id field
                    :type-override-fn-id type-id :value-present false}])]
    (binding [source/*installed-inputs* catalog]
      (writer/with-write [storage :graph]
                         (is (= [id] (:functions (preparation/create-records! storage records)))))
      (let [graph (source/capture-nodes storage [id] (constantly nil))]
        (is (= [alias-id] (mapv :slot-id (:fn-slots graph))))
        (is (= [field] (mapv :slot-id (:bindings graph))))
        (is (= [id] (mapv :fn-id (:fn-slots graph))))
        (is (thrown? clojure.lang.ExceptionInfo
              (browser-input/check! catalog (assoc-in graph [:slots 0 :name] "other"))))))))


(defn- exercise-list!
  [storage detach?]
  (let [home (sp/create-entity storage :ns {:name "personal"})
        parent (ids/fn-id "core.collections" :list)
        field (ids/slot-id parent :items)
        input (random-uuid)
        owner (random-uuid)
        binding-id (ids/binding-id owner field)
        sequence-id (ids/primitive-fn-id :sequence)
        native {:id parent :name "list" :input-type-fn-id input :return-type-fn-id sequence-id}
        child {:id owner :name "entries" :namespace-id (:id home) :parent-ids [parent] :input-type-fn-id input}
        edge {:id binding-id :fn-id owner :slot-id field :kind :binding :list-append true :value-present false}
        items (mapv (fn [position value]
                      {:kind :binding-list-item :binding-id binding-id :position position
                       :id (ids/binding-list-item-id binding-id position) :value value})
                    (range) [:view false nil "text"])
        installed {:native-constructors {parent {:kind :lists :fields #{field}}}
                   :native-list-fields {field {:parent parent :type [:list :any] :type-id sequence-id}}
                   :fns {parent native input {:id input}} :slots {field {:type-fn-id sequence-id}}
                   :members {input [{:slot-id field}]}}
        records (into [(assoc child :kind :fn) edge] items)]
    (when-not (sp/read-entity storage :fn sequence-id) (sp/create-entity storage :fn {:id sequence-id :name "sequence"}))
    (sp/create-entity storage :fn {:id input :name "list-input"})
    (binding [access/*package-input-types* {parent input owner input}]
      (sp/create-entity storage :fn native))
    (sp/create-entity storage :slot {:id field :name "items" :type-fn-id sequence-id})
    (sp/create-entity storage :fn-slot {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position 0})
    (binding [source/*installed-inputs* installed]
      (writer/with-write [storage :graph]
                         (is (= [owner] (:functions (preparation/create-records! storage records))))))
    (let [read! (fn [kind requested] (vals (sp/read-entities storage kind (vec requested))))
          query! (fn [kind requested] (sp/query-entities storage kind {:fn-id (vec requested)}))
          edges (query! :input-binding [owner])
          stored (sp/read-entity storage :fn owner)
          catalog (assoc installed :bindings {}
                         :fns (sp/read-entities storage :fn [input parent])
                         :slots (sp/read-entities storage :slot [field])
                         :members {input (query! :fn-slot [input])})
          graph (binding [source/*installed-inputs* catalog]
                  (source/capture-nodes storage [owner] (constantly nil)))]
      (is (= (mapv :value items) (mapv :value (:list-items graph))))
      (is (= [binding-id] (mapv :id (:bindings graph))))
      (is (= [binding-id] (mapv :id edges)))
      (is (thrown? clojure.lang.ExceptionInfo
            (browser-input/check! catalog (assoc-in graph [:list-items 0 :value] :different))))
      (is (thrown? clojure.lang.ExceptionInfo
            (browser-input/check! catalog (update graph :bindings #(mapv (fn [b] (with-meta b nil)) %)))))
      (exercise-projection! storage catalog parent (:id home) field sequence-id)
      (let [helpers (keys (browser-input/generated-owners catalog graph))]
        (is (= 2 (count helpers)))
        (binding [source/*installed-inputs* catalog]
          (writer/with-write [storage :graph]
                             (let [receipt [(select-keys stored [:id :name :namespace-id])]
                                   validated (deletion/validate-locked! storage receipt)]
                               (is (= (conj (set helpers) owner) (set (keys (:rows validated)))))))))
      (is (= [[edge items]] (constructors/collect installed {owner stored} edges (constantly nil) read! query!)))
      (is (thrown? clojure.lang.ExceptionInfo (constructors/collect installed {owner stored} edges (constantly :bare-type) read! query!)))
      (when detach?
        (let [link (rows/normalize (first edges))
              helpers (keys (browser-input/generated-owners catalog graph))]
          (writer/with-write [storage :graph]
                             (binding [vs/*tombstone-delete?* true]
                               (access/with-binding-write owner binding-id #(sp/delete-entity storage :input-binding binding-id))
                               (input-refs/retire-constructor! storage stored link)))
          (is (empty? (read! :fn helpers)) "Replacing the list leaves no anonymous implementation")
          (is (some? (sp/read-entity storage :fn owner)))))
      (binding [source/*installed-inputs* catalog]
        (writer/with-write [storage :graph]
                           (let [deleted (deletion/delete-locked! storage [(select-keys stored [:id :name :namespace-id])])]
                             (is (= [owner] (get-in deleted [:result :deleted]))))))
      (is (empty? (read! :fn (conj (keys (browser-input/generated-owners catalog graph)) owner))))
      (is (= input (:id (sp/read-entity storage :fn input)))))))


(deftest ordered-inputs-round-trip-on-versioned-storage
  (let [storage (setup/create-versioned-test-storage)]
    (try
      (exercise-list! storage false)
      (finally (sp/close storage)))))


(deftest detached-list-retires-its-private-constructor
  (let [storage (setup/create-versioned-test-storage)]
    (try
      (exercise-list! storage true)
      (finally (sp/close storage)))))


(deftest borrowed-browser-input-captures-the-stored-callback
  (let [storage (setup/create-versioned-test-storage)]
    (try
      (let [home (sp/create-entity storage :ns {:name "personal"})
            parent (ids/fn-id "core.logic" :const)
            field (ids/slot-id parent :value)
            owner (random-uuid)
            input (:id (sp/create-entity storage :fn {:name "callback-input"}))]
        (binding [access/*package-input-types* {parent input owner input}]
          (sp/create-entity storage :fn {:id parent :name "const" :input-type-fn-id input})
          (sp/create-entity storage :fn {:id owner :name "label" :namespace-id (:id home)
                                         :parent-ids [parent] :input-type-fn-id input :lambda-params []}))
        (sp/create-entity storage :slot {:id field :name "value" :type-fn-id (ids/primitive-fn-id :any)})
        (sp/create-entity storage :fn-slot {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position 0})
        (let [edge (setup/create-input! storage owner [field] {:expression-kind "value" :value-present true :value ["Settings"]})
              installed {:fns (sp/read-entities storage :fn [input parent])
                         :slots (sp/read-entities storage :slot [field])
                         :members {input (sp/query-entities storage :fn-slot {:fn-id input})} :bindings {}}]
          (source/with-context-snapshot
            {:stock-source installed} storage
            (fn [fixed authorize!]
              (let [graph (source/capture-nodes fixed [owner] authorize!)]
                (is (= [[]] (mapv :lambda-params (:fns graph))))
                (is (= [[(:id edge) owner field ["Settings"]]]
                       (mapv (juxt :id :fn-id :slot-id :value) (:bindings graph))))
                (is (thrown? clojure.lang.ExceptionInfo
                      (browser-input/check! installed (assoc-in graph [:bindings 0 :value] ["changed"])))))))))
      (finally (sp/close storage)))))
