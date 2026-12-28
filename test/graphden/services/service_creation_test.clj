(ns ^:integration graphden.services.service-creation-test
  "Proposed service UUIDs pass the ordinary graph form parser and SQL insert.
   A retry cannot update an existing service, and malformed UUIDs fail early."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records :as records]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.golden-app :as golden]
    [graphden.test-infra.graph-harness :as harness]))


(use-fixtures :once (golden/fixture (ns-name *ns*)))


(defn- parsed
  [parser data]
  (let [{:keys [ctx storage]} golden/*bootstrap*]
    (setup/exec-with-storage ctx storage (golden/fn-id parser) {:form-data data})))


(deftest create-identity-parsing-never-changes-the-update-contract
  (let [id (random-uuid)]
    (is (= id (:id (parsed :parse-service-create-from-form {:create-id (str id)}))))
    (is (not (contains? (parsed :parse-service-create-from-form {}) :id)))
    (doseq [value [nil "" "not-a-uuid"]]
      (is (thrown? Exception (parsed :parse-service-create-from-form {:create-id value}))))
    (is (not (contains? (parsed :parse-service-from-form {:create-id (str id)}) :id))
        "The ordinary PUT field parser cannot change service identity")))


(deftest service-form-creation-rejects-an-existing-proposed-identity
  (let [{:keys [ctx storage]} golden/*bootstrap*
        _ (setup/sync-and-invalidate! ctx storage
                                      [{:name :service-identity-body :parent :const :bind {:value [:value true]}}
                                       {:name :service-identity-worker :parent :future
                                        :bind {:body [:ref :service-identity-body]}}])
        fn-id (records/fn-id nil :service-identity-worker)
        id (random-uuid)
        form {:create-id (str id) :fn-id (str fn-id) :enabled? "false"
              :restart-policy "never" :cardinality "singleton"}
        create #(setup/exec-with-storage
                  ctx storage (golden/fn-id :try-apply-create)
                  {:entity-type "service" :type-str "service" :form-data %
                   :entity-data (parsed :parse-service-create-from-form %)})]
    (try
      (is (= id (:created (create form))))
      (let [original (sp/read-entity storage :service id)
            again (create (assoc form :enabled? "true"))]
        (is (= 409 (:http-status again)))
        (is (string? (:error again)))
        (is (= original (sp/read-entity storage :service id)))
        (is (false? (:enabled? original))))
      (finally
        (when (sp/read-entity storage :service id) (sp/delete-entity storage :service id))))))


(defn- instances-response
  [service-id]
  (binding [harness/*graph* golden/*bootstrap*]
    (harness/via-route :partial-service-instances :_partial-service-instances-handler
                       {:uri "/partials/service-instances" :request-method :get
                        :query-string (str "service-id=" service-id)})))


(deftest service-instances-partial-reads-only-the-requested-identity
  (let [{:keys [ctx storage]} golden/*bootstrap*
        _ (setup/sync-and-invalidate! ctx storage
                                      [{:name :instance-read-body :parent :const :bind {:value [:value true]}}
                                       {:name :instance-read-worker :parent :future
                                        :bind {:body [:ref :instance-read-body]}}])
        fn-id (records/fn-id nil :instance-read-worker)
        services (mapv (fn [_]
                         (sp/create-entity storage :service
                                           {:fn-id fn-id :enabled? false
                                            :restart-policy :never :cardinality :singleton}))
                       (range 2))
        [first-service second-service] services
        now (java.time.Instant/now)
        instance (sp/create-entity storage :service-instance
                                   {:service-id (:id first-service) :executor-id "<pod>"
                                    :host "host-one" :port 9090 :started-at now :seen-at now})]
    (try
      (let [html (:body (instances-response (:id first-service)))]
        (is (str/includes? html (str "data-service-id=\"" (:id first-service) "\"")))
        (is (str/includes? html "data-instance-count=\"1\""))
        (is (str/includes? html "host-one:9090"))
        (is (str/includes? html "&lt;pod&gt;"))
        (is (not (str/includes? html "<pod>"))))
      (let [html (:body (instances-response (:id second-service)))]
        (is (str/includes? html "data-instance-count=\"0\""))
        (is (not (str/includes? html "host-one"))))
      (doseq [invalid ["" "not-a-uuid"]]
        (is (thrown? Exception (instances-response invalid))))
      (sp/delete-entity storage :service-instance (:id instance))
      (is (str/includes? (:body (instances-response (:id first-service)))
                         "data-instance-count=\"0\""))
      (finally
        (when (sp/read-entity storage :service-instance (:id instance))
          (sp/delete-entity storage :service-instance (:id instance)))
        (doseq [service [first-service second-service]]
          (sp/delete-entity storage :service (:id service)))))))
