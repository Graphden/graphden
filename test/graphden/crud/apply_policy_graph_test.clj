(ns ^:integration ^:serial graphden.crud.apply-policy-graph-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.entities :as entities]
    [graphden.executor.test-setup :as setup]
    [graphden.test-infra.graph-harness :as gh]))


(use-fixtures :once (setup/create-container-fixture)
  (gh/graph-fixture (str (ns-name *ns*))))


(deftest guarded-outcomes-keep-success-and-authority-rejections
  (doseq [outcome [{:created (random-uuid) :type-warnings [{:reason "warning"}]}
                   {:updated (random-uuid) :dependent-type-warning-count 2}
                   {:error "Denied" :http-status 403}
                   {:error "Collision" :http-status 409}
                   {:error "Secret flow refused"}]]
    (is (= outcome (gh/exec-name :_apply-response {:outcome outcome :fallback "Fallback"}))))
  (is (= {:error "Failed to create fn"}
         (gh/exec-name :_apply-response
                       {:outcome {:error :crud/write-failed} :fallback "Failed to create fn"}))))


(deftest safe-rejection-facts-select-wire-status-after-rollback
  (doseq [[facts status] [[{:kind :package} 403] [{:kind :secret-leaf} 403]
                          [{:kind :validation} 400] [{:kind :validation :status 409} 409]
                          [{:kind :storage :duplicate-key? true :status 500} 409]
                          [{:kind :storage :status 404} 404]
                          [{:kind :storage :include-null-status? true} nil]]]
    (is (= {:error "Safe reason" :http-status status}
           (gh/exec-name :_apply-response
                         {:outcome {:error "Safe reason" :write-rejection facts} :fallback "Fallback"}))))
  (is (= {:error "Fallback"}
         (gh/exec-name :_apply-response
                       {:outcome {:error :crud/write-failed :write-rejection {:kind :storage}}
                        :fallback "Fallback"}))))


(deftest form-graphs-assemble-the-exact-atomic-input
  (let [id (random-uuid)
        form {:rename-to "renamed"}
        data {:name "example"}
        args {:entity-type "fn" :entity-data data :type-str "fn" :form-data form}
        calls (atom [])]
    (with-redefs [entities/apply-create-core
                  (fn [parsed _ctx] (swap! calls conj parsed) {:error :crud/write-failed})
                  entities/apply-update-core
                  (fn [parsed _ctx] (swap! calls conj parsed) {:error :crud/write-failed :http-status nil})]
      (is (= {:error "Failed to create fn"} (gh/exec-name :try-apply-create args)))
      (is (= {:error "Failed to update entity" :http-status nil}
             (gh/exec-name :try-apply-update (assoc args :id-uuid id)))))
    (is (= [(assoc args :entity-type :fn) (assoc args :entity-type :fn :id-uuid id)] @calls))))
