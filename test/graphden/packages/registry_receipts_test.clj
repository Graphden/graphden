(ns ^{:cost :heavy} graphden.packages.registry-receipts-test
  "Committed package receipts and UUID-conditional cleanup through real graph handlers."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.registry-fixture :as rf :refer [*bootstrap* run-named storage]]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.graph-harness :as graph]
    [graphden.test-infra.seams :as ts]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once ts/isolated-seams-fixture (rf/bootstrap-fixture "registry-receipts-test"))


(def ^:private routes
  {:create-branch-handler [:api-branches-root "/branches"]
   :list-branches-handler [:api-branches-root "/branches"]
   :delete-branch-handler [:api-branch-by-ref "/branches/:ref"]
   :delete-entity-handler [:entity-by-id "/:type/:id"]
   :_uninstall-handler [:api-packages-uninstall "/packages/uninstall"]
   :withdraw-package-handler [:api-packages-withdraw "/packages/withdraw"]
   :publish-package-handler [:api-packages-publish "/packages/publish"]})


(defn- request!
  [bootstrap handler request]
  (let [[route path] (routes handler)]
    (binding [graph/*graph* bootstrap]
      ((graph/route-handler route handler (:request-method request) path)
       (merge {:uri path} request)))))


(defn- delete-request
  [params]
  {:request-method :delete :query-params params :headers {}})


(defn- publish-version!
  [name version value]
  (run-named "publish-package"
             {:pkg-name name :pkg-version version
              :bundle {:namespace name :namespaces [name]
                       :fns [{:namespace name :name :receipt-leaf :parent :core.logic/const :bind {:value [:value value]}}]
                       :dependencies [] :package-dependencies [] :secrets [] :secret-paths-included? false}}))


(deftest install-update-receipts-describe-actual-created-namespace-and-written-pin
  (let [name "receipt-demo"
        first-release (publish-version! name "1.0.0" 1)
        second-release (publish-version! name "1.0.1" 2)
        installed (run-named "install-package" {:pkg-name name :pkg-version "1.0.0"})
        namespaces (:created-namespaces installed)
        pin (:pin installed)]
    (is (true? (:ok installed)))
    (is (= (:id first-release) (str (:package-version-id installed))))
    (is (= (:content-hash first-release) (:content-hash installed)))
    (is (= ["receipt-demo@1-0-0"] (mapv :name namespaces)))
    (doseq [row namespaces]
      (is (= row (select-keys (sp/read-entity (storage) :ns (:id row)) [:id :name :parent-id]))))
    (is (= pin (select-keys (sp/read-entity (storage) :package-install (:id pin))
                            [:id :package-name :version :branch-id])))
    (is (= (str (:id pin)) (:id (first (filter #(= name (:package-name %))
                                               (run-named "list-installed-packages" {}))))))
    (let [retry (run-named "install-package" {:pkg-name name :pkg-version "1.0.0"})
          updated (run-named "update-package-version" {:pkg-name name :pkg-version "1.0.1"})
          rolled-back (run-named "update-package-version" {:pkg-name name :pkg-version "1.0.0"})]
      (is (empty? (:created-namespaces retry)) "idempotent install claims no existing namespace")
      (is (= (:id pin) (get-in retry [:pin :id])))
      (is (= ["receipt-demo@1-0-1"] (mapv :name (:created-namespaces updated))))
      (is (= (:id second-release) (str (:package-version-id updated))))
      (is (= (:id pin) (get-in updated [:pin :id]) (get-in rolled-back [:pin :id])))
      (is (empty? (:created-namespaces rolled-back)) "rollback reuses its prior materialization"))))


(deftest cleanup-with-wrong-uuid-cannot-remove-a-pin-or-release
  (let [name "receipt-cleanup"
        release (publish-version! name "1.0.0" 1)
        installed (run-named "install-package" {:pkg-name name :pkg-version "1.0.0"})
        pin-id (get-in installed [:pin :id])
        wrong (str (random-uuid))
        uninstall (fn [id]
                    (request! *bootstrap* :_uninstall-handler
                              (delete-request {"name" name "expected-id" (str id)})))
        withdraw (fn [id]
                   (request! *bootstrap* :withdraw-package-handler
                             (delete-request {"name" name "version" "1.0.0"
                                              "expected-id" (str id)})))]
    (is (= 409 (:status (uninstall wrong))))
    (is (some? (sp/read-entity (storage) :package-install pin-id)))
    (is (= 200 (:status (uninstall pin-id))))
    (is (nil? (sp/read-entity (storage) :package-install pin-id)))
    (let [rejected (withdraw wrong)]
      (is (= 409 (:status rejected)))
      (is (= "identity-changed" (:reason (json/parse-string (:body rejected) true)))))
    (is (some? (sp/read-entity (storage) :package-version (parse-uuid (:id release)))))
    (is (= 200 (:status (withdraw (:id release)))))
    (is (nil? (sp/read-entity (storage) :package-version (parse-uuid (:id release)))))))


(defn- bootstrap-on
  [branch-id]
  (let [view (vs/switch-branch (storage) branch-id)]
    (assoc *bootstrap* :storage view
           :ctx (assoc (:ctx *bootstrap*) :storage view :graph-cache (atom nil)))))


(defn- handler-body
  [bootstrap handler request]
  (let [response (request! bootstrap handler request)]
    (is (= 200 (:status response)) (str handler " " (:body response)))
    (json/parse-string (:body response) true)))


(defn- create-sibling!
  [name]
  (:branch (handler-body *bootstrap* :create-branch-handler
                         (rf/publish-req {:name name :id (str (random-uuid))}))))


(defn- raw-lifecycle-counts
  []
  (let [raw (vs/unwrap (storage))]
    (into {} (map (fn [entity] [entity (count (sp/query-entities raw entity {}))]))
          [:branch :fn :fn-version :fn-slot :fn-slot-version :input-binding :input-binding-version
           :slot :ns :package-install :package-version])))


(defn- lifecycle-consumer!
  [view namespace-id reference-id]
  (let [to-str (get (:all-name->id *bootstrap*) :to-str)
        slot (ids/slot-id to-str :value)
        owner (setup/create-derived! view {:id (random-uuid) :name "welcome"
                                           :namespace-id namespace-id :parent-ids [to-str]})]
    (setup/bind-ref! view (:id owner) slot reference-id)))


(defn- release-from-source!
  [bootstrap version]
  (handler-body bootstrap :publish-package-handler
                (rf/publish-req {:name "tutorial-greet" :version version
                                 :ns-root "tutorial-greetings"})))


(defn- cleanup-lifecycle!
  [consumer author pin releases namespaces caller-binding]
  (let [consumer-id (parse-uuid (:id consumer))
        on-consumer (bootstrap-on consumer-id)]
    (let [blocked (request! on-consumer :_uninstall-handler
                            (delete-request {"name" "tutorial-greet"
                                             "expected-id" (str (:id pin))}))]
      (is (= 409 (:status blocked)) "A live graph reference keeps the pin"))
    (binding [vs/*tombstone-delete?* true]
      (access/with-binding-write (:fn-id caller-binding) (:id caller-binding)
                                 #(sp/delete-entity (:storage on-consumer) :input-binding (:id caller-binding))))
    ;; The ordinary uninstall endpoint returns the refreshed HTMX panel,
    ;; not a JSON envelope. Its decisive outcome is exact pin removal.
    (let [response (request! on-consumer :_uninstall-handler
                             (delete-request {"name" "tutorial-greet"
                                              "expected-id" (str (:id pin))}))]
      (is (= 200 (:status response)))
      (is (re-find #"text/html"
                   (or (some (fn [[key value]]
                               (when (= "content-type" (str/lower-case (name key))) value))
                             (:headers response)) "")))
      (is (nil? (sp/read-entity (:storage on-consumer) :package-install (:id pin)))))
    ;; Use the public graph handler over VersionedStorage, not physical SQL
    ;; deletion. This is what frees branch-born identities and tenant quota.
    (doseq [branch [consumer author]]
      (is (true? (:ok (handler-body *bootstrap* :delete-branch-handler
                                    {:uri (str "/api/branches/" (:id branch))
                                     :request-method :delete :headers {}})))))
    (doseq [release releases]
      (is (true? (:ok (handler-body *bootstrap* :withdraw-package-handler
                                    (delete-request {"name" "tutorial-greet"
                                                     "version" (:version release)
                                                     "expected-id" (:id release)}))))))
    (let [[route path] (routes :delete-entity-handler)
          remove-empty (binding [graph/*graph* *bootstrap*]
                         (graph/route-handler route :delete-entity-handler :delete path))]
      (doseq [ns-row (reverse namespaces)]
        (let [response (remove-empty {:uri (str "/api/entities/ns/" (:id ns-row))
                                      :request-method :delete :headers {}})]
          (is (= 200 (:status response)) (str "Exact empty namespace cleanup: " (:body response))))))))


(deftest two-owned-siblings-repeat-install-update-rollback-and-cleanup-without-identity-leaks
  (let [before (raw-lifecycle-counts)
        const-id (get (:all-name->id *bootstrap*) :const)
        value-slot (ids/slot-id const-id :value)]
    (dotimes [_ 2]
      (let [author (create-sibling! "tutorial-vendor")
            consumer (create-sibling! "tutorial-site")
            author-bootstrap (bootstrap-on (parse-uuid (:id author)))
            consumer-bootstrap (bootstrap-on (parse-uuid (:id consumer)))
            author-view (:storage author-bootstrap)
            consumer-view (:storage consumer-bootstrap)
            source-ns (sp/create-entity author-view :ns {:name "tutorial-greetings"})
            source-id (ids/fn-id "tutorial-greetings" :greet)
            input-id (:input-type-fn-id (sp/read-entity author-view :fn const-id))
            source (binding [access/*package-input-types* {source-id input-id}]
                     (sp/create-entity author-view :fn {:id source-id :name "greet" :input-type-fn-id input-id
                                                        :namespace-id (:id source-ns) :parent-ids [const-id]}))
            value (setup/bind-value! author-view (:id source) value-slot 1)
            first-release (release-from-source! author-bootstrap "1.0.0")
            installed (rf/execute consumer-bootstrap (get-in consumer-bootstrap [:all-name->id :install-package])
                                  {:pkg-name "tutorial-greet" :pkg-version "1.0.0"})
            first-ns (first (:created-namespaces installed))
            first-ref (:id (first (sp/query-entities consumer-view :fn {:namespace-id (:id first-ns) :name "greet"})))
            shop (sp/create-entity consumer-view :ns {:name "tutorial-shop"})
            caller (lifecycle-consumer! consumer-view (:id shop) first-ref)]
        (is (true? (:ok first-release)))
        (is (true? (:ok installed)))
        (is (= "tutorial-greetings@1-0-0" (:name first-ns)))
        (is (nil? (sp/read-entity consumer-view :fn (:id source))) "Sibling sees no later author version")
        (access/with-binding-write (:id source) (:id value)
                                   #(sp/update-entity author-view :input-binding (:id value) {:value 2}))
        (let [second-release (release-from-source! author-bootstrap "1.0.1")
              invoke #(rf/execute consumer-bootstrap (get-in consumer-bootstrap [:all-name->id :update-package-version])
                                  {:pkg-name "tutorial-greet" :pkg-version %})
              updated (invoke "1.0.1")
              second-ns (first (:created-namespaces updated))
              second-ref (:id (first (sp/query-entities consumer-view :fn {:namespace-id (:id second-ns) :name "greet"})))]
          (is (= second-ref (:ref-fn-id (sp/read-entity consumer-view :input-binding (:id caller)))))
          (let [[binding] (filter #(= [[] [value-slot]] ((juxt :scope-path :target-path) %))
                                  (map rows/normalize (sp/query-entities consumer-view :input-binding {:fn-id second-ref})))]
            (is (= ["value" true 2] ((juxt :expression-kind :value-present :value) binding))))
          (is (= 1 (:rewritten-refs updated)))
          (is (empty? (:created-namespaces (invoke "1.0.0"))) "Rollback claims no pre-existing namespace")
          (is (= first-ref (:ref-fn-id (sp/read-entity consumer-view :input-binding (:id caller)))))
          (is (empty? (:created-namespaces (invoke "1.0.1"))))
          (is (= second-ref (:ref-fn-id (sp/read-entity consumer-view :input-binding (:id caller)))))
          (is (= (:id (:pin installed)) (:id (:pin updated))))
          (cleanup-lifecycle! consumer author (:pin updated)
                              [first-release second-release] [source-ns shop first-ns second-ns] caller)
          (is (= before (raw-lifecycle-counts))
              "Same branch/package/namespace/function names can repeat with baseline physical counts"))))))


(deftest branch-create-id-is-create-only-and-supports-exact-lost-response-cleanup
  (let [id (random-uuid)
        counts-before (raw-lifecycle-counts)
        created (create-sibling! "receipt-existing-branch")
        existing-id (:id created)
        existing-row (sp/read-entity (storage) :branch (parse-uuid existing-id))
        counts-with-existing (raw-lifecycle-counts)
        rejected (request! *bootstrap* :create-branch-handler
                           (rf/publish-req {:name "must-not-adopt-existing" :id existing-id}))]
    (is (= 409 (:status rejected)))
    (is (false? (:ok (json/parse-string (:body rejected) true))))
    (is (= existing-row (sp/read-entity (storage) :branch (parse-uuid existing-id))))
    (is (= counts-with-existing (raw-lifecycle-counts)) "No adopted identity or appended versions")
    (let [malformed (request! *bootstrap* :create-branch-handler
                              (rf/publish-req {:name "must-not-create-malformed" :id "wrong"}))]
      (is (= 400 (:status malformed)))
      (is (= counts-with-existing (raw-lifecycle-counts))))
    ;; The library guard repeats the no-existing check inside the writer,
    ;; including when a caller does not use HTTP's earlier validation.
    (try
      (vs/create-branch! (storage) "must-not-revive" {:id (parse-uuid existing-id)})
      (is false "Expected a create-only identity refusal")
      (catch clojure.lang.ExceptionInfo error
        (is (= :constraint-violation/branch-id-exists (:type (ex-data error))))))
    ;; Simulate a committed create with a lost response: only the pre-staged
    ;; UUID/name/base is available for the fresh read and exact deletion.
    (request! *bootstrap* :create-branch-handler
              (rf/publish-req {:name "receipt-lost-reply" :id (str id)}))
    (let [listed (:branches (handler-body *bootstrap* :list-branches-handler
                                          {:request-method :get :headers {}}))
          row (first (filter #(= (str id) (:id %)) listed))]
      (is (= "receipt-lost-reply" (:name row)))
      (is (= (str (vs/current-branch-id (storage))) (:base-branch-id row))))
    (doseq [branch-id [id (parse-uuid existing-id)]]
      (is (true? (:ok (handler-body *bootstrap* :delete-branch-handler
                                    {:uri (str "/api/branches/" branch-id)
                                     :request-method :delete :headers {}})))))
    (is (= counts-before (raw-lifecycle-counts)))))
