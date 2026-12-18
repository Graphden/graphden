(ns graphden.editor.root-migration-templates-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [graphden.editor.root-legacy :as legacy]
    [graphden.editor.root-migration-templates :as templates]))


(defn- refusal-reason
  [configuration]
  (try (templates/definitions "migration-invalid" configuration)
       nil
       (catch clojure.lang.ExceptionInfo error (:reason (ex-data error)))))


(deftest legacy-role-assoc-parents-follow-shipped-component-chain
  (doseq [[component {:keys [roles]}] legacy/components]
    (is (= (set roles)
           (set (keys (templates/role-assoc-parents component))))))
  (is (= :app.ui-appearance/_view-assoc
         (get (templates/role-assoc-parents :appearance) :view)))
  (is (= :app.ui-appearance/appearance-root-component
         (templates/root-component-return-type :appearance)))
  (is (= :app.ui-account-menu/_root-view-assoc
         (get (templates/role-assoc-parents :account-menu) :view))))


(deftest migration-declarations-reference-only-changed-role-identities
  (let [root "migration-probe"
        menu-view (random-uuid)
        catalog-view (random-uuid)
        catalog-query (random-uuid)
        status-view (random-uuid)
        path-view (random-uuid)
        feedback-view (random-uuid)
        selected {:account-menu {:initial (legacy/default-role-id :account-menu :initial)
                                 :view menu-view}
                  :tutorial-catalog {:view catalog-view :query catalog-query}
                  :execution-status {:view status-view}
                  :execution-path {:view path-view}
                  :feedback {:view feedback-view}}
        {:keys [definitions references overrides]} (templates/definitions root selected)
        by-name (into {} (map (juxt :name identity)) definitions)]
    (is (= {:account-menu {:view menu-view}
            :tutorial-catalog {:view catalog-view :query catalog-query}
            :execution-status {:view status-view}
            :execution-path {:view path-view}
            :feedback {:view feedback-view}} overrides))
    (is (= {(keyword root "_migration-account-menu-view-source") menu-view
            (keyword root "_migration-tutorial-catalog-view-source") catalog-view
            (keyword root "_migration-tutorial-catalog-query-source") catalog-query
            (keyword root "_migration-execution-status-view-source") status-view
            (keyword root "_migration-execution-path-view-source") path-view
            (keyword root "_migration-feedback-view-source") feedback-view}
           references))
    (is (= #{:_migration-account-menu-view-wrapper
             :_migration-tutorial-catalog-view-wrapper
             :_migration-tutorial-catalog-query-wrapper
             :_migration-execution-status-view-wrapper
             :_migration-execution-path-view-wrapper
             :_migration-feedback-view-wrapper}
           (set (map :name (filter #(str/ends-with? (name (:name %)) "-wrapper") definitions)))))
    (is (= (keyword root "_migration-account-menu-view-source")
           (get-in by-name [:_migration-account-menu-view-base :parent])))
    (is (= :assoc
           (get-in by-name [:_migration-account-menu-view-wrapper :parent])))
    (is (= (keyword root "_migration-account-menu-view-base")
           (get-in by-name [:_migration-account-menu-view-wrapper :args :map])))
    (is (= (keyword root "_migration-account-menu-view-common-tree")
           (get-in by-name [:_migration-account-menu-view-wrapper :args :value])))
    (is (= :app.ui-account-menu/_root-common-tree
           (get-in by-name [:_migration-account-menu-view-common-tree :args :default])))
    (is (= [:input]
           (get-in by-name [:_migration-account-menu-view-wrapper :lambda-params])))
    (is (= :call (get-in by-name [:editor-root :parent])))
    (is (= (count definitions) (count (distinct (map :name definitions)))))))


(deftest missing-or-unchanged-legacy-roles-inherit-the-shipped-root
  (let [empty-plan (templates/definitions "migration-empty" {})
        default-plan (templates/definitions
                       "migration-default"
                       {:fn-picker {:view (legacy/default-role-id :fn-picker :view)}})]
    (is (= {} (:overrides empty-plan) (:overrides default-plan)))
    (is (= [] (vec (keys (:references empty-plan)))))
    (is (= [:editor-root] (mapv :name (:definitions empty-plan))))
    (is (= :app.ui-config/component-editor-root
           (get-in empty-plan [:definitions 0 :args :func :ref])))))


(deftest known-components-outside-the-root-bridge-stay-with-the-ordinary-configuration
  (let [selected {:inspector {:view (random-uuid)}
                  :tutorial-catalog {:view (legacy/default-role-id :tutorial-catalog :view)}}]
    (is (= {} (:overrides (templates/definitions "migration-other" selected))))))


(deftest unsupported-legacy-roles-refuse-before-building-a-root
  (is (= :invalid-configuration
         (refusal-reason {:fn-picker {:view "not-a-uuid"}})))
  (is (= :invalid-configuration
         (refusal-reason {:tutorial-catalog {:update (random-uuid)}})))
  (is (= :invalid-configuration
         (refusal-reason {:unknown-component {:view (random-uuid)}})))
  (is (= :invalid-configuration
         (refusal-reason {:account-menu "not-a-role-map"}))))


(deftest structured-role-readers-distinguish-values-from-function-identities
  (let [row {:bind {:key [:value :view] :map [:ref :app.ui-example/previous]}}]
    (is (= :view (#'templates/role-field row :key :value)))
    (is (= :app.ui-example/previous (#'templates/role-field row :map :ref)))
    (is (nil? (#'templates/role-field row :map :value)))
    (is (nil? (#'templates/role-field row :key :ref)))))
