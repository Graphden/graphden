(ns graphden.system.prepared-ring-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.context :as ctx]
    [graphden.executor.prepared-ring :as prepared]
    [graphden.http-host.lifecycle :as http-host]
    [graphden.input.read-view :as view]
    [graphden.input.route-mounts :as mounts]
    [graphden.packages.records.ids :as ids]
    [graphden.system.api-url-drift :as drift]
    [graphden.system.branch-router :as br]
    [graphden.system.branch-router.cache :as cache]
    [graphden.system.init.exec :as exec]
    [graphden.system.route-collection :as routes]
    [graphden.tenancy.context :as tenancy]
    [integrant.core :as ig]
    [reitit.ring :as ring]))


(defn- tagged
  [handler dependencies]
  (vary-meta handler assoc ::prepared/dependencies dependencies))


(defn- branch-router
  [branches prepare]
  (let [router (assoc (br/->BranchRouter nil (first branches) (atom {}) (random-uuid))
                      :prepare-ring prepare)]
    (doseq [id branches]
      (let [context {:storage {:branch-id id} :prepared-ring (atom nil)}
            handler (#'br/install-handler! context router)]
        (swap! (:handlers router) assoc id {:ctx context :handler handler :last-used (System/currentTimeMillis)})))
    router))


(deftest only-authorized-rows-from-the-prepared-snapshot-are-registered
  (let [storage (Object.)
        owner (random-uuid)
        unrelated (random-uuid)
        calls (atom [])
        authorize! (with-meta (constantly nil)
                     {:graphden.tenancy.context/prepare-namespaces #(swap! calls into (map :id %))})
        read-owner (fn [snapshot id] (#'view/authorized-source snapshot authorize! {id {:id id}}))]
    (is (= [:built #{owner}]
           (view/with-dependencies storage
                                   (fn []
                                     (read-owner storage owner)
                                     (read-owner (Object.) unrelated)
                                     :built))))
    (is (= [owner unrelated] @calls))
    (is (thrown? clojure.lang.ExceptionInfo
          (view/with-dependencies storage
                                  #(#'view/authorized-source storage (constantly :denied) {owner {:id owner}}))))))


(deftest branch-refresh-preserves-route-discovery-and-held-handlers
  (let [main (random-uuid) fork (random-uuid) dep (random-uuid)
        calls (atom {})
        build (fn [context _]
                (let [id (get-in context [:storage :branch-id])
                      n (get (swap! calls update id (fnil inc 0)) id)
                      path (str "/api/" n)]
                  (tagged (ring/ring-handler (ring/router [[path {:get (constantly {:status 200 :body n})}]])) #{dep})))
        router (branch-router [main fork] build)
        held (br/handler-for router nil)
        paths #(drift/router-paths (br/handler-for router %))]
    (is (= ["/api/1"] (paths fork) (paths main)))
    (let [context (br/ctx-for router main)]
      (ctx/invalidate-graph-cache! context #{})
      (ctx/invalidate-graph-cache! context #{(random-uuid)})
      (is (= ["/api/1"] (paths main)))
      (ctx/invalidate-graph-cache! context #{dep})
      (is (identical? context (br/ctx-for router main)))
      (is (= 1 (@calls main)))
      (is (= ["/api/2"] (paths main)))
      (is (= 2 (:body (held {:request-method :get :uri "/api/2"}))))
      (is (= ["/api/1"] (paths fork)))
      (br/invalidate-cached-branch! router fork [dep])
      (is (= ["/api/2"] (paths fork)))
      (ctx/invalidate-graph-cache! context)
      (is (= ["/api/3"] (paths main)))
      (is (= {main 3 fork 2} @calls)))))


(deftest prepared-optional-routes-share-discovery-and-invalidation
  (let [branch (random-uuid)
        main (random-uuid)
        registry (ids/fn-id "app.registry" :_registry-ring-response)
        mcp (ids/fn-id "app.mcp" :_mcp-ring-response)
        registry-dep (random-uuid)
        generation (atom 1)
        mcp-installed? (atom false)
        route (fn [paths body dependencies]
                (tagged (ring/ring-handler
                          (ring/router (mapv #(vector % {:get (constantly {:status 200 :body body})}) paths)))
                        dependencies))
        prepare (fn [_ id]
                  (cond
                    (= id main) (route ["/api/main" "/api/shared"] :main #{main})
                    (= id registry) (route [(str "/api/registry-" @generation) "/api/shared"]
                                           :registry #{registry-dep})
                    (and (= id mcp) @mcp-installed?) (route ["/mcp"] :mcp #{mcp})))
        router (assoc (br/->BranchRouter nil branch (atom {}) main)
                      :prepare-ring prepare :optional-handler-fn-ids [registry mcp])
        context {:storage {:branch-id branch} :prepared-ring (atom nil)}
        held (#'br/install-handler! context router)
        request (fn [path] (held {:request-method :get :uri path}))
        discover #(second (#'exec/application-routers context router))]
    (swap! (:handlers router) assoc branch {:ctx context :handler held :last-used (System/currentTimeMillis)})
    (is (= :registry (:body (request "/api/shared"))))
    (is (= :main (:body (request "/api/main"))))
    (is (= {"registry-router" ["/api/registry-1" "/api/shared"]}
           (update-vals (discover) drift/router-paths)))
    (swap! generation inc)
    (ctx/invalidate-graph-cache! context #{registry-dep})
    (is (= :registry (:body (request "/api/registry-2"))))
    (reset! mcp-installed? true)
    (ctx/invalidate-graph-cache! context #{mcp})
    (is (= :mcp (:body (request "/mcp"))))
    (is (= {"registry-router" ["/api/registry-2" "/api/shared"] "mcp-router" ["/mcp"]}
           (update-vals (discover) drift/router-paths)))))


(deftest a-stock-catalog-selects-the-prepared-application-dispatcher
  (let [override (constantly nil)
        default-router (fn [options] (ig/init-key :exec/branch-router options))]
    (with-redefs [br/create-router (fn [_ _ opts] opts)
                  br/set-active-router! (constantly nil)
                  http-host/start! (constantly nil)]
      (is (nil? (:prepare-ring (default-router {:context {}}))))
      (is (= mounts/prepare-stock-application
             (:prepare-ring (default-router {:context {:stock-source (Object.)}}))))
      (is (= override
             (:prepare-ring (default-router {:context {:stock-source (Object.)}
                                             :prepare-ring override})))))))


(deftest nested-preparation-resumes-the-rewritten-request-outside-the-outer-scope
  (doseq [revoke? [false true]]
    (let [main (random-uuid)
          child (random-uuid)
          principal {:id (random-uuid)}
          authenticated? (atom true)
          child-ready? (atom false)
          builds (atom [])
          invoked (atom [])
          ctx {:request-scope (fn [_ _ invoke]
                                (binding [tenancy/*current-org* "tenant"
                                          tenancy/*current-principal* (when @authenticated? principal)]
                                  (invoke)))}
          router (assoc (br/->BranchRouter ctx main (atom {}) (random-uuid)) :prepare-ring true)
          request {:uri "/mcp" :request-method :post :headers {} :body "original"}
          rewritten (-> request
                        (assoc-in [:headers "x-graphden-branch"] "child")
                        (assoc :body "rewritten"))
          handlers {main (fn [_] (#'br/dispatch-scoped-request router rewritten))
                    child (fn [req]
                            (swap! invoked conj [(tenancy/current-org) tenancy/*current-principal* req])
                            {:status 200 :body (:body req)})}
          resolve-id (fn [_ ref] (case ref nil main "child" child nil))
          response (with-redefs-fn {#'routes/dispatch-first (constantly nil)
                                    #'br/resolve-branch-id resolve-id
                                    #'br/resolve-branch-id-uncached resolve-id
                                    #'br/available-entry! (fn [_ branch]
                                                            (when (or (= branch main) @child-ready?)
                                                              {:handler (handlers branch)}))
                                    #'br/run-entry (fn [entry req] ((:handler entry) req))
                                    #'br/cached-entry (fn [r branch]
                                                        (swap! builds conj [branch (tenancy/current-org) tenancy/*current-principal*])
                                                        (let [entry {:ctx {:prepared-ring (atom nil)}}]
                                                          (swap! (:handlers r) assoc branch entry)
                                                          entry))
                                    #'prepared/current! (fn [_]
                                                          (reset! child-ready? true)
                                                          (when revoke? (reset! authenticated? false)))}
                     #(#'br/dispatch-scoped-request router request))]
      (is (= [[child tenancy/public-org nil]] @builds))
      (is (= (if revoke? {:status 403 :body "Forbidden"} {:status 200 :body "rewritten"}) response))
      (is (= (if revoke? [] [["tenant" principal rewritten]]) @invoked)))))


(deftest invalidation-of-a-new-dependency-vetoes-publication
  (let [branch (random-uuid)
        a (random-uuid) b (random-uuid)
        started (promise) release (promise)
        builds (atom 0)
        prepare (fn [_ _]
                  (let [n (swap! builds inc)]
                    (when (= n 2)
                      (deliver started true)
                      (deref release 5000 nil))
                    (tagged (constantly n) (if (= n 1) #{a} #{b}))))
        router (branch-router [branch] prepare)
        held (br/handler-for router branch)
        context (br/ctx-for router branch)]
    (ctx/invalidate-graph-cache! context #{a})
    (let [readers (doall (repeatedly 4 #(future (held {}))))]
      (try
        (is (true? (deref started 5000 false)))
        (ctx/invalidate-graph-cache! context #{b})
        (finally (deliver release true)))
      (is (= [3 3 3 3] (mapv #(deref % 5000 :timeout) readers)))
      (ctx/invalidate-graph-cache! context #{a})
      (is (= 3 (held {}) @builds)))))


(deftest heal-serves-the-old-handler-without-resurrecting-an-evicted-entry
  (let [branch (random-uuid) started (promise) release (promise)
        builds (atom 0)
        prepare (fn [_ _]
                  (let [n (swap! builds inc)]
                    (when (= n 2)
                      (deliver started true)
                      (deref release 5000 nil))
                    (constantly n)))
        router (branch-router [branch] prepare)
        held (br/handler-for router branch)
        context (br/ctx-for router branch)
        worker (future (prepared/heal! context))]
    (try
      (is (true? (deref started 5000 false)))
      (is (= 1 (held {})))
      (cache/invalidate! router branch)
      (finally (deliver release true)))
    (is (fn? (deref worker 5000 :timeout)))
    (is (empty? @(:handlers router)))))


(deftest personal-authority-cannot-populate-a-shared-generation
  (let [branch (random-uuid)
        calls (atom 0)
        router (branch-router [branch] (fn [_ _]
                                         (swap! calls inc)
                                         (fn [_] [(tenancy/current-org) tenancy/*current-principal*])))
        held (br/handler-for router branch)]
    (binding [tenancy/*current-org* "tenant" tenancy/*current-principal* {:id "user"}]
      (is (= ["tenant" {:id "user"}] (held {})))
      (ctx/invalidate-graph-cache! (br/ctx-for router branch))
      (is (thrown? clojure.lang.ExceptionInfo (held {})))
      (is (= 1 @calls)))
    (is (= [tenancy/public-org nil] (held {})))
    (is (= 2 @calls))))


(deftest copied-context-cannot-replace-an-installed-authentication-policy
  (let [cell (atom nil)
        first-state (prepared/installation-state cell)
        protected (prepared/install! first-state (constantly (constantly {:status 401})))
        second-state (prepared/installation-state cell)
        open (prepared/install! second-state (constantly (constantly {:status 200})))]
    (is (identical? cell first-state))
    (is (not (identical? first-state second-state)))
    (is (= 200 (:status (open {}))))
    (is (= 401 (:status (protected {}))))
    (is (thrown? clojure.lang.ExceptionInfo (prepared/install! cell (constantly open))))
    (prepared/invalidate! {:prepared-ring cell} nil)
    (is (= 401 (:status (protected {}))))))
