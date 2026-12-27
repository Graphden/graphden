(ns graphden.test-infra.public-inputs
  "Public input names shared by source inference and installed signatures."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [is]]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.installed-stock :as installed]))


(def branch-market-policy
  {:moderate-package-version! #{:pkg-name :pkg-version :decision :note}
   :semver-rank #{:version}
   :moderation-queue #{}
   :approvals-report #{:stamp :target-branch-id :approver-ids :approvals :author-id :allow-self?}
   :set-branch-policy! #{:branch-id :write-policy}
   :set-branch-review-policy! #{:branch-id :required-approvals :allow-self-approval? :approver-ids}
   :add-branch-comment! #{:source-branch-id :body :entity-name :entity-id}})


(def crud-apply-policy
  {:try-apply-create #{:entity-type :entity-data :type-str :form-data}
   :try-apply-update #{:entity-type :entity-data :type-str :form-data :id-uuid}
   :try-apply-seq-append #{:parsed :seq-binding}
   :try-apply-seq-update #{:parsed :item}
   :try-apply-seq-move #{:parsed :item}})


(def explorer-view
  {:explorer-view #{:name :uses :uses-all :also :also-all :effects :kinds :problems :namespaces :exclude :unused}})


(def history-presentation
  {:load-fn-change-events #{:fn-id :limit :offset}
   :preview-fn-history-restore #{:fn-id :branch-id :revision}
   :commit-fn-history-restore #{:fn-id :branch-id :revision :expected-current}
   :save-explorer-view #{:command :request}
   :apply-inheritance #{:command :request}})


(def layout-representation
  {:parse-json-body #{:request}
   :_parse-layout-body #{:request}
   :_fn-slot-seals #{:fn-id}
   :_layout-strip-facts-apply #{:elements :graph}
   :_layout-literal-reprs-apply #{:elements :graph}
   :slot-type-provenance #{:parsed}
   :render-value-repr #{:value :fn-id}
   :form-registry-target #{:registry :type-expr}
   :form-registry-selector #{:dispatch}
   :_form-exact-target #{:registry :type-expr}
   :_form-bounds #{:type-expr}
   :_form-value-fits? #{:value :type-expr}
   :trace-headers #{}})


(def list-projection
  {:graph-tree #{}
   :_types-usages-apply #{:parsed}
   :graph-search #{:q :descriptions?}
   :graph-namespace-fns #{:namespace-id}})


(def registry-receipt-policy
  {:current-user-label #{}
   :create-owned-branch! #{:branch-name}
   :secret-path-args #{:fn-defs}
   :strip-secret-paths #{:fn-defs}
   :materialize-package-fns #{:ns-root :version :fns}
   :package-version-materialized? #{:ns-root :version :fns}
   :package-upsert-pin #{:pkg-name :pkg-version}
   :package-pin-receipt #{:pkg-name :pkg-version}
   :remove-package-pin-apply #{:pkg-name :expected-id}
   :mirror-store-package-version! #{:pkg-name :version :row :origin-url :origin}})


(def small-policy
  {:str-clip #{:string :limit}
   :non-blank? #{:string}
   :str-pad-left #{:string :length :pad}
   :str-pad-right #{:string :length :pad}
   :header-get #{:headers :header-name}
   :pick-encoding #{:headers}
   :ui-prefs-read #{}
   :_live-service-endpoint #{:rows}})


(def view-member-policy
  {:view-members #{:name :views :uses :effects :kinds :problems :namespaces :exclude :unused}})


(def callbacks
  [[:_form-body-kw-callback {:value :text} :keyword]
   [:_mkv-package-name {:item {:package-name :text}} :text]])


(def ^:private status-codes
  {:ok-response 200 :not-modified-response 304 :unauthorized-response 401
   :not-found-response 404 :method-not-allowed-response 405 :too-many-requests-response 429 :error-response 500})


(defn exercise-responses!
  "Call the status and content-type axes directly so a derived response
   cannot hide a missing public name by pre-binding the other input."
  [ctx]
  (doseq [[n status] status-codes
          :let [root (ids/fn-id "web.response" n)
                prepared (installed/prepare ctx root)]
          args [{:headers {"Content-Type" "x/y"} :body "b"} {:headers {} :body ""}]]
    (is (= (assoc args :status status) (runtime/execute prepared root args)) (str n)))
  (let [root (ids/fn-id "web.response" :json-content-type)
        args {:status 201 :body "{}"}]
    (is (= (assoc args :headers {"Content-Type" "application/json"})
           (runtime/execute (installed/prepare ctx root) root args)))))


(defn exercise-callback-inputs!
  "Invoke the public argument across the nested callback and the fixed point."
  [ctx]
  (doseq [[n args expected] [[:render-prometheus {:m {"OS load-avg" 1.5}} "graphden_os_load_avg 1.5"]
                             [:_prom-fixed {:m {"nested" {"threads" 2}}} ["graphden_nested_threads 2"]]
                             [:platform-owned-def-names {:fn-defs [{:name :local :namespace "test.local"}]} []]]
          :let [root (ids/fn-id "core.system" n)]]
    (is (= expected (runtime/execute (installed/prepare ctx root) root args)) (str n))))


(defn exercise-shared-inputs!
  "A public input can feed several nested readers. Omission of an optional
   record and explicit nil both reach the fallback. The old execute endpoint
   also accepted incomplete records and omitted required entries. Explicit
   calls now check the declared fields before evaluating those readers."
  [prepare]
  (let [inspector (ids/fn-id "app.ui-inspector" :_inspector-diff-arg-label)
        canvas (ids/fn-id "app.ui-canvas-values" :_canvas-values-entry-title)
        diff (partial runtime/execute (prepare inspector) inspector)
        title (partial runtime/execute (prepare canvas) canvas)
        rejection (fn [run args]
                    (try (run args) nil
                         (catch clojure.lang.ExceptionInfo error
                           (let [{:keys [code type]} (ex-data error)] (or code type)))))]
    (is (= "arg ?" (diff {}) (diff {:diff nil})))
    (is (= "arg title" (diff {:diff {:change "added" :branch "main" :effects "" :local false
                                     :entity "arg" :slot "title" :position "2" :preview "" :fields []}})))
    (is (= "Inherited type at parent" (title {:entry {:label "value" :source-label "parent" :kind "slot"}})))
    (is (= :execution-error/type-mismatch (rejection diff {:diff {}})))
    (is (= :missing-required-input (rejection title {})))
    (is (= :record-input-required (rejection title {:entry nil})))
    (is (= :missing-required-input (rejection title {:entry {}})))))


(defn exercise!
  "Only use a native declaration when the function has no composition
   signature. Missing and ambiguous signatures must fail even for no inputs."
  [{:keys [structured-signatures base-fn-defs]}]
  (let [by-name (group-by :name (vals structured-signatures))]
    (doseq [group [branch-market-policy
                   (zipmap (keys status-codes) (repeat #{:headers :body}))
                   {:json-content-type #{:status :body}}
                   crud-apply-policy
                   explorer-view
                   history-presentation
                   layout-representation
                   list-projection
                   registry-receipt-policy
                   small-policy
                   view-member-policy]
            [n expected] group]
      (let [[signature & more] (by-name n)
            native (base-fn-defs n)
            inputs (if signature (:input-types signature) (:args native))]
        (is (and (or signature native) (empty? more) (= expected (set (keys inputs))))
            (str n " expected " expected ", got " (keys inputs)))))
    (doseq [[n inputs result] callbacks]
      (let [[signature & more] (by-name n)]
        (is (and (empty? more) (= inputs (:input-types signature)) (= result (:return signature)))
            (str n " callback signature"))))
    (doseq [n (conj (keys list-projection) :explorer-view)]
      (is (= #{:db} (:effects (first (by-name n)))) (str n " database effect")))))


(defn- installed-call
  [ctx module function]
  (let [id (ids/fn-id module function)]
    (partial runtime/execute (installed/prepare ctx id) id)))


(defn exercise-version-inputs!
  "Branch selection captures the same versions across multiple callbacks."
  [ctx]
  (let [resolve-one (installed-call ctx "storage.versioned" :_rv-resolved-version-for-eid)
        topic {:branch-id "topic" :created-at 2}
        latest {:branch-id "main" :created-at 4}
        versions {"a" [latest topic {:branch-id "main" :created-at 1}]}]
    (doseq [[id chain expected] [["a" ["unused" "topic" "main"] topic]
                                 ["a" ["main"] latest]
                                 ["absent" ["topic"] nil]
                                 ["a" [] nil]]]
      (is (= expected (resolve-one {:item {:id id} :branch-chain chain :versions-by-eid versions}))))
    (let [invalid {:item {:id "a"} :versions-by-eid {"a" [42]}}]
      (is (nil? (resolve-one (assoc invalid :branch-chain []))))
      (is (= :execution-error/type-mismatch
             (try (resolve-one (assoc invalid :branch-chain ["main"])) nil
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))
  (let [mapped (installed-call ctx "storage.versioned" :_rv-mapped-rows)
        args {:identities [{:id "a"} {:id "b"} {:id "missing"}]
              :branch-chain [:missing :main] :version-data-fields [:label]
              :versions-by-eid {:key-fn {:version-id-field :eid}
                                :version-rows [{:eid "a" :branch-id :main :created-at 1 :label "old"}
                                               {:eid "a" :branch-id :main :created-at 3 :label "current"}
                                               {:eid "b" :branch-id :main :created-at 4 :label "second"}]}}]
    (is (= [{:id "a" :label "current"} {:id "b" :label "second"} nil] (mapped args)))
    (is (= [nil nil nil] (mapped (assoc args :branch-chain []))))
    (is (= [] (mapped (assoc args :identities []))))))


(defn exercise-resource-inputs!
  [ctx]
  (let [route (installed/prepare ctx (ids/fn-id "app.common" :route))
        method (get-in route [::installed/routes [:method]])
        bundle (installed-call ctx "core.system" :concat-resources)
        calls (atom [])
        reader (fn [item] (swap! calls conj item) (str/upper-case item))]
    (is (false? (:required method)))
    (is (= [:union :keyword :null :text] (:type method)))
    (doseq [[paths expected] [[nil ""] [[] ""] [["z"] "Z"] [["b" "a" "b"] "B\n\nA\n\nB"]]]
      (reset! calls [])
      (is (= expected (bundle {:paths paths :coll {:reader reader}})))
      (is (= (vec paths) @calls)))))


(defn exercise-envelope-inputs!
  [ctx]
  (let [response (installed-call ctx "web.errors" :json-envelope-response)
        headers {"Content-Type" "application/json"}]
    (doseq [[input expected] [[nil {:status 200 :headers headers :body "{}"}]
                              [{} {:status 200 :headers headers :body "{}"}]
                              [{:http-status 201 :data "x"} {:status 201 :headers headers :body "{\"data\":\"x\"}"}]
                              [{:http-status 429 :error "retry"} {:status 429 :headers (assoc headers "Retry-After" "1")
                                                                  :body "{\"error\":\"retry\"}"}]]]
      (is (= expected (response {:envelope input}))))
    (let [failure (try (response {:envelope {:http-status 600}})
                       nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= :execution-error/type-mismatch (:type failure)))
      (is (= :refinement-mismatch (get-in failure [:errors 0 :code]))))
    (doseq [[n status reason] [[:_import-err-not-a-vector 400 "body-not-a-bundle"] [:_wd-err-pinned 409 "still-installed"]]]
      (let [result ((installed-call ctx "app.registry" n) {})]
        (is (= status (:status result)))
        (is (= headers (:headers result)))
        (is (str/includes? (:body result) reason))))))


(defn exercise-membership-inputs!
  "Only the selected branch consumes the predicate set."
  [ctx]
  (let [matches? (installed-call ctx "web.crud" :_types-candidates-effects-ok?)
        check (fn [allowed]
                (matches? {:values {:item-0 {:allowed-effects allowed}
                                    :item-1 {:allowed-effects allowed :item :sample
                                             :snapshot {:sample {:effects #{:db}}}}}}))]
    (is (true? (check nil)))
    (is (false? (check #{})))
    (is (true? (check #{:db})))
    (is (= :execution-error/type-mismatch
           (try (check #{"db"}) nil
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))
