(ns ^:integration ^:serial graphden.crud.structured-run-test
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.fn-execution :as fn-execution]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-run :as run]
    [graphden.executor.browser-plan :as wire]
    [graphden.executor.browser-server-values :as values]
    [graphden.input.access :as access]
    [graphden.input.read-view :as view]
    [graphden.input.route-mounts :as mounts]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as router]
    [graphden.tenancy.context :as tenant]
    [graphden.test-infra.browser-loopback :as browser]
    [graphden.test-infra.golden-app :as golden]))


(use-fixtures :once (golden/fixture (ns-name *ns*)))


(deftest nested-jvm-results-preserve-data-without-changing-browser-literals
  (let [id (random-uuid)
        t [:map :keyword :any]
        result {:rows [{:ids [id] :score 1.5}]}]
    (is (= result (values/project-jvm t result)))
    (is (thrown? clojure.lang.ExceptionInfo (wire/encode-result result)))
    (doseq [unsafe [{:rows [Double/NaN]} {:rows [(Object.)]} {:rows [{id true}]}
                    {:rows (nth (iterate vector id) 68)}]]
      (is (thrown? clojure.lang.ExceptionInfo (values/project-jvm t unsafe))))))


(deftest configured-pure-dictionary-run-keeps-the-result-wire-boundary
  (let [nested [(random-uuid)]
        type [:map :any :any]
        signature {:execution #{:jvm-server} :effects #{} :return type}
        analysis {:public-input {:root {:type {}}}
                  :scopes {[] {:signature signature :configured-contract {:type {}}}
                           nested {:signature signature :configured-contract {:type {:form-data type}}}}}
        prepare (fn [analysis result]
                  (#'run/prepare-run {} {:analysis analysis :invoke (constantly result)}))
        rejection (fn [action]
                    (try (action) (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))
        result {:name "configured"}
        approved (prepare analysis result)
        opaque (prepare analysis {:value (Object.)})]
    (is (= {} (:free-slots approved)))
    (is (= result ((:invoke approved) {} {})))
    (is (= :browser-plan/unsupported (rejection #((:invoke opaque) {} {}))))
    (is (= :browser-plan/unsupported
           (rejection #(prepare (assoc-in analysis [:public-input :root :type] {:form-data type}) result))))
    (is (= :browser-plan/unsupported
           (rejection #(prepare (assoc-in analysis [:scopes nested :signature :effects] #{:db}) result))))))


(deftest closed-pure-run-keeps-heterogeneous-intermediates-inside-the-jvm
  (let [part [(random-uuid)]
        signature {:execution #{:jvm-server} :effects #{} :return :text}
        analysis {:public-input {:root {:type {}}}
                  :scopes {[] {:signature signature :configured-contract {:type {}}}
                           part {:signature (assoc signature :return [:list :any])
                                 :configured-contract {:type {:items [:list :any]}}}}}
        prepare (fn [model value]
                  (#'run/prepare-run {} {:analysis model :invoke (constantly value)}))]
    (is (= "joined" ((:invoke (prepare analysis "joined")) {} {})))
    (is (thrown? clojure.lang.ExceptionInfo ((:invoke (prepare analysis (Object.))) {} {})))
    (doseq [unsafe [(assoc-in analysis [:public-input :root :type] {:items [:list :any]})
                    (assoc-in analysis [:scopes part :signature :effects] #{:db})
                    (assoc-in analysis [:scopes part :signature :execution] #{:browser})
                    (assoc-in analysis [:scopes [] :signature :return] :any)]]
      (is (thrown? clojure.lang.ExceptionInfo (prepare unsafe "joined"))))))


(deftest uuid-results-keep-their-declared-type
  (let [id (random-uuid)]
    (is (= id (values/project-jvm :uuid id)))
    (is (thrown? clojure.lang.ExceptionInfo (values/project-jvm :uuid (str id))))
    (is (thrown? clojure.lang.ExceptionInfo (values/project-jvm :text id)))))


(deftest pure-record-run-checks-both-wire-boundaries
  (let [signature {:execution #{:jvm-server} :effects #{} :return {:items [:list [:union :null :text :int :float :bool [:list :any] :hiccup-raw-string]]
                                                                   :active :int}}
        analysis {:public-input {:root {:type {:state {:active :int}}}}
                  :scopes {[] {:signature signature :configured-contract {:type {:selector :any}}}}}
        prepare (fn [analysis result]
                  (#'run/prepare-run {} {:analysis analysis :invoke (constantly result)}))
        result {:items [1 "label" [:div {:value true}]] :active 2}
        invoke (fn [result] ((:invoke (prepare analysis result)) {} {}))]
    (is (= result (invoke (assoc result :private "omit"))))
    (is (thrown? clojure.lang.ExceptionInfo (invoke (assoc result :items [(Object.)]))))
    (is (thrown? clojure.lang.ExceptionInfo (invoke (assoc result :active "wrong"))))
    (doseq [unsafe [(assoc-in analysis [:public-input :root :type :state] :any)
                    (assoc-in analysis [:scopes [] :signature :effects] #{:db})
                    (assoc-in analysis [:scopes [] :signature :return :items] [:list :any])
                    (assoc-in analysis [:scopes [] :signature :return :items] :any)
                    (assoc-in analysis [:scopes [] :signature :return :items] :hiccup-raw-string)
                    (assoc-in analysis [:scopes [] :signature :execution] #{:browser})]]
      (is (thrown? clojure.lang.ExceptionInfo (prepare unsafe result))))))


(deftest typed-list-run-validates-the-public-surface-and-every-result
  (let [signature {:execution #{:jvm-server} :effects #{} :return [:list :int]}
        analysis {:public-input {:root {:type {:left {:value :int} :right {:value :int}}}}
                  :scopes {[] {:signature signature :configured-contract {:type {:items [:list :any]}}}}}
        prepare (fn [model result]
                  (#'run/prepare-run {} {:analysis model :invoke (constantly result)}))
        invoke (fn [result] ((:invoke (prepare analysis result)) {} {}))]
    (is (= [7 9] (invoke [7 9])))
    (is (thrown? clojure.lang.ExceptionInfo (invoke [7 "9"])))
    (is (thrown? clojure.lang.ExceptionInfo (invoke [(Object.)])))
    (doseq [unsafe [(assoc-in analysis [:public-input :root :type :left] :any)
                    (assoc-in analysis [:scopes [] :signature :effects] #{:db})
                    (assoc-in analysis [:scopes [] :signature :return] [:list :any])
                    (assoc-in analysis [:scopes [] :signature :execution] :unknown)]]
      (is (thrown? clojure.lang.ExceptionInfo (prepare unsafe [1]))))))


(deftest hiccup-run-preserves-effects-and-rejects-opaque-output
  (let [signature {:execution #{:jvm-server} :effects #{:env}
                   :return [:union :null :text :int :float :bool [:list :any] :hiccup-raw-string]}
        analysis {:public-input {:root {:type {}}}
                  :scopes {[] {:signature signature
                               :configured-contract {:type {:content :any}}}}}
        prepare (fn [a value]
                  (#'run/prepare-run {} {:analysis a :invoke (constantly value)}))
        result [:div {} "env-dependent"]
        prepared (prepare analysis result)]
    (is (= #{:env} (:declared-effects prepared)))
    (let [unrelated-id (assoc-in analysis [:scopes [] :signature-source :base-fn-id] (random-uuid))]
      (is (= result ((:invoke (prepare unrelated-id result)) {} {}))))
    (is (= result ((:invoke prepared) {} {})))
    (is (thrown? clojure.lang.ExceptionInfo ((:invoke (prepare analysis [:div {} (Object.)])) {} {})))
    (doseq [field [:text :any]]
      (let [open (assoc analysis :public-input
                        {:root {:type {:input field}}
                         :routes {[:input] {:kind :input-field :type field :required false}}})]
        (is (= result ((:invoke (prepare open result)) {:input "label"} {})))))
    (doseq [unsafe [(assoc-in analysis [:public-input :root :type] {:input :input-stream})
                    (assoc analysis :closures {:callback {}})
                    (assoc-in analysis [:scopes [] :signature :execution] #{:browser})
                    (assoc-in analysis [:scopes [] :signature :return] [:list :any])]]
      (is (thrown? clojure.lang.ExceptionInfo (prepare unsafe result))))))


(defn- floor-child!
  [storage floor]
  (let [input (:id (sp/create-entity storage :fn {:name "stored-floor-arguments"}))]
    (:id (sp/create-entity storage :fn {:name "stored-floor-child" :parent-ids [floor]
                                        :input-type-fn-id input}))))


(defn- projected-child!
  "The supplied record's :ref is ordinary numeric data for the floor argument."
  [storage floor]
  (binding [access/*offline?* true]
    (let [number-slot (ids/slot-id floor :number)
          input (:id (sp/create-entity storage :fn {:name "projected-floor-input"}))
          record (:id (sp/create-entity storage :fn {:name "floor-config"}))
          config (:id (sp/create-entity storage :slot {:name "config" :type-fn-id record :required true}))
          leaf (:id (sp/create-entity storage :slot {:name "ref" :required true
                                                     :type-fn-id (:type-fn-id (sp/read-entity storage :slot number-slot))}))
          child (:id (sp/create-entity storage :fn {:name "projected-floor-child" :parent-ids [floor]
                                                    :input-type-fn-id input}))]
      (sp/create-entities storage :fn-slot [{:fn-id record :slot-id leaf :position 0}
                                            {:fn-id input :slot-id number-slot :position 0}
                                            {:fn-id input :slot-id config :position 1}])
      (sp/create-entity storage :input-binding {:fn-id child :scope-path [] :target-path [number-slot]
                                                :expression-kind "projection" :value-present false
                                                :projection-scope-path [] :projection-path [config leaf]})
      [child config])))


(defn- browser-handler
  [app]
  (fn [{:keys [request-method uri] :as req}]
    (if (and (= :get request-method) (re-matches #"/api/execute/[0-9a-f-]+" uri))
      (router/dispatch app req)
      (case [request-method uri]
        [:get "/"] {:status 200 :headers {"Content-Type" "text/html"} :body "<!doctype html><title>Run fixture</title>"}
        ([:get "/api/graph/entities"]
         [:get "/partials/execute-popover"]
         [:get "/partials/execute-history"]
         [:get "/partials/execute-result"]
         [:get "/partials/execute-result-effects"]
         [:post "/api/value-form"]
         [:post "/api/execute"]
         [:post "/partials/execute-result-inline"]) (router/dispatch app req)
        {:status 404}))))


(deftest ordinary-run-selects-the-stored-input-contract
  (let [{:keys [storage]} golden/*bootstrap*
        floor (ids/fn-id "core.arithmetic" :floor)
        ceil (ids/fn-id "core.arithmetic" :ceil)
        child (binding [access/*offline?* true] (floor-child! storage floor))
        [projected-child config] (projected-child! storage floor)
        token (str (random-uuid))
        denied (atom nil)
        guard (fn [_ id] (when (= @denied id) (throw (ex-info "Denied" {:type :authz/forbidden}))))
        ctx (assoc (:ctx golden/*bootstrap*) :execute-guard guard :auth-provider (auth/single-token-provider token))
        app (router/create-router ctx "_app-ring-response" {:prepare-ring mounts/prepare-stock-application})
        post (fn [id args & [options]]
               (let [response (router/dispatch app {:request-method :post :uri "/api/execute"
                                                    :headers {"content-type" "application/json"
                                                              "authorization" (str "Bearer " token)}
                                                    :body (json/generate-string (merge {:fn-id id :args args :timeout-ms 30000} options))})]
                 (json/parse-string (:body response) true)))
        view (fn [id]
               (let [response (router/dispatch app {:request-method :get :uri "/api/graph/entities"
                                                    :query-string (str "scope=subtree&root-id=" id)
                                                    :headers {"authorization" (str "Bearer " token)}})]
                 (some #(when (= (str id) (:id %)) (:structured-input %))
                       (:fns (json/parse-string (:body response) true)))))]
    (let [projected (view child)] (is (true? (:run-available projected)) (pr-str projected)))
    (let [parse (ids/fn-id "core.system" :parse-json)
          data {:items [false nil 3]}
          parsed (post parse {:string (json/generate-string data)})
          broken (post parse {:string "not json"} {:persist? true})]
      (is (= data (:result parsed)) (pr-str parsed))
      (is (= "failed" (:status broken)) (pr-str broken))
      (is (some? (:execution-id broken))))
    (is (= -2 (:result (post ceil {:number -2.3}))))
    (is (= -3 (:result (post child {:number -2.3}))))
    (when (= "1" (System/getenv "GD_STRUCTURED_RUN_PLAYWRIGHT"))
      (browser/exercise! (browser-handler app) token "tools/browser-test/fixtures/structured-input-run.js" projected-child ceil))
    (is (= {:reason "invalid-structured-arguments" :code "unknown-input-field"}
           (:error-data (post child {:unknown 10}))))
    (let [basis (:run-repeat (view projected-child))
          value {:ref -7.6}
          response (post projected-child {:config value} {:persist? true})
          execution-id (some-> (:execution-id response) parse-uuid)
          rows (when execution-id (sp/query-entities storage :fn-execution-arg {:execution-id execution-id}))
          detail (when execution-id
                   (-> (router/dispatch app {:request-method :get :uri (str "/api/execute/" execution-id)
                                             :headers {"authorization" (str "Bearer " token)}})
                       :body (json/parse-string true)))]
      (is (= -8 (:result response)) (pr-str response))
      (is (= [[config value nil]] (mapv (juxt :slot-id :value :ref-fn-version-id) rows)))
      (let [entries (:entries (run/free-arg-facts ctx projected-child))]
        (is (= [[:config config]] (mapv (juxt :ext-name :slot-id) entries)))
        (is (= (run/public-free-slots ctx projected-child) (into {} (map (juxt :ext-name :slot-id)) entries))))
      (is (= {:config (str config)} (:slots basis)))
      (is (and (string? (:graph-hash basis)) (= (:graph-hash basis) (:graph-hash detail))))
      (is (and (string? (:branch-id basis)) (= (:branch-id basis) (:branch-id detail))))
      (is (= (str projected-child) (:fn-id detail)))
      (is (= [[(str config) value []]] (mapv (juxt :slot-id :value :items) (:args detail)))))
    (let [before (get-in (view child) [:run-repeat :graph-hash])
          {:keys [invoke]} (run/plan ctx child {:number 6.8})
          attempt (fn []
                    (try (invoke {:number 6.8} ctx)
                         (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
      (with-redefs [tenant/browser-source-policy (fn [_] #(when (= floor (:id %)) :interface))]
        (is (= :input-source-interface-only (attempt))))
      (binding [access/*offline?* true]
        (sp/create-entity storage :input-binding
                          {:fn-id child :scope-path [] :target-path [(ids/slot-id floor :number)]
                           :expression-kind "value" :value-present true :value -4.6}))
      (is (= :stored-input-changed (attempt)))
      (is (not= before (get-in (view child) [:run-repeat :graph-hash]))))
    (is (= -5 (:result (post child {}))))
    (is (= -5 (:result (fn-execution/apply-execute ctx {:args {} :timeout-ms 30000} {:id child}))))
    (is (= "rejected" (:status (post child {:number 1}))))
    (reset! denied child)
    (is (nil? (:run-repeat (view child))))
    (is (= "forbidden" (get-in (post child {:number 2.5}) [:error-data :reason])))
    (reset! denied nil)
    (binding [access/*offline?* true]
      (let [broken (:id (sp/create-entity storage :fn {:name "untrusted-floor-child"
                                                       :input-type-fn-id (:input-type-fn-id (sp/read-entity storage :fn floor))
                                                       :return-type-fn-id (ids/primitive-fn-id :int)}))]
        (is (= "structured-input-unavailable" (get-in (post broken {:number 2.5}) [:error-data :reason])))))))


(deftest runs-a-component-list-with-open-optional-inputs
  (let [{:keys [storage ctx]} golden/*bootstrap*
        child (fn [parent]
                (let [record (:input-type-fn-id (sp/read-entity storage :fn parent))]
                  (:id (sp/create-entity storage :fn {:name (str "example-" (random-uuid))
                                                      :parent-ids [parent] :input-type-fn-id record}))))
        cons-id (ids/fn-id "core.collections" :cons)
        hiccup (ids/fn-id "web.html" :hiccup)
        root (binding [access/*offline?* true]
               (let [button (child (ids/fn-id "web.components" :button))
                     items (child cons-id)
                     stack (child (ids/fn-id "web.components" :stack))]
                 (sp/create-entities storage :input-binding
                                     [{:fn-id items :scope-path [] :target-path [(ids/slot-id cons-id :coll)]
                                       :expression-kind "value" :value-present true :value []}
                                      {:fn-id items :scope-path [] :target-path [(ids/slot-id cons-id :item)]
                                       :expression-kind "ref" :value-present false :ref-fn-id button}
                                      {:fn-id stack :scope-path [] :target-path [(ids/slot-id hiccup :children)]
                                       :expression-kind "ref" :value-present false :ref-fn-id items}])
                 stack))
        plan (run/plan ctx root {})
        result ((:invoke plan) {} ctx)]
    (is (= "div" (name (first result))))
    (is (some #(and (vector? %) (= "button" (some-> % first name))) (drop 2 result)))))


(deftest editing-a-service-template-does-not-expose-its-handle
  (let [{:keys [storage ctx]} golden/*bootstrap*
        parent (ids/fn-id "web.http" :http-server)
        frozen (view/collect storage parent (constantly nil))]
    (is (#'authoring/extension-contract? ctx frozen parent))
    (is (run/authorable-package-root? ctx frozen parent))
    (is (nil? (:runnable (run/editor-input ctx frozen parent))))))


(defn- test-child!
  [storage parent attributes]
  (let [record (:input-type-fn-id (sp/read-entity storage :fn parent))]
    (binding [access/*offline?* true]
      (:id (sp/create-entity storage :fn (merge {:name (str "probe-" (random-uuid))
                                                 :parent-ids [parent] :input-type-fn-id record}
                                                attributes))))))


(deftest effect-drift-remains-inspectable-without-a-run-offer
  (let [{:keys [storage ctx]} golden/*bootstrap*
        parent (ids/fn-id "core.system" :env)
        owner (test-child! storage parent {:expects-effects []})
        frozen (view/collect storage owner (constantly nil))
        display (:input (structured/read-subtree-input storage owner ctx true))
        row (bind/checked-row ctx frozen {:fn-id owner :path [:name] :value "EXAMPLE"} (random-uuid))]
    (is (= :available (:status display)))
    (is (= #{:env} (:computed-effects display)))
    (is (not (:run-available display)))
    (is (= "EXAMPLE" (:value row)))
    (is (nil? (:runnable (run/editor-input ctx (assoc-in frozen [:bindings (:id row)] row) owner))))))


(deftest a-referenced-function-may-still-need-a-callback
  (let [{:keys [storage ctx]} golden/*bootstrap*
        parent (ids/fn-id "core.strings" :str-join)
        target (ids/fn-id "core.hof" :map)
        owner (test-child! storage parent {})
        frozen (view/collect-roots storage [owner target] (constantly nil))
        row (bind/checked-row ctx frozen {:fn-id owner :path [:coll] :ref-fn-id target} (random-uuid))
        edited (assoc-in frozen [:bindings (:id row)] row)]
    (is (= target (:ref-fn-id row)))
    (let [{:keys [analysis runnable]} (run/editor-input ctx edited owner)]
      (is (nil? runnable))
      (is (= [{:path [:coll] :binding-id (:id row)}]
             (mapv #(select-keys % [:path :binding-id]) (structured/visible-occupied-fields edited analysis)))))))
