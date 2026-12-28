(ns ^:integration ^:serial graphden.packages.registry-ui-extension-test
  "A two-component editor extension crosses a package boundary by graph reference."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.entities.delete-batch :as deletion]
    [graphden.editor.component-config :as config]
    [graphden.editor.component-creation :as creation]
    [graphden.editor.component-export-fixture :as export-fixture]
    [graphden.editor.components :as components]
    [graphden.editor.preference-write :as preferences]
    [graphden.executor.browser-source :as source]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry-core]
    [graphden.packages.loader :as loader]
    [graphden.packages.records :as records]
    [graphden.packages.registry-fixture :as rf]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router.epoch :as epoch]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.seams :as seams]
    [graphden.test-infra.shared-bootstrap :as sb]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once seams/isolated-seams-fixture)


(defn- with-project
  [database run]
  (exec/with-isolated-rich-types
    (fn []
      ;; Each project starts with only its installed package signatures.
      (reset! registry-core/*rich-types-override*
              (sb/ensure-swept-rich-types! ["core" "web" "app" "registry" "mcp"]))
      ((rf/bootstrap-fixture database) run))))


(defn- add-component!
  [parent component]
  (let [ctx (:ctx rf/*bootstrap*)
        command {:owner (tenancy/current-user-id) :namespace-id (str parent) :component component}
        preview (creation/preview ctx command)
        result (when (:ok preview) (creation/apply! ctx (:request preview)))]
    (is (:ok preview) (pr-str preview))
    (is (and (:ok result) (:committed result) (not (:publication-incomplete? result))) (pr-str result))
    (is (= (:manifest preview) (:manifest result)))
    (:manifest result)))


(defn- selection
  [storage id]
  {:fn-id (str id) :branch-id (str (vs/current-branch-id storage)) :org (tenancy/current-org)})


(defn- configuration
  [ctx id]
  (source/with-context-snapshot
    ctx (:storage ctx)
    (fn [storage authorize!]
      (config/configuration (source/collect-manifest storage id authorize!) id))))


(defn- view-paths
  [manifests]
  (into {} (for [{:keys [component namespaces]} manifests
                 {:keys [name path]} namespaces
                 :when (= name component)]
             [(keyword component) path])))


(defn- expected-configuration
  [{:keys [keymap appearance]}]
  {:keymap {:view (records/fn-id keymap :keymap-view)}
   :appearance {:view (records/fn-id appearance :appearance-view)}})


(defn- export-extension!
  [root]
  (let [storage (rf/storage)
        parent (get (loader/sync-namespaces! storage [root]) root)
        _ (epoch/seed-watermark! storage)
        keymap (add-component! parent "keymap")
        selected (selection storage (get-in keymap [:roots :configuration-id]))]
    (is (= :saved (preferences/write! storage "components" selected true (:expected-preference keymap))))
    (epoch/seed-watermark! storage)
    (let [appearance (add-component! parent "appearance")
          id (parse-uuid (get-in appearance [:roots :configuration-id]))
          path (get-in appearance [:namespaces 0 :path])
          paths (view-paths [keymap appearance])
          functions (into (:functions keymap) (:functions appearance))
          names (set (map :name functions))]
      (is (contains? names "appearance-title"))
      (is (contains? names "keymap-view"))
      (is (= id (records/fn-id path :ui)))
      (is (= #{:keymap :appearance} (set (keys paths))))
      (is (= (expected-configuration paths) (configuration (:ctx rf/*bootstrap*) id)))
      (let [bundle (rf/run-named "export-namespace" {:root root})]
        (is (= root (:namespace bundle)))
        (is (<= (count functions) (count (:fns bundle)))
            "The export includes both cohorts and their anonymous expression functions")
        (is (seq (:dependencies bundle)))
        (is (some #(= [path :ui] ((juxt :namespace :name) %)) (:fns bundle)))
        {:bundle bundle :path path :views paths :source-id id}))))


(defn- check-personal-exports!
  [ctx root-id]
  (let [storage (:storage ctx)
        prepared (export-fixture/prepare! ctx root-id)
        failure components/failure-facts
        diagnostic (atom nil)]
    (is (:committed prepared))
    (is (empty? (:publication-warnings prepared)))
    (with-redefs [components/failure-facts
                  (fn [error]
                    (reset! diagnostic (select-keys (ex-data error) [:type :reason :stage]))
                    (failure error))]
      (doseq [component ["keymap" "appearance"]]
        (reset! diagnostic nil)
        (let [exported (export-fixture/export! ctx root-id component)]
          (is (:ok exported) (str component " " @diagnostic)))))
    ;; Remove the ordinary root before testing the preference-only pin guards.
    (let [ids (:functions prepared)
          receipts (mapv #(select-keys % [:id :name :namespace-id]) (vals (sp/read-entities storage :fn ids)))
          result (deletion/delete-receipts! ctx receipts)]
      (is (= (set ids) (set (:deleted result))))
      (is (empty? (:already-absent result))))))


(defn- check-pin!
  [pkg-name own]
  (let [storage (rf/storage)
        pin (first (sp/query-entities storage :package-install {:package-name pkg-name}))
        uninstall #(rf/request! :_uninstall-handler
                                {:request-method :delete
                                 :query-params {"name" pkg-name "expected-id" (str (:id pin))}
                                 :headers {}})]
    (is (uuid? (:id pin)))
    (is (= 409 (:status (uninstall))) "An active personal root keeps its package pin")
    (sp/delete-entity storage :ui-pref (:id own))
    (let [other (sp/create-entity storage :ui-pref
                                  {:owner-id "another-owner" :key "components" :value (:value own)})]
      (is (= 409 (:status (uninstall))) "Another owner's selection also keeps the pin")
      (sp/delete-entity storage :ui-pref (:id other)))
    (is (= 200 (:status (uninstall))) "Unpin succeeds after both selections are cleared")
    (is (nil? (sp/read-entity storage :package-install (:id pin))))))


(deftest two-component-package-installs-and-selects-in-another-project
  (let [root "sharing.ui-extension"
        args {:pkg-name "sharing.keyboard-and-appearance" :pkg-version "1.0.0"}
        {:keys [bundle path views source-id]} (with-project "registry-ui-extension-sender" #(export-extension! root))
        installed-path #(str root "@1-0-0" (subs % (count root)))
        root-id (records/fn-id (installed-path path) :ui)]
    (with-project "registry-ui-extension-recipient"
      (fn []
        (let [ctx (:ctx rf/*bootstrap*)
              storage (:storage ctx)]
          (is (nil? (sp/read-entity storage :fn source-id)))
          (is (nil? (sp/read-entity storage :fn root-id)))
          (is (:ok (rf/run-named "publish-package" (assoc args :bundle bundle))))
          (is (:ok (rf/run-named "install-package" args)))
          (is (some? (sp/read-entity storage :fn root-id)))
          (is (= (expected-configuration (update-vals views installed-path)) (configuration ctx root-id))
              "Both role references point to the recipient's versioned copies")
          (let [own (sp/create-entity storage :ui-pref
                                      {:owner-id (tenancy/current-user-id) :key "components"
                                       :value (selection storage root-id)})]
            (check-personal-exports! ctx root-id)
            (rf/with-routes #(check-pin! (:pkg-name args) own))))))))
