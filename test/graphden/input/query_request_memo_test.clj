(ns graphden.input.query-request-memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.entities :as entities]
    [graphden.executor.compile-runtime :as executor]
    [graphden.input.hof-memo :as hof-memo]
    [graphden.input.memo :as memo]
    [graphden.input.package-identity :as package-identity]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.native-packages :as native-packages]))


(deftest ^:serial independent-queries-see-updates-and-check-effects
  (let [query (get-in (native-packages/load-native ["web"]) [:base-fn-defs :query-entities :impl])
        effects (atom [])
        rows (atom [])]
    (with-redefs [entities/list-entities (fn [_ _ _] @rows)]
      (doseq [entity ["package-version" "sample"]]
        (let [args {:entity-type entity :where {:name "example"}}]
          (reset! rows [])
          (reset! effects [])
          (binding [executor/*allowed-effects* #{:db} executor/*effect-trace* effects]
            (is (= [] (query args {})))
            (reset! rows [{:name "example"}])
            (is (= @rows (query args {})))
            (is (= [:db :db] @effects)))
          (binding [executor/*allowed-effects* #{}]
            (is (= :execution/forbidden-effect
                   (try (query args {}) (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))))))


(deftest ^:serial owned-download-closures-are-keyed-by-program-and-captures
  (let [root (ids/fn-id "app.registry" :api-packages-install)
        download (ids/fn-id "app.registry" :_mrp-response)
        try-id (ids/fn-id "core.system" :try)
        request (ids/fn-id "web.http-client" :http-request)
        try-scope [root [(random-uuid)]]
        body [try-scope [(ids/slot-id try-id :body)]]
        child [root (conj (second try-scope) (random-uuid))]
        url [child [(ids/slot-id request :url)]]
        method [child [(ids/slot-id request :method)]]
        source [[root []] [(random-uuid)]]
        try-args '{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]}
        try-abi {:base-fn-id try-id :target-id download
                 :argument-paths (into {} (map #(vector % [(ids/slot-id try-id %)])) (keys try-args))
                 :root-entry {:fn-id try-id :namespace "core.system" :name :try :args try-args :return '[:union a b] :effects #{}}}
        plan {:scopes {try-scope try-abi
                       child {:base-fn-id request :argument-paths {:method (second method)}
                              :root-entry {:fn-id request :effects #{:network}}}}
              :expressions {body {:op :closure :scope child :target-id request}
                            url {:op :read :type :text :source source}
                            method {:op :literal :type :text :value "get"}}
              :closures {body {:scope child :parameters [] :call-sites []}}
              :value-obligations {} :container-obligations {}
              :frame-layouts {child {:scopes #{child} :required-addresses #{}}}}
        analysis {:fn-id root :scopes {(second try-scope) {:signature-source try-abi}}}
        profiles (fn [ir] (hof-memo/profiles ir analysis))]
    (with-redefs [owned/owned-fn-id? #{root download}]
      (is (= [source] (get-in (profiles plan) [body :external])))
      (is (empty? (profiles (assoc-in plan [:scopes child :root-entry :effects] #{:io}))))
      (is (empty? (profiles (assoc-in plan [:expressions method :value] "post"))))
      (is (empty? (profiles (assoc-in plan [:scopes try-scope :target-id] (random-uuid))))))
    (with-redefs [owned/owned-fn-id? #{root}]
      (is (empty? (profiles plan))))
    (let [mirror (ids/fn-id "app.registry" :mirror-remote-package!)
          checked (assoc analysis :fn-id mirror)
          other (ids/fn-id "app.registry" :_rrv-list-response)]
      (with-redefs [owned/owned-fn-id? #{mirror download other}]
        (is (= [source] (get-in (hof-memo/profiles plan checked) [body :external])))
        (is (empty? (hof-memo/profiles (assoc-in plan [:expressions method :value] "post") checked)))
        (is (empty? (hof-memo/profiles (assoc-in plan [:scopes try-scope :target-id] other) checked)))))
    (doseq [name [:_anon-3ca3d6de1abba2be :resolve-remote-version :_inst-remote-version]]
      (let [resolver-id (ids/fn-id "app.registry" name)
            response (ids/fn-id "app.registry" :_rrv-list-response)
            request (assoc-in plan [:scopes try-scope :target-id] response)
            checked (assoc analysis :fn-id resolver-id)]
        (with-redefs [owned/owned-fn-id? #{resolver-id response download}]
          (is (= [source] (get-in (hof-memo/profiles request checked) [body :external])))
          (is (empty? (hof-memo/profiles plan checked)))
          (is (empty? (hof-memo/profiles (assoc-in request [:expressions method :value] "post") checked))))))
    (doseq [[verb response-name names] [["get" :_hub-fetch-response [:hub-fetch-bundle :_sync-pull-fetched :_sync-pull-applied :_sync-pull-handler :api-sync-pull]]
                                        ["post" :_hub-push-response [:hub-push-bundle! :_sync-push-sent :_sync-push-ok-body :_sync-push-handler :api-sync-push]]]
            name names
            :let [response (ids/fn-id "app.registry" response-name)
                  request (-> plan (assoc-in [:scopes try-scope :target-id] response)
                              (assoc-in [:expressions method :value] verb))
                  synchronize (ids/fn-id "app.registry" name)
                  checked (assoc analysis :fn-id synchronize)]]
      (let [profiles #(package-identity/verify-with-packages
                        {:declarations (mapv (fn [id] {:fn-id id}) %)}
                        (fn [] (hof-memo/profiles request checked)))]
        (is (= [source] (get-in (profiles [synchronize response]) [body :external])))
        (is (empty? (profiles [synchronize])))
        (is (empty? (profiles [response]))))
      (with-redefs [owned/owned-fn-id? #{synchronize response root}]
        (is (= [source] (get-in (hof-memo/profiles request checked) [body :external])))
        (is (empty? (hof-memo/profiles (assoc-in request [:expressions method :value] "delete") checked)))
        (is (empty? (hof-memo/profiles request (assoc checked :fn-id root))))))))


(deftest hub-request-keys-share-only-their-own-root-invocation
  (let [owner (random-uuid)
        request [owner [(random-uuid)]]
        ordinary [owner [(random-uuid)]]
        scopes (zipmap [request ordinary] (repeat {:argument-paths {}}))
        plan {:scopes scopes ::memo/request-scopes #{request}}
        root-key (Object.)
        main (memo/scope-key-reader {:ir plan :root-request-key root-key})
        callback (memo/scope-key-reader {:ir plan :root-request-key root-key :invocation-key (Object.)})
        next-root (memo/scope-key-reader {:ir plan :root-request-key (Object.)})]
    (is (= (main request) (callback request)))
    (is (not= (main request) (next-root request)))
    (is (not= (main ordinary) (callback ordinary)))))


(deftest version-reads-require-the-original-storage-callable
  (let [root (ids/fn-id "app.branches" :list-fn-versions)
        versions (ids/fn-id "app.branches" :_lfv-versions)
        raw (ids/fn-id "app.branches" :_lfv-versions-raw)
        call (ids/fn-id "core.system" :call)
        parent [root [(random-uuid)]]
        scope [root (conj (second parent) (random-uuid))]
        query [[root []] [(random-uuid)]]
        func [scope [(ids/slot-id call :func)]]
        signature {:base-fn-id call :argument-paths {:func (second func) :arg [(ids/slot-id call :arg)]}
                   :root-entry {:fn-id call :namespace "core.system" :name :call :effects #{}
                                :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b}}
        plan {:scopes {parent {:target-id versions :base-fn-id (ids/fn-id "core.logic" :if) :root-entry {:effects #{}}}
                       scope (assoc signature :target-id raw)}
              :expressions {query {:op :supplied} func {:op :read :source query}}}
        field {:kind :input-field :address query :name :storage-query :type [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]}
        analysis {:fn-id root :scopes {(second scope) {:signature-source signature}} :public-input {:root {:fields [field]}}}
        selected #(hof-memo/version-scopes % analysis)]
    (with-redefs [owned/owned-fn-id? #{root versions raw}]
      (is (= #{parent} (selected plan)))
      (doseq [changed [(assoc-in plan [:expressions query :op] :literal)
                       (assoc-in plan [:expressions func :source] func)
                       (assoc-in plan [:expressions query :default-source] func)
                       (assoc-in plan [:expressions func :resolver-call?] true)
                       (assoc-in plan [:scopes parent :root-entry :effects] #{:db})
                       (assoc-in plan [:scopes scope :target-id] (random-uuid))
                       (assoc-in plan [:scopes scope :root-entry :effects] #{:network})]]
        (is (nil? (selected changed)))))))


(deftest mounted-version-queries-use-the-current-handler-cell
  (let [root (ids/fn-id "app.routes" :api-fn-versions)
        handler (ids/fn-id "app.branches" :list-fn-versions-handler)
        selector-id (ids/fn-id "core.collections" :_callback-envelope-value)
        method [root [(random-uuid)]]
        call [root (conj (second method) (random-uuid))]
        port [(ids/slot-id selector-id :preferred)]
        edge (random-uuid)
        query [method [(random-uuid)]]
        type [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]
        plan {:scopes {method {:target-id handler :argument-paths {}}
                       call {:base-fn-id selector-id :argument-paths {:preferred port}}}
              :closures {:entry {:scope method :raw-envelope-parameters [:storage-query :request :default]}}
              :frame-layouts {method {:scopes [method]}}
              :expressions {query {:op :invoke :type type :binding-id edge :scope call :target-id selector-id}
                            [call port] {:op :literal :value :storage-query}}}
        binding {:host-selector? true :binding-id edge :expected-type type}
        analysis {:fn-id root :scopes {(second method) {:bindings {query binding}}}}
        reader (fn [cell]
                 (memo/scope-key-reader {:ir (assoc plan ::memo/mounted-queries {method query})
                                         :cells {query cell} :invocation-key (Object.)}))
        cell (Object.)]
    (with-redefs [owned/owned-fn-id? #{root handler}]
      (is (= {:address query :scope method} (hof-memo/mounted-query plan analysis)))
      (is (nil? (hof-memo/mounted-query (assoc-in plan [:expressions [call port] :value] :request) analysis)))
      (is (nil? (hof-memo/mounted-query (assoc-in plan [:frame-layouts method :scopes] []) analysis)))
      (is (nil? (hof-memo/mounted-query plan (assoc-in analysis [:scopes (second method) :bindings query :host-selector?] false)))))
    (is (= ((reader cell) method) ((reader cell) method)))
    (is (not= ((reader cell) method) ((reader (Object.)) method)))))
