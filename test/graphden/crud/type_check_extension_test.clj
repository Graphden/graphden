(ns ^:integration ^:serial graphden.crud.type-check-extension-test
  "Compare editor extensions with the checked inputs used by Run and the picker."
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.entities :as entities]
    [graphden.crud.inheritance :as inheritance]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-run :as run]
    [graphden.input.authoring-principal :as principal]
    [graphden.input.read-view :as view]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once (ga/fixture (ns-name *ns*)))


(defn- with-author
  [check!]
  (let [token (str (random-uuid))
        ctx (assoc (:ctx ga/*bootstrap*) :auth-provider (auth/single-token-provider token))
        request {:headers {"authorization" (str "Bearer " token)}}]
    (principal/with-standalone-request ctx request #(check! ctx))))


(defn- with-extension
  [label parent check!]
  (with-author
    (fn [ctx]
      (let [row (entities/create-entity "fn" {:name label :parent-ids [(ga/fn-id parent)]} ctx)]
        (check! ctx (:id row))))))


(deftest extension-exposes-only-the-parents-free-inputs
  (with-extension "tce-fetch" :service-get
    (fn [ctx child]
      (let [parent (ga/fn-id :service-get)
            inputs (run/public-free-slots ctx child)]
        (is (= #{:service :path :headers :body :auth-value :timeout-ms} (set (keys inputs))))
        (is (= (run/public-free-slots ctx parent) inputs))
        (is (not (contains? inputs :url)) "The parent already binds the URL")
        (is (not (contains? inputs :status)) "Response fields belong to the result"))))
  (is (not (contains? (run/public-free-slots (:ctx ga/*bootstrap*) (ga/fn-id :encode-stringify-wrap)) :status))))


(deftest binding-a-response-body-closes-the-input-and-admits-the-handler
  (doseq [[parent label body] [[:text-ok-response "pceb-hello" "hello"]
                               [:json-ok-response "pceb-json" "{\"ok\":true}"]]]
    (with-extension label parent
      (fn [ctx child]
        (let [command {:fn-id child :path ["body"] :value body}
              preview (bind/preview ctx command)]
          (is (= #{:body} (set (keys (run/public-free-slots ctx child)))))
          (is (:committed (bind/bind! ctx (merge command (select-keys preview [:expected-state])))))
          (is (= {} (run/public-free-slots ctx child)))
          (is (= body (:body (installed/execute-branch-local ctx child {}))))
          (let [response (ga/exec-route :api-types-candidates "/candidates" :types-candidates-handler
                                        {:uri "/api/types/candidates" :request-method :post
                                         :headers {"content-type" "application/json"}
                                         :body (json/generate-string
                                                 {:expected ["fn" {:request "ring-request-shape"} "ring-response-shape"]
                                                  :name-prefix label})})
                candidates (:candidates (json/parse-string (:body response) true))]
            (is (some #(= label (:name %)) candidates))))))))


(deftest extending-a-configured-function-inherits-its-checked-value
  (with-extension "configured-parent" :str-upper
    (fn [ctx parent]
      (let [command {:fn-id parent :path ["string"] :value "inherited"}
            preview (bind/preview ctx command)
            storage (:storage ctx)]
        (is (:committed (bind/bind! ctx (merge command (select-keys preview [:expected-state])))))
        (let [frozen (view/collect storage parent (tenancy/browser-source-policy storage))
              inspection (run/editor-input ctx frozen parent)
              denied (assoc ctx :execute-guard
                            (fn [_ id]
                              (when (= parent id)
                                (throw (ex-info "Denied" {:type :authz/forbidden})))))]
          (is (:extend-available (authoring/root-extend-offer ctx storage frozen parent inspection)))
          (is (nil? (authoring/root-extend-offer denied storage frozen parent nil))))
        (let [child (:id (entities/create-entity "fn" {:name "configured-child" :parent-ids [parent]} ctx))]
          (is (uuid? child))
          (is (= {} (run/public-free-slots ctx child)))
          (is (= "INHERITED" (installed/execute-branch-local ctx child {}))))))))


(deftest extending-an-installed-composition-requires-verified-source-and-dependency-access
  (with-extension "checked-child" :text-ok-response
    (fn [ctx _]
      (let [parent (ga/fn-id :text-ok-response)
            storage (:storage ctx)
            frozen (view/collect storage parent (tenancy/browser-source-policy storage))
            offer (fn [context graph] (authoring/root-extend-offer context storage graph parent nil))
            denied (assoc ctx :execute-guard
                          (fn [_ id]
                            (when (not= parent id)
                              (throw (ex-info "Denied" {:type :authz/forbidden})))))]
        (let [inspection (run/editor-input ctx frozen parent)]
          (with-redefs [run/compiled-analysis (fn [& _] (throw (AssertionError. "Duplicate compilation")))]
            (is (:extend-available (authoring/root-extend-offer ctx storage frozen parent inspection)))
            (is (nil? (authoring/root-extend-offer ctx storage frozen parent
                                                   (assoc-in inspection [:analysis :compiled-input?] false))))))
        (is (:extend-available (offer ctx frozen)))
        (is (nil? (offer ctx (assoc-in frozen [:fns parent :parent-ids] [(random-uuid)]))))
        (is (nil? (offer denied frozen)))))))


(deftest first-parent-derives-the-input-of-a-new-graph
  (with-extension "first-parent" :str-upper
    (fn [ctx parent]
      (let [id (:id (entities/create-entity "fn" {:name "fresh-graph"} ctx))
            command {:action "reparent" :kind "parent-edge" :target-fn-id id :parent-ids [parent]}
            preview (inheritance/preview ctx command)
            apply-command (assoc command :expected-state (:expected-state preview)
                                 :accepted-orphan-binding-ids [])]
        (is (uuid? id))
        (is (not (:allowed (inheritance/preview ctx (assoc command :parent-ids [parent (ga/fn-id :str-upper)])))))
        (is (:allowed preview) (pr-str (select-keys preview [:reason :type])))
        (when (:allowed preview)
          (is (:ok (inheritance/apply! ctx apply-command)))
          (is (= #{:string} (set (keys (run/public-free-slots ctx id)))))
          (is (= "HELLO" (installed/execute-branch-local ctx id {:string "hello"})))
          (is (not (:ok (inheritance/apply! ctx apply-command)))))))))


(deftest new-graph-can-select-a-primitive-parent
  (with-author
    (fn [ctx]
      (let [id (:id (entities/create-entity "fn" {:name "empty-graph"} ctx))
            command {:action "reparent" :kind "parent-edge" :target-fn-id id :parent-ids [(ga/fn-id :const)]}
            preview (inheritance/preview ctx command)]
        (is (:allowed preview) (pr-str (select-keys preview [:reason :type])))
        (when (:allowed preview)
          (is (:ok (inheritance/apply! ctx (assoc command :expected-state (:expected-state preview)
                                                  :accepted-orphan-binding-ids [])))))))))
