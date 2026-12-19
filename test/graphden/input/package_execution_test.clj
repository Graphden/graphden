(ns ^:serial graphden.input.package-execution-test
  "Package replay tests replace shared lookup proof readers."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.analysis :as analysis]
    [graphden.input.asserted-vector :as asserted-vector]
    [graphden.input.compile :as input]
    [graphden.input.ir :as ir]
    [graphden.input.lazy-list-abi :as lazy-list]
    [graphden.input.literal-lookup :as literal-lookup]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.map-entry-abi :as map-entry]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-certification :as certification]
    [graphden.input.source-legacy-readers :as legacy-readers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.slot-resolution :as slots]
    [graphden.packages.sync :as sync]
    [graphden.storage.postgres.codec :as codec]
    [graphden.storage.protocol.config :as storage-config]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator])
  (:import
    (java.nio.charset
      StandardCharsets)))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
      (run))))


(defn- declarations
  [resource names]
  (let [{:keys [fns] module-ns :namespace} (migration-fixture/original-module resource)]
    (into [] (comp (filter #(contains? names (:name %)))
                   (map #(assoc % :namespace module-ns))) fns)))


(def ^:private loaded (delay (:base-fn-defs (native-packages/load-native ["core"]))))
(def ^:private mathx-loaded (delay (:base-fn-defs (native-packages/load-native ["core" "mathx"]))))


(defn- runtimes
  ([source root] (runtimes source root execution/compile-package))
  ([source root compile-package] (runtimes source root compile-package @loaded))
  ([source root compile-package base-fn-defs]
   (let [prepared (parse/prepare-module source {} {})
         records (group-by :kind (parse/parse-prepared-module prepared))
         graph {:fns (:fn records) :slots (:slot records) :fn-slots (:fn-slot records)
                :bindings (:binding records) :list-items (:binding-list-item records)}
         base-declarations (filter #(contains? base-fn-defs (:name %)) source)
         _ (doseq [{:keys [name] module-ns :namespace} base-declarations]
             (registry/record-rich-types! (ids/fn-id module-ns name) name (get base-fn-defs name)))
         roots (:by-id @registry/*rich-types-override*)
         implementations (into {} (map (fn [{:keys [name] module-ns :namespace}]
                                         [(ids/fn-id module-ns name) (:impl (get base-fn-defs name))])) base-declarations)
         canonical (compile-package (snapshot/package-index prepared source)
                                    root roots implementations)
         legacy (eager/compile-all (assoc (lookups/build-lookups graph)
                                          :base-fns (registry/compute-base-fns-map base-fn-defs)))
         invoke (fn [compiled args]
                  (executor/execute {:compiled-registry (atom compiled)
                                     :graph-cache (atom graph) :base-fns {}}
                                    root args))]
     {:analysis (:analysis canonical) :staged-source (:staged-source canonical)
      :canonical #(invoke {root (:invoke canonical)} %)
      :legacy #(invoke legacy %)})))


(defn- rejection-code
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo failure (:code (ex-data failure)))))


(deftest native-assert-some-reads-the-result-of-a-reference
  (let [primitives (into (declarations "packages/core/logic/fns.edn" #{:assert-some})
                         (declarations "packages/core/collections/fns.edn" #{:get}))
        outcome (fn [f]
                  (try {:value (executor/with-fresh-call-cache #(f {}))}
                       (catch clojure.lang.ExceptionInfo failure
                         {:message (ex-message failure) :data (ex-data failure)})))]
    (doseq [[index value] (map-indexed vector [nil false 0 "found"])]
      (let [lookup (keyword (str "lookup-" index))
            checked (keyword (str "checked-lookup-" index))
            root (ids/fn-id "fixture" checked)
            source (into primitives
                         [{:namespace "fixture" :name lookup :parent :get
                           :args {:coll {:value {:item value}} :key {:value :item} :default nil}}
                          {:namespace "fixture" :name checked :parent :assert-some
                           :args {:value lookup}}])
            {:keys [analysis legacy canonical]} (runtimes source root)
            prior (outcome legacy)]
        (is (= [:value] (mapv :mode (:dependencies analysis))))
        (if (nil? value)
          (is (= :execution-error/nil-assertion (get-in prior [:data :type])))
          (is (= {:value value} prior)))
        (is (= prior (outcome canonical)))))))


(deftest an-open-optional-if-arm-accepts-the-original-supplied-values
  (let [root (ids/fn-id "fixture" :optional-else)
        forms (into (declarations "packages/core/logic/fns.edn" #{:if})
                    (conj (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                          {:namespace "fixture" :name :optional-else :parent :if
                           :args {:test false :then "then"}}))
        {:keys [analysis legacy canonical]} (runtimes forms root)]
    (is (symbol? (get-in analysis [:public-input :routes [:else] :completion-type])))
    (doseq [[args expected] [[{} nil] [{:else false} false]
                             [{:else "otherwise"} "otherwise"] [{:else {:x 1}} {:x 1}]]]
      (is (= expected (legacy args) (canonical args))))))


(deftest form-decode-replays-one-value-across-the-lazy-callback-branches
  (binding [types/*type-aliases-override* (atom {})]
    (let [{:keys [base-fn-defs fn-defs]} (native-packages/load-native ["web"])
          type-forms (filter #(some % [:type :list :map :union :refine :variant :fn-type]) fn-defs)
          source (into (vec type-forms)
                       cat
                       [(declarations "packages/core/logic/fns.edn" #{:ensure-type :if :is-a?})
                        (declarations "packages/core/collections/fns.edn" #{:last :update-vals})
                        (declarations "packages/web/crud-parse/fns.edn"
                                      #{:_form-decode-raw :_form-decoded :_form-decoded-value :form-decode})])
          root (ids/fn-id "web.crud" :form-decode)
          _ (sync/register-type-aliases! source)
          compile-owner (fn [{:keys [prepared]} owner roots implementations]
                          (let [{:keys [blocked package]} (certification/verify-plan prepared source {} roots)]
                            (is (nil? (get blocked owner)))
                            (execution/compile-package package owner roots implementations)))
          {:keys [analysis legacy canonical]}
          (runtimes source root compile-owner base-fn-defs)]
      (is (= #{[] [:string]} (set (keys (get-in analysis [:public-input :routes])))))
      (doseq [body [nil "" "bare" "a=1" "a=first&a=last&b=x+y" "a=nonempty&a=&b="]]
        (let [args {:string body}]
          (is (= (legacy args) (canonical args)) (pr-str body)))))))


(deftest auth-middleware-routes-the-ring-request-and-continuation-in-v2
  (binding [types/*type-aliases-override* (atom {})]
    (let [{:keys [base-fn-defs fn-defs]} (native-packages/load-native ["web"])
          type-forms (filter #(some % [:type :list :map :union :refine :variant :fn-type]) fn-defs)
          source (into (vec type-forms)
                       cat
                       [(declarations "packages/core/logic/fns.edn" #{:if})
                        (declarations "packages/core/collections/fns.edn" #{:assoc :get})
                        (declarations "packages/core/system/fns.edn"
                                      #{:_ring-response--w-status :_ring-response--w-headers :ring-response})
                        (declarations "packages/web/reitit/fns.edn" #{:middleware :proceed})
                        (declarations "packages/web/ring-adapter/fns.edn"
                                      #{:authenticate-request :_request-principal :request-authenticated? :auth-active?
                                        :_default-auth-fail-body :default-auth-fail-response :_auth-enforce
                                        :_auth-required-body :auth-required-middleware})])
          root (ids/fn-id "web.ring-adapter" :auth-required-middleware)
          _ (sync/register-type-aliases! source)
          implementations (into {} (keep (fn [{module :namespace :keys [name]}]
                                           (when-let [base (get base-fn-defs name)]
                                             (let [id (ids/fn-id module name)]
                                               (registry/record-rich-types! id name base)
                                               [id (:impl base)]))))
                                source)
          roots (:by-id @registry/*rich-types-override*)
          prepared (parse/prepare-module source {} {})
          {:keys [package blocked]} (certification/verify-plan prepared source {} roots)
          {:keys [invoke]} (execution/compile-package package root roots implementations)
          request {:request-method :post :uri "/test" :query-string nil :headers {} :body nil :async-channel nil
                   :remote-addr "127.0.0.1" :server-port 9000}
          accepted (assoc-in request [:headers "authorization"] "Bearer fixture")
          provider (auth/single-token-provider "fixture")
          invoke-request (fn [provider request]
                           (let [ctx {:compiled-registry (atom {root invoke}) :auth-provider provider}
                                 mw (executor/execute ctx root {})
                                 reads (atom [])
                                 next-handler (fn [request]
                                                (swap! reads conj request)
                                                {:status 204 :headers {} :body nil})]
                             [(((:wrap mw) next-handler) request) @reads]))]
      (is (nil? (get blocked root)))
      (is (= [{:status 204 :headers {} :body nil} [request]] (invoke-request nil request)))
      (is (= [{:status 204 :headers {} :body nil} [accepted]] (invoke-request provider accepted)))
      (let [[response reads] (invoke-request provider request)]
        (is (= 401 (:status response)))
        (is (empty? reads))))))


(deftest required-callback-field-preserves-the-optional-native-read
  (let [source (into (declarations "packages/core/refinements/fns.edn" #{:nullable-text})
                     (concat (declarations "packages/core/logic/fns.edn" #{:not})
                             (declarations "packages/core/strings/fns.edn" #{:blank? :non-blank?})))
        root (ids/fn-id "core.strings" :non-blank?)
        public (ids/slot-id root :string)
        calls (atom [])
        base-definitions (update-in @loaded [:blank? :impl]
                                    (fn [invoke]
                                      (fn [args ctx]
                                        (swap! calls conj (set (keys args)))
                                        (invoke args ctx))))
        compile-owner (fn [package id roots impls]
                        (let [prepared (:prepared package)
                              verified (certification/verify-plan prepared source {} roots)
                              certified (:package verified)
                              stored (get-in certified [:closure-baselines root :legacy :arguments])
                              changed (mapv #(cond-> % (= [:args :string] (:source-path %))
                                                     (assoc :source-slot-id public)) stored)]
                          (is (= :unproved-optional-native-reader
                                 (rejection-code #(execution/compile-package
                                                    (assoc-in certified [:closure-baselines root :legacy :arguments] changed)
                                                    id roots impls))))
                          (let [compiled (execution/compile-package certified id roots impls)
                                frozen (snapshot/freeze-source-analysis certified [id] roots)
                                native (update-vals (get-in frozen [:options :implementations])
                                                    #(assoc % :impl (get impls (:base-fn-id %))))
                                competing (assoc-in native [id :argument-paths :value] [public])]
                            (is (= :unproved-optional-native-reader
                                   (rejection-code #(input/compile-named (:analysis compiled)
                                                                         {:context (:context compiled)
                                                                          :implementations competing}))))
                            compiled)))]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! source)
      (let [{:keys [legacy canonical analysis]} (runtimes source root compile-owner base-definitions)]
        (is (= [public :text true]
               ((juxt :id :type :required)
                (some #(when (= :string (:name %)) %) (get-in analysis [:scopes [] :configured-contract :fields])))))
        (doseq [[args expected] [[{} false] [{:string nil} false] [{:string ""} false] [{:string "x"} true]]]
          (reset! calls [])
          (is (= expected (legacy args) (canonical args)))
          (is (= [#{:string} #{:string}] @calls)))))))


(deftest typed-positional-inputs-retain-their-list-item-identity
  (let [list-base (declarations "packages/core/collections/fns.edn" #{:list})
        tuple {:name :tuple :namespace "fixture" :parent :list
               :args {:items {:append [{:as :path}] :closed true}}}
        typed {:name :typed :namespace "fixture" :parent :tuple :args {:path {:as :path :type :text}}}
        renamed (assoc typed :name :renamed :args {:path {:as :url :type :text}})
        definitions (into list-base [tuple typed renamed])
        owner (ids/fn-id "fixture" :tuple)
        field (ids/slot-id owner :path)
        stored-item (ids/binding-list-item-id (ids/binding-id owner (ids/slot-id (ids/fn-id "core.collections" :list) :items)) 0)
        compile-owner (fn [package root roots implementations]
                        (let [entry (get-in (snapshot/freeze-declarations package [root] roots) [:entries root])
                              anchor (get-in entry [:configurations [:path] :positional-pin])]
                          (when (= root (ids/fn-id "fixture" :typed))
                            (is (= [field stored-item] ((juxt :slot-id :item-id) anchor)))
                            (let [certified (snapshot/with-certified-owner package root roots)
                                  altered (assoc-in certified [:closure-baselines root :v2 :configurations [:path]
                                                               :positional-pin :item-id] field)]
                              (is (= :positional-type-origin-mismatch
                                     (rejection-code #(snapshot/freeze-declarations altered [root] roots))))))
                          (execution/compile-package package root roots implementations)))]
    (doseq [[name arg] [[:typed :path] [:renamed :url]]]
      (let [runtime (runtimes definitions (ids/fn-id "fixture" name) compile-owner)]
        (is (= ["/about"] ((:legacy runtime) {arg "/about"}) ((:canonical runtime) {arg "/about"})))))))


(deftest a-native-argument-reads-the-more-specific-same-name-field
  (let [root (ids/fn-id "fixture" :tag)
        base (ids/fn-id "core.strings" :str-upper)
        field (ids/slot-id root :string)
        native (ids/slot-id base :string)
        source (into (declarations "packages/core/strings/fns.edn" #{:str-upper})
                     [{:name :tag-name :namespace "fixture" :refine {:base :text :constraint [:in #{"a" "b"}]}}
                      {:name :tag :namespace "fixture" :parent :str-upper :args {:string {:type :tag-name}}}
                      {:name :preset :namespace "fixture" :parent :tag :args {:string "a"}}])
        compile-owner (fn [package root roots implementations]
                        (let [{:keys [entries]} (snapshot/freeze-declarations package [root] roots)
                              entry (get entries root)
                              result (execution/compile-package package root roots implementations)]
                          (is (= {field native} (get-in entry [:origin-ledger :mapping :native-field-links])))
                          (is (= [field] (get-in result [:analysis :scopes [] :signature-source :argument-paths :string])))
                          result))
        open (runtimes source root compile-owner)
        preset (runtimes source (ids/fn-id "fixture" :preset) compile-owner)]
    (is (= "B" ((:legacy open) {:string "b"}) ((:canonical open) {:string "b"})))
    (is (= "A" ((:legacy preset) {}) ((:canonical preset) {})))
    (let [wider (assoc-in (nth source 2) [:args :string :type] :any)
          inputs (assoc source 2 wider)
          plan (source/plan-module inputs (parse/prepare-module inputs {} {}))]
      (is (= [:field-projection-required]
             (mapv :code (:blockers (first (filter #(= root (:identity %)) (:definitions plan)))))))
      (let [fn-id (ids/fn-id "fixture" :competing)
            ;; A second parent still exposes its own independent :string.
            ambiguous {:namespace "fixture" :name :competing :parents [:tag :str-trim]}
            inputs (into source (conj (declarations "packages/core/strings/fns.edn" #{:str-trim})
                                      ambiguous))
            prepared (parse/prepare-module inputs {} {})]
        (is (= :unverified-source-declaration
               (rejection-code #(snapshot/freeze-declarations (snapshot/package-index prepared inputs) [fn-id]))))))))


(deftest a-closed-list-of-known-pairs-preserves-order-and-result-type
  (let [pair (fn [name key value]
               {:namespace "fixture" :name name :parent :list
                :args {:items {:append [{:value key} {:value value}] :closed true}}})
        source (into (declarations "packages/core/collections/fns.edn" #{:list :pairs->map})
                     (concat (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                             [(pair :earlier :name "Ada")
                              (pair :later :name 2)
                              (pair :flag :ready true)
                              {:namespace "fixture" :name :result :parent :pairs->map
                               :args {:entries {:append [:earlier :later :flag] :closed true}}}]))
        root (ids/fn-id "fixture" :result)
        {:keys [canonical legacy analysis]} (runtimes source root)]
    (is (= {:name 2 :ready true} (legacy {}) (canonical {})))
    (is (= {:name :int :ready :bool} (get-in analysis [:scopes [] :signature :return])))))


(deftest a-scoped-typed-reference-keeps-a-single-original-row
  (let [source (into (declarations "packages/core/logic/fns.edn" #{:if :const})
                     (concat (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                             (declarations "packages/core/strings/fns.edn" #{:str-trim})
                             [{:namespace "fixture" :name :producer :parent :const
                               :args {:value " trim me "} :return-type :text}
                              {:namespace "fixture" :name :choose :parent :if
                               :args {:then :str-trim :else {:value "empty"}
                                      :string {:ref :producer :type :text}}}]))
        root (ids/fn-id "fixture" :choose)
        target (ids/slot-id (ids/fn-id "core.strings" :str-trim) :string)
        binding-id (ids/binding-id root target)
        compile-owner (fn [package owner roots implementations]
                        (let [migrated (snapshot/with-certified-owner package owner roots)
                              record (get-in migrated [:closure-baselines owner])
                              path [:then :string]
                              row (get-in record [:v2 :scoped-inputs path :row])
                              tampered [(update-in record [:proposed :configure] dissoc path)
                                        (assoc-in record [:proposed :configure path :type] :int)]]
                          (is (= {:type :text} (get-in record [:proposed :configure path])))
                          (is (= [:ref :fixture/producer] (get-in record [:proposed :bind path])))
                          (is (= [binding-id (ids/primitive-fn-id :text)] ((juxt :id :type-override-fn-id) row)))
                          (is (= 1 (count (filter #(= binding-id (:id %)) (get-in record [:v2 :bindings])))))
                          (doseq [candidate tampered]
                            (is (= :blocked (get-in (source/verify-module {:definitions [candidate]} (:prepared migrated))
                                                    [:definitions 0 :status]))))
                          (execution/compile-package migrated owner roots implementations)))
        {:keys [canonical legacy]} (runtimes source root compile-owner)]
    (is (= "trim me" (legacy {:test true}) (canonical {:test true})))
    (is (= "empty" (legacy {:test false}) (canonical {:test false})))))


(deftest an-inline-scoped-reference-keeps-its-authored-pin-and-order
  (let [body {:parent :if
              :args {:then :str-trim :else {:value "empty"}
                     :string {:type :text :ref :producer}}}
        source (into (declarations "packages/core/logic/fns.edn" #{:if :const})
                     (concat (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                             (declarations "packages/core/strings/fns.edn" #{:str-trim})
                             [{:namespace "fixture" :name :producer :parent :const
                               :args {:value " trim me "} :return-type :text}
                              {:namespace "fixture" :name :choose-inline :parent :const
                               :args {:value body}}]))
        root (ids/fn-id "fixture" :choose-inline)
        child (parse/inline-declaration body [:choose-inline :value] "fixture")
        child-id (ids/fn-id "fixture" (:name child))
        compile-owner (fn [package owner roots implementations]
                        (let [migrated (snapshot/with-certified-owner package owner roots)
                              record (get-in migrated [:closure-baselines owner])
                              inline (first (vals (get-in record [:v2 :inline-definitions])))
                              target (ids/slot-id (ids/fn-id "core.strings" :str-trim) :string)
                              row (get-in inline [:scoped-inputs [:then :string] :row])]
                          (is (= child-id (:fn-id inline)))
                          (is (= [(ids/binding-id child-id target) (ids/primitive-fn-id :text)]
                                 ((juxt :id :type-override-fn-id) row)))
                          (execution/compile-package migrated owner roots implementations)))
        {:keys [legacy canonical]} (runtimes source root compile-owner)]
    (is (= "trim me" (legacy {:test true}) (canonical {:value {:test true}})))
    (is (= "empty" (legacy {:test false}) (canonical {:value {:test false}})))))


(deftest an-original-reference-type-refines-the-binding-before-execution
  (let [source (into (declarations "packages/core/logic/fns.edn" #{:const})
                     (concat (declarations "packages/core/collections/fns.edn" #{:first})
                             (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                             [{:namespace "fixture" :name :texts :parent :const
                               :args {:value {:value ["first"]}} :return-type [:list :text]}
                              {:namespace "fixture" :name :choose :parent :first
                               :args {:coll {:ref :texts :type [:list :text]}}}]))
        root (ids/fn-id "fixture" :choose)
        {:keys [canonical legacy]} (runtimes source root)]
    (is (= "first" (legacy {}) (canonical {})))
    (is (= :types/check-failed
           (try
             (runtimes (assoc-in source [(dec (count source)) :args :coll :type] [:list :int]) root)
             nil
             (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))


(deftest coalesce-evaluates-references-on-both-generic-value-slots
  (let [source (into (declarations "packages/core/logic/fns.edn" #{:coalesce :const})
                     (concat (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                             [{:namespace "fixture" :name :empty-value :parent :const
                               :args {:value {:value nil}} :return-type :null}
                              {:namespace "fixture" :name :text-value :parent :const
                               :args {:value {:value "fallback"}} :return-type :text}
                              {:namespace "fixture" :name :choose :parent :coalesce
                               :args {:value :empty-value :default :text-value}}]))
        root (ids/fn-id "fixture" :choose)
        {:keys [canonical legacy analysis]} (runtimes source root)]
    (is (= [:value :value] (mapv :mode (:dependencies analysis))))
    (is (= "fallback" (legacy {}) (canonical {})))))


(deftest coalesce-default-follows-the-legacy-environment-route
  (let [source (into (declarations "packages/core/logic/fns.edn" #{:coalesce :const})
                     (concat (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                             (declarations "packages/core/collections/fns.edn" #{:get})
                             [{:namespace "fixture" :name :fallback-value :parent :const
                               :args {:value "fallback"} :return-type :any}
                              {:namespace "fixture" :name :choose :parent :coalesce
                               :args {:value {:parent :get
                                              :args {:coll {:as :data :type [:map :keyword :any]}
                                                     :key {:value :primary} :default nil}}
                                      :default :fallback-value}}]))
        root (ids/fn-id "fixture" :choose)
        compile-owner (fn [package owner roots implementations]
                        (let [rows (group-by :kind (parse/parse-prepared-module (:prepared package)))
                              graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                                            :bindings (:binding rows) :list-items (:binding-list-item rows)})
                              migrated (snapshot/with-certified-owner (assoc package :legacy-graph graph) owner roots)
                              proof (get-in migrated [:closure-baselines root :legacy-leaf])]
                          (is (= (ids/slot-id (ids/fn-id "core.collections" :get) :default) (:slot-id proof)))
                          (is (= [(ids/slot-id (ids/fn-id "core.logic" :coalesce) :default)]
                                 (get-in proof [:row :target-path])))
                          (execution/compile-package migrated root roots implementations)))
        {:keys [canonical legacy]} (runtimes source root compile-owner)]
    (doseq [[data expected] [[{} "fallback"] [{:primary nil} "fallback"] [{:primary false} "fallback"] [{:primary 0} 0]]]
      (is (= expected (legacy {:data data}) (canonical {:value {:data data}}))))))


(deftest legacy-reference-can-open-the-reader-of-a-forwarded-input
  (let [source (into (declarations "packages/core/logic/fns.edn" #{:if :nil?})
                     (concat (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                             (declarations "packages/core/strings/fns.edn" #{:str-trim})
                             [{:namespace "fixture" :name :choose :parent :if
                               :args {:test {:parent :nil? :args {:value {:as :rows}}}
                                      :then {:value "empty"} :else {:value "nonempty"}
                                      :rows :str-trim :string {:type :text}}}]))
        owner (ids/fn-id "fixture" :choose)
        compile-owner (fn [package root roots implementations]
                        (let [migrated (snapshot/with-certified-owner package root roots)
                              entry (get-in migrated [:closure-baselines root])]
                          (is (= [:ref :core.strings/str-trim] (get-in entry [:proposed :bind [:test :rows]])))
                          (is (= [:project [:string]] (get-in entry [:proposed :bind [:test :rows :string]])))
                          (execution/compile-package migrated root roots implementations)))
        {:keys [canonical legacy]} (runtimes source owner compile-owner)]
    (doseq [value ["  a  " "  "]]
      (is (= "nonempty" (legacy {:string value}) (canonical {:string value}))))))


(deftest one-legacy-literal-feeds-both-checked-reference-occurrences
  (let [source (into (declarations "packages/core/logic/fns.edn" #{:if})
                     (concat (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                             (declarations "packages/core/strings/fns.edn" #{:str-upper})
                             [{:namespace "fixture" :name :upper-word :parent :str-upper
                               :args {:string {:as :word}}}
                              {:namespace "fixture" :name :choose :parent :if
                               :args {:then :upper-word :else :upper-word :word "hello"}}]))
        owner (ids/fn-id "fixture" :choose)
        compile-owner (fn [package root roots implementations]
                        (let [migrated (snapshot/with-migrated-bindings package [root] roots)
                              proof (get-in migrated [:closure-baselines root])
                              copied (some #(when (:copy-of (val %)) (key %)) (get-in proof [:v2 :scoped-inputs]))
                              omitted (update-in proof [:proposed :bind] dissoc copied)
                              replay (source/verify-module {:definitions [omitted]} (:prepared migrated))]
                          (is (vector? copied))
                          (is (= :scoped-origin-mismatch (get-in replay [:definitions 0 :blockers 0 :code])))
                          (execution/compile-package migrated root roots implementations)))
        {:keys [canonical legacy]} (runtimes source owner compile-owner)]
    (doseq [test-value [true false]]
      (is (= "HELLO" (legacy {:test test-value}) (canonical {:test test-value}))))))


(deftest scoped-value-reference-retains-the-checks-of-its-new-use
  (let [operation (fn [name field input-type result]
                    {:namespace "scoped" :name name :args {field {:type input-type}} :return-type result})
        base-declarations [(operation :sink :left :text :text) (operation :reader :deep :any :text)
                           (operation :middle :inner :any :any) (operation :leaf :sample :any :any)]
        source (into base-declarations [{:namespace "scoped" :name :producer :parent :middle :args {:inner :leaf}}
                                        {:namespace "scoped" :name :host :parent :sink
                                         :args {:left :reader :deep :producer}}])
        native (into {} (map (fn [{:keys [name args] :as base}]
                               (let [field (first (keys args))]
                                 [name (assoc base :impl
                                              (fn [arguments _]
                                                (let [value (runtime/resolve-arg arguments field)]
                                                  (if (= :reader name) (pr-str value) value))))]))) base-declarations)
        owner (ids/fn-id "scoped" :host)
        receipt (atom nil)
        {:keys [canonical legacy analysis]}
        (runtimes source owner
                  (fn [package id roots implementations]
                    (let [migrated (snapshot/with-certified-owner package id roots)]
                      (reset! receipt (get-in migrated [:closure-baselines id]))
                      (execution/compile-package migrated id roots implementations))) native)
        certificate (some :scope-certificate (get-in @receipt [:legacy :arguments]))
        child-path (conj (get-in certificate [:row :scope-path]) (get-in certificate [:row :id]))
        inner (ids/slot-id (ids/fn-id "scoped" :middle) :inner)
        checks (into {} (map (juxt :address :expected-type)) (:obligations analysis))]
    (is (= :authored-source-equivalent (:verification @receipt)))
    (is (= (:obligations analysis) (:obligations certificate)))
    (is (= :any (get checks (:address certificate))))
    (is (= :any (get checks [[owner child-path] [inner]])))
    (doseq [value [nil false "field"]]
      (is (= (pr-str value) (legacy {:sample value})
             (canonical {:left {:deep {:inner {:sample value}}}}))))))


(deftest secondary-record-fields-remain-visible-during-native-parent-execution
  (let [decl {:namespace "fixture" :name :TextInput :type {:text :text}}
        child {:namespace "fixture" :name :upper-record :parents [:str-upper :TextInput]}
        source (into [decl child] (declarations "packages/core/strings/fns.edn" #{:str-upper}))
        root (ids/fn-id "fixture" :upper-record)
        {:keys [legacy canonical analysis]} (runtimes source root)]
    (is (= [(:fn-id analysis) []] (:root-scope analysis)))
    (is (= :text (get-in analysis [:public-input :routes [:text] :completion-type])))
    (is (= "MIXED" (legacy {:string "MiXeD" :text "separate"})
           (canonical {:string "MiXeD" :text "separate"})))))


(deftest a-stored-literal-cannot-fill-only-one-of-two-legacy-renames
  (let [decls (concat (declarations "packages/core/collections/fns.edn" #{:vec :get})
                      (declarations "packages/web/crud-parse/fns.edn" #{:row-id-name-pair}))
        sample {:namespace "fixture" :name :pair :parent :row-id-name-pair
                :args {:item {:value {:id "u1" :name "n1"}}}}
        source (conj (vec decls) sample)
        root (ids/fn-id "fixture" :pair)
        compiled (fn [package owner roots _]
                   (let [context (:prepared package)
                         graph (legacy-readers/owner-index context owner)
                         plan (certification/verify-plan context source {:legacy-graph graph} roots)]
                     (is (= :scope-replay-mismatch (get-in plan [:blocked owner :code])))
                     {:invoke (fn [_ _] nil)}))
        {:keys [legacy]} (runtimes source root compiled)]
    (is (= ["u1" "n1"] (legacy {})))))


(deftest a-projected-literal-map-proves-its-checked-lookup-result
  (let [root (ids/fn-id "fixture" :has-error)
        source (into [{:namespace "fixture" :name :error? :parent :some?
                       :args {:value {:parent :get :args {:coll {:as :listing :type [:map :keyword :any]}
                                                          :key {:value :error} :default nil}}}}
                      {:namespace "fixture" :name :has-error :parent :error?
                       :args {:listing {:value {:kind "fns" :error "bad-kind"}}}}]
                     cat [(declarations "packages/core/logic/fns.edn" #{:some?})
                          (declarations "packages/core/collections/fns.edn" #{:get})])
        evidence (atom nil)
        prove literal-lookup/proves-read?
        compile-source (fn [package owner roots native]
                         (execution/compile-package (snapshot/with-certified-owner package owner roots) owner roots native))
        {:keys [legacy canonical]}
        (with-redefs [literal-lookup/proves-read?
                      (fn [before after certs check]
                        (when (prove before after certs check)
                          (reset! evidence [before after certs check])
                          true))]
          (runtimes source root compile-source @loaded))]
    (is (= true (legacy {}) (canonical {})))
    (is (some? @evidence))
    (when-let [[before after certs check] @evidence]
      (is (= :any (:expected-type check)))
      (is (not (prove before after [] check)))
      (is (not (prove before after (mapv #(assoc-in % [:row :value :error] 7) certs) check)))
      (is (not (prove before after certs (assoc check :id (random-uuid))))))))


(deftest read-of-a-constant-record-retains-a-checked-keyword-result
  (let [root (ids/fn-id "fixture" :tagged?)
        source (into [{:namespace "fixture" :name :tagged :parent :const
                       :args {:value {:value {:tag :ok :value "text"}}}}
                      {:namespace "fixture" :name :tagged? :parent :variant-is?
                       :args {:coll :tagged :tag {:value :ok}}}]
                     cat [(declarations "packages/core/logic/fns.edn" #{:const :equal?})
                          (declarations "packages/core/collections/fns.edn" #{:get})
                          (declarations "packages/core/variants/fns.edn" #{:variant-tag :variant-is?})])
        evidence (atom nil)
        prove literal-lookup/proves-read?
        compile-source (fn [package owner roots native]
                         (let [verified (snapshot/with-certified-owner package owner roots)]
                           (execution/compile-package verified owner roots native)))
        {:keys [legacy canonical]} (with-redefs [literal-lookup/proves-read?
                                                 (fn [before after certs check]
                                                   (when (prove before after certs check)
                                                     (reset! evidence [before after certs check])
                                                     true))]
                                     (runtimes source root compile-source @loaded))]
    (is (= true (legacy {}) (canonical {})))
    (is (some? @evidence))
    (when-let [[before after certs check] @evidence]
      (let [address (:address check)
            map-address (:address (first certs))
            lookup-path (second (first map-address))
            key-address [[root lookup-path] (get-in after [:scopes lookup-path :signature-source :argument-paths :key])]
            constant-path (conj lookup-path (get-in (first certs) [:row :id]))
            record-address [[root constant-path] (get-in after [:scopes constant-path :signature-source :argument-paths :value])]
            at (fn [path addr] [:scopes path :bindings addr :expression :value])
            binding (get-in after [:scopes lookup-path :bindings map-address])
            expected (:expected-type binding)
            actual (get-in binding [:reference :actual-type])]
        (is (= [:map :keyword :any] (literal-lookup/keyword-map-read-type after map-address expected actual)))
        (is (nil? (literal-lookup/keyword-map-read-type
                    (assoc-in after (at constant-path record-address) {:tag :ok "extra" 0})
                    map-address expected actual)))
        (is (nil? (literal-lookup/keyword-map-read-type after map-address [:union :null [:map :text :any]] actual)))
        (is (false? (boolean (prove before after [] check))))
        (doseq [graph [(assoc-in after (at lookup-path key-address) :missing)
                       (assoc-in after (at constant-path record-address) {:tag "wrong"})
                       (assoc-in after [:proofs address :status] :deferred)
                       (assoc-in after [:scopes constant-path :signature-source :base-fn-id] (random-uuid))]]
          (is (false? (boolean (prove before graph certs check)))))))))


(deftest forwarded-input-reaches-two-distinct-uses-of-one-legacy-slot
  (let [base {:namespace "fixture" :name :combine
              :args {:left {:type :text} :right {:type :text}} :return-type :text}
        native (assoc base :impl (fn [args _]
                                   (str (runtime/resolve-arg args :left) "/" (runtime/resolve-arg args :right))))
        owner (ids/fn-id "fixture" :both)
        source (into (declarations "packages/core/strings/fns.edn" #{:str-upper})
                     [base
                      {:namespace "fixture" :name :left-reader :parent :str-upper}
                      {:namespace "fixture" :name :right-reader :parent :str-upper}
                      {:namespace "fixture" :name :both :parent :combine
                       :args {:left :left-reader :right :right-reader :string {:type :text}}}])
        compile-package (fn [package root roots impls]
                          (let [migrated (snapshot/with-migrated-forwarding package root :string roots)
                                receipt (get-in migrated [:closure-baselines root])]
                            (is (= :authored-source-equivalent (:verification receipt)))
                            (is (= {[:left :string] [:project [:string]] [:right :string] [:project [:string]]}
                                   (select-keys (get-in receipt [:proposed :bind]) [[:left :string] [:right :string]])))
                            (execution/compile-package migrated root roots impls)))
        {:keys [legacy canonical]} (runtimes source owner compile-package (assoc @loaded :combine native))]
    (is (= "AB/AB" (legacy {:string "Ab"}) (canonical {:string "Ab"})))
    (is (= "/" (legacy {:string ""}) (canonical {:string ""})))))


(deftest forwarded-input-preserves-lazy-conditional-branches
  (let [owner (ids/fn-id "fixture" :choose)
        source (into [{:namespace "fixture" :name :left-reader :parent :str-upper}
                      {:namespace "fixture" :name :right-reader :parent :str-upper}
                      {:namespace "fixture" :name :choose :parent :if
                       :args {:then :left-reader :else :right-reader :string {:type :text}}}]
                     cat [(declarations "packages/core/strings/fns.edn" #{:str-upper})
                          (declarations "packages/core/logic/fns.edn" #{:if})
                          (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})])
        calls (atom 0)
        implementations (update-in @loaded [:str-upper :impl]
                                   (fn [impl]
                                     (fn [args context]
                                       (swap! calls inc)
                                       (impl args context))))
        compile-package (fn [package root roots impls]
                          (let [migrated (snapshot/with-migrated-forwarding package root :string roots)]
                            (execution/compile-package migrated root roots impls)))
        {:keys [legacy canonical]} (runtimes source owner compile-package implementations)]
    (doseq [test [true false]
            run [legacy canonical]]
      (reset! calls 0)
      (is (= "DATA" (run {:test test :string "data"})))
      (is (= 1 @calls)))))


(defn- staged-options
  [legacy proposed visible]
  (let [text (pr-str proposed)]
    {:legacy-module legacy :bytes (String/.getBytes text StandardCharsets/UTF_8)
     :sha256 (ids/digest-hex "SHA-256" text) :visible-fn-ids visible}))


(defn- staged-floor
  [payload checksum]
  (let [module-ns "core.arithmetic"
        root (ids/fn-id module-ns :floor)
        base (get @loaded :floor)
        _ (registry/record-rich-types! root :floor base)
        frozen (execution/compile-staged-primitive root (:by-id @registry/*rich-types-override*)
                                                   {root (:impl base)}
                                                   {:bytes payload :sha256 checksum :visible-fn-ids #{root}})]
    (assoc frozen :execute #(executor/execute {:compiled-registry (atom {root (:invoke frozen)})} root %))))


(deftest runtime-matches-when-a-scoped-argument-introduces-an-inline-reference
  (let [strings (declarations "packages/core/strings/fns.edn" #{:_csv-escape-cell :str-upper :str-trim})
        inline {:parent :str-trim :args {:string " Ada "}}
        host {:namespace "fixture" :name :host :parent :_csv-escape-cell
              :args {:value :str-upper :string inline}}
        source (conj strings host)
        owner (ids/fn-id "fixture" :host)
        slot (ids/slot-id (ids/fn-id "core.strings" :str-upper) :string)
        compile-with-proof (fn [package root roots implementations]
                             (let [verified (snapshot/with-certified-owner package root roots)
                                   entry (get-in verified [:closure-baselines root])
                                   child (get-in entry [:v2 :inline-definitions [slot]])]
                               (is (= :authored-source-equivalent (:verification entry)))
                               (is (= (:fn-id child) (get-in entry [:v2 :scoped-inputs [:value :string] :row :ref-fn-id])))
                               (execution/compile-package verified root roots implementations)))
        {:keys [legacy canonical]} (runtimes source owner compile-with-proof)]
    (is (= "ADA" (legacy {}) (canonical {})))))


(deftest checked-polymorphic-list-execution-matches-the-legacy-graph
  (let [child {:namespace "fixture" :name :directory :parent :zipmap
               :args {:keys {:append [{:value :first} {:value :second}] :closed true}
                      :vals {:append ["one" 2] :closed true}}}
        source (conj (declarations "packages/core/collections/fns.edn" #{:zipmap}) child)
        root (ids/fn-id "fixture" :directory)
        base (ids/fn-id "core.collections" :zipmap)
        prepared (parse/prepare-module source {} {})
        entry (first (:definitions (source/plan-module [child] prepared)))
        module {:namespace "fixture" :fns [(dissoc child :namespace)]}
        staged (assoc module :input-format 2 :fns [(dissoc (:proposed entry) :namespace)])
        run (fn [visible]
              (let [options (staged-options module staged visible)]
                (runtimes source root #(execution/compile-staged-module %1 %2 %3 %4 options))))
        {:keys [canonical legacy analysis]} (run #{root base})]
    (is (= :checked (:status analysis)))
    (is (= {:first "one" :second 2} (legacy {}) (canonical {})))
    (is (= :staged-function-not-visible (rejection-code #(run #{root}))))))


(deftest inherited-list-contributors-execute-in-legacy-order
  (let [prefix {:namespace "fixture" :name :subtotal :parent :sub :args {:nums [100 10]}}
        suffix {:namespace "fixture" :name :total :parent :subtotal
                :args {:nums {:append [{:parent :floor :args {:number 2.7}}] :closed true}}}
        source (into (declarations "packages/core/arithmetic/fns.edn" #{:sub :floor}) [prefix suffix])
        {:keys [canonical legacy analysis]} (runtimes source (ids/fn-id "fixture" :total))]
    (is (= :checked (:status analysis)))
    (is (= 88 (legacy {}) (canonical {})))))


(deftest shipped-described-rename-retains-binding-metadata-and-runtime-values
  (let [source (into (declarations "packages/core/strings/fns.edn" #{:to-str})
                     (declarations "packages/app/branches/fns.edn" #{:_approval-status-source-ref}))
        owner (ids/fn-id "app.branches" :_approval-status-source-ref)
        target (ids/slot-id (ids/fn-id "core.strings" :to-str) :value)
        alias-id (ids/slot-id owner :source-branch-id)
        {:keys [canonical legacy analysis]} (runtimes source owner)
        configured (some #(when (= target (:id %)) %) (get-in analysis [:scopes [] :configured-contract :fields]))]
    (is (= :checked (:status analysis)))
    (is (= "The proposal (source) branch to report on." (:description configured)))
    (is (= alias-id (get-in analysis [:public-input :routes [:source-branch-id] :origin-field-id])))
    (is (= :text (get-in analysis [:scopes [] :signature :return])))
    (is (= "00112233-4455-6677-8899-aabbccddeeff"
           (legacy {:source-branch-id #uuid "00112233-4455-6677-8899-aabbccddeeff"})
           (canonical {:source-branch-id #uuid "00112233-4455-6677-8899-aabbccddeeff"})))))


(deftest described-rename-checks-each-id-at-the-typed-list-read
  (let [source (into (declarations "packages/core/collections/fns.edn" #{:empty?})
                     (declarations "packages/web/crud-delete/fns.edn" #{:_owner-fn-ids-empty?}))
        {:keys [canonical legacy]} (runtimes source (ids/fn-id "web.crud" :_owner-fn-ids-empty?))]
    (doseq [xs [[] [(random-uuid)]]]
      (is (= (empty? xs) (legacy {:owner-fn-ids xs}) (canonical {:owner-fn-ids xs}))))
    (doseq [invalid [nil "text" [1]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match"
            (canonical {:owner-fn-ids invalid}))))))


(deftest shipped-documenting-value-does-not-install-a-default-binding
  (let [source (declarations "packages/core/system/fns.edn" #{:parse-json})
        owner (ids/fn-id "core.system" :parse-json)
        field (ids/slot-id owner :keywordize)
        {:keys [canonical legacy analysis]} (runtimes source owner)
        node (some #(when (= field (:id %)) %) (get-in analysis [:scopes [] :configured-contract :fields]))
        package (snapshot/package-index (parse/prepare-module source {} {}) source)
        frozen (snapshot/freeze-declarations package [owner] (:by-id @registry/*rich-types-override*))
        declared (some #(when (= field (:id %)) %) (get-in frozen [:entries owner :contract :fields]))]
    (is (= :checked (:status analysis)))
    (is (= {:type :bool :required false :value true
            :description "When true, convert string keys to keywords."} (:declaration declared)))
    (is (false? (:required node)))
    (is (empty? (get-in frozen [:entries owner :bindings])))
    (is (= [[[owner []] [(ids/slot-id owner :string)]]] (:required-addresses analysis)))
    (doseq [[arguments expected] [[{:string "{\"flag\":false,\"missing\":null}"} {"flag" false "missing" nil}]
                                  [{:string "{\"flag\":false}" :keywordize false} {"flag" false}]
                                  [{:string "{\"flag\":false}" :keywordize true} {:flag false}]]]
      (is (= expected (legacy arguments) (canonical arguments))))))


(deftest documenting-value-does-not-hide-an-explicit-inherited-false
  (let [child {:namespace "fixture" :name :string-keys :parent :parse-json
               :args {:keywordize {:value false}}}
        source (conj (declarations "packages/core/system/fns.edn" #{:parse-json}) child)
        owner (ids/fn-id "fixture" :string-keys)
        {:keys [canonical legacy analysis]} (runtimes source owner)
        argument {:string "{\"flag\":false,\"missing\":null}"}]
    (is (= :checked (:status analysis)))
    (is (= {"flag" false "missing" nil} (legacy argument) (canonical argument)))))


(deftest frozen-get-in-callback-retains-unconsumed-runtime-obligations
  (binding [types/*type-aliases-override* (atom {})]
    (let [base (into (declarations "packages/core/collections/fns.edn" #{:get-in})
                     (declarations "packages/core/refinements/fns.edn" #{:path-segment}))
          base-id (ids/fn-id "core.collections" :get-in)
          native (get @loaded :get-in)]
      (sync/register-type-aliases! base)
      (registry/record-rich-types! base-id :get-in native)
      (doseq [[value path default expected] [[{:leaf false} [:leaf] "fallback" false]
                                             [{:leaf nil} [:leaf] false nil]
                                             [{} [:leaf] false false]
                                             [nil [:leaf] false false]
                                             [{:leaf 7} ["leaf"] "fallback" "fallback"]]]
        (let [child {:namespace "fixture" :name :lookup :parent :get-in
                     :args {:map {:value value} :path {:value path} :default {:value default}}}
              source (conj base child)
              owner (ids/fn-id "fixture" :lookup)
              package (snapshot/package-index (parse/prepare-module source {} {}) source)
              roots (:by-id @registry/*rich-types-override*)
              {:keys [context options]} (snapshot/freeze-closure package [owner] roots)
              checked (analysis/analyze-effective-input context owner options)
              actual ((:impl native) {:map value :path path :default default} {})]
          (is (= :checked (:status checked)))
          (is (= expected actual))
          (is (= actual (validator/validate! (get-in checked [:scopes [] :signature :return]) actual)))
          (let [compiled (execution/compile-package package owner roots {base-id (:impl native)})]
            (is (= expected (executor/execute {:compiled-registry (atom {owner (:invoke compiled)})} owner {}))))))
      (let [without-proof (update @loaded :get-in dissoc :local-type-rules)]
        (is (= :rule-signature-view-required
               (rejection-code #(runtimes base base-id execution/compile-package without-proof))))))))


(deftest frozen-lookup-abi-and-source-field-share-the-declared-binder
  (binding [types/*type-aliases-override* (atom {})]
    (let [child {:namespace "fixture" :name :json-lookup :parent :get-in
                 :args {:map :parse-json :path {:value [:leaf]} :default {:value false}}}
          source (into (declarations "packages/core/collections/fns.edn" #{:get-in})
                       (concat (declarations "packages/core/refinements/fns.edn" #{:path-segment})
                               (declarations "packages/core/system/fns.edn" #{:parse-json}) [child]))
          owner (ids/fn-id "fixture" :json-lookup)
          base (ids/fn-id "core.collections" :get-in)
          field (ids/slot-id base :map)
          _ (sync/register-type-aliases! source)
          _ (doseq [name [:get-in :parse-json]
                    :let [native (get @loaded name)]]
              (registry/record-rich-types! (ids/fn-id (:namespace native) name) name native))
          roots (:by-id @registry/*rich-types-override*)
          package (snapshot/package-index (parse/prepare-module source {} {}) source)
          {:keys [context options]} (snapshot/freeze-closure package [owner] roots)
          checked (analysis/analyze-effective-input context owner options)
          obligations (filterv #(= [[owner []] [field]] (:address %)) (:obligations checked))]
      (is (= '[:union :null [:map a :any]]
             (get-in options [:implementations owner :argument-declarations :map :type])))
      (is (= field (get-in options [:implementations owner :argument-declarations :map :id])))
      (is (= :checked (:status checked)))
      (is (= 1 (count obligations)))
      (is (= :field-read (:trigger (first obligations))))
      (is (= (:expected-type (first obligations))
             (:type (some #(when (= field (:id %)) %) (get-in checked [:scopes [] :configured-contract :fields])))))
      (let [implementations (into {} (for [name [:get-in :parse-json]
                                           :let [native (get @loaded name)]]
                                       [(ids/fn-id (:namespace native) name) (:impl native)]))
            {:keys [invoke]} (execution/compile-package package owner roots implementations)
            lookup #(invoke {:map {:string % :keywordize true}} {})]
        (is (= 32 (lookup "{\"leaf\":32}")))
        (is (false? (lookup "null")))
        (doseq [invalid ["[]" "1"]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match" (lookup invalid))))))))


(deftest generated-list-projection-reads-the-authored-outer-field
  (let [child {:namespace "fixture" :name :greeting :parent :str
               :args {:parts ["Hello " {:as :person :type :text} "!"]}}
        source (conj (declarations "packages/core/strings/fns.edn" #{:str}) child)
        root (ids/fn-id "fixture" :greeting)
        {:keys [canonical legacy analysis]} (runtimes source root)
        field (ids/slot-id root :person)]
    (is (= :checked (:status analysis)))
    (is (= field (get-in analysis [:public-input :routes [:person] :origin-field-id])))
    (is (= "Hello Ada!" (legacy {:person "Ada"}) (canonical {:person "Ada"})))))


(deftest staged-primitive-executes-without-legacy-preparation
  (let [module {:input-format 2 :namespace "core.arithmetic"
                :fns [{:name :floor :input {:number :numeric} :return-type :int}]}
        text (pr-str module)
        {:keys [analysis execute]} (staged-floor (String/.getBytes text StandardCharsets/UTF_8)
                                                 (ids/digest-hex "SHA-256" text))]
    (is (= :checked (:status analysis)))
    (is (= -3 (execute {:number -2.5})))
    (is (= :unknown-input-field (rejection-code #(execute {:value 1}))))))


(deftest stored-input-compiles-a-shipped-native-implementation-through-the-executor
  (let [originals (conj (declarations "packages/core/arithmetic/fns.edn" #{:floor})
                        {:name :stored-floor :namespace "fixture" :parent :floor})
        owner (ids/fn-id "fixture" :stored-floor)
        compile-snapshot (fn [package root roots implementations]
                           (let [{:keys [context]} (snapshot/freeze-closure package [root] roots)
                                 trusted (into {} (map (fn [[id impl]] [id {:signature (get roots id) :impl impl}])) implementations)]
                             (input/compile-stored context root trusted)))
        {:keys [canonical legacy analysis]} (runtimes originals owner compile-snapshot)]
    (is (= :checked (:status analysis)))
    (is (= #{[] [:number]} (set (keys (get-in analysis [:public-input :routes])))))
    (doseq [[argument expected] [[3.2 3] [-1.2 -2] [0 0]]]
      (is (= expected (legacy {:number argument}) (canonical {:number argument}))))
    (is (= :unknown-input-field (rejection-code #(canonical {:value 1}))))))


(defn- staged-gcd
  [payload checksum]
  (let [module-ns "mathx.ops"
        root (ids/fn-id module-ns :gcd-with-12)
        parent (ids/fn-id module-ns :gcd)
        base (get @mathx-loaded :gcd)
        _ (registry/record-rich-types! parent :gcd base)
        frozen (execution/compile-staged-literal-root root (:by-id @registry/*rich-types-override*)
                                                      {parent (:impl base)}
                                                      {:bytes payload :sha256 checksum :visible-fn-ids #{root parent}})]
    (assoc frozen :execute #(executor/execute {:compiled-registry (atom {root (:invoke frozen)})} root %))))


(deftest staged-composed-root-keeps-only-its-residual-field
  (let [module {:input-format 2 :namespace "mathx.ops"
                :fns [{:name :gcd :input {:a :int :b :int} :return-type :int :effects #{}}
                      {:name :gcd-with-12 :parent :gcd :bind {:a [:value 12]}}]}
        text (pr-str module)
        {:keys [analysis execute]} (staged-gcd (String/.getBytes text StandardCharsets/UTF_8)
                                               (ids/digest-hex "SHA-256" text))]
    (is (= :checked (:status analysis)))
    (is (= #{[] [:b]} (set (keys (get-in analysis [:public-input :routes])))))
    (is (= {:b :int} (get-in analysis [:public-input :root :type])))
    (is (= 6 (execute {:b 18})))
    (is (= :unknown-input-field (rejection-code #(execute {:a 9 :b 18}))))))


(deftest staged-module-replays-byte-derived-bindings-before-execution
  (let [module-ns "offline.fixture"
        name :fixed-floor
        root (ids/fn-id module-ns name)
        floor (ids/fn-id "core.arithmetic" :floor)
        legacy {:namespace module-ns :fns [{:name name :parent :floor :args {:number 8.75}}]}
        source (into (mapv #(assoc % :namespace module-ns) (:fns legacy))
                     (declarations "packages/core/arithmetic/fns.edn" #{:floor}))
        prepared (parse/prepare-module source {} {})
        proposal (get-in (source/plan-module [(first source)] prepared) [:definitions 0 :proposed])
        module (assoc legacy :input-format 2 :fns [(dissoc proposal :namespace)])
        run (fn [options] (runtimes source root #(execution/compile-staged-module %1 %2 %3 %4 options)))
        options (staged-options legacy module #{root floor})
        {:keys [canonical staged-source] legacy-invoke :legacy} (run options)]
    (is (= (:sha256 options) (:sha256 staged-source)))
    (is (= 8 (legacy-invoke {}) (canonical {})))
    (is (= :staged-function-not-visible
           (rejection-code #(run (assoc options :visible-fn-ids #{root})))))
    (is (= :staged-function-not-visible
           (rejection-code #(run (assoc options :visible-fn-ids #{floor})))))
    (let [changed (assoc-in module [:fns 0 :bind :number] [:value 9])
          changed-options (staged-options (:legacy-module options) changed #{root floor})]
      (is (= :unverified-staged-declaration (rejection-code #(run changed-options)))))
    (let [changed (assoc module :fns [])]
      (is (= :staged-module-ledger-mismatch
             (rejection-code #(run (staged-options legacy changed #{root floor}))))))))


(deftest staged-legacy-rename-keeps-omission-and-nil-at-the-original-reader
  (let [path "packages/examples/regression/migrate-on-fn-ref/fns.edn"
        module (migration-fixture/original-module path)
        module-ns (:namespace module)
        core (declarations "packages/core/collections/fns.edn" #{:list :conj})
        source (into core (map #(assoc % :namespace module-ns)) (:fns module))
        owners (mapv #(ids/fn-id module-ns (:name %)) (:fns module))
        visible (into #{} (map #(ids/fn-id (:namespace %) (:name %))) source)
        compile-staged (fn [package root roots implementations]
                         (let [certified (reduce #(snapshot/with-certified-owner %1 %2 roots) package owners)
                               staged (assoc module :input-format 2
                                             :fns (mapv #(-> (get-in certified [:closure-baselines % :proposed])
                                                             (dissoc :namespace :source-file)) owners))]
                           (execution/compile-staged-module certified root roots implementations
                                                            (staged-options module staged visible))))
        reads (atom [])
        conj-impl (get-in @loaded [:conj :impl])
        native (assoc-in @loaded [:conj :impl] (fn [args ctx]
                                                 (swap! reads conj (contains? args :item))
                                                 (conj-impl args ctx)))
        pair (ids/fn-id module-ns :_ex-pair-with-first)
        {:keys [canonical legacy analysis]} (runtimes source pair compile-staged native)]
    (is (false? (get-in analysis [:public-input :routes [:item2] :required])))
    (doseq [input [{} {:item2 nil} {:item2 false} {:item2 "second"}]
            run [legacy canonical]]
      (reset! reads [])
      (is (= ["first" (:item2 input)] (run input)))
      (is (= [true true] @reads)))
    (let [outer (ids/fn-id module-ns :ex-outer)
          {:keys [canonical legacy]} (runtimes source outer compile-staged)]
      (is (= [["first" nil]] (legacy {}) (canonical {})))
      (is (= [["first" 42]] (legacy {:item2 42}) (canonical {:items {:item-0 {:item2 42}}}))))))


(deftest shipped-json-handler-executes-from-verified-scoped-source
  (let [core (vec (concat
                    (declarations "packages/core/collections/fns.edn" #{:assoc})
                    (declarations "packages/core/refinements/fns.edn" #{:http-status :text-map})
                    (declarations "packages/core/system/fns.edn"
                                  #{:ring-response-shape :ring-response :_ring-response--w-status
                                    :_ring-response--w-headers :to-json-string})))
        web (vec (concat
                   (declarations "packages/web/response/fns.edn" #{:json-content-type :ok-response :json-ok-response})
                   (declarations "packages/web/crud/fns.edn" #{:value-kinds})
                   (declarations "packages/web/crud-routes/fns.edn"
                                 #{:json-handler :_json-handler-body :value-kinds-handler})))
        prepared-core (parse/prepare-module core {} {})
        prepared-web (parse/prepare-module web (:name->id prepared-core) (:defs-by-name prepared-core))
        root (ids/fn-id "web.crud" :json-handler)
        descendant (ids/fn-id "web.crud" :value-kinds-handler)
        parents (mapv (partial ids/fn-id "web.response") [:ok-response :json-content-type])
        prepare-staged
        (fn [_ owner roots implementations]
          (let [{:keys [source-proof]} (certification/verify-plan prepared-core core {} roots)
                {certified :package ids :certified {:keys [definitions]} :plan}
                (certification/verify-plan prepared-web web source-proof roots)
                {:keys [source proposed]} (get-in certified [:closure-baselines owner])
                legacy {:namespace "web.crud" :fns [(dissoc source :namespace :source-file)]}
                staged (assoc legacy :input-format 2 :fns [(dissoc proposed :namespace :source-file)])
                options (staged-options legacy staged (set (keys (:declarations certified))))]
            (is (every? ids (conj parents owner)))
            (is (= :authored-source-equivalent
                   (:verification (first (filter #(= descendant (:identity %)) definitions)))))
            (is (= [:project [:data]] (get-in proposed [:bind [:body :data]])))
            (execution/compile-staged-module certified owner roots implementations options)))
        {:keys [canonical legacy analysis]} (runtimes (into core web) root prepare-staged)]
    (is (= :checked (:status analysis)))
    (doseq [value [{:ok true} [1 false "data"] "value"]]
      (let [args {:data value}
            result (canonical args)]
        (is (= 200 (:status result)))
        (is (= "application/json" (get-in result [:headers "Content-Type"])))
        (is (= (legacy args) result))))
    (is (= :unknown-input-field (rejection-code #(canonical {:body {:data "occupied"}}))))))


(deftest prepared-package-rename-executes-through-both-compilers
  (let [source (into (declarations "packages/core/strings/fns.edn" #{:str-trim})
                     (declarations "packages/web/crud-parse/fns.edn" #{:_parse-fn-form-pid-trim-item}))
        {:keys [canonical legacy analysis]}
        (runtimes source (ids/fn-id "web.crud" :_parse-fn-form-pid-trim-item))]
    (is (= :checked (:status analysis)))
    (doseq [[input expected] [["  shipped  " "shipped"] ["\nsecond\t" "second"] ["" ""]]]
      (is (= expected (legacy {:item input}) (canonical {:item input}))))
    (is (= :unknown-input-field (rejection-code #(canonical {:string "hidden"}))))))


(deftest prepared-package-reference-routes-named-inputs-through-both-compilers
  (let [name :_csv-upper-test
        source (conj (declarations "packages/core/strings/fns.edn" #{:_csv-escape-cell :str-upper})
                     {:name name :namespace "fixture" :parent :_csv-escape-cell
                      :args {:value :str-upper}})
        {:keys [canonical legacy analysis]} (runtimes source (ids/fn-id "fixture" name))]
    (is (= :input-field (get-in analysis [:public-input :routes [:value :string] :kind])))
    (doseq [[input expected] [["graph" "GRAPH"] ["graph,input" "\"GRAPH,INPUT\""]]]
      (is (= expected (legacy {:string input}) (canonical {:value {:string input}}))))))


(defn- map-source
  []
  (into [{:name :_checked-map-upper-test :namespace "fixture" :parent :map :args {:func :str-upper}}]
        (concat (declarations "packages/core/hof/fns.edn" #{:map})
                (declarations "packages/core/strings/fns.edn" #{:str-upper}))))


(deftest prepared-package-map-matches-the-legacy-package-execution
  (let [root (ids/fn-id "fixture" :_checked-map-upper-test)
        {:keys [canonical legacy analysis]} (runtimes (map-source) root)]
    (is (= :checked (:status analysis)))
    (is (= [:list :text] (get-in analysis [:scopes [] :signature :return])))
    (is (= [:union :null [:list :text]] (get-in analysis [:public-input :routes [:coll] :type])))
    (is (= [[:string]] (mapv :parameters (vals (:closures analysis)))))
    (doseq [[input expected] [[nil []] [[] []] [["a" "" "a" "graph"] ["A" "" "A" "GRAPH"]]]]
      (is (= expected (legacy {:coll input}) (canonical {:coll input}))))
    (is (= :execution-error/type-mismatch
           (try (canonical {:coll [1]})
                (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))


(deftest prepared-cache-cell-lives-for-exactly-one-compilation
  (let [cell (ids/fn-id "core.concurrency" :cell)
        owner (ids/fn-id "fixture" :exercise-cache)
        value {:status 200 :headers {} :body "original"}
        cache {["asset"] value}
        source (into (declarations "packages/core/concurrency/fns.edn" #{:cell :deref :reset})
                     (concat (declarations "packages/core/logic/fns.edn" #{:if})
                             (declarations "packages/core/collections/fns.edn" #{:get})
                             (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int :http-status :text-map})
                             (declarations "packages/core/system/fns.edn" #{:ring-response-shape})
                             (declarations "packages/web/http/fns.edn" #{:response-cache-cell :_response-cache-current :response-cache-get})
                             [{:namespace "fixture" :name :store :parent :reset
                               :args {:a :response-cache-cell :v {:value cache}}}
                              {:namespace "fixture" :name :lookup-cache :parent :response-cache-get
                               :args {:key {:value ["asset"]}}}
                              {:namespace "fixture" :name :exercise-cache :parent :if
                               :args {:then :store :else :lookup-cache}}]))
        instances (atom [])
        observe (fn [package root roots implementations]
                  (let [allocate (implementations cell)
                        allocate! (fn [args ctx]
                                    (let [instance (allocate args ctx)]
                                      (swap! instances conj instance)
                                      instance))]
                    (execution/compile-package package root roots (assoc implementations cell allocate!))))
        {:keys [canonical legacy]} (runtimes source owner observe)]
    (is (= 1 (count @instances)))
    (doseq [[test expected] [[false nil] [true cache] [false value]]]
      (is (= expected (legacy {:test test}) (canonical {:test test}))))
    (is (= 1 (count @instances)))
    (let [another (:canonical (runtimes source owner observe))]
      (is (= 2 (count @instances)))
      (is (not (identical? (first @instances) (second @instances))))
      (is (nil? (another {:test false})))
      (is (= value (canonical {:test false}))))))


(deftest a-cell-retains-immutable-numeric-literals
  (let [owner (ids/fn-id "fixture" :numeric-cell)
        seed {:samples [0 0.125 1.5M 2/3]}
        source (conj (declarations "packages/core/concurrency/fns.edn" #{:cell})
                     {:name :numeric-cell :namespace "fixture" :parent :cell
                      :args {:initial-value {:value seed}}})
        {:keys [legacy canonical]} (runtimes source owner)]
    (is (= seed @(legacy {}) @(canonical {})))
    (is (identical? (canonical {}) (canonical {})))))


(deftest native-cell-needs-its-own-frozen-literal
  (let [natives (into (declarations "packages/core/concurrency/fns.edn" #{:cell})
                      (declarations "packages/core/logic/fns.edn" #{:const}))
        owner (ids/fn-id "fixture" :unpinned)]
    (doseq [args [{} {:initial-value :seed}]]
      (let [source (conj natives
                         {:name :seed :namespace "fixture" :parent :const :args {:value {:value {}}}}
                         {:name :unpinned :namespace "fixture" :parent :cell :args args})]
        (is (= :compile-time-value-compilation-required
               (rejection-code #(runtimes source owner))))))))


(deftest a-cell-cannot-be-initialized-from-an-unverified-binding
  (let [source (into (declarations "packages/core/concurrency/fns.edn" #{:cell :deref})
                     (declarations "packages/web/http/fns.edn" #{:response-cache-cell :_response-cache-current}))
        owner (ids/fn-id "web.http" :_response-cache-current)
        target (ids/fn-id "web.http" :response-cache-cell)
        cell (ids/fn-id "core.concurrency" :cell)
        binding (ids/binding-id target (ids/slot-id cell :initial-value))
        lower ir/lower-checked
        calls (atom 0)
        observe (fn [package root roots implementations]
                  (execution/compile-package package root roots
                                             (assoc implementations cell (fn [_ _] (swap! calls inc)))))]
    (doseq [change [#(dissoc % :compile-cells?)
                    #(assoc-in % [:input-bindings binding :value] {:different true})
                    #(assoc-in % [:input-bindings binding :scope-path] [(random-uuid)])
                    #(update-in % [:implementations target :root-entry] dissoc :compile-time-value?)
                    #(assoc-in % [:implementations target :root-entry :effects] #{:state})]]
      (with-redefs [ir/lower-checked (fn [analysis options] (lower analysis (change options)))]
        (is (= :compile-time-value-compilation-required
               (rejection-code #(runtimes source owner observe))))))
    (is (zero? @calls))))


(deftest scoped-list-operand-executes-at-its-preserved-legacy-position
  (let [directory {:namespace "fixture" :name :operand-directory :parent :zipmap
                   :args {:keys {:append [{:value :prefix} {:value :upper}] :closed true}
                          :vals {:append [{:value false} :str-upper] :closed true}}}
        child {:namespace "fixture" :name :operand-call :parent :operand-directory :args {:string "checked"}}
        source (into (declarations "packages/core/strings/fns.edn" #{:str-upper})
                     (concat (declarations "packages/core/collections/fns.edn" #{:zipmap}) [directory child]))
        owner (ids/fn-id "fixture" :operand-call)
        compile-certified (fn [package root roots implementations]
                            (execution/compile-package (snapshot/with-migrated-bindings package [root] roots)
                                                       root roots implementations))
        {:keys [canonical legacy analysis]} (runtimes source owner compile-certified)]
    (is (= :checked (:status analysis)))
    (is (empty? (:obligations analysis)))
    (is (= {:prefix false :upper "CHECKED"} (legacy {}) (canonical {})))))


(deftest untyped-positional-input-executes-with-its-original-any-slot
  (let [directory {:namespace "fixture" :name :positional-directory :parent :str
                   :args {:parts {:append [{:value false} {:as :upper}] :closed true}}}
        wrapper {:namespace "fixture" :name :positional-wrapper :parent :const :args {:value :positional-directory}}
        dependencies (into (declarations "packages/core/logic/fns.edn" #{:const})
                           (declarations "packages/core/strings/fns.edn" #{:str}))
        owner (ids/fn-id "fixture" :positional-call)
        retained-checks (atom nil)
        compile-certified (fn [package root roots implementations]
                            (let [migrated (snapshot/migrate-binding package root roots)]
                              (reset! retained-checks (get-in migrated [:legacy :arguments 0 :scope-certificate :obligations]))
                              (execution/compile-package (snapshot/with-migrated-bindings package [root] roots)
                                                         root roots implementations)))]
    (doseq [value [nil false {:input [:as :data] :bind false :configure nil}]]
      (let [child {:namespace "fixture" :name :positional-call :parent :positional-wrapper :args {:upper {:value value}}}
            source (into dependencies [directory wrapper child])
            {:keys [canonical legacy analysis]} (runtimes source owner compile-certified)]
        (is (= :checked (:status analysis)))
        (is (= 1 (count (:obligations analysis))))
        (is (= #{[:value-type :field-read [:list :any]]}
               (into #{} (map (juxt :kind :trigger :expected-type)) (:obligations analysis))))
        (is (= (set @retained-checks) (set (:obligations analysis))))
        (is (= (str false value) (legacy {}) (canonical {})))))))


(deftest inherited-forwarding-and-scoped-owner-chain-executes-like-legacy
  (let [a {:namespace "owner-proof" :name :a :parent :_csv-escape-cell
           :args {:value :to-json-string :data {:type :jsonb}}}
        b {:namespace "owner-proof" :name :b :parent :a
           :args {:data {:value nil} :extra {:type :text}}}
        c {:namespace "owner-proof" :name :c :parent :b
           :args {:extra :str-trim :string "unread"}}
        source (into (declarations "packages/core/strings/fns.edn" #{:_csv-escape-cell :str-trim})
                     (concat (declarations "packages/core/system/fns.edn" #{:to-json-string}) [a b c]))
        root (ids/fn-id "owner-proof" :c)
        calls (atom [])
        original (get-in @loaded [:to-json-string :impl])
        implementations (-> @loaded
                            (assoc-in [:to-json-string :impl]
                                      (fn [& args] (swap! calls conj :selected) (apply original args)))
                            (assoc-in [:str-trim :impl]
                                      (fn [& _] (swap! calls conj :unread) (throw (ex-info "Unread reference forced" {})))))
        {:keys [canonical legacy analysis]}
        (runtimes source root
                  (fn [package owner roots impls]
                    (execution/compile-package (snapshot/with-certified-owner package owner roots) owner roots impls))
                  implementations)]
    (is (= :checked (:status analysis)))
    (is (empty? (:required-addresses analysis)))
    (is (= "null" (legacy {})))
    (is (= [:selected] @calls))
    (reset! calls [])
    (is (= "null" (canonical {})))
    (is (= [:selected] @calls))))


(deftest inline-scoped-owner-executes-like-its-legacy-declaration
  (let [forwarded {:namespace "inline-scope" :name :forwarded :parent :_csv-escape-cell
                   :args {:value :to-json-string :data {:type :jsonb}}}
        configured {:namespace "inline-scope" :name :configured :parent :forwarded
                    :args {:data {:value false} :extra {:type :text}}}
        child {:parent :configured :args {:extra :str-trim :string " unused "}}
        dependencies (into (declarations "packages/core/strings/fns.edn" #{:_csv-escape-cell :str-trim})
                           (declarations "packages/core/system/fns.edn" #{:to-json-string}))
        owner (ids/fn-id "inline-scope" :host)
        compile-certified (fn [package root roots implementations]
                            (execution/compile-package (snapshot/with-certified-owner package root roots)
                                                       root roots implementations))]
    (doseq [inline [child {:parent :_csv-escape-cell :args {:value child}}]]
      (let [host {:namespace "inline-scope" :name :host :parent :_csv-escape-cell :args {:value inline}}
            {:keys [canonical legacy analysis]} (runtimes (into dependencies [forwarded configured host])
                                                          owner compile-certified)]
        (is (= :checked (:status analysis)))
        (is (empty? (:required-addresses analysis)))
        (is (= "false" (legacy {}) (canonical {})))))))


(deftest scoped-inline-annotation-preserves-input-and-execution
  (let [child {:parent :_csv-escape-cell
               :args {:value :str-trim :string {:as :string :type :text :description "Source"}}}
        host {:namespace "inline-annotation" :name :host :parent :_csv-escape-cell :args {:value child}}
        dependencies (declarations "packages/core/strings/fns.edn" #{:_csv-escape-cell :str-trim})
        owner (ids/fn-id "inline-annotation" :host)
        compile-certified (fn [package root roots implementations]
                            (execution/compile-package (snapshot/with-certified-owner package root roots)
                                                       root roots implementations))
        {:keys [canonical legacy analysis]} (runtimes (conj dependencies host) owner compile-certified)]
    (is (= :checked (:status analysis)))
    (is (= "input" (legacy {:string " input "}) (canonical {:value {:value {:string " input "}}})))))


(deftest same-owner-joint-proof-preserves-nil-false-and-unread-reference
  (let [parent {:namespace "joint-runtime" :name :with-extra :parent :_csv-escape-cell
                :args {:extra {:type :text :required false}}}
        owner {:namespace "joint-runtime" :name :joint :parent :with-extra
               :args {:value :to-json-string :extra :str-trim
                      :data {:type :jsonb} :string "unread"}}
        source (into (declarations "packages/core/strings/fns.edn" #{:_csv-escape-cell :str-trim})
                     (concat (declarations "packages/core/system/fns.edn" #{:to-json-string}) [parent owner]))
        root (ids/fn-id "joint-runtime" :joint)
        calls (atom [])
        original (get-in @loaded [:to-json-string :impl])
        implementations (-> @loaded
                            (assoc-in [:to-json-string :impl]
                                      (fn [& args] (swap! calls conj :selected) (apply original args)))
                            (assoc-in [:str-trim :impl]
                                      (fn [& _] (swap! calls conj :unread) (throw (ex-info "Unread joint reference forced" {})))))
        {:keys [canonical legacy analysis]}
        (runtimes source root
                  (fn [package id roots impls]
                    (execution/compile-package (snapshot/with-certified-owner package id roots) id roots impls))
                  implementations)]
    (is (= :checked (:status analysis)))
    (doseq [[value expected] [[nil "null"] [false "false"]]
            run [legacy canonical]]
      (reset! calls [])
      (is (= expected (run {:data value})))
      (is (= [:selected] @calls)))))


(defn- generic-forward-runtimes
  [value-type encode retained]
  (binding [types/*type-aliases-override* (atom {})]
    (let [producer {:namespace "fixture" :name :generic-map-producer
                    :args {:payload :any} :return-type :map-result}
          host {:namespace "fixture" :name :generic-map-host :parent :const
                :args {:value :generic-map-producer :payload {:type :any}}}
          source (into (declarations "packages/core/logic/fns.edn" #{:const})
                       [{:namespace "fixture" :name :map-result :map {:key :keyword :value value-type}} producer host])
          _ (sync/register-type-aliases! source)
          base (assoc producer :impl (fn [arguments _context] {:payload (encode (runtime/resolve-arg arguments :payload))}))
          base-definitions (assoc @loaded :generic-map-producer base)
          compile-certified (fn [package root roots implementations]
                              (let [migrated (snapshot/migrate-forwarded-field package root :payload roots)]
                                (reset! retained {:verification (:verification migrated)
                                                  :certificate (some :scope-certificate (get-in migrated [:legacy :arguments]))})
                                (execution/compile-package (snapshot/with-migrated-forwarding package root :payload roots)
                                                           root roots implementations)))]
      (runtimes source (ids/fn-id "fixture" :generic-map-host) compile-certified base-definitions))))


(deftest generic-const-forwarding-executes-with-the-exact-named-map-return
  (let [retained (atom nil)
        {:keys [canonical legacy analysis]} (generic-forward-runtimes :text pr-str retained)]
    (is (= :checked (:status analysis)))
    (is (= [:map :keyword :text] (get-in analysis [:scopes [] :signature :return])))
    (is (= (ids/slot-id (ids/fn-id "core.logic" :const) :value)
           (get-in @retained [:certificate :generic-reference :field-id])))
    (is (= (set (:obligations analysis)) (set (get-in @retained [:certificate :obligations]))))
    (doseq [value [nil false {:input [:as :data] :bind false :configure nil}]]
      (is (= {:payload (pr-str value)} (legacy {:payload value}) (canonical {:payload value}))))))


(deftest generic-const-forwarding-executes-with-a-checked-dictionary-read
  (let [retained (atom nil)
        {:keys [canonical legacy]} (generic-forward-runtimes :any identity retained)]
    (doseq [value [nil false {:key "value"}]]
      (is (= {:payload value} (legacy {:payload value}) (canonical {:payload value}))))
    (is (= :authored-source-equivalent (:verification @retained)))
    (is (= [[:map :keyword :any]]
           (mapv :expected-type
                 (filter #(= (get-in @retained [:certificate :generic-reference :field-id]) (first (:path %)))
                         (get-in @retained [:certificate :obligations])))))))


(defn- named-callable-runtime
  [record-shape? compile-package]
  (let [request (if record-shape? {:value :text} [:map :keyword :text])
        type-source (if record-shape? {:type request} {:map {:key :keyword :value :text}})
        callable [:fn {:arg :request-shape} :response-shape]
        definitions [(merge {:namespace "callable-proof" :name :request-shape} type-source)
                     (merge {:namespace "callable-proof" :name :response-shape} type-source)
                     {:namespace "callable-proof" :name :reader
                      :args {:func {:type callable} :arg {:type :request-shape}}
                      :return-type :response-shape}
                     {:namespace "callable-proof" :name :echo
                      :args {:arg {:type :request-shape}} :return-type :response-shape}
                     {:namespace "callable-proof" :name :wrapper :parent :to-json-string
                      :args {:data :reader :func {:type callable}}}
                     {:namespace "callable-proof" :name :run :parent :wrapper
                      :args {:func :echo :arg {:value {:value "checked"}}}}]
        source (into (declarations "packages/core/system/fns.edn" #{:to-json-string}) definitions)
        calls (atom 0)
        base-definitions (assoc @loaded
                                :reader {:namespace "callable-proof"
                                         :args {:func {:type [:fn {:arg request} request]} :arg {:type request}}
                                         :return-type request :effects #{}
                                         :impl (get-in @loaded [:invoke :impl])}
                                :echo {:namespace "callable-proof" :args {:arg {:type request}}
                                       :return-type request :effects #{}
                                       :impl (fn [args _] (swap! calls inc) (runtime/resolve-arg args :arg))})]
    (assoc (runtimes source (ids/fn-id "callable-proof" :run)
                     (fn [package id roots impls]
                       (compile-package (snapshot/with-certified-owner package id roots) id roots impls))
                     base-definitions)
           :calls calls)))


(deftest exact-named-dictionary-callable-forwarding-preserves-graph-execution
  (let [{:keys [canonical legacy analysis calls]} (named-callable-runtime false execution/compile-package)]
    (is (= :checked (:status analysis)))
    (doseq [run [legacy canonical]]
      (reset! calls 0)
      (is (= "{\"value\":\"checked\"}" (run {})))
      (is (= 1 @calls)))))


(deftest exact-named-record-callable-executes-through-the-checked-parameter-path
  (let [retained (atom nil)
        capture (fn [package id roots impls]
                  (let [{:keys [context options]} (snapshot/freeze-closure package [id] roots)
                        checked (analysis/analyze-effective-input context id options)]
                    (reset! retained {:verification (get-in package [:closure-baselines id :verification])
                                      :status (:status checked)
                                      :call-sites (mapcat :call-sites (vals (:closures checked)))})
                    (execution/compile-package package id roots impls)))
        {:keys [canonical legacy calls]} (named-callable-runtime true capture)]
    (is (= :authored-source-equivalent (:verification @retained)))
    (is (= :checked (:status @retained)))
    (is (= [[:value]] (mapv :value-path (:call-sites @retained))))
    (doseq [run [legacy canonical]]
      (reset! calls 0)
      (is (= "{\"value\":\"checked\"}" (run {})))
      (is (= 1 @calls)))))


(deftest shipped-method-map-keeps-a-bound-handler-callable-after-return
  (let [source (into (declarations "packages/core/collections/fns.edn" #{:assoc :assoc-fn :assoc-empty})
                     (concat (declarations "packages/app-base/common/fns.edn" #{:method-map :assoc-handler})
                             [{:namespace "callable-proof" :name :echo
                               :args {:arg {:type :text}} :return-type :text}
                              {:namespace "callable-proof" :name :route :parent :app.common/method-map
                               :args {:method "GET" :handler :echo}}]))
        base-defs (assoc @loaded :echo {:name :echo :namespace "callable-proof"
                                        :args {:arg :text} :return-type :text :effects #{}
                                        :impl (fn [args _] (runtime/resolve-arg args :arg))})
        root (ids/fn-id "callable-proof" :route)
        callback-id (ids/fn-id "callable-proof" :echo)
        compile-package (fn [package id roots impls]
                          (let [certified (snapshot/with-certified-owner package id roots)]
                            (is (= :authored-source-equivalent (get-in certified [:closure-baselines id :verification])))
                            (execution/compile-package certified id roots impls)))
        {:keys [canonical legacy analysis]} (runtimes source root compile-package base-defs)]
    (is (= :checked (:status analysis)))
    (doseq [run [legacy canonical]]
      (let [handler (get-in (run {}) ["GET" "handler"])]
        (is (= callback-id (:graphden.executor/fn-id (meta handler))))
        (is (= "request" (handler "request")))
        (is (= "other thread" @(future (handler "other thread"))))))))


(deftest a-forwarded-value-reaches-every-legacy-list-reader
  (let [source (into (declarations "packages/core/strings/fns.edn" #{:str})
                     (map #(assoc % :namespace "forwarded-list")
                          [{:name :_item :parent :str :args {:parts [{:as :label}]}}
                           {:name :left :parent :str :args {:parts [{:value "left="} :_item]}}
                           {:name :right :parent :str :args {:parts [{:value ";right="} :_item]}}
                           {:name :both :parent :str
                            :args {:parts [:left :right] :label {:type :text}}}]))
        root (ids/fn-id "forwarded-list" :both)
        compile-certified (fn [package id roots implementations]
                            (execution/compile-package (snapshot/with-certified-owner package id roots)
                                                       id roots implementations))
        {:keys [canonical legacy]} (runtimes source root compile-certified)]
    (doseq [label ["shared" ""]]
      (let [args {:label label}]
        (is (= (str "left=" label ";right=" label) (legacy args) (canonical args)))))))


(deftest migrated-zipmap-closes-only-the-final-unbound-legacy-continuation
  (let [prefix {:namespace "fixture" :name :base-row :parent :zipmap
                :args {:keys [{:value :first}] :vals [{:value "a"}]}}
        suffix {:namespace "fixture" :name :extended-row :parent :base-row
                :args {:keys {:append [{:value :second}]} :vals {:append [{:value "b"}]}}}
        originals (into (declarations "packages/core/collections/fns.edn" #{:zipmap}) [prefix suffix])
        root (ids/fn-id "fixture" :extended-row)
        compile-root (fn [package id roots impls]
                       (let [{:keys [context options]} (snapshot/freeze-source-analysis package [id] roots)
                             open (analysis/analyze-effective-input context id options)]
                         (is (= 2 (count (filter #(= [:input-field :tail true] ((juxt :kind :name :whole-bindable?) %))
                                                 (vals (get-in open [:public-input :routes]))))))
                         (execution/compile-package package id roots impls)))
        {:keys [legacy canonical analysis]} (runtimes originals root compile-root)
        public (set (map :name (get-in analysis [:public-input :root :fields])))]
    (is (= :checked (:status analysis)))
    (is (= {:first "a" :second "b"} (legacy {}) (canonical {})))
    (is (empty? public))
    (is (= :unknown-input-field (rejection-code #(canonical {:keys {:tail [:injected]}}))))))


(deftest migrated-zipmap-retains-list-demand-and-reference-sharing
  (let [tick (fn [name value]
               {:namespace "fixture" :name name :parent :str-upper :args {:string {:value value}}})
        owner {:namespace "fixture" :name :unequal-row :parent :zipmap
               :args {:keys [:first-key :second-key :extra-key :unused-key]
                      :vals [:first-value :first-value]}}
        originals (into (declarations "packages/core/collections/fns.edn" #{:zipmap})
                        (concat (declarations "packages/core/strings/fns.edn" #{:str-upper})
                                [(tick :first-key "a") (tick :second-key "b") (tick :extra-key "c")
                                 (tick :unused-key "d") (tick :first-value "value") owner]))
        calls (atom [])
        implementations (update-in @loaded [:str-upper :impl]
                                   (fn [impl]
                                     (fn [args ctx]
                                       (let [v (impl args ctx)]
                                         (swap! calls conj v)
                                         v))))
        {:keys [legacy canonical]} (runtimes originals (ids/fn-id "fixture" :unequal-row)
                                             execution/compile-package implementations)
        _ (is (empty? @calls))
        expected (legacy {})
        reads @calls]
    (reset! calls [])
    (is (= {"A" "VALUE" "B" "VALUE"} expected (canonical {})))
    (is (= reads @calls))
    (is (= 1 (count (filter #{"VALUE"} reads))))
    (is (not-any? #{"D"} reads))))


(deftest cond-skips-unchosen-computations-and-forces-selected-references-once
  (let [base (declarations "packages/core/logic/fns.edn" #{:cond :const})
        value (fn [name v] {:namespace "flat-cond" :name name :parent :const :args {:value {:value v}}})
        source (into base [(value :never "skipped") (value :yes "selected")
                           {:namespace "flat-cond" :name :choose :parent :cond
                            :args {:clauses {:append [{:value false} :never :yes :yes :never :never] :closed true}}}])
        calls (atom [])
        result (delay (throw (ex-info "Forced a result returned as data" {})))
        natives (update-in @loaded [:const :impl]
                           (fn [invoke]
                             (fn [args ctx]
                               (let [v (invoke args ctx)]
                                 (swap! calls conj v)
                                 (if (= v "selected") result (throw (ex-info "Forced an unselected clause" {})))))))
        {:keys [legacy canonical]} (runtimes source (ids/fn-id "flat-cond" :choose) execution/compile-package natives)]
    (doseq [invoke [legacy canonical]]
      (reset! calls [])
      (is (identical? result (invoke {})))
      (is (= ["selected"] @calls))
      (is (false? (realized? result))))))


(deftest cond-keeps-the-checked-return-when-the-caller-can-extend-the-tail
  (let [base (declarations "packages/core/logic/fns.edn" #{:cond})
        owner {:namespace "flat-cond" :name :prefix :parent :cond
               :args {:clauses [{:value false} {:value "skipped"} {:value true} {:value false}]}}
        root (ids/fn-id "flat-cond" :prefix)
        {:keys [legacy canonical]} (runtimes (conj base owner) root)]
    (is (false? (legacy {})))
    (is (false? (canonical {})))
    (is (false? (canonical {:clauses {:tail [true "extra"]}})))
    (is (= :lazy-sequence-abi-required
           (rejection-code #(runtimes base (ids/fn-id "core.logic" :cond)))))
    (let [nonexhaustive (update-in owner [:args :clauses] subvec 0 2)
          compile-owner #(runtimes (conj base %) root)
          closed (update-in nonexhaustive [:args :clauses] #(hash-map :append % :closed true))]
      (is (nil? ((:canonical (compile-owner closed)) {})))
      (let [prove lazy-list/delayed-producer
            checked (atom nil)
            {:keys [analysis canonical]} (with-redefs [lazy-list/delayed-producer
                                                       (fn [& args] (reset! checked args) (apply prove args))]
                                           (compile-owner nonexhaustive))
            [plan expressions scopes consumer reads] @checked]
        (is (= :any (get-in analysis [:scopes [] :signature :return])))
        (is (= 17 (canonical {:clauses {:tail [true 17]}})))
        (is (nil? (canonical {})))
        (is (nil? (prove (assoc-in plan [:scopes (second consumer) :signature :return] :int)
                         expressions scopes consumer reads)))
        (is (nil? (prove plan expressions scopes consumer (conj reads [consumer []]))))))))


(deftest cond-delays-unselected-results-across-inherited-appends
  (let [base (declarations "packages/core/logic/fns.edn" #{:cond :const})
        source (into base [{:namespace "append-cond" :name :unselected :parent :const
                            :args {:value {:value "unselected"}}}
                           {:namespace "append-cond" :name :choose :parent :cond
                            :args {:clauses [{:value false} :unselected]}}
                           {:namespace "append-cond" :name :extended :parent :choose
                            :args {:clauses {:append [{:value true} {:value "selected"}]}}}])
        natives (update-in @loaded [:const :impl]
                           (fn [invoke]
                             (fn [args ctx]
                               (let [value (invoke args ctx)]
                                 (when (= "unselected" value)
                                   (throw (ex-info "Forced an unselected clause" {})))
                                 value))))
        {:keys [legacy canonical]} (runtimes source (ids/fn-id "append-cond" :extended)
                                             execution/compile-package natives)]
    (is (= "selected" (legacy {}) (canonical {})))))


(deftest do-forces-steps-in-order-and-stops-at-the-first-error
  ;; The injected native implementations close over this run's event log.
  (let [module (str "ordered-" (random-uuid))
        wait (fn [name ms] {:namespace module :name name :parent :sleep :args {:ms {:value ms}}})
        root (ids/fn-id module :three-steps)
        base (declarations "packages/core/concurrency/fns.edn" #{:do :sleep})
        source (into base (concat (declarations "packages/core/logic/fns.edn" #{:const})
                                  [(wait :first-wait 0) (wait :second-wait 1)
                                   {:namespace module :name :result :parent :const :args {:value {:value "done"}}}
                                   {:namespace module :name :three-steps :parent :do
                                    :args {:steps {:append [:first-wait :second-wait :result] :closed true}}}]))
        events (atom [])
        fail? (atom false)
        natives (-> @loaded
                    (update-in [:sleep :impl]
                               (fn [invoke]
                                 (fn [args ctx]
                                   (let [ms (runtime/resolve-arg args :ms)]
                                     (swap! events conj ms)
                                     (when (and @fail? (= 1 ms)) (throw (ex-info "Failed step" {:type :step-failed})))
                                     (invoke args ctx)))))
                    (update-in [:const :impl]
                               (fn [invoke] (fn [args ctx] (swap! events conj :result) (invoke args ctx)))))
        prove lazy-list/delayed-producer
        witness (atom nil)
        {:keys [legacy canonical analysis]} (with-redefs [lazy-list/delayed-producer
                                                          (fn [& args] (reset! witness args) (apply prove args))]
                                              (runtimes source root execution/compile-package natives))
        typed (runtimes (assoc-in source [(dec (count source)) :return-type] :text)
                        root execution/compile-package natives)]
    (is (contains? (get-in analysis [:scopes [] :signature :effects]) :time))
    (is (= :any (get-in analysis [:scopes [] :signature :return])))
    (is (= :text (get-in typed [:analysis :scopes [] :signature :return])))
    (doseq [invoke [legacy canonical (:canonical typed)] failed [false true]]
      (reset! events [])
      (reset! fail? failed)
      (binding [executor/*effect-trace* (atom #{})]
        (is (= (if failed :step-failed "done")
               (try (invoke {}) (catch clojure.lang.ExceptionInfo ex (:type (ex-data ex))))))
        (is (= (if failed [0 1] [0 1 :result]) @events))
        (is (= #{:time} @executor/*effect-trace*))))
    (let [[plan expressions scopes consumer reads] @witness
          child (prove plan expressions scopes consumer reads)
          operand (first (get-in scopes [child :generated-list :operands]))
          path [:scopes (second child) :signature :resolved-bindings operand :type]
          return-path [:scopes (second consumer) :signature :return]
          tail [child (get-in scopes [child :argument-paths :tail])]]
      (is (some? child))
      (is (nil? (prove (assoc-in plan return-path :int) expressions scopes consumer reads)))
      (is (nil? (prove (assoc-in plan return-path :text) (assoc-in expressions [tail :op] :supplied) scopes consumer reads)))
      (is (nil? (prove (assoc-in plan path [:secret :text]) expressions scopes consumer reads)))
      (is (nil? (prove (assoc-in plan (conj (pop path) :list-elements) [{:type [:secret :text]}])
                       expressions scopes consumer reads)))
      (is (nil? (prove plan expressions (assoc-in scopes [consumer :root-entry :taint-propagate?] false) consumer reads))))
    (is (= :lazy-sequence-abi-required (rejection-code #(runtimes base (ids/fn-id "core.concurrency" :do)))))))


(deftest sealed-steps-check-the-keys-of-a-dynamic-map
  (let [source (vec (concat (declarations "packages/core/concurrency/fns.edn" #{:do})
                            (declarations "packages/core/collections/fns.edn" #{:pairs->map})
                            [{:namespace "fixture" :name :finish-map :parent :do
                              :return-type [:map :keyword :any]
                              :args {:steps {:append [:pairs->map] :closed true}}}]))
        root (ids/fn-id "fixture" :finish-map)
        invoke (:canonical (runtimes source root))]
    (is (= {:k 5} (invoke {:steps {:item-0 {:entries [[:k 5]]}}})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match"
          (invoke {:steps {:item-0 {:entries [["k" 5]]}}})))))


(deftest ordinary-numeric-list-remains-open-at-invocation
  (let [prefix {:namespace "fixture" :name :difference-prefix :parent :sub :args {:nums [20 3]}}
        suffix {:namespace "fixture" :name :difference-complete :parent :difference-prefix
                :args {:nums {:append [2 4] :closed true}}}
        originals (into (declarations "packages/core/arithmetic/fns.edn" #{:sub}) [prefix suffix])
        part (runtimes originals (ids/fn-id "fixture" :difference-prefix))
        full (runtimes originals (ids/fn-id "fixture" :difference-complete))]
    (is (= 15 ((:canonical part) {:nums {:tail [2]}})))
    (is (= 11 ((:canonical full) {}) ((:legacy full) {})))))


(deftest an-inherited-list-builder-feeds-its-certified-forwarded-field
  (let [source (into (declarations "packages/core/strings/fns.edn" #{:str :str-trim})
                     [{:namespace "forwarded-list" :name :wrapper :parent :str-trim
                       :args {:string :str :parts {:type [:list :any]}}}
                      {:namespace "forwarded-list" :name :parts :parent :wrapper
                       :args {:parts ["  first" " second "]}}])
        root (ids/fn-id "forwarded-list" :parts)
        compile-certified (fn [package id roots implementations]
                            (execution/compile-package (snapshot/with-certified-owner package id roots)
                                                       id roots implementations))
        {:keys [legacy canonical]} (runtimes source root compile-certified)]
    (is (= "first second" (legacy {}) (canonical {})))))


(deftest a-scoped-literal-preserves-its-sibling-list-builder
  (let [source (into (declarations "packages/core/strings/fns.edn" #{:str :str-trim})
                     [{:namespace "forwarded-list" :name :scope-and-list :parent :str
                       :args {:parts [:str-trim {:value "!"}] :string "   attached   "}}])
        root (ids/fn-id "forwarded-list" :scope-and-list)
        compile-certified (fn [package id roots implementations]
                            (execution/compile-package (snapshot/with-certified-owner package id roots)
                                                       id roots implementations))
        {:keys [legacy canonical]} (runtimes source root compile-certified)]
    (is (= "attached!" (legacy {}) (canonical {})))))


(deftest repeated-value-reference-keeps-the-original-reader-results
  (let [forms (into (declarations "packages/app/views/fns.edn"
                                  #{:_view-filter-text-value :_view-filter-trimmed :_view-filter-text :_view-filter-text-item})
                    (concat (declarations "packages/core/refinements/fns.edn" #{:nullable-text :positive-int :non-negative-int})
                            (declarations "packages/core/logic/fns.edn" #{:if :const :some?})
                            (declarations "packages/core/strings/fns.edn" #{:str-trim :to-str :blank?})))
        module "app.views"
        name :_view-filter-text-item
        root (ids/fn-id module name)
        original (first (filter #(= name (:name %)) forms))
        legacy-module {:namespace module :fns [(dissoc original :namespace)]}
        compile-owner (fn [package owner roots implementations]
                        (let [certified (snapshot/with-migrated-bindings package [owner] roots)
                              entry (get-in certified [:closure-baselines owner])
                              readers (vals (get-in entry [:v2 :scoped-inputs]))
                              visible (into #{} (map :fn-id) (get-in certified [:prepared :fn-defs]))
                              staged (assoc legacy-module :input-format 2 :fns [(dissoc (:proposed entry) :namespace)])]
                          (is (= {"ref" 1 "projection" 3} (frequencies (map (comp :expression-kind :row) readers))))
                          (execution/compile-staged-module certified owner roots implementations
                                                           (staged-options legacy-module staged visible))))]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! forms)
      (let [{:keys [legacy canonical analysis]} (runtimes forms root compile-owner)
            paths (keep (fn [[path {:keys [name kind]}]]
                          (when (and (= :item name) (= :input-field kind)) path))
                        (get-in analysis [:public-input :routes]))
            [item] paths]
        (is (= 1 (count paths)))
        (doseq [[input expected] [[nil nil] ["   " nil] ["  Alice  " "Alice"] [0 "0"]]]
          (is (= expected (legacy {:item input}) (canonical (assoc-in {} item input)))))))))


(deftest terminal-named-input-feeds-distinct-legacy-slot-identities
  (let [source (into (declarations "packages/core/collections/fns.edn" #{:zipmap})
                     (concat (declarations "packages/core/strings/fns.edn" #{:str :to-str})
                             [{:namespace "fixture" :name :first-text :parent :str
                               :args {:parts [{:value "["} {:as :word} {:value "]"}]}}
                              {:namespace "fixture" :name :second-text :parent :str
                               :args {:parts [{:as :word} {:value "!"}]}}
                              {:namespace "fixture" :name :count-text :parent :to-str
                               :args {:value {:as :n}}}
                              {:namespace "fixture" :name :template :parent :zipmap
                               :args {:keys [{:value :first} {:value :second} {:value :n}]
                                      :vals [:first-text :second-text :count-text]
                                      :word {:type :text} :n {:type :int}}}]))
        root (ids/fn-id "fixture" :template)
        compile-template (fn [package owner roots implementations]
                           (let [rows (group-by :kind (parse/parse-prepared-module (:prepared package)))
                                 graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                                               :bindings (:binding rows) :list-items (:binding-list-item rows)})
                                 hydrated (assoc package :legacy-graph graph)
                                 migrated (snapshot/with-migrated-forwarding hydrated owner [:word :n] roots)]
                             (execution/compile-package migrated owner roots implementations)))
        {:keys [canonical legacy]} (runtimes source root compile-template)
        args {:word "sample" :n 7}]
    (is (= {:first "[sample]" :second "sample!" :n "7"} (legacy args) (canonical args)))
    (doseq [consumer [{:name :descendant :parent :template}
                      {:name :list-client :parent :str :args {:parts [:template]}}
                      {:name :client :parent :to-str :args {:value :template}}]]
      (is (= :nonunique-reference-use
             (rejection-code #(runtimes (conj source (assoc consumer :namespace "fixture")) root compile-template)))))))


(deftest original-query-lookup-preserves-ring-middleware-fields
  (let [source (into (declarations "packages/core/refinements/fns.edn" #{:nullable-text :path-segment :text-map})
                     (concat (declarations "packages/core/collections/fns.edn" #{:get-in})
                             (declarations "packages/web/ring-adapter/fns.edn" #{:ring-request-shape})
                             (declarations "packages/web/crud-delete/fns.edn" #{:_query-param-string-key})))
        root (ids/fn-id "web.crud" :_query-param-string-key)
        compile-query (fn [package root roots implementations]
                        (execution/compile-package (snapshot/with-certified-owner package root roots)
                                                   root roots implementations))]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! source)
      (let [{:keys [legacy canonical]} (runtimes source root compile-query)
            request {:request-method :get :uri "/" :headers {} :query-string "" :body nil :async-channel nil}]
        (doseq [value [nil false "found" 0]
                extra [:middleware "middleware" 7]
                :let [args {:request (assoc request :query-params {"q" value} extra 17) :param-name "q"}]]
          (is (= value (legacy args) (canonical args))))))))


(deftest staged-query-param-preserves-all-original-lookups
  (let [module-ns "web.crud"
        root (ids/fn-id module-ns :query-param)
        inherited {:namespace "fixture.query" :name :query-forwarded :parent :web.crud/query-param
                   :args {:request {:as :request} :param-name {:as :param-name}}}
        writer {:namespace "fixture.query" :name :query-fixed :parent :fixture.query/query-forwarded
                :args {:param-name {:value "fixed"}}}
        child (ids/fn-id (:namespace inherited) (:name inherited))
        source (into (declarations "packages/web/crud-delete/fns.edn"
                                   #{:query-param :_query-param-string-key :_query-param-keyword-key
                                     :_query-param-fallback :_query-param-raw})
                     (concat (declarations "packages/core/collections/fns.edn" #{:get :get-in})
                             (declarations "packages/core/logic/fns.edn" #{:coalesce})
                             (declarations "packages/core/strings/fns.edn" #{:str-to-keyword})
                             (declarations "packages/core/refinements/fns.edn"
                                           #{:nullable-text :nullable-keyword :path-segment :text-map})
                             (declarations "packages/web/ring-adapter/fns.edn" #{:ring-request-shape})
                             [inherited writer]))
        compile-query (fn [package owner roots implementations]
                        (let [{:keys [blocked source-proof context] certified :package}
                              (certification/verify-plan (:prepared package) source {} roots)
                              {:keys [verification proposed] original :source} (get-in source-proof [:baselines owner])
                              parent (get-in source-proof [:baselines root :proposed])
                              legacy {:namespace (:namespace original) :fns [(dissoc original :namespace)]}
                              staged (assoc legacy :input-format 2 :fns [(dissoc proposed :namespace)])]
                          (is (= :authored-source-equivalent verification) (pr-str (get blocked owner)))
                          (is (= {[:project [:request]] 3 [:project [:param-name]] 3}
                                 (frequencies (filter #(= :project (first %)) (vals (:bind parent))))))
                          (is (some #{:inherited-projection-required}
                                    (map :code (:blockers (source/plan-module [writer] context)))))
                          (execution/compile-staged-module certified owner roots implementations
                                                           (staged-options legacy staged (set (keys (:declarations certified)))))))
        natives (:base-fn-defs (native-packages/load-native ["web"]))
        request {:request-method :get :uri "/" :headers {} :body nil :async-channel nil}]
    (doseq [id [root child]
            :let [{:keys [legacy canonical]} (binding [types/*type-aliases-override* (atom {})]
                                               (sync/register-type-aliases! source)
                                               (runtimes source id compile-query natives))]
            [params query expected] [[{"q" 7 :q "shadowed"} "q=raw" 7]
                                     [{:q [1 2]} "q=raw" [1 2]]
                                     [{} "q=raw" "raw"]
                                     [{"q" false :q false} "q=raw" "raw"]
                                     [{} nil nil]]]
      (let [args {:request (assoc request :query-params params :query-string query) :param-name "q"}]
        (is (= expected (legacy args) (canonical args)))))))


(deftest projected-ring-record-keeps-json-body-and-header-reads
  (let [module-ns "web.crud"
        root (ids/fn-id module-ns :parse-json-body)
        readers (declarations "packages/web/crud-parse/fns.edn"
                              #{:_request-body :_request-content-type :_json-body? :parse-json-body})
        readers (mapv (fn [{:keys [name] :as declaration}]
                        (if (= :parse-json-body name)
                          (-> declaration
                              (assoc-in [:args :request] {:type :ring-request-shape})
                              (assoc-in [:args :then :args :string]
                                        {:parent :ensure-type :args {:value :_request-body :type {:value :text}}}))
                          declaration))
                      readers)
        source (into readers
                     (concat (declarations "packages/core/collections/fns.edn" #{:get :get-in})
                             (declarations "packages/core/logic/fns.edn" #{:and :if :some? :ensure-type})
                             (declarations "packages/core/strings/fns.edn" #{:str-contains?})
                             (declarations "packages/core/system/fns.edn" #{:parse-json})
                             (declarations "packages/core/refinements/fns.edn"
                                           #{:nullable-text :text-map :path-segment :positive-int :non-negative-int})
                             (declarations "packages/web/ring-adapter/fns.edn" #{:ring-request-shape})))
        compile-parser (fn [package id roots implementations]
                         (let [{:keys [blocked source-proof] certified :package}
                               (certification/verify-plan (:prepared package) source {} roots)]
                           (is (= :authored-source-equivalent (get-in source-proof [:baselines id :verification]))
                               (pr-str (get blocked id)))
                           (execution/compile-package certified id roots implementations)))
        request {:request-method :post :uri "/" :headers {"content-type" "application/json"}
                 :body "{\"ok\":true}" :query-string nil :async-channel nil :query-params {"id" "1"}
                 7 :middleware}
        {:keys [canonical legacy]} (binding [types/*type-aliases-override* (atom {})]
                                     (sync/register-type-aliases! source)
                                     (runtimes source root compile-parser))]
    (doseq [[value expected] [[request {:ok true}]
                              [(assoc request :body "[1,2]") '(1 2)]
                              [(assoc request :body nil) nil]
                              [(assoc-in request [:headers "content-type"] "text/plain") nil]]]
      (is (= expected (legacy {:request value}) (canonical {:request value}))))))


(deftest nullable-text-rename-supplies-nil-to-native-coalesce-on-omission
  (let [source (into (declarations "packages/core/refinements/fns.edn" #{:nullable-text})
                     (concat (declarations "packages/core/logic/fns.edn" #{:coalesce})
                             [{:namespace "fixture" :name :query-text :parent :coalesce
                               :args {:value {:as :query :type :nullable-text} :default {:value ""}}}]))
        id (ids/fn-id "fixture" :query-text)]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! source)
      (let [{:keys [canonical legacy analysis]} (runtimes source id)]
        (is (false? (get-in analysis [:public-input :routes [:query] :required])))
        (doseq [[args expected] [[{} ""] [{:query nil} ""] [{:query ""} ""] [{:query "a=b"} "a=b"]]]
          (is (= expected (legacy args) (canonical args))))))))


(deftest coalesce-replays-both-projected-nullable-operands
  (let [source (into (declarations "packages/core/refinements/fns.edn" #{:nullable-text})
                     (concat (declarations "packages/core/logic/fns.edn" #{:coalesce :const})
                             (declarations "packages/core/collections/fns.edn" #{:get})
                             [{:namespace "fixture" :name :choose-text :parent :coalesce
                               :args {:value {:as :first-text :type :nullable-text}
                                      :default {:as :last-text :type :nullable-text}}}
                              {:namespace "fixture" :name :read-choice :parent :get
                               :args {:coll {:as :choices :type [:map :keyword :any]}
                                      :key {:value :q} :default nil}}
                              {:namespace "fixture" :name :fallback-choice :parent :const
                               :args {:value {:as :last-option :type :nullable-text}}}
                              {:namespace "fixture" :name :choose-read :parent :choose-text
                               :args {:first-text :read-choice :last-text :fallback-choice}}]))
        id (ids/fn-id "fixture" :choose-read)]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! source)
      (let [{:keys [canonical legacy]} (runtimes source id)]
        (doseq [[a b expected] [[nil nil nil] [nil "b" "b"] ["a" "b" "a"]]]
          (is (= expected (legacy {:choices {:q a} :last-option b})
                 (canonical {:first-text {:choices {:q a}} :last-text {:last-option b}}))))))))


(deftest empty-tag-fallback-admits-the-value-read-by-the-native-lookup
  (let [source (into (declarations "packages/registry/registry/fns.edn" #{:_pie-tags})
                     (concat (declarations "packages/core/logic/fns.edn" #{:coalesce})
                             (declarations "packages/core/collections/fns.edn" #{:get})))
        root (ids/fn-id "app.registry" :_pie-tags)
        {:keys [analysis canonical legacy]} (runtimes source root)]
    (is (= :any (get-in analysis [:scopes [] :signature :return])))
    (doseq [[row expected] [[{:tags ["public" "tools"] "extra" 42} ["public" "tools"]]
                            [{:tags [1 nil]} [1 nil]] [{:tags []} []]
                            [{:tags nil} []] [{} []] [{:tags false} []] [{:tags "legacy"} "legacy"]]]
      (is (= expected (legacy {:item row}) (canonical {:value {:item row}}))))))


(deftest coalesce-projected-any-operands-preserve-values-and-short-circuit
  (let [base (declarations "packages/core/logic/fns.edn" #{:coalesce})
        definition {:namespace "fixture" :name :choose-any :parent :coalesce
                    :args {:value {:as :first-option :type :any}
                           :default {:as :next-option :type :any}}}
        id (ids/fn-id "fixture" :choose-any)
        {:keys [canonical legacy]} (runtimes (conj base definition) id)]
    (doseq [[first-value fallback expected] [[0 :skip 0] [true nil true] [{:k 1} "skip" {:k 1}]
                                             [false "other" "other"] [nil false false] [nil nil nil]]
            :let [args {:first-option first-value :next-option fallback}]]
      (is (= expected (legacy args) (canonical args))))))


(defn- version-collections
  "Reproduce the published :first/coll writer identity. Its nullable
   declaration would otherwise select the nested :reverse/coll reader."
  [names]
  (mapv (fn [definition]
          (if (= :first (:name definition))
            (let [field (ids/slot-id (ids/fn-id "core.collections" :first) :coll)
                  original (history/prior-declaration-type field (get-in definition [:args :coll :type]))]
              (slots/with-original-binding-domain definition (assoc-in definition [:args :coll :type] original)))
            definition))
        (declarations "packages/core/collections/fns.edn" names)))


(deftest branch-search-captures-the-identity-row-outside-its-item-callback
  (let [storage (declarations "packages/storage/versioned/fns.edn"
                              #{:_rv-resolved-version-for-eid :_rv-latest-version-on-branch :_rv-versions-grouped-by-bid
                                :_rv-versions-for-this-eid :_rv-this-eid :_rv-extract-branch-id :_rv-versions-on-bid
                                :_rv-versions-on-bid-sorted :_rv-versions-on-bid-sorted-asc :_rv-extract-created-at})
        source (into storage (concat (declarations "packages/core/hof/fns.edn" #{:some :group-by :sort-by})
                                     (version-collections #{:first :get :reverse})))
        owner (ids/fn-id "storage.versioned" :_rv-resolved-version-for-eid)
        compile-owner (fn [package root roots implementations]
                        (let [verify #(certification/verify-plan (:prepared package) source {} roots)
                              certified (:package (verify))
                              readers @#'legacy-readers/callback-readers*
                              lower ir/lower-checked
                              compile-runtime #(execution/compile-package certified root roots implementations)
                              wrong (fn [& options]
                                      (let [witness (apply readers options)]
                                        (fn [& args] (assoc (apply witness args) :positional {}))))]
                          (is (= :authored-source-equivalent (get-in certified [:closure-baselines root :verification])))
                          (is (= :unsupported-reference-use
                                 (get-in (with-redefs [legacy-readers/callback-readers* wrong] (verify)) [:blocked root :code])))
                          (is (= :unproved-captured-value-owner
                                 (with-redefs [ir/lower-checked (fn [plan options]
                                                                  (let [writer (ids/fn-id "storage.versioned" :_rv-versions-grouped-by-bid)
                                                                        row (some #(when (= writer (:ref-fn-id %)) %) (vals (:input-bindings options)))]
                                                                    (lower plan (update options :input-bindings dissoc (:id row)))))]
                                   (rejection-code compile-runtime))))
                          (compile-runtime)))
        groups (atom 0)
        natives (update-in @loaded [:group-by :impl]
                           (fn [invoke] (fn [args ctx] (swap! groups inc) (invoke args ctx))))
        {:keys [analysis canonical legacy]} (runtimes source owner compile-owner natives)
        routes (get-in analysis [:public-input :routes])
        inputs (into {} (keep (fn [[path route]] (when (= :input-field (:kind route)) [(:name route) path]))) routes)
        topic {:branch-id "topic" :created-at 2}
        latest {:branch-id "main" :created-at 4}
        versions {"a" [latest topic {:branch-id "main" :created-at 1}] "b" [{:branch-id "main" :created-at 8}]}]
    (is (= #{:item :branch-chain :versions-by-eid} (set (keys inputs))))
    (is (= (ids/slot-id (ids/fn-id "storage.versioned" :_rv-this-eid) :item)
           (:origin-field-id (get routes (:item inputs)))))
    (doseq [[id chain expected evaluations] [["a" ["unused" "topic" "main"] topic 1]
                                             ["a" ["main"] latest 1]
                                             ["absent" ["topic" "main"] nil 1]
                                             ["a" [] nil 0]]]
      (let [flat {:item {:id id} :branch-chain chain :versions-by-eid versions}
            named (reduce-kv (fn [result field v] (assoc-in result (get inputs field) v)) {} flat)]
        (doseq [[invoke args] [[legacy flat] [canonical named]]]
          (reset! groups 0)
          (is (= expected (invoke args)))
          (is (= evaluations @groups)))))
    (let [invalid (-> {} (assoc-in (:item inputs) {:id "a"})
                      (assoc-in (:versions-by-eid inputs) {"a" [42]}))]
      (is (nil? (canonical (assoc-in invalid (:branch-chain inputs) []))))
      (is (= :execution-error/type-mismatch
             (try (canonical (assoc-in invalid (:branch-chain inputs) ["main"])) nil
                  (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))))


(deftest branch-chain-preserves-one-input-and-one-query-per-step
  (let [module-ns "storage.branches"
        root (ids/fn-id module-ns :branch-chain)
        branches (declarations "packages/storage/branches/fns.edn"
                               #{:BranchChainInput :branch-chain :_branch-chain-initial-state
                                 :_branch-chain-initial-chain :_branch-chain-step :_branch-chain-has-parent?
                                 :_branch-chain-parent-id :_branch-chain-cur-row :_branch-chain-cur-row-raw
                                 :_branch-chain-fetch :_branch-chain-hsql :_branch-chain-hsql-select
                                 :_branch-chain-hsql-where :_branch-chain-cur-id :_branch-chain-recurse
                                 :_branch-chain-next-state :_branch-chain-extended-chain :_branch-chain-cur-chain
                                 :_branch-chain-result})
        source (into branches (concat (declarations "packages/core/recursion/fns.edn" #{:fix})
                                      (declarations "packages/core/logic/fns.edn" #{:if :some?})
                                      (declarations "packages/core/system/fns.edn" #{:invoke})
                                      (declarations "packages/core/collections/fns.edn" #{:first :list :vec :get :conj :zipmap})
                                      (declarations "packages/core/refinements/fns.edn"
                                                    #{:keyword-map :keyword-or-text :nullable-keyword-map :nullable-uuid
                                                      :positive-int :non-negative-int})
                                      (declarations "packages/storage/versioned/fns.edn" #{:branch-row-shape})
                                      (declarations "packages/storage/pg/fns.edn" #{:pg-query :decode-row})))
        reads (atom [])
        rows (atom {})
        natives (-> (:base-fn-defs (native-packages/load-native ["storage"]))
                    (assoc-in [:pg-query :impl]
                              (fn [args _]
                                (let [id (peek (:where (runtime/resolve-arg args :hsql)))]
                                  (swap! reads conj id)
                                  (if-let [row (@rows id)] [row] []))))
                    (assoc-in [:decode-row :impl] (fn [args _] (codec/row->entity (runtime/resolve-arg args :row)))))
        compile-owner (fn [package id roots implementations]
                        (let [{:keys [blocked] certified :package}
                              (certification/verify-plan (:prepared package) source {} roots)
                              {:keys [verification proposed] original :source} (get-in certified [:closure-baselines id])
                              legacy {:namespace module-ns :fns [(dissoc original :namespace)]}
                              staged (assoc legacy :input-format 2 :fns [(dissoc proposed :namespace)])]
                          (is (= :authored-source-equivalent verification) (pr-str (get blocked id)))
                          (is (= 2 (count (filter #{[:project [:branch-id]]} (vals (:bind proposed))))))
                          (execution/compile-staged-module certified id roots implementations
                                                           (staged-options legacy staged (set (keys (:declarations certified)))))))
        {:keys [canonical legacy]} (binding [types/*type-aliases-override* (atom {})]
                                     (sync/register-type-aliases! source)
                                     (runtimes source root compile-owner natives))
        root-id #uuid "a0000000-0000-0000-0000-000000000000"
        topic #uuid "b0000000-0000-0000-0000-000000000000"
        missing #uuid "c0000000-0000-0000-0000-000000000000"
        branches {root-id {:id root-id :name "root" :base_branch_id nil}
                  topic {:id topic :name "topic" :base_branch_id root-id}}
        execute (fn [call id]
                  (reset! reads [])
                  (binding [storage-config/*max-recursion-depth* 3]
                    [(try (vec (call {:branch-id id}))
                          (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))) @reads]))]
    (reset! rows branches)
    (doseq [[id expected] [[topic [topic root-id]] [root-id [root-id]] [missing [missing]]]]
      (is (= [expected expected] (execute legacy id) (execute canonical id))))
    (swap! rows assoc-in [topic :base_branch_id] topic)
    (is (= [:recursion-error/max-depth-exceeded [topic topic topic]]
           (execute legacy topic) (execute canonical topic)))))


(deftest mapped-version-rows-share-one-staged-capture
  (let [ns-id "storage.versioned"
        owner (ids/fn-id ns-id :_rv-mapped-rows)
        storage (declarations "packages/storage/versioned/fns.edn"
                              #{:_rv-mapped-rows :_rv-versions-by-eid :_rv-version-id-extractor :_rv-resolve-one
                                :_rv-version-found? :_rv-version-present? :_rv-version-live? :_rv-resolved-version-deleted-at
                                :_rv-resolved-version-for-eid :_rv-versions-grouped-by-bid :_rv-versions-for-this-eid
                                :_rv-this-eid :_rv-extract-branch-id :_rv-latest-version-on-branch :_rv-versions-on-bid
                                :_rv-versions-on-bid-sorted :_rv-versions-on-bid-sorted-asc :_rv-extract-created-at
                                :_rv-merged-row :_rv-version-data-selected})
        source (into storage (concat (declarations "packages/core/logic/fns.edn" #{:and :if :nil? :some?})
                                     (declarations "packages/core/hof/fns.edn" #{:map :some :group-by :sort-by})
                                     (declarations "packages/core/refinements/fns.edn" #{:keyword-map :positive-int :non-negative-int})
                                     (version-collections #{:get :first :reverse :merge :select-keys})))
        compile-owner (fn [package root roots implementations]
                        (let [{:keys [blocked] certified :package}
                              (certification/verify-plan (:prepared package) source {} roots)
                              {:keys [source proposed verification]} (get-in certified [:closure-baselines root])
                              legacy {:namespace ns-id :fns [(dissoc source :namespace)]}
                              staged (assoc legacy :input-format 2 :fns [(dissoc proposed :namespace)])
                              visible (set (keys (:declarations certified)))
                              compile-form #(execution/compile-staged-module certified root roots implementations
                                                                             (staged-options legacy % visible))]
                          (is (= :authored-source-equivalent verification) (pr-str (get blocked root)))
                          (is (= 3 (count (filter #{[:project [:versions-by-eid]]} (vals (:bind proposed))))))
                          (is (= :unverified-staged-declaration
                                 (rejection-code #(compile-form (assoc-in staged [:fns 0 :bind :versions-by-eid]
                                                                          [:value {}])))))
                          (compile-form staged)))
        versions [{:eid "a" :branch-id :main :created-at 1 :label "old"}
                  {:eid "a" :branch-id :main :created-at 3 :label "current"}
                  {:eid "b" :branch-id :main :created-at 4 :label "second"}]
        identities [{:id "a"} {:id "b"} {:id "missing"}]
        reads (atom 0)
        natives (update-in @loaded [:group-by :impl]
                           (fn [invoke]
                             (fn [args ctx]
                               (when (= versions (runtime/resolve-arg args :coll))
                                 (swap! reads inc))
                               (invoke args ctx))))
        {:keys [legacy canonical]} (binding [types/*type-aliases-override* (atom {})]
                                     (sync/register-type-aliases! source)
                                     (runtimes source owner compile-owner natives))
        args {:identities identities :branch-chain [:missing :main] :version-data-fields [:label]}]
    (doseq [[inputs evaluations] [[args 1] [(assoc args :branch-chain []) 0] [(assoc args :identities []) 0]]]
      (reset! reads 0)
      (let [before (legacy (assoc inputs :version-rows versions :version-id-field :eid))]
        (is (= evaluations @reads))
        (reset! reads 0)
        (is (= before (canonical (assoc inputs :versions-by-eid
                                        {:version-rows versions :key-fn {:version-id-field :eid}}))))
        (is (= evaluations @reads))))))


(deftest an-inferred-callback-cannot-consume-just-one-of-two-same-name-captures
  (let [source (into (declarations "packages/web/crud-types/fns.edn" #{:_types-candidates-name-prefix-ok? :_types-candidates-name-str})
                     (concat (declarations "packages/core/refinements/fns.edn" #{:nullable-text})
                             (declarations "packages/core/hof/fns.edn" #{:filter})
                             (declarations "packages/core/logic/fns.edn" #{:or :nil?})
                             (declarations "packages/core/strings/fns.edn" #{:str-starts-with? :name})
                             [{:namespace "fixture" :name :prefix-names :parent :filter
                               :args {:pred :_types-candidates-name-prefix-ok? :coll {:value [:alpha :beta]}
                                      :name-prefix {:value "a"}}}]))
        owner (ids/fn-id "fixture" :prefix-names)
        prepared (parse/prepare-module source {} {})
        core @loaded
        result (binding [types/*type-aliases-override* (atom {})]
                 (sync/register-type-aliases! source)
                 (doseq [{:keys [name] module :namespace} source :when (get core name)]
                   (registry/record-rich-types! (ids/fn-id module name) name (get core name)))
                 (certification/verify-plan prepared source {} (:by-id @registry/*rich-types-override*)))]
    (is (= :unsupported-reference-use (get-in result [:blocked owner :code])) (pr-str (:blocked result)))))


(deftest filtering-on-a-direct-capture-preserves-its-named-input
  (let [source (into (declarations "packages/app/execution/fns.edn"
                                   #{:_sp-matches-on-current :_sp-on-current?-cb :_sp-svc-row-branch-id
                                     :_sp-matches :_sp-row-matches-fn?-cb :_sp-svc-row-fn-id})
                     (concat (declarations "packages/core/hof/fns.edn" #{:filter})
                             (declarations "packages/core/logic/fns.edn" #{:equal?})
                             (declarations "packages/core/collections/fns.edn" #{:get})))
        root (ids/fn-id "app.execution" :_sp-matches-on-current)
        compile-owner (fn [package id roots implementations]
                        (let [certified (:package (certification/verify-plan (:prepared package) source {} roots))]
                          (is (= :authored-source-equivalent (get-in certified [:closure-baselines id :verification])))
                          (execution/compile-package certified id roots implementations)))
        {:keys [canonical legacy]} (runtimes source root compile-owner)
        first-row {:fn-id "a" :branch-id "main" "original" false 3 :additional}
        second-row {:fn-id "b" :branch-id "main"}
        other-branch {:fn-id "a" :branch-id "topic"}
        rows [first-row second-row other-branch nil]]
    (doseq [[id branch services expected] [["a" "main" rows [first-row]] ["a" "topic" rows [other-branch]]
                                           ["b" "main" rows [second-row]] ["c" "main" rows []] ["a" "main" [] []]]]
      (is (= expected (legacy {:fn-id id :current-branch-id branch :enriched-services services})
             (canonical {:pred {:current-branch-id branch} :coll {:pred {:fn-id id} :enriched-services services}}))))
    (is (= :execution-error/type-mismatch
           (try (canonical {:pred {:current-branch-id "main"} :coll {:pred {:fn-id "a"} :enriched-services [42]}})
                nil
                (catch clojure.lang.ExceptionInfo failure (:type (ex-data failure))))))))


(deftest native-lookup-reads-a-record-through-the-identity
  (let [source (into (declarations "packages/core/collections/fns.edn" #{:get})
                     (concat (declarations "packages/core/logic/fns.edn" #{:const})
                             [{:namespace "fixture" :name :request-shape :type {:uri :text :method :keyword}}
                              {:namespace "fixture" :name :request-holder :parent :const
                               :args {:value {:as :request :type :request-shape}}}
                              {:namespace "fixture" :name :request-field :parent :get
                               :args {:coll {:ref :request-holder :type :request-shape}}}]))
        root (ids/fn-id "fixture" :request-field)
        holder (ids/fn-id "fixture" :request-holder)
        compile-owner (fn [package owner roots impls]
                        (let [certified (:package (certification/verify-plan (:prepared package) source {} roots))
                              compiled (execution/compile-package certified owner roots impls)
                              frozen (snapshot/freeze-source-analysis certified [owner] roots)
                              native (update-vals (get-in frozen [:options :implementations])
                                                  #(assoc % :impl (get impls (:base-fn-id %))))]
                          (is (= :runtime-obligations-required
                                 (rejection-code #(input/compile-named
                                                    (:analysis compiled)
                                                    {:context (:context compiled)
                                                     :implementations (assoc-in native [holder :root-entry :effects] #{:io})}))))
                          compiled))
        record {:uri "/orders" :method :get "uri" "extra" 17 false}]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! source)
      (let [{:keys [legacy canonical]} (runtimes source root compile-owner)]
        (doseq [[key expected] [[:uri "/orders"] ["uri" "extra"] [17 false] [:missing nil]]]
          (is (= expected (legacy {:request record :key key}) (canonical {:coll {:request record} :key key}))))
        (is (= :missing-required-input
               (rejection-code #(canonical {:coll {:request (dissoc record :method)} :key "uri"}))))
        (let [invalid (assoc record :method 42)]
          (is (= "/orders" (canonical {:coll {:request invalid} :key :uri})))
          (is (thrown? clojure.lang.ExceptionInfo (canonical {:coll {:request invalid} :key :method}))))))))


(deftest checked-list-reference-keeps-its-primitive-read-type
  (let [source (into (declarations "packages/core/collections/fns.edn" #{:get})
                     (concat (declarations "packages/core/arithmetic/fns.edn" #{:gt})
                             (declarations "packages/app/execution/fns.edn"
                                           #{:_list-exec-limit-parsed :_list-exec-limit-less-than-1?})))
        root (ids/fn-id "app.execution" :_list-exec-limit-less-than-1?)
        project lookup-abi/single-collection-inputs
        {:keys [canonical legacy]}
        (with-redefs [lookup-abi/single-collection-inputs
                      (fn [analysis expressions scopes]
                        (let [result (project analysis expressions scopes)]
                          (doseq [[address expression] expressions
                                  :when (not= expression (get result address))]
                            (let [competing [(first address) [(ids/slot-id root :another-reader)]]
                                  additional (assoc expressions competing {:op :read :source address})]
                              (is (= expression (get (project analysis additional scopes) address)))))
                          result))]
          (runtimes source root))
        supplied (fn [parsed] {:nums {:item-1 {:parsed parsed}}})]
    (doseq [[limit expected] [[0 true] [1 false] [101 false]]]
      (let [parsed {:limit limit "extra" 7 8 :other}]
        (is (= expected (legacy {:parsed parsed}) (canonical (supplied parsed))))))
    (is (thrown? clojure.lang.ExceptionInfo (canonical (supplied {:limit 0.5}))))
    (is (thrown? clojure.lang.ExceptionInfo (canonical (supplied "outside the lookup domain"))))))


(defn- compile-certified-staged
  [originals {:keys [prepared]} owner roots impls]
  (let [graph (legacy-readers/owner-index prepared owner)
        {:keys [package blocked plan]} (certification/verify-plan prepared originals {:legacy-graph graph} roots)
        {:keys [source proposed]} (or (get-in package [:closure-baselines owner])
                                      (some #(when (and (= owner (:identity %)) (= :authored-source-equivalent (:verification %))) %)
                                            (:definitions plan)))
        legacy {:namespace (:namespace source) :fns [(dissoc source :namespace)]}
        staged (assoc legacy :input-format 2 :fns [(dissoc proposed :namespace)])]
    (when-not proposed (throw (ex-info "Source was not certified" (get blocked owner))))
    (execution/compile-staged-module package owner roots impls
                                     (staged-options legacy staged (set (keys (:declarations package)))))))


(deftest a-callback-receives-the-record-supplied-at-its-reference-use
  (let [module "record-callback"
        source (vec (concat (declarations "packages/core/logic/fns.edn" #{:const})
                            (declarations "packages/core/system/fns.edn" #{:try})
                            (declarations "packages/core/strings/fns.edn" #{:to-str})
                            (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int})
                            [{:namespace module :name :body :parent :const :lambda-params []
                              :args {:value {:as :payload :type {:name :text :count :int}}}}
                             {:namespace module :name :fallback :parent :to-str :lambda-params [:exception]
                              :args {:value {:as :exception :type :any}}}
                             {:namespace module :name :attempt :parent :try :args {:body :body :on-throw :fallback}}]))
        root (ids/fn-id module :attempt)
        {:keys [legacy canonical]} (runtimes source root (partial compile-certified-staged source))
        payload {:name "example" :count 5}]
    (is (= payload (legacy {:payload payload}) (canonical {:body {:payload payload}})))
    (is (= :missing-required-input (rejection-code #(canonical {:body {:payload {:name "example"}}}))))))


(deftest an-authored-url-prefix-is-proved-at-the-refined-consumer
  (binding [types/*type-aliases-override* (atom {})]
    (let [module "join-refinement"
          source (into (declarations "packages/core/strings/fns.edn" #{:str})
                       (concat (declarations "packages/core/refinements/fns.edn" #{:non-blank-text})
                               [{:namespace module :name :accept-url :args {:url :non-blank-text} :return-type :text}
                                {:namespace module :name :url :parent :str :args {:parts [{:value "/item/"} {:value 5}]}}
                                {:namespace module :name :page :parent :accept-url :args {:url :url}}]))
          native {:name :accept-url :namespace module :return-type :text :args {:url :non-blank-text} :effects #{}
                  :impl (fn [args _] (runtime/resolve-arg args :url))}
          root (ids/fn-id module :page)
          _ (sync/register-type-aliases! source)
          {:keys [legacy canonical analysis]} (runtimes source root (partial compile-certified-staged source)
                                                        (assoc @loaded :accept-url native))
          url (some #(when (= (ids/fn-id module :url) (:fn-id %)) %) (vals (:scopes analysis)))]
      (is (= "/item/5" (legacy {}) (canonical {})))
      (is (= :text (get-in url [:signature :return]))))))


(deftest entity-parameter-extraction-requires-only-the-request-uri
  (binding [types/*type-aliases-override* (atom {})]
    (let [base-fn-defs (:base-fn-defs (native-packages/load-native ["web"]))
          source (into (declarations "packages/web/crud-delete/fns.edn"
                                     #{:extract-entity-params :_entity-route-params :_entity-uri-params
                                       :_entity-type-from-string :_entity-type-str :_entity-id-str})
                       cat
                       [(declarations "packages/core/collections/fns.edn" #{:get :get-in :zipmap})
                        (declarations "packages/core/logic/fns.edn" #{:coalesce})
                        (declarations "packages/core/refinements/fns.edn"
                                      #{:nullable-text :nullable-keyword :keyword-map :nullable-keyword-map
                                        :path-segment :positive-int :non-negative-int})])
          root (ids/fn-id "web.crud" :extract-entity-params)
          _ (sync/register-type-aliases! source)
          {:keys [legacy canonical]} (runtimes source root (partial compile-certified-staged source) base-fn-defs)]
      (doseq [[request expected]
              [[{:uri "/api/entities/slot/y" :path-params {:type "fn" :id "x"}}
                {:type-str "fn" :id-str "x" :entity-type :fn}]
               [{:uri "/api/entities/slot/y"} {:type-str "slot" :id-str "y" :entity-type :slot}]
               [{:uri "/api/entities/slot"} {:type-str "slot" :id-str nil :entity-type :slot}]
               [{:uri "/api/entities/unknown/x"} {:type-str "unknown" :id-str "x" :entity-type nil}]
               [{:uri "/api/entities/slot/y" :path-params {}} {:type-str nil :id-str nil :entity-type nil}]]]
        (is (= expected (legacy {:request request}) (canonical {:request request})))))))


(deftest projected-branch-dictionary-retains-all-lookup-results
  (let [root (ids/fn-id "app.branches" :as-json-branch)
        source (into (declarations "packages/app/branches/fns.edn"
                                   #{:as-json-branch :_branch-row-id :_branch-row-name :_branch-row-base-branch-id
                                     :_branch-row-created-at :_branch-row-archived-at :_branch-id-str
                                     :_branch-base-id-str :_branch-created-at-str :_branch-archived-at-str})
                     (concat (declarations "packages/core/collections/fns.edn" #{:get :zipmap})
                             (declarations "packages/core/logic/fns.edn" #{:if :some?})
                             (declarations "packages/core/strings/fns.edn" #{:to-str})
                             (declarations "packages/core/refinements/fns.edn"
                                           #{:keyword-map :nullable-keyword-map :positive-int :non-negative-int})))
        {:keys [legacy canonical]} (binding [types/*type-aliases-override* (atom {})]
                                     (sync/register-type-aliases! source)
                                     (runtimes source root (partial compile-certified-staged source)))
        row {:id #uuid "8b007c2e-092f-4e90-96c1-bcace1f7b8c8" :name "topic"
             :require-merge? false :required-approvals 0 :approver-ids [:owner]}]
    (doseq [value [nil {} row]]
      (let [args {:branch-row value}]
        (is (= (legacy args) (canonical args)))))
    (is (= {:id (str (:id row)) :name "topic" :require-merge? false :required-approvals 0}
           (select-keys (canonical {:branch-row row}) [:id :name :require-merge? :required-approvals])))
    ;; The fixed zipmap owns both lists. A caller cannot extend the branch schema.
    (doseq [patch [{:keys {:tail ["extra"]} :vals {:tail [7]}} {:keys {:tail 7}}]]
      (is (= :unknown-input-field (rejection-code #(canonical (assoc patch :branch-row row))))))))


(deftest form-parser-preserves-lookup-and-containment-of-typed-keys
  (let [source (vec (concat (declarations "packages/web/crud/fns.edn" #{:_form-data-shape})
                            (declarations "packages/web/crud-parse/fns.edn"
                                          #{:parse-ns-from-form :_form-name-fragment :_form-description-fragment
                                            :_parse-form-parent-id-raw :_parse-form-parent-id-fragment})
                            (declarations "packages/core/collections/fns.edn" #{:get :contains? :zipmap :merge})
                            (declarations "packages/core/logic/fns.edn" #{:if :not})
                            (declarations "packages/core/strings/fns.edn" #{:to-str :blank?})
                            (declarations "packages/core/system/fns.edn" #{:parse-uuid})
                            (declarations "packages/core/refinements/fns.edn"
                                          #{:keyword-or-text :nullable-text :nullable-uuid :positive-int :non-negative-int})))
        root (ids/fn-id "web.crud" :parse-ns-from-form)
        parent-id #uuid "23bfea0d-3e60-4bf5-9906-5cafea007cac"
        {:keys [legacy canonical]} (binding [types/*type-aliases-override* (atom {})]
                                     (sync/register-type-aliases! source)
                                     (runtimes source root (partial compile-certified-staged source)))]
    (doseq [[form expected] [[{} {}]
                             [{"name" "ignored" :description nil} {:description nil}]
                             [{:name "test" :parent-id (str parent-id)} {:name "test" :parent-id parent-id}]
                             [{:name "test" :parent-id ""} {:name "test"}]]]
      (let [input {:form-data form}]
        (is (= expected (legacy input) (canonical input)))))))


(deftest a-declared-nullary-handler-retains-its-supplied-list-tail-after-return
  (let [originals (vec (concat (declarations "packages/core/collections/fns.edn" #{:assoc :assoc-fn :assoc-empty})
                               (declarations "packages/app-base/common/fns.edn" #{:method-map :assoc-handler})
                               (declarations "packages/core/strings/fns.edn" #{:str-join})
                               [{:namespace "callback-proof" :name :body :parent :str-join :lambda-params []
                                 :args {:coll ["prefix"] :separator ","}}
                                {:namespace "callback-proof" :name :route :parent :app.common/method-map
                                 :args {:method "GET" :handler :body}}]))
        root (ids/fn-id "callback-proof" :route)
        body (ids/fn-id "callback-proof" :body)
        replay #(runtimes originals root (partial compile-certified-staged originals))
        {:keys [canonical legacy analysis]} (replay)
        tail [:value :handler :coll :tail]
        handler (fn [run supplied] (get-in (run supplied) ["GET" "handler"]))
        lower ir/lower-checked]
    (is (contains? (get-in analysis [:public-input :routes]) tail))
    (doseq [run [legacy canonical]]
      (let [get-response (handler run {})]
        (is (= [] (:graphden.executor/lambda-params (meta get-response))))
        (is (= "prefix" (get-response {:uri "/"})))))
    (let [first-handler (handler canonical (assoc-in {} tail ["first"]))
          second-handler (handler canonical (assoc-in {} tail ["second"]))]
      (is (= ["prefix,first" "prefix,second" "prefix,first"]
             (mapv (fn [f] @(future (f {:uri "/"}))) [first-handler second-handler first-handler]))))
    (with-redefs [ir/lower-checked (fn [checked options]
                                     (lower checked (update-in options [:declarations body] dissoc :lambda-params)))]
      (is (= :callback-parameter-type-mismatch (rejection-code replay))))))


(deftest an-asserted-vector-preserves-its-supplied-tail-elements
  (binding [types/*type-aliases-override* (atom {})]
    (let [name :response-assertion
          root (ids/fn-id "fixture" name)
          payload {:status 200 :headers {} :body "answer"}
          expected [200 nil nil "answer"]
          forms (vec (concat (declarations "packages/core/logic/fns.edn" #{:assert-eq :coalesce :const})
                             (declarations "packages/core/collections/fns.edn" #{:get :get-in :vec})
                             (declarations "packages/core/refinements/fns.edn" #{:path-segment})
                             (declarations "packages/web/tests/fns.edn" #{:_wt-resp-sig})
                             [{:namespace "fixture" :name name :parent :assert-eq
                               :args {:actual {:parent :_wt-resp-sig :args {:resp {:parent :const :args {:value {:value payload}}}}}
                                      :expected {:value expected}}}]))
          _ (sync/register-type-aliases! forms)
          prove asserted-vector/with-tail-domain
          witness (atom nil)
          {:keys [legacy canonical]}
          (with-redefs [asserted-vector/with-tail-domain
                        (fn [graph expressions scopes]
                          (let [result (prove graph expressions scopes)]
                            (when (not= result expressions) (reset! witness [graph expressions scopes]))
                            result))]
            (runtimes forms root (partial compile-certified-staged forms)))
          supplied (fn [tail]
                     (try (canonical {:actual {:coll {:tail tail}}})
                          (catch clojure.lang.ExceptionInfo ex (ex-data ex))))]
      (is (= expected (legacy {}) (canonical {})))
      (let [[graph expressions scopes] @witness
            tail (get-in graph [:public-input :routes [:actual :coll :tail] :address])
            variable (types/list-elem (get-in expressions [tail :type]))
            actual [[root []] [(ids/slot-id (ids/fn-id "core.logic" :assert-eq) :actual)]]]
        (is (some? tail))
        (is (= expressions (prove (assoc-in graph [:substitution variable] :text) expressions scopes)))
        (is (= expressions (prove graph expressions (assoc-in scopes [[root []] :root-entry :effects] #{:io}))))
        (is (= expressions (prove (update graph :dependencies #(remove (fn [edge] (= actual (:from edge))) %)) expressions scopes)))
        (let [shared (assoc expressions [[root []] [(random-uuid)]] {:op :read :source tail})]
          (is (= shared (prove graph shared scopes)))))
      (executor/with-fresh-call-cache
        (fn []
          (let [v [42] l (list 42)
                one (java.util.ArrayList. ["same"]) two (java.util.ArrayList. ["same"])]
            (doseq [element [v l one two nil false]]
              (let [failure (supplied (list element))]
                (is (= :execution-error/assertion-failed (:type failure)))
                (is (identical? element (last (:actual failure))))))
            (let [first-read (last (:actual (supplied [one])))
                  next-read (last (:actual (supplied [two])))]
              (java.util.ArrayList/.add one "changed")
              (is (= ["same" "changed"] first-read))
              (is (= ["same"] next-read))))))
      (doseq [invalid [(java.util.ArrayList. [42]) {:item 42}]]
        (is (= :execution-error/type-mismatch (:type (supplied invalid))))))))


(deftest into-preserves-the-decoded-entry-and-the-optional-vector-tail
  (let [source (vec (concat (declarations "packages/core/refinements/fns.edn" #{:nullable-int :nullable-text})
                            (declarations "packages/core/collections/fns.edn" #{:get :into :vec})
                            (declarations "packages/core/logic/fns.edn" #{:coalesce})
                            (declarations "packages/core/hof/fns.edn" #{:map})
                            (declarations "packages/core/strings/fns.edn"
                                          #{:str-split :url-decode :_qs-pairs-split :_qs-pair-split :_qs-pair-k :_qs-pair-v
                                            :_qs-pair-k-decoded :_qs-pair-v-decoded :_qs-decode-pair :_qs-pairs-decoded :_qs-pairs-as-map})))
        witness (atom nil)
        prove map-entry/with-list-domains
        root (ids/fn-id "core.strings" :_qs-pairs-as-map)
        query-path [:from :coll :string :string]
        tail-path [:from :func :coll :tail]]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! source)
      (let [{:keys [analysis legacy canonical]} (with-redefs [map-entry/with-list-domains
                                                              (fn [graph expressions scopes]
                                                                (let [result (prove graph expressions scopes)]
                                                                  (when-not (= result expressions) (reset! witness [graph expressions scopes]))
                                                                  result))]
                                                  (runtimes source root (partial compile-certified-staged source)))
            input (assoc-in {} query-path "q=a%20b&q=last&v=x=y")]
        (let [[graph expressions scopes] @witness
              tail (get-in analysis [:public-input :routes tail-path :address])
              variable (types/list-elem (get-in expressions [tail :type]))
              vec-scope (first (keep (fn [[scope node]] (when (= :vec (get-in node [:root-entry :name])) scope)) scopes))]
          (is (some? vec-scope))
          (is (types/type-var? variable))
          (is (= expressions (prove (assoc-in graph [:substitution variable] :text) expressions scopes)))
          (is (= expressions (prove graph expressions (assoc-in scopes [vec-scope :root-entry :effects] #{:io}))))
          (let [other-reader (assoc expressions [[root []] [(random-uuid)]] {:op :read :source tail})]
            (is (= other-reader (prove graph other-reader scopes)))))
        (is (false? (get-in analysis [:public-input :routes tail-path :required])))
        (doseq [[query expected] [["q=a%20b&q=last&v=x=y" {"q" "last" "v" "x=y"}] ["q=a%20b" {"q" "a b"}] ["q=" {"q" ""}]]]
          (is (= expected (legacy {:string query}) (canonical (assoc-in {} query-path query)))))
        (is (= (canonical input) (canonical (assoc-in input tail-path []))))
        (is (thrown-with-msg? IllegalArgumentException #"must be a pair" (canonical (assoc-in input tail-path [123]))))
        (is (thrown? clojure.lang.ExceptionInfo (canonical (assoc-in input tail-path "outside sequence domain"))))))))


(deftest staged-map-specializes-its-renamed-reader-from-the-forwarded-list
  (let [source (into (vec (concat (declarations "packages/core/system/fns.edn" #{:concat-resources :_concat-resources-list})
                                  (declarations "packages/core/hof/fns.edn" #{:map})
                                  (declarations "packages/core/strings/fns.edn" #{:str-join :str-upper})))
                     [{:namespace "mapped" :name :assets :parent :concat-resources :args {:reader :str-upper}}])
        id (ids/fn-id "mapped" :assets)
        calls (atom [])
        upper (get-in @loaded [:str-upper :impl])
        natives (assoc-in @loaded [:str-upper :impl]
                          (fn [args ctx]
                            (swap! calls conj (runtime/resolve-arg args :string))
                            (upper args ctx)))
        compile-source (partial compile-certified-staged source)
        {:keys [legacy canonical analysis]} (runtimes source id compile-source natives)]
    (is (= #{[] [:paths]} (set (keys (get-in analysis [:public-input :routes])))))
    (doseq [[paths expected] [[[] ""] [["z"] "Z"] [["b" "a" "b"] "B\n\nA\n\nB"]]
            execute [legacy canonical]]
      (reset! calls [])
      (is (= expected (execute {:paths paths})))
      (is (= paths @calls)))
    (let [readers @#'legacy-readers/env-callback-readers*]
      (with-redefs [legacy-readers/env-callback-readers*
                    (fn [& args]
                      (let [original (apply readers args)]
                        (fn [& site] (assoc (apply original site) :positional {(random-uuid) :string}))))]
        (is (= :scope-replay-mismatch (rejection-code #(runtimes source id compile-source natives))))))))


(deftest staged-query-filters-keep-the-original-fixed-key-set
  (binding [types/*type-aliases-override* (atom {})]
    (let [query (declarations "packages/web/crud/fns.edn" #{:_storage-where-map :query-entities})
          source (into (vec (concat query
                                    (declarations "packages/core/refinements/fns.edn" #{:keyword-map})
                                    (declarations "packages/core/collections/fns.edn" #{:zipmap})
                                    (declarations "packages/app/editor/fns.edn" #{:_ro-where})))
                       [{:namespace "mapped" :name :filter-query :parent :query-entities
                         :args {:entity-type {:value "resource-override"} :where :_ro-where}}])
          root (ids/fn-id "mapped" :filter-query)
          donor (some #(when (= :query-entities (:name %)) %) query)
          calls (atom [])
          observe (fn [args _]
                    (let [where (runtime/resolve-arg args :where)]
                      (swap! calls conj where)
                      [where]))
          natives (assoc @loaded :query-entities (assoc donor :impl observe))
          _ (sync/register-type-aliases! source)
          {:keys [legacy canonical]} (runtimes source root (partial compile-certified-staged source) natives)]
      (is (= [{:path "a"}] (legacy {:asset-path "a"}) (canonical {:where {:asset-path "a"}})))
      (reset! calls [])
      (doseq [extra [{:keys {:tail ["unpaired"]}}
                     {:keys {:tail [:extra]} :vals {:tail [false]}}
                     {:keys {:tail ["invalid"]} :vals {:tail ["paired"]}}]]
        (is (= :unknown-input-field
               (rejection-code #(canonical {:where (assoc extra :asset-path "a")})))))
      (is (empty? @calls)))))


(deftest staged-json-envelope-preserves-status-headers-and-public-input
  (let [root (ids/fn-id "web.errors" :json-envelope-response)
        originals (vec (concat (declarations "packages/core/refinements/fns.edn"
                                             #{:http-status :text-map :keyword-map :nullable-keyword-map :positive-int :non-negative-int})
                               (declarations "packages/core/system/fns.edn"
                                             #{:ring-response-shape :_ring-response--w-status :_ring-response--w-headers :ring-response :to-json-string})
                               (declarations "packages/core/collections/fns.edn" #{:get :assoc :dissoc :zipmap})
                               (declarations "packages/core/logic/fns.edn" #{:coalesce :if :equal?})
                               (declarations "packages/web/errors/fns.edn"
                                             #{:_jer-env :_jer-status-read :_jer-status :_jer-body-map :_jer-json :_jer-429?
                                               :_jer-headers-json :_jer-headers-retry :_jer-headers :json-envelope-response})
                               (declarations "packages/registry/registry/fns.edn" #{:_import-err-not-a-vector :_wd-err-pinned})))
        compile-staged (partial compile-certified-staged originals)]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! originals)
      (let [{:keys [legacy canonical analysis]} (runtimes originals root compile-staged)
            headers {"Content-Type" "application/json"}]
        (is (= #{[] [:envelope]} (set (keys (get-in analysis [:public-input :routes])))))
        (doseq [[input expected] [[nil {:status 200 :headers headers :body "{}"}]
                                  [{} {:status 200 :headers headers :body "{}"}]
                                  [{:http-status 201 :data "x"} {:status 201 :headers headers :body "{\"data\":\"x\"}"}]
                                  [{:http-status 429 :error "retry"} {:status 429 :headers (assoc headers "Retry-After" "1")
                                                                      :body "{\"error\":\"retry\"}"}]]]
          (is (= expected (legacy {:envelope input}) (canonical {:envelope input}))))
        (let [failure (try (canonical {:envelope {:http-status 600}})
                           nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
          (is (= :execution-error/type-mismatch (:type failure)))
          (is (= :refinement-mismatch (get-in failure [:errors 0 :code])))))
      (doseq [[name status reason] [[:_import-err-not-a-vector 400 "body-not-a-bundle"] [:_wd-err-pinned 409 "still-installed"]]]
        (let [{:keys [legacy canonical]} (runtimes originals (ids/fn-id "app.registry" name) compile-staged)
              response (canonical {})]
          (is (= (legacy {}) response))
          (is (= status (:status response)))
          (is (= {"Content-Type" "application/json"} (:headers response)))
          (is (str/includes? (:body response) reason)))))))


(deftest staged-branch-lookup-preserves-guarded-reads-and-lookup-order
  (let [owner (ids/fn-id "app.branches" :resolve-branch-ref)
        originals (vec (concat (declarations "packages/core/refinements/fns.edn" #{:nullable-uuid :nullable-text :positive-int :non-negative-int})
                               (declarations "packages/core/logic/fns.edn" #{:coalesce :const :if :is-a? :some? :not})
                               (declarations "packages/core/strings/fns.edn" #{:blank?})
                               (declarations "packages/core/system/fns.edn" #{:parse-uuid})
                               (declarations "packages/storage/versioned/fns.edn" #{:branch-row-shape})
                               (declarations "packages/app/branches/fns.edn"
                                             #{:_branch-by-name :_branch-by-id :_branch-ref-input :_branch-ref-id :_branch-ref-by-id
                                               :_branch-ref-named? :_branch-ref-by-name :resolve-branch-ref})))
        known #uuid "10000000-0000-0000-0000-000000000001"
        missing #uuid "10000000-0000-0000-0000-000000000002"
        row {:id known :name "main" :base-branch-id nil}
        calls (atom [])
        lookups {:_branch-by-id [:id known] :_branch-by-name [:ref "main"]}
        native (into @loaded (for [{:keys [name] :as declaration} originals :let [[argument matching] (get lookups name)] :when argument]
                               [name (assoc declaration :impl
                                            (fn [args _]
                                              (let [value (runtime/resolve-arg args argument)]
                                                (swap! calls conj [argument value])
                                                (when (= matching value) row))))]))
        call (fn [invoke value]
               (reset! calls [])
               [(invoke {:ref value}) @calls])]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! originals)
      (let [{:keys [legacy canonical analysis]} (runtimes originals owner (partial compile-certified-staged originals) native)]
        (is (= #{[] [:ref]} (set (keys (get-in analysis [:public-input :routes])))))
        (let [guards (into {} (keep (fn [[address binding]] (when-let [type (:guarded-read-type binding)] [address type])))
                           (mapcat :bindings (vals (:scopes analysis))))
              reads (into #{} (map (juxt :address :expected-type :kind :trigger)) (:obligations analysis))]
          (is (= #{:text :uuid} (set (vals guards))))
          (doseq [[address type] guards]
            (is (contains? reads [address type :value-type :field-read]))))
        (doseq [[value expected] [[nil [nil []]] ["" [nil []]] ["   " [nil []]]
                                  ["missing" [nil [[:ref "missing"]]]] ["main" [row [[:ref "main"]]]]
                                  [(str known) [row [[:id known]]]]
                                  [(str missing) [nil [[:id missing] [:ref (str missing)]]]]]]
          (is (= expected (call legacy value) (call canonical value)))))
      ;; An independently truthy alternative or a predicate for another tag
      ;; cannot justify a text lookup at the selected use.
      (doseq [[change selected?] [[#(assoc-in % [:args :else] true) true]
                                  [#(assoc-in % [:args :test :args :type :value] :keyword) false]]]
        (let [source (mapv #(if (= :_branch-ref-named? (:name %)) (change %) %) originals)
              {:keys [analysis canonical]} (runtimes source owner (partial compile-certified-staged source) native)]
          (is (not-any? #(= :text (:guarded-read-type %)) (mapcat (comp vals :bindings) (vals (:scopes analysis)))))
          (reset! calls [])
          (if selected?
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match" (canonical {:ref nil})))
            (is (nil? (canonical {:ref "main"}))))
          (is (empty? @calls)))))))


(deftest independent-scopes-can-supply-different-values-for-one-declared-field
  (let [owner (ids/fn-id "independent" :choose)
        deps (into (declarations "packages/core/logic/fns.edn" #{:const :is-a? :if})
                   (declarations "packages/core/refinements/fns.edn" #{:positive-int :non-negative-int :nullable-text}))
        build (fn [type]
                (let [base {:namespace "independent" :name :read-token :args {:data {:type type}} :return-type :any}
                      operand (if (= :text type) {:ref :token-source :type :text} :token-source)
                      originals (into deps [base
                                            {:namespace "independent" :name :token-source :parent :const
                                             :args {:value {:as :token :type :nullable-text}}}
                                            {:namespace "independent" :name :test-token :parent :is-a?
                                             :args {:value :token-source :type {:value :text}}}
                                            {:namespace "independent" :name :use-token :parent :read-token :args {:data operand}}
                                            {:namespace "independent" :name :choose :parent :if
                                             :args {:test :test-token :then :use-token :else nil}}])
                      native (assoc @loaded :read-token (assoc base :impl (fn [args _] (runtime/resolve-arg args :data))))
                      compile-owner (fn [{:keys [prepared]} id roots impls]
                                      (let [graph (legacy-readers/owner-index prepared id)
                                            verified (certification/verify-plan prepared originals {:legacy-graph graph} roots)]
                                        (execution/compile-package (:package verified) id roots impls)))]
                  (sync/register-type-aliases! originals)
                  (runtimes originals owner compile-owner native)))]
    (binding [types/*type-aliases-override* (atom {})]
      (let [{:keys [canonical analysis]} (build :any)
            routes (get-in analysis [:public-input :routes])
            [guard fields] (:address (get routes [:test :value :token]))
            [consumer other-fields] (:address (get routes [:then :data :token]))]
        (is (= [(ids/slot-id (ids/fn-id "independent" :token-source) :token)] fields other-fields))
        (is (not= guard consumer))
        (doseq [value ["independent input" nil]]
          (is (= value (canonical {:test {:value {:token "guard input"}} :then {:data {:token value}}})))))
      (let [{:keys [canonical]} (build :text)
            invoke #(canonical {:test {:value {:token "guard input"}} :then {:data {:token %}}})]
        (is (= "selected" (invoke "selected")))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match" (invoke nil)))))))


(deftest staged-addition-checks-a-nullable-index-at-its-authored-item
  (let [originals (into (declarations "packages/core/collections/fns.edn" #{:position-in})
                        (concat (declarations "packages/core/arithmetic/fns.edn" #{:add})
                                (declarations "packages/core/refinements/fns.edn" #{:nullable-int})
                                [{:namespace "fixture" :name :find-position :parent :position-in
                                  :args {:coll {:value [3 5]} :value {:as :needle}}}
                                 {:namespace "fixture" :name :advance :parent :add
                                  :args {:nums [{:ref :find-position :type :int} 1]}}]))
        root (ids/fn-id "fixture" :advance)
        compile-staged (fn [{:keys [prepared]} owner roots impls]
                         (let [{:keys [package plan]} (certification/verify-plan prepared originals {} roots)
                               entry (first (filter #(= owner (:identity %)) (:definitions plan)))
                               legacy {:namespace "fixture" :fns [(dissoc (:source entry) :namespace)]}
                               staged (assoc legacy :input-format 2 :fns [(dissoc (:proposed entry) :namespace)])]
                           (execution/compile-staged-module package owner roots impls
                                                            (staged-options legacy staged (set (keys (:declarations package)))))))]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! originals)
      (let [{:keys [analysis legacy canonical]} (runtimes originals root compile-staged)
            paths (keys (get-in analysis [:public-input :routes]))
            [needle & more] (filter #(= :needle (peek %)) paths)]
        (is (and (some? needle) (empty? more)))
        (is (not-any? #(= :tail (peek %)) paths))
        (is (= 2 (legacy {:needle 5}) (canonical (assoc-in {} needle 5))))
        (is (= :execution-error/type-mismatch
               (try (canonical (assoc-in {} needle 7)) nil
                    (catch clojure.lang.ExceptionInfo failure (:type (ex-data failure))))))))))


(deftest uri-segment-keeps-the-local-index-assertion-lazy
  (let [root (ids/fn-id "app.branches" :_branches-target-ref)
        originals (vec (mapcat (fn [[package names]] (declarations (str "packages/" package "/fns.edn") names))
                               [["core/refinements" #{:nullable-int :nullable-text :positive-int :non-negative-int :text-map :path-segment}]
                                ["core/logic" #{:const :not :some? :if}]
                                ["core/collections" #{:vec :get :position-in}]
                                ["core/strings" #{:str-split :non-blank? :blank?}]
                                ["core/hof" #{:filter}] ["core/arithmetic" #{:add}]
                                ["web/ring-adapter" #{:ring-request-shape :ring-uri :ring-request-field :ring-request
                                                      :_uri-split :_uri-filtered-segments :_uri-segments :_uri-marker-pos
                                                      :_uri-marker-found? :_uri-marker-next-pos :_uri-marker-next-segment :uri-segment-after}]
                                ["app/branches" #{:_branches-target-ref}]]))]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! originals)
      (let [{:keys [analysis legacy canonical]} (runtimes originals root (partial compile-certified-staged originals))
            routes (filterv #(= :request (peek %)) (keys (get-in analysis [:public-input :routes])))
            request (fn [uri] {:request-method :get :uri uri :headers {} :query-string "" :body nil :async-channel nil})
            paths (keys (get-in analysis [:public-input :routes]))
            [guard & extra] (for [node (vals (:scopes analysis))
                                  [address binding] (:bindings node)
                                  :when (= :int (:guarded-read-type binding))]
                              [address (get-in binding [:reference :actual-type])])]
        (is (= [[:request]] routes))
        (is (= [[:limit]] (filterv #(= :limit (peek %)) paths)))
        (is (not-any? #(= :tail (peek %)) paths))
        (is (empty? extra))
        (is (= #{:null :int} (set (types/union-members (second guard)))))
        (is (some #(= [(first guard) :int :value-type :field-read]
                      ((juxt :address :expected-type :kind :trigger) %)) (:obligations analysis)))
        (doseq [[uri result] [["/elsewhere" nil] ["/branches" nil] ["/api/branches/" nil]
                              ["/api/branches/test" "test"] ["/api/branches/main/approve" "main"]]]
          (let [input {:request (request uri)}]
            (is (= result (legacy input) (canonical input)))))
        (doseq [limit [nil 0 1 2 3 4]]
          (let [input {:request (request "/api/branches/test") :limit limit}]
            (is (= (legacy input) (canonical input)))))
        (is (= :unknown-input-field
               (rejection-code #(canonical {:request (request "/api/branches/test")
                                            :then {:coll {:request (request "/independent")}}})))))
      (let [uri-reader (ids/fn-id "web.ring-adapter" :uri-segment-after)
            remove-request-edge
            (fn [{:keys [prepared]} owner roots impls]
              (let [graph (legacy-readers/owner-index prepared owner)
                    {:keys [package]} (certification/verify-plan prepared originals {:legacy-graph graph} roots)
                    {:keys [source proposed]} (get-in package [:closure-baselines owner])
                    path (some (fn [[path expr]] (when (= [:project [:request]] expr) path)) (:bind proposed))
                    legacy {:namespace (:namespace source) :fns [(dissoc source :namespace)]}
                    draft (-> proposed (dissoc :namespace) (update :bind dissoc path))
                    staged (assoc legacy :input-format 2 :fns [draft])]
                (execution/compile-staged-module package owner roots impls
                                                 (staged-options legacy staged (set (keys (:declarations package)))))))]
        (is (= :unverified-staged-declaration
               (rejection-code #(runtimes originals uri-reader remove-request-edge)))))
      (let [changed (mapv #(if (= :_uri-split (:name %)) (assoc-in % [:args :limit] {:as :cutoff}) %) originals)]
        (is (= :unproved-shared-input
               (rejection-code #(runtimes changed root (partial compile-certified-staged changed)))))))))


(deftest captured-merge-defaults-preserve-the-source-compiler-parameter-slot
  (let [name :merge-in-fills-missing-keys-and-keeps-existing-ones
        root (ids/fn-id "core.tests" name)
        originals (vec (concat (declarations "packages/core/refinements/fns.edn" #{:path-segment})
                               (declarations "packages/core/logic/fns.edn" #{:assert-eq})
                               (declarations "packages/core/collections/fns.edn" #{:merge-in :_merge-in-fn :merge :update-in})
                               (declarations "packages/core/tests/fns.edn" #{name})))
        compile-owner (fn [{:keys [prepared]} owner roots impls]
                        (let [{:keys [package]} (certification/verify-plan prepared originals {} roots)
                              entry (get-in package [:closure-baselines owner])]
                          (is (= :authored-source-equivalent (:verification entry)))
                          (let [compiled (execution/compile-package package owner roots impls)
                                analysis (:analysis compiled)
                                target (ids/fn-id "core.collections" :_merge-in-fn)
                                {:keys [from binding-id]} (some #(when (= target (:target-fn-id %)) %) (:dependencies analysis))
                                [[_ scope] [slot]] from
                                caller (get-in analysis [:scopes scope :fn-id])
                                witness (legacy-readers/callback-readers prepared caller roots)
                                reader (ids/slot-id target :existing)
                                proved (witness slot target binding-id)]
                            (is (= {reader :existing} (:positional proved)))
                            (is (= :defaults (get (:captured proved) (ids/slot-id target :defaults))))
                            (is (nil? (witness slot target (random-uuid))))
                            compiled)))]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! originals)
      (let [{:keys [legacy canonical]} (runtimes originals root compile-owner)]
        (is (= {:a {:x 1 :y 2}} (legacy {}) (canonical {})))))))


(deftest captured-merge-defaults-can-be-computed-in-the-declaring-invocation
  (let [root (ids/fn-id "fixture" :settings)
        defaults {:namespace "fixture" :name :settings-defaults :parent :const
                  :return-type [:map :keyword :any]
                  :args {:value {:x 0 :y 2}}}
        merge-settings {:namespace "fixture" :name :settings :parent :merge-in
                        :args {:m {:value {:a {:x 1}}} :path [{:value :a}] :defaults :settings-defaults}}
        originals (vec (concat (declarations "packages/core/refinements/fns.edn" #{:path-segment})
                               (declarations "packages/core/collections/fns.edn" #{:merge-in :_merge-in-fn :merge :update-in})
                               (declarations "packages/core/logic/fns.edn" #{:const})
                               [defaults merge-settings]))
        compile-owner (fn [{:keys [prepared]} owner roots impls]
                        (let [{:keys [package]} (certification/verify-plan prepared originals {} roots)]
                          (execution/compile-package package owner roots impls)))]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! originals)
      (let [{:keys [legacy canonical]} (runtimes originals root compile-owner)]
        (is (= {:a {:x 1 :y 2}} (legacy {}) (canonical {})))))))


(deftest an-inherited-refinement-keeps-the-exact-named-type
  (let [originals (into (declarations "packages/core/logic/fns.edn" #{:const})
                        (declarations "packages/core/refinements/fns.edn" #{:color :url :color-const}))
        root (ids/fn-id "core.refinements" :color-const)]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! originals)
      (let [prepared (parse/prepare-module originals {} {})
            planned (source/plan-module originals prepared)
            select-owner #(some (fn [entry] (when (= root (:identity entry)) entry)) (:definitions %))
            verified (select-owner (source/verify-module planned prepared))
            wrong-type (update planned :definitions
                               (partial mapv #(cond-> % (= root (:identity %))
                                                      (assoc-in [:proposed :configure [:value] :type] :core.refinements/url))))
            {:keys [legacy canonical]} (runtimes originals root)]
        (is (= :authored-source-equivalent (:verification verified)))
        (is (= {[:value] {:type :core.refinements/color}} (get-in verified [:proposed :configure])))
        (is (= :blocked (:status (select-owner (source/verify-module wrong-type prepared)))))
        (doseq [color ["#ABC" "#AbCdEf08"]]
          (is (= color (legacy {:value color}) (canonical {:value color}))))))))


(deftest a-renamed-inline-record-keeps-its-authored-field-type
  (let [originals (into (declarations "packages/core/collections/fns.edn" #{:get})
                        (declarations "packages/registry/marketplace/fns.edn" #{:_mkv-package-name}))
        owner (ids/fn-id "app.marketplace" :_mkv-package-name)
        record-id (ids/anonymous-fn-id (ids/shape-hash {:package-name :text}))]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! originals)
      (let [{:keys [legacy canonical analysis]} (runtimes originals owner)
            field (get-in analysis [:public-input :routes [:item :package-name]])]
        (is (= (ids/slot-id record-id :package-name) (:origin-field-id field)))
        (is (= :text (:completion-type field)))
        (doseq [item [{:package-name "demo"} {:package-name "" "extra" 17 1 :other}]]
          (is (= (:package-name item) (legacy {:item item}) (canonical {:item item}))))))))


(deftest a-native-get-projection-retains-the-authored-jsonb-domain
  (let [fields {:_ui-theme-create-owner :owner
                :_ui-theme-create-parent-raw :namespace-id}
        originals (into (declarations "packages/core/collections/fns.edn" #{:get})
                        (declarations "packages/app/ui-theme/fns.edn" (set (keys fields))))]
    (doseq [[name field] fields
            :let [{:keys [legacy canonical analysis]} (runtimes originals (ids/fn-id "app.ui-theme" name))]]
      (is (= :jsonb (get-in analysis [:public-input :routes [:input] :completion-type])))
      (doseq [args [{} {:input nil} {:input []} {:input (vector 17)}
                    {:input 42} {:input false} {:input "plain text"}
                    {:input {field false}} {:input {field "answer"}}]]
        (is (= (legacy args) (canonical args))))
      (is (= :execution-error/type-mismatch
             (try
               (canonical {:input #uuid "10000000-0000-0000-0000-000000000001"})
               (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))))


(deftest renamed-steps-treat-supplied-delays-as-values
  (let [source (conj (vec (declarations "packages/core/concurrency/fns.edn" #{:do}))
                     {:namespace "fixture" :name :ordered :parent :do :args {:steps {:as :items}}})
        prepare lazy-list/supplied-steps
        prepared (atom nil)
        invoke (with-redefs [lazy-list/supplied-steps
                             (fn [& args] (reset! prepared (apply prepare args)))]
                 (:canonical (runtimes source (ids/fn-id "fixture" :ordered))))
        value (delay (throw (ex-info "Unexpected execution" {})))]
    (is (nil? (invoke {:items []})))
    (is (= 3 (invoke {:items [1 2 3]})))
    (is (= :opaque-input-key-required (rejection-code #(invoke {:items [value]}))))
    (is (identical? value (@prepared {:steps [value]} {})))
    (is (not (realized? value)))))


(deftest sealed-steps-validate-a-supplied-record-result
  (let [source (conj (vec (declarations "packages/core/concurrency/fns.edn" #{:do}))
                     {:namespace "fixture" :name :respond :parent :do
                      :args {:steps {:append [{:as :response}] :closed true}}
                      :return-type {:status :int :body :any}})
        invoke (:canonical (runtimes source (ids/fn-id "fixture" :respond)))
        payload (lazy-seq (throw (ex-info "Unexpected traversal" {})))
        response {:status 200 :body "ok"}]
    (is (= response (invoke {:response response})))
    (is (= :opaque-input-key-required (rejection-code #(invoke {:response (assoc response :body payload)}))))
    (is (not (realized? payload)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match"
          (invoke {:response (assoc response :status "bad")})))))
