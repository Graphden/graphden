(ns graphden.input.legacy-literal-routes-test
  (:require
    [clojure.edn :as edn]
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.interface :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.input.generated-source :as generated]
    [graphden.input.legacy-literal-routes :as literal]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.package-execution :as execution]
    [graphden.input.query-lookup-inline :as inline]
    [graphden.input.query-lookup-package :as normalized]
    [graphden.input.query-lookup-source :as query]
    [graphden.input.source-origins :as origins]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.input.staged-module :as staged]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.core :as types]))


(defn- definitions
  [path names]
  (let [{:keys [fns] module-ns :namespace} (migration-fixture/original-module (str "packages/" path "/fns.edn"))]
    (into [] (comp (filter #(contains? names (:name %))) (map #(assoc % :namespace module-ns))) fns)))


(defn- query-definitions
  [extra]
  (into []
        cat
        [(definitions "core/collections" #{:get :get-in})
         (definitions "core/logic" #{:coalesce :const :equal?})
         (definitions "core/strings" #{:str-to-keyword})
         (definitions "core/refinements" #{:path-segment :nullable-text :nullable-keyword :text-map})
         (definitions "web/ring-adapter" #{:ring-request-shape})
         (definitions "web/crud-delete" #{:_query-param-raw :_query-param-string-key :_query-param-keyword-key
                                          :_query-param-fallback :query-param})
         extra]))


(defn- legacy-rows
  [prepared]
  (let [rows (group-by :kind (parse/parse-prepared-module prepared))]
    {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
     :bindings (:binding rows) :list-items (:binding-list-item rows)}))


(deftest lexical-writer-shadows-only-the-string-query-reader
  (let [query-body {:parent :query-param :args {:request {:as :request} :param-name {:value "id"}}}
        route (assoc query-body :name :route :namespace "fixture")
        wrapper {:name :wrapper :namespace "fixture" :parent :const :args {:value query-body}}
        source (query-definitions [route wrapper])
        prepared (parse/prepare-module source {} {})
        graph (lookups/build-lookups (legacy-rows prepared))
        owner (ids/fn-id "fixture" :route)
        child (:fn-id (origins/child-at (origins/index prepared [wrapper])
                                        (ids/fn-id "fixture" :wrapper) [:args :value]))
        proof (literal/descriptor graph owner :param-name)
        inline-proof (literal/descriptor graph child :param-name)
        written (ids/slot-id (ids/fn-id "web.crud" :_query-param-string-key) :param-name)
        selector-id (ids/slot-id (ids/fn-id "web.crud" :query-param) :param-name)]
    (let [witness (query/descriptor graph owner route)
          inline-witness (query/descriptor graph child query-body)
          parent (ids/fn-id "web.crud" :query-param)]
      (is (= (:binding-id proof) (:binding-id witness)))
      (is (= (:binding-id inline-proof) (:binding-id inline-witness)))
      (is (= (ids/fn-id "core.refinements" :nullable-text) (:return-type-id witness)))
      (is (= (:reads witness) (:reads inline-witness)))
      (is (= 3 (count (:reads witness))))
      (is (nil? (query/descriptor graph owner (assoc-in route [:args :param-name :value] "other"))))
      (is (nil? (query/descriptor (assoc-in graph [:fn-map parent :expects-effects] #{:storage/write}) owner route))))
    (is (= (ids/binding-id owner selector-id) (:binding-id proof)))
    (is (= "id" (:value proof)))
    (is (= #{:request} (:accepted proof)))
    (is (= [written] (:written proof)))
    (is (= 2 (count (:prefer-incoming proof))))
    (is (not-any? (:write-mask proof) (:prefer-incoming proof)))
    (is (= proof (assoc inline-proof :owner-id owner :binding-id (ids/binding-id owner selector-id))))
    (is (= (ids/binding-id child selector-id) (:binding-id inline-proof)))
    (is (nil? (literal/descriptor graph owner :request)))
    (doseq [[key value] [[:fn-id (random-uuid)] [:id (random-uuid)] [:ref-fn-id owner]
                         [:resolver-fn-id owner] [:list-closed true] [:value-present false]
                         [:type-override-fn-id (ids/primitive-fn-id :text)] [:required false]]]
      (is (nil? (literal/descriptor (assoc-in graph [:binding-by-fn-slot [owner selector-id] key] value)
                                    owner :param-name))))))


(deftest expanded-inline-query-retains-the-original-bound-reference
  (let [body {:parent :query-param :args {:request {:as :request} :param-name {:value "id"}}}
        wrapper {:name :has-id? :namespace nil :parent :equal? :args {:a body :b {:value "match"}}}
        source (query-definitions [wrapper])
        owner (ids/fn-id nil :has-id?)
        prepared (parse/prepare-module source {} {})
        rows (legacy-rows prepared)
        graph (lookups/build-lookups rows)
        package (assoc (snapshot/package-index prepared source) :legacy-graph graph)
        child (origins/child-at @(:inline-origins package) owner [:args :a])]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (let [{:keys [fn-defs base-fn-defs]} (native-packages/load-native ["web"])
            _ (sync/register-type-aliases! fn-defs)
            _ (doseq [[name {module-ns :namespace :as base}] base-fn-defs]
                (registry/record-rich-types! (ids/fn-id module-ns name) name base))
            signatures (:by-id @registry/*rich-types-override*)
            old (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map base-fn-defs)))
            old-context {:compiled-registry (atom old) :graph-cache (atom rows) :base-fns {}}
            {:keys [roots entry]} (inline/prepare package owner signatures)
            implementations (into {} (map (fn [[name {module-ns :namespace impl :impl}]]
                                            [(ids/fn-id module-ns name) impl])) base-fn-defs)
            visible (set (keys (:declarations package)))
            sidecar (generated/emit package [owner] roots)
            installed (generated/install package [owner] roots visible sidecar)
            product (get-in installed [:query-lookups owner :inline-product-origin])
            changed (pr-str (assoc-in (staged/read-pinned (:bytes sidecar) (:sha256 sidecar))
                                      [:owners 0 :inline-origin :source-path] [:args :b]))
            helper-ids (get-in installed [:query-lookups owner :generated-ids])
            normalized (get-in installed [:query-lookups owner :package])
            runtime (execution/compile-package installed owner roots implementations)
            request {:request-method :get :uri "/fixture" :query-string "" :headers {} :body nil :async-channel nil}]
        (is (= (select-keys child [:fn-id :root-owner-id :enclosing-owner-id :source-path])
               (dissoc product :source-sha256)))
        (is (= (select-keys sidecar [:sha256]) (:generated-source runtime)))
        (doseq [[expected candidate payload]
                [[:unverified-generated-inline-origin (assoc installed :inline-origins (delay {})) sidecar]
                 [:generated-source-ledger-mismatch package
                  {:bytes (String/.getBytes changed java.nio.charset.StandardCharsets/UTF_8)
                   :sha256 (ids/digest-hex "SHA-256" changed)}]]]
          (is (= expected (try (generated/install candidate [owner] roots visible payload)
                               (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))
        (is (= 3 (count helper-ids)))
        (is (= (set helper-ids) (set (keys (:staged-proposals normalized)))))
        (is (= (:fn-id child) (get-in normalized [:closure-baselines (:fn-id child) :identity])))
        (is (= (:proposed entry) (edn/read-string (pr-str (:proposed entry)))))
        (is (= [(:fn-id child)] (vec (keep :ref-fn-id (get-in entry [:v2 :bindings])))))
        (is (= :unknown-input-field
               (try ((:invoke runtime) {:request {}} {})
                    (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
        (doseq [[fields expected] [[{} false]
                                   [{:query-params {"id" 17}} false]
                                   [{:query-params {"id" "match"}} true]
                                   [{:query-string "id=match"} true]]]
          (let [request (merge request fields)]
            (is (= expected (executor/execute old-context owner {:request request})
                   ((:invoke runtime) {:a {:request request}} {})))))))))


(deftest lexical-query-coercion-requires-all-incoming-writes-to-preserve-its-readers
  (let [extra (concat (definitions "core/strings" #{:str-trim :to-str})
                      (definitions "registry/marketplace" #{:_mkq-param :_mkq-kind-raw :_mkq-mine?}))
        forms (query-definitions extra)
        prepared (parse/prepare-module forms {} {})
        graph (lookups/build-lookups (legacy-rows prepared))
        incoming (writers/incoming-uses graph)
        package (assoc (snapshot/package-index prepared forms)
                       :legacy-graph (assoc graph ::writers/incoming (delay incoming)))
        owner (ids/fn-id "app.marketplace" :_mkq-kind-raw)
        wrapper (ids/fn-id "app.marketplace" :_mkq-mine?)
        original (first (get-in package [:originals owner]))
        visible (set (keys (:declarations package)))]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (let [{:keys [fn-defs base-fn-defs]} (native-packages/load-native ["web"])
            _ (sync/register-type-aliases! fn-defs)
            _ (doseq [[n d] base-fn-defs]
                (registry/record-rich-types! (ids/fn-id (:namespace d) n) n d))
            roots (:by-id @registry/*rich-types-override*)
            implementations (into {} (map (fn [[n d]] [(ids/fn-id (:namespace d) n) (:impl d)])) base-fn-defs)
            {:keys [proof]} (normalized/prepare package owner roots)
            checked (:legacy-graph package)
            check #(query/coerced-expansion %1 owner original %2 visible)
            untrusted (update incoming owner conj {:target owner :owner wrapper :kind :resolver-fn-id})
            request {:request-method :get :uri "/" :query-string "kind=+test+&mine=1"
                     :headers {} :body nil :async-channel nil}]
        (is (= "kind" (:value proof)))
        (is (= 3 (count (:reads proof))))
        (is (nil? (check graph roots)))
        (is (nil? (check (assoc checked ::writers/incoming (delay untrusted)) roots)))
        (is (nil? (check checked (assoc-in roots [(ids/fn-id "core.strings" :str-trim) :return] :any))))
        (let [legacy ((eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map base-fn-defs))) owner)
              raw-request (assoc request :query-string "other=overridden")
              incoming (surface/translate-arguments (surface/surface-entries owner graph) {:request raw-request})
              fallback-name-id (last (:prefer-incoming proof))
              reader (get-in proof [:reads 1 :request])]
          (is (= "" (legacy incoming {})))
          (is (= "overridden" (legacy (assoc incoming fallback-name-id "other") {})))
          (is (= "independent" (legacy (assoc incoming reader (assoc raw-request :query-params {:kind "independent"})) {}))))
        (doseq [[field value] [[:request {:value {}}] [:param-name {:value "overridden"}]]]
          (let [caller {:name :overrides :namespace "fixture" :parent :core.logic/const
                        :args {:value :app.marketplace/_mkq-kind-raw field value}}
                linked (lookups/build-lookups (legacy-rows (parse/prepare-module (conj forms caller) {} {})))]
            (is (nil? (check (assoc linked ::writers/incoming (delay (writers/incoming-uses linked))) roots)))))
        (let [artifact (generated/emit package [owner wrapper] roots)
              installed (generated/install package [owner wrapper] roots visible artifact)]
          (doseq [[id path expected] [[owner [:string :value :request] "test"]
                                      [wrapper [:a :string :value :request] true]]]
            (let [run (execution/compile-package installed id roots implementations)]
              (is (= (:sha256 artifact) (get-in run [:generated-source :sha256])))
              (is (= expected ((:invoke run) (assoc-in {} path request) {})))
              (is (= expected ((:invoke run) (assoc-in {} path (assoc request :query-string nil :query-params {"kind" " test " "mine" "1"})) {})))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type"
                    ((:invoke run) (assoc-in {} path (assoc request :query-string 42)) {}))))))))))
