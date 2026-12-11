(ns ^:integration ^:serial graphden.input.offline-annotations-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.structured-run :as structured-run]
    [graphden.executor.composition.core :as composition]
    [graphden.executor.context :as context]
    [graphden.executor.interface :as executor]
    [graphden.executor.runtime :as runtime]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.packages.loader :as loader]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (setup/create-container-fixture))


(deftest original-type-annotation-reaches-each-nested-reader
  (binding [access/*offline?* true]
    (let [storage (setup/create-versioned-test-storage)
          base (vs/unwrap storage)
          module "test.scoped-annotations"
          fid (partial ids/fn-id module)
          owner (fid :annotated)
          field (ids/slot-id (fid :read-payload) :payload)
          id (ids/binding-id owner field)
          declarations [{:name :join-payloads :args {:left {:type :text} :right {:type :text}} :return-type :text}
                        {:name :read-payload :args {:payload {:type :text}} :return-type :text}
                        {:name :relay-payloads :parent :join-payloads :args {:left :read-payload :right :read-payload}}
                        {:name :annotated :parent :relay-payloads
                         :args {:payload {:as :payload :type :text :description "Shared text payload."}}}]
          forms (mapv #(assoc % :namespace module) declarations)
          impls {:join-payloads (fn [args _] (str (runtime/resolve-arg args :left) "|" (runtime/resolve-arg args :right)))
                 :read-payload (fn [args _] (runtime/resolve-arg args :payload))}
          packages {:fn-defs (filterv #(not (impls (:name %))) forms)
                    :base-fn-defs (into {} (keep #(when (impls (:name %)) [(:name %) (assoc % :impl (impls (:name %)))])) forms)}
          records (parse/parse-prepared-module (parse/prepare-module forms {} {}))
          signatures (into {} (for [{:keys [name args]} forms :when (impls name)]
                                [(fid name) {:fn-id (fid name) :namespace module :name name :args (update-vals args :type)
                                             :return :text :effects #{} :execution #{:jvm-server}}]))
          new-ctx #(context/create-context {:storage storage :base-fns (with-meta impls {::owned/native-signatures signatures})})]
      (try
        (owned/record-owned-impls! (into {} (map (fn [[n impl]] [(fid n) impl])) impls))
        (sp/create-entity storage :fn {:id (ids/primitive-fn-id :text) :name "text"})
        (composition/write-records! storage records (loader/sync-namespaces! storage #{module}))
        (with-redefs [loader/load-packages (constantly packages)]
          (let [source (offline/snapshot base)
                before (executor/execute-with-named-args (new-ctx) owner {:payload "value"})
                build #(offline/artifact % {:package-names ["test"]})
                artifact (build source)
                plan (:plan artifact)
                rows (filter #(and (= owner (:fn-id %)) (= [field] (:target-path %))) (get-in plan [:additions :input-binding]))
                original (some #(when (= id (:binding-id %)) %) (:binding-version source))
                corrupted (update source :binding-version conj
                                  (assoc original :id (random-uuid) :description "Earlier annotation."))]
            (is (= "value|value" before))
            (is (empty? (:exceptions plan)) (pr-str (:exceptions plan)))
            (is (= 2 (count (set (map :scope-path rows)))))
            (is (some #(= id (:id %)) rows))
            (is (every? #(= [(ids/primitive-fn-id :text) "Shared text payload." nil]
                            ((juxt :type-override-fn-id :description :expression-kind) %)) rows))
            (is (some #(= [:cross-reference-input id] ((juxt :code :id) %))
                      (get-in (build corrupted) [:plan :exceptions])))
            (when (empty? (:exceptions plan))
              (is (= {:status :applied} (offline/apply! base artifact)))
              (let [ctx (new-ctx)
                    args {:left {:payload "value"} :right {:payload "value"}}
                    run (:invoke (structured-run/plan ctx owner args))]
                (is (= before (run args ctx))))
              (is (= {:status :restored} (offline/restore! base artifact)))
              (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))))
        (finally (sp/close storage))))))
