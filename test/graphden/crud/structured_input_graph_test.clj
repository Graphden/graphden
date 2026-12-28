(ns ^:integration ^:serial graphden.crud.structured-input-graph-test
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.executor.context :as context]
    [graphden.input.access :as access]
    [graphden.input.route-mounts :as mounts]
    [graphden.input.wire-values :as wire-values]
    [graphden.packages.records.ids :as record-ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as router]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.golden-app :as golden]))


(use-fixtures :once (golden/fixture (ns-name *ns*)))


(defn- seed-owner!
  [storage fixture-name extra-fields]
  (let [inner (sp/create-entity storage :fn {:name (str fixture-name "-profile")})
        input (sp/create-entity storage :fn {:name (str fixture-name "-input")})
        profile (sp/create-entity storage :slot {:name "profile" :type-fn-id (:id inner)})
        name-field (sp/create-entity storage :slot {:name "name" :type-fn-id (:text (record-ids/primitive-fn-ids))})
        owner (sp/create-entity storage :fn {:name fixture-name :input-type-fn-id (:id input)})]
    (sp/create-entities storage :fn-slot
                        (into [{:fn-id (:id input) :slot-id (:id profile) :position 0}
                               {:fn-id (:id inner) :slot-id (:id name-field) :position 0}]
                              (map-indexed (fn [index field]
                                             {:fn-id (:id inner) :position (inc index)
                                              :slot-id (:id (sp/create-entity storage :slot field))}))
                              extra-fields))
    ;; Direct fixture writes bypass the editor commands that invalidate the shared graph.
    (context/invalidate-graph-cache! (:ctx golden/*bootstrap*) [(:id owner) (:id input) (:id inner)])
    (:id owner)))


(defn- send-command
  [app token phase body]
  (router/dispatch app
                   {:request-method :post
                    :uri (str "/api/structured-input/" phase)
                    :headers (cond-> {"content-type" "application/json"}
                               token (assoc "authorization" (str "Bearer " token)))
                    :body (json/generate-string body)}))


(defn- decode
  [response]
  (json/parse-string (:body response) true))


(defn- input-view
  [app token owner]
  (let [response (router/dispatch app
                                  {:request-method :get :uri "/api/graph/entities"
                                   :query-string (str "scope=subtree&root-id=" owner)
                                   :headers {"authorization" (str "Bearer " token)}})]
    (is (= 200 (:status response)))
    (some #(when (= (str owner) (:id %)) (:structured-input %))
          (:fns (decode response)))))


(defn- input-type-response
  [app token owner id version]
  (router/dispatch app
                   {:request-method :get :uri "/partials/provenance"
                    :query-string (str "fn-id=" owner "&input-binding-id=" id "&version-id=" version)
                    :headers (cond-> {} token (assoc "authorization" (str "Bearer " token)))}))


(defn- check-hidden-type
  [app token owner id version]
  (let [{:keys [status body]} (input-type-response app token owner id version)]
    (is (= 200 status))
    (is (not (re-find #"data-checked-input-type|:text|original" body)))))


(defn- prepare!
  [app token command]
  (let [response (send-command app token "preview" command)]
    (is (= 200 (:status response)))
    (merge command (select-keys (decode response) [:expected-version :expected-state]))))


(deftest authenticated-fixture-routes-roundtrip-test
  (let [storage (:storage golden/*bootstrap*)
        owner (binding [access/*offline?* true] (seed-owner! storage "leaf-transport-fixture" []))
        token (str (random-uuid))
        ctx (assoc (:ctx golden/*bootstrap*) :auth-provider (auth/single-token-provider token))
        app (router/create-router ctx "_app-ring-response" {:prepare-ring mounts/prepare-stock-application})
        create {:action "bind" :fn-id (str owner) :path ["profile" "name"] :value "original"}]
    (is (= 403 (:status (send-command app token "preview" (assoc create :offline? true)))))
    (let [leaf (get-in (input-view app token owner) [:fields 0 :fields 0])]
      (is (= "name" (:name leaf)))
      (is (not (contains? leaf :bind-path))))
    (binding [access/*offline?* true]
      (let [fields (:fields (input-view app token owner))]
        (is (= ["profile"] (get-in fields [0 :bind-path])))
        (is (= (:path create) (get-in fields [0 :fields 0 :bind-path]))))
      (is (= 401 (:status (send-command app nil "preview" create))))
      (is (= 400 (:status (send-command app token "preview" []))))
      (is (= 422 (:status (send-command app token "preview" (assoc create :value 42)))))
      (let [bound (send-command app token "apply" (prepare! app token create))
            id (:binding-id (decode bound))
            edit {:action "edit" :fn-id (str owner) :binding-id id :value "revised"}
            removal {:action "remove" :fn-id (str owner) :binding-id id}]
        (is (= 200 (:status bound)))
        (is (= "original" (:value (sp/read-entity storage :input-binding (parse-uuid id)))))
        (let [view (input-view app token owner)
              [occupied :as occupied-fields] (:occupied view)]
          (is (= [] (:fields view)))
          (is (= 1 (count occupied-fields)))
          (is (= {:path (:path create) :type "text" :binding-id id :edit-value "original"}
                 (dissoc occupied :version-id :display-id)))
          (is (uuid? (parse-uuid (:display-id occupied))))
          (let [version (:version-id occupied)
                {:keys [status body]} (input-type-response app token owner id version)]
            (is (parse-uuid version))
            (is (= 200 status))
            (is (re-find #"data-checked-input-type" body))
            (is (re-find #">:text</code>" body))
            (is (not (re-find #"original|type-inline-resolution-tier" body)))
            (is (= 401 (:status (input-type-response app nil owner id version))))
            (check-hidden-type app token owner (random-uuid) version)
            (check-hidden-type app token owner "bad-id" version)
            (let [input (:input-type-fn-id (sp/read-entity storage :fn owner))]
              (check-hidden-type app token input id version)
              (binding [tenancy/*seams-override* (atom (tenancy/seams-isolation-seed))]
                (tenancy/install-browser-source-policy!
                  (fn [_] (fn [row & _] (when (= input (:id row)) (throw (ex-info "Denied" {:type :authz/forbidden}))))))
                (check-hidden-type app token owner id version)))
            (binding [access/*offline?* false]
              (let [read-only (input-view app token owner)]
                (is (not (contains? read-only :occupied)))
                (is (= [{:path ["profile" "name"] :type "text"}] (:bound-fields read-only))))
              (check-hidden-type app token owner id version))))
        (let [prepared (prepare! app token edit)
              version (:expected-version prepared)
              wrong-action (merge removal (select-keys prepared [:expected-version :expected-state]))]
          (is (= version (get-in (input-view app token owner) [:occupied 0 :version-id])))
          (is (= 409 (:status (send-command app token "apply" wrong-action))))
          (is (= 200 (:status (send-command app token "apply" prepared))))
          (is (= 409 (:status (send-command app token "apply" prepared))))
          (is (= "revised" (:value (sp/read-entity storage :input-binding (parse-uuid id)))))
          (check-hidden-type app token owner id version)
          (is (not= version (get-in (input-view app token owner) [:occupied 0 :version-id]))))
        (let [prepared (prepare! app token removal)]
          (is (= 200 (:status (send-command app token "apply" prepared))))
          (is (nil? (sp/read-entity storage :input-binding (parse-uuid id))))
          (let [view (input-view app token owner)]
            (is (= "name" (get-in view [:fields 0 :fields 0 :name])))
            (is (= [] (:occupied view))))
          (is (= 409 (:status (send-command app token "apply" prepared)))))
        (let [literal ["map" [[["keyword" nil "name"] ["string" "false"]]]]
              bind-profile (assoc create :path ["profile"] :value-format "tagged" :value literal)
              bound (send-command app token "apply" (prepare! app token bind-profile))
              profile-id (:binding-id (decode bound))
              occupied (first (:occupied (input-view app token owner)))
              edit-profile {:action "edit" :fn-id (str owner) :binding-id profile-id
                            :value-format "tagged" :value ["map" [[["keyword" nil "name"] ["string" "null"]]]]}]
          (is (= 200 (:status bound)))
          (is (= ["profile"] (:path occupied)))
          (is (= "tagged" (:edit-value-format occupied)))
          (is (= literal (:edit-value occupied)))
          (is (= {:name "false"} (:value (sp/read-entity storage :input-binding (parse-uuid profile-id)))))
          (is (= 400 (:status (send-command app token "preview" (assoc edit-profile :value ["map" [] []])))))
          (is (= 200 (:status (send-command app token "apply" (prepare! app token edit-profile)))))
          (is (= {:name "null"} (:value (sp/read-entity storage :input-binding (parse-uuid profile-id))))))))))


(deftest whole-record-edit-reopens-with-current-field-names-test
  (binding [access/*offline?* true]
    (let [storage (:storage golden/*bootstrap*)
          owner (seed-owner! storage "record-transport-fixture" [{:name "nickname" :type-fn-id (record-ids/primitive-fn-id :null)}])
          token (str (random-uuid))
          ctx (assoc (:ctx golden/*bootstrap*) :auth-provider (auth/single-token-provider token))
          app (router/create-router ctx "_app-ring-response" {:prepare-ring mounts/prepare-stock-application})
          command {:fn-id (str owner)}
          commit! (fn [proposal]
                    (let [proposal (merge command proposal)
                          response (send-command app token "apply" (prepare! app token proposal))]
                      (is (= 200 (:status response)))
                      (decode response)))]
      (commit! {:action "rename" :path ["profile" "name"] :new-name "display-name"})
      (commit! {:action "rename" :path ["profile" "nickname"] :new-name "alias"})
      (let [literal (fn [name] {:alias nil :display-name name})
            tagged #(-> (wire-values/edit-literal nil %) :edit-value)
            id (:binding-id (commit! {:action "bind" :path ["profile"] :value-format "tagged"
                                      :value (tagged (literal "before"))}))
            read-editor #(first (:occupied (input-view app token owner)))
            before (read-editor)
            prefill (wire-values/decode-typed-literal (:edit-value before))]
        (is (= {:name "before" :nickname nil} (:value (sp/read-entity storage :input-binding (parse-uuid id)))))
        (is (= "tagged" (:edit-value-format before)))
        (is (= (literal "before") prefill))
        (is (= 422 (:status (send-command app token "preview"
                                          (merge command {:action "edit" :binding-id id :value {:name "after" :nickname nil}})))))
        (commit! {:action "edit" :binding-id id :value-format "tagged"
                  :value (tagged (assoc prefill :display-name "after"))})
        (let [after (read-editor)]
          (is (= id (:binding-id after)))
          (is (not= (:version-id before) (:version-id after)))
          (is (= (literal "after") (wire-values/decode-typed-literal (:edit-value after)))))
        (is (= {:name "after" :nickname nil} (:value (sp/read-entity storage :input-binding (parse-uuid id)))))))))
