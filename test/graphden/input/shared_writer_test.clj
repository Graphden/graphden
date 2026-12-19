(ns ^:serial graphden.input.shared-writer-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.legacy-use :as local]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.native-packages :as native-packages]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(defn- select-owner-proof
  "Exercise the alternative source proof directly, even where an earlier
   complete plan already succeeds. Parsing, checking and compilation are real."
  [package root selected roots]
  (let [ordinary @#'snapshot/migrate-scoped-binding]
    (with-redefs-fn {#'snapshot/migrate-scoped-binding
                     (fn [package owner roots]
                       (if (= selected owner)
                         (let [scoped (@#'snapshot/scoped-analysis package owner roots (@#'snapshot/plan-entry package owner))]
                           (or (@#'snapshot/migrate-owner-value package owner roots scoped)
                               (throw (ex-info "Missing owner writer proof" {:fn-id owner}))))
                         (ordinary package owner roots)))}
      #(snapshot/with-certified-owner package root roots))))


(defn- runtimes
  [producer-type owner-value?]
  (let [shared-seed? (= :shared-seed owner-value?)
        open? (or (= :open owner-value?) shared-seed?)
        ns-id (if owner-value? "owner-value-fixture" "shared-writer-fixture")
        calls (atom 0)
        value (atom "computed")
        source (mapv #(assoc % :namespace ns-id)
                     [{:name :producer :args (if open? {:seed :any} {}) :return-type producer-type}
                      {:name :any-reader :args {:value :any} :return-type :any}
                      {:name :text-reader :args {:value :text} :return-type :text}
                      {:name :select :args (cond-> {:left :any :right :any :mode :keyword} shared-seed? (assoc :other :any))
                       :return-type :any}
                      {:name :example :parent :select
                       :args (cond-> {:value :producer :left :any-reader :right :text-reader}
                               shared-seed? (assoc :other :producer))}])
        native {:producer (fn [args _] (swap! calls inc) (if open? (runtime/resolve-arg args :seed) @value))
                :any-reader (fn [args _] (runtime/resolve-arg args :value))
                :text-reader (fn [args _] (runtime/resolve-arg args :value))
                :select (fn [args _]
                          (case (runtime/resolve-arg args :mode)
                            :skip :skipped
                            :left (runtime/resolve-arg args :left)
                            :right (runtime/resolve-arg args :right)
                            :both [(runtime/resolve-arg args :left) (runtime/resolve-arg args :right)]))}
        root (ids/fn-id ns-id :example)
        prepared (parse/prepare-module source {} {})
        rows (group-by :kind (parse/parse-prepared-module prepared))
        graph {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
               :bindings (:binding rows) :list-items (:binding-list-item rows)}
        _ (doseq [{:keys [name] :as declaration} source :when (contains? native name)]
            (registry/record-rich-types! (ids/fn-id ns-id name) name
                                         (assoc declaration :impl (get native name))))
        roots (:by-id @registry/*rich-types-override*)
        implementations (into {} (map (fn [[name impl]] [(ids/fn-id ns-id name) impl])) native)
        legacy-graph (lookups/build-lookups graph)
        legacy-graph (assoc legacy-graph ::writers/incoming (delay (writers/incoming-uses legacy-graph)))
        index (assoc (snapshot/package-index prepared source) :legacy-graph legacy-graph)
        package (if owner-value? (select-owner-proof index root root roots) (snapshot/with-certified-owner index root roots))
        canonical (execution/compile-package package root roots implementations)
        frozen (snapshot/freeze-invocation package root roots)
        trusted (into {} (map (fn [[id impl]] [id {:signature (get roots id) :impl impl}])) implementations)
        stored (input/compile-stored (context/build-context (select-keys (:context frozen) [:fns :fields :members :bindings])) root trusted)
        base-defs (into {} (keep (fn [{:keys [name] :as declaration}]
                                   (when (contains? native name) [name (assoc declaration :impl (get native name))]))) source)
        legacy (eager/compile-all (assoc legacy-graph :base-fns (registry/compute-base-fns-map base-defs)))
        invoke (fn [compiled args]
                 (executor/execute {:compiled-registry (atom compiled) :graph-cache (atom graph) :base-fns {}}
                                   root args))]
    {:calls calls :value value :analysis (:analysis canonical) :proposed (get-in package [:closure-baselines root :proposed])
     :legacy #(invoke legacy %) :source #(invoke {root (:invoke canonical)} %)
     :stored #(invoke {root (:invoke stored)} %)}))


(deftest a-closed-writer-shares-one-lazy-cell-across-different-reader-domains
  (let [{:keys [legacy source stored analysis calls]} (runtimes :text false)
        owner (ids/fn-id "shared-writer-fixture" :example)
        producer (ids/fn-id "shared-writer-fixture" :producer)
        physical (ids/slot-id (ids/fn-id "shared-writer-fixture" :any-reader) :value)
        original (ids/binding-id owner physical)
        value-edges (filter #(= producer (:target-fn-id %)) (:dependencies analysis))]
    (is (zero? @calls))
    (is (= #{[:mode]} (into #{} (keep (fn [[path route]] (when (= :input-field (:kind route)) path)))
                            (get-in analysis [:public-input :routes]))))
    (is (= (ids/slot-id (ids/fn-id "shared-writer-fixture" :select) :mode)
           (get-in analysis [:public-input :routes [:mode] :origin-field-id])))
    (is (= [original] (mapv :binding-id value-edges)))
    (doseq [invoke [legacy source stored]
            [mode expected expected-calls] [[:skip :skipped 0] [:left "computed" 1] [:right "computed" 1]
                                            [:both ["computed" "computed"] 1] [:skip :skipped 0]]]
      (reset! calls 0)
      (is (= expected (invoke {:mode mode})))
      (is (= expected-calls @calls)))))


(deftest an-any-producer-keeps-the-concrete-consumers-validator-at-its-read
  (let [{:keys [legacy source stored calls value]} (runtimes :any false)]
    (doseq [candidate [nil false 42 "valid"]]
      (reset! value candidate)
      (doseq [invoke [legacy source stored]]
        (reset! calls 0)
        (is (= candidate (invoke {:mode :left})))
        (is (= 1 @calls))
        (reset! calls 0)
        (is (= :skipped (invoke {:mode :skip})))
        (is (zero? @calls)))
      (doseq [invoke [source stored]]
        (reset! calls 0)
        (if (string? candidate)
          (is (= candidate (invoke {:mode :right})))
          (is (thrown? clojure.lang.ExceptionInfo (invoke {:mode :right}))))
        (is (= 1 @calls))))))


(deftest an-existing-reader-plan-keeps-the-map-guard-before-the-map-read
  (let [base-names #{:and :is-a? :some? :const :assert-eq :get}
        native (select-keys (:base-fn-defs (native-packages/load-native ["core"])) base-names)
        writer-value (atom "const")
        observed (atom [])
        native (-> native
                   (update-in [:const :impl]
                              (fn [original]
                                (fn [args ctx]
                                  (let [v (original args ctx)]
                                    (if (= "const" v)
                                      (do (swap! observed conj :writer) @writer-value)
                                      v)))))
                   (update-in [:get :impl]
                              (fn [original]
                                (fn [args ctx]
                                  (swap! observed conj [:get (runtime/resolve-arg args :coll)])
                                  (original args ctx)))))
        forms (vec (concat
                     (fixtures/declarations "packages/core/logic/fns.edn" base-names)
                     (fixtures/declarations "packages/core/collections/fns.edn" #{:get})
                     (fixtures/declarations "packages/app-base/common/fns.edn" #{:named-fn-def?})
                     (fixtures/declarations "packages/app-base/tests/fns.edn" #{:named-fn-def-rejects-non-map})))
        prepared (parse/prepare-module forms {} {})
        rows (group-by :kind (parse/parse-prepared-module prepared))
        graph {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
               :bindings (:binding rows) :list-items (:binding-list-item rows)}
        raw (lookups/build-lookups graph)
        raw (assoc raw ::writers/incoming (delay (writers/incoming-uses raw)))
        owner (ids/fn-id "app.common.tests" :named-fn-def-rejects-non-map)
        _ (doseq [[name {ns-id :namespace :as base}] native]
            (registry/record-rich-types! (ids/fn-id ns-id name) name base))
        roots (:by-id @registry/*rich-types-override*)
        impls (into {} (map (fn [[name {ns-id :namespace :keys [impl]}]] [(ids/fn-id ns-id name) impl])) native)
        index (assoc (snapshot/package-index prepared forms) :legacy-graph raw)
        child #uuid "213c3856-288c-5b0d-9f13-aa2a41ad63fc"
        strict (snapshot/with-certified-owner index owner roots)
        package (select-owner-proof index owner child roots)
        compiled (execution/compile-package package owner roots impls)
        original (eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map native)))
        direct (execution/compile-package package child roots impls)
        previous (execution/compile-package strict child roots impls)
        reader [:values :item-1 :value :item]
        surface #(get-in % [:analysis :public-input :routes reader])
        proposed (get-in package [:closure-baselines child :proposed])
        run (fn [program root args]
              (reset! observed [])
              (let [out (try [:value (executor/execute {:compiled-registry (atom program) :graph-cache (atom graph)} root args)]
                             (catch clojure.lang.ExceptionInfo error [:error (:type (ex-data error))]))]
                [out @observed]))]
    (is (= :authored-source-equivalent (get-in package [:closure-baselines owner :verification])))
    (is (= (run original owner {}) (run {owner (:invoke compiled)} owner {})))
    (is (= {:type :any :required true} (get-in proposed [:input :item])))
    (is (= [:project [:item]] (get-in proposed [:bind [:values :item-0 :item]])))
    (is (= {:default [:project [:item]]} (get-in proposed [:configure reader])))
    (is (= #uuid "1a0b2ca1-df2c-56ce-8c4c-929acac07630" (get-in package [:closure-baselines child :legacy-leaf :row :id])))
    (is (= (surface previous) (surface direct)))
    (doseq [value ["const" nil false {:name "raw"}]
            override [::absent nil false {} {:name "override"}]]
      (reset! writer-value value)
      (let [old (run original child (if (= ::absent override) {} {:item override}))
            args (if (= ::absent override) {} (assoc-in {} reader override))
            current (run {child (:invoke direct)} child args)]
        (is (= (run {child (:invoke previous)} child args) current))
        (if (and (map? value) (false? override))
          (do (is (= [[:value false] [:writer [:get false]]] old))
              (is (= [[:error :execution-error/type-mismatch] [:writer]] current)))
          (is (= old current)))))))


(deftest an-owner-field-initializes-once-and-preserves-each-reader-type
  (let [{:keys [legacy source stored calls value proposed]} (runtimes :any true)]
    (is (= {:type :any :required true} (get-in proposed [:input :value])))
    (doseq [raw [nil false "valid"]
            run [legacy source stored]]
      (reset! value raw)
      (reset! calls 0)
      (is (= :skipped (run {:mode :skip})))
      (is (zero? @calls))
      (is (= raw (run {:mode :left})))
      (is (= 1 @calls)))
    (doseq [run [source stored]]
      (reset! calls 0)
      (reset! value "valid")
      (is (= ["valid" "valid"] (run {:mode :both})))
      (is (= 1 @calls))
      (reset! value false)
      (is (thrown? clojure.lang.ExceptionInfo (run {:mode :right}))))))


(deftest an-alternative-proof-preserves-unexpected-errors
  (let [previous (ex-info "Existing proof" {:type :input/source-scope :code :scope-replay-mismatch})
        run (fn [alternative]
              (with-redefs-fn {#'snapshot/plan-entry (constantly {})
                               #'snapshot/scoped-analysis (constantly {})
                               #'snapshot/migrate-existing-readers (fn [& _] (throw previous))
                               #'snapshot/migrate-owner-value (fn [& _] (throw alternative))}
                #(try (@#'snapshot/migrate-scoped-binding {} (random-uuid) {})
                      (catch clojure.lang.ExceptionInfo error error))))]
    (is (identical? previous (run (ex-info "Candidate lacked a proof" {:type :input/source-scope :code :capture-replay-mismatch}))))
    (doseq [data [{:type :input/source-scope :code :stale-input-surface}
                  {:type :implementation/failed :code :capture-replay-mismatch}]]
      (let [unexpected (ex-info "Unexpected failure" data)]
        (is (identical? unexpected (run unexpected)))))))


(deftest an-open-owner-initializer-preserves-the-producers-public-read
  (let [{:keys [analysis legacy source stored calls proposed]} (runtimes :any :open)
        routes (get-in analysis [:public-input :routes])
        id (ids/fn-id "owner-value-fixture" :producer)]
    (is (= {:type :any :required true} (get-in proposed [:input :value])))
    (is (= #{[:mode] [:value :seed] [:right :value]} (into #{} (keep (fn [[path r]] (when (= :input-field (:kind r)) path))) routes)))
    (is (= (ids/slot-id id :seed) (get-in routes [[:value :seed] :origin-field-id])))
    (doseq [[mode seed expected call-count] [[:skip false :skipped 0] [:left nil nil 1] [:left false false 1]
                                             [:both "value" ["value" "value"] 1]]]
      (reset! calls 0)
      (is (= expected (legacy {:mode mode :seed seed})))
      (is (= call-count @calls))
      (doseq [invoke [source stored]]
        (reset! calls 0)
        (is (= expected (invoke {:mode mode :value {:seed seed}})))
        (is (= call-count @calls))))
    (let [args {:mode :right :value "override" :seed false}]
      (reset! calls 0)
      (is (= "override" (legacy args)))
      (is (zero? @calls))
      (doseq [invoke [source stored]]
        (reset! calls 0)
        (is (= "override" (invoke {:mode :right :right {:value "override"} :value {:seed false}})))
        (is (zero? @calls))))
    (doseq [invoke [source stored]]
      (reset! calls 0)
      (is (thrown? clojure.lang.ExceptionInfo (invoke {:mode :right :value {:seed false}})))
      (is (= 1 @calls)))))


(deftest a-separate-local-reader-retains-the-writer-id-and-the-other-operand
  (let [base-names #{:re-find? :str-lower}
        base (select-keys (:base-fn-defs (native-packages/load-native ["core"])) base-names)
        forms (vec (concat (fixtures/declarations "packages/core/strings/fns.edn" base-names)
                           [{:namespace "local-writer" :name :subject :parent :str-lower :args {:string "ALPHA"}}
                            {:namespace "local-writer" :name :needle :parent :str-lower :args {:string "PHA"}}
                            {:namespace "local-writer" :name :example :parent :re-find?
                             :args {:string :subject :pattern :needle}}]))
        prepared (parse/prepare-module forms {} {})
        records (group-by :kind (parse/parse-prepared-module prepared))
        graph {:fns (:fn records) :slots (:slot records) :fn-slots (:fn-slot records)
               :bindings (:binding records) :list-items (:binding-list-item records)}
        raw (lookups/build-lookups graph)
        owner (ids/fn-id "local-writer" :example)
        source (ids/fn-id "local-writer" :subject)
        native (ids/fn-id "core.strings" :re-find?)
        old-slot (ids/slot-id (ids/fn-id "core.strings" :str-lower) :string)
        old-id (ids/binding-id owner old-slot)
        actual-slot (ids/slot-id native :string)
        _ (doseq [[name {ns-id :namespace :as declaration}] base]
            (registry/record-rich-types! (ids/fn-id ns-id name) name declaration))
        roots (:by-id @registry/*rich-types-override*)
        impls (into {} (map (fn [[name declaration]] [(ids/fn-id (:namespace declaration) name) (:impl declaration)])) base)
        selected (local/select-binding raw owner)
        pkg (snapshot/with-certified-owner (assoc (snapshot/package-index prepared forms) :legacy-graph raw) owner roots)
        proof (get-in pkg [:closure-baselines owner])
        original ((eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map base))) owner)
        canonical (:invoke (execution/compile-package pkg owner roots impls))
        frozen (select-keys (:context (snapshot/freeze-invocation pkg owner roots)) [:fns :fields :members :bindings])
        trusted (into {} (map (fn [[id impl]] [id {:signature (get roots id) :impl impl}])) impls)
        stored (:invoke (input/compile-stored (context/build-context frozen) owner trusted))]
    (is (:independent-operands? selected))
    (is (= old-slot (:stored-slot selected)))
    (is (= [old-id [actual-slot] source] ((juxt :id :target-path :ref-fn-id) (:binding selected))))
    (is (= :authored-source-equivalent (:verification proof)))
    (is (= old-id (get-in proof [:legacy-leaf :row :id])))
    (is (= true (original {} {}) (canonical {} {}) (stored {} {})))
    (let [open (update graph :bindings #(remove (fn [r]
                                                  (= [(ids/fn-id "local-writer" :needle) old-slot]
                                                     ((juxt :fn-id :slot-id) r))) %))]
      (is (nil? (local/select-binding (lookups/build-lookups open) owner))))
    (is (nil? (local/select-binding (assoc-in raw [:children-by-fn owner] #{(random-uuid)}) owner)))))


(deftest the-owner-reuses-an-existing-physical-public-input-through-one-anchor
  (let [{:keys [legacy source stored calls proposed]} (runtimes :any :shared-seed)]
    (is (= {:type :any :required false :default nil} (get-in proposed [:input :seed])))
    (doseq [invoke [legacy source stored]]
      (reset! calls 0)
      (is (= :skipped (invoke {:mode :skip})))
      (is (zero? @calls))
      (doseq [value [nil false "value"]]
        (reset! calls 0)
        (is (= value (invoke {:mode :left :seed value})))
        (is (= 1 @calls))))))
