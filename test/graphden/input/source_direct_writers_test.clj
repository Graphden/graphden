(ns ^:serial graphden.input.source-direct-writers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.analysis :as analysis]
    [graphden.input.joint-writer-cells-test :as fixtures]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-direct-writers :as direct]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.input.variables :as variables]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- input-data
  [source]
  (let [prepared (parse/prepare-module source {} {})
        records (parse/parse-prepared-module prepared)
        rows (group-by :kind records)]
    {:prepared prepared :records records
     :graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                    :bindings (:binding rows) :list-items (:binding-list-item rows)})}))


(defn- prepare
  [module forms implementations]
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [id #(ids/fn-id module %)
          root (id :root)
          source (mapv #(assoc % :namespace module) forms)
          {:keys [graph prepared records]} (input-data source)
          natives (into {} (for [{:keys [name] :as d} source :let [f (implementations name)] :when f]
                             [name (assoc d :impl f)]))
          _ (doseq [[name d] natives] (registry/record-rich-types! (id name) name d))
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) records)
          impls (into {} (map (fn [[k v]] [(id k) v])) implementations)
          result (cert/verify-plan prepared source {:definitions [] :legacy-graph graph} signatures)
          entry (first (filter #(= root (:identity %)) (get-in result [:plan :definitions])))
          compile-old (bound-fn []
                        (eager/reset-compile-all-cache!)
                        (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives))))
          old (delay (compile-old))]
      {:root root :impls impls :result result :entry entry :signatures signatures :records records
       :original (fn [] (executor/execute {:compiled-registry (atom @old) :graph-cache (atom {})} root {}))})))


(defn- error-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (ex-data error))))


(defn- compile-error
  [{:keys [result root signatures impls]}]
  (select-keys (error-data #(execution/compile-package (:package result) root signatures impls)) [:type :reason]))


(defn- staged-error
  [{:keys [result root entry]} change]
  (let [pkg (update-in (:package result) [:closure-baselines root] change)
        original {:namespace (get-in entry [:source :namespace]) :fns [(dissoc (:source entry) :namespace)]}
        staged (assoc original :input-format 2 :fns [(dissoc (:proposed entry) :namespace)])]
    (:code (error-data #(snapshot/with-staged-module pkg original staged)))))


(deftest all-direct-writers-migrate-without-a-callable-owner-skeleton
  (let [module "test.direct.writers"
        root (ids/fn-id module :root)
        calls (atom [])
        use-right? (atom true)
        impls {:join (fn [args _]
                       (let [left (runtime/resolve-arg args :left)]
                         (runtime/resolve-arg args :left)
                         (when @use-right? (runtime/resolve-arg args :right))
                         left))
               :int-value (fn [args _] (swap! calls conj :left) (runtime/resolve-arg args :left))
               :text-value (fn [args _] (swap! calls conj :right) (runtime/resolve-arg args :right))}
        source [{:name :join :args {:left {:type 'a} :right :any} :return-type 'a}
                {:name :int-value :args {:left :int} :return-type :int}
                {:name :text-value :args {:right :text} :return-type :text}
                {:name :number :parent :int-value :args {:left {:value 3}}}
                {:name :textual :parent :text-value :args {:right {:value "s"}}}
                {:name :root :parent :join :return-type :int :args {:left :number :right :textual}}]
        omitted (prepare module (update source 5 dissoc :args) impls)
        analyze analysis/analyze-effective-input
        {:keys [entry records original] :as data}
        (with-redefs [analysis/analyze-effective-input
                      (fn [context owner options]
                        (when (and (:infer-signature options) (= owner root)
                                   (not-any? #(= root (:fn-id %)) (vals (:bindings context))))
                          (throw (ex-info "Inferred the absent initializer's owner return" {:type :test/unbound-owner})))
                        (analyze context owner options))]
          (prepare module source impls))
        roots (into {} (for [r records :when (and (= :binding (:kind r)) (= root (:fn-id r)))] [(:id r) (:slot-id r)]))
        proofs (cons (:legacy-leaf entry) (get-in entry [:legacy-leaf :other-initializers]))]
    (is (= {:type :types/check-failed :reason :return-type-mismatch} (compile-error omitted)))
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= 2 (count roots)))
    (is (= (set (keys roots)) (get-in entry [:captured-inputs :joint-writers :writer-binding-ids])))
    (is (= #{:left :right} (set (map (comp first :public-path) (get-in entry [:captured-inputs :readers])))))
    (is (= roots (into {} (map (fn [{:keys [row slot-id]}] [(:id row) slot-id])) proofs)))
    (when (= :authored-source-equivalent (:verification entry))
      (let [{:keys [all]} (fixtures/programs data)]
        (doseq [[right? trace] [[true [:left :right]] [false [:left]]]
                invoke (cons original (map #(fn [] ((:invoke %) {} {})) all))]
          (reset! use-right? right?)
          (reset! calls [])
          (is (= 3 (invoke)))
          (is (= trace @calls))))
      (is (= :unverified-staged-declaration (staged-error data #(assoc-in % [:captured-inputs :initializer :slot-id] (random-uuid)))))
      (is (= :unverified-staged-declaration (staged-error data #(update-in % [:legacy :records] pop)))))))


(deftest nested-consumers-share-the-original-cell-through-independent-type-inference
  (let [module "test.direct.nested"
        calls (atom 0)
        impls {:join (fn [args _]
                       (let [left (runtime/resolve-arg args :left)]
                         (runtime/resolve-arg args :right)
                         left))
               :pass (fn [args _] (runtime/resolve-arg args :value))
               :producer (fn [_ _] (swap! calls inc) "result")}
        source [{:name :join :args {:left {:type 'a} :right :any} :return-type 'a}
                {:name :pass :args {:value {:type 't}} :return-type 't}
                {:name :producer :return-type :text}
                {:name :reader :parent :pass :args {:value {:as :state}}}
                {:name :root :parent :join :return-type :text :args {:left :reader :right :reader :state :producer}}]
        omitted (prepare module (update-in source [4 :args] dissoc :state) impls)
        wrong (prepare module (assoc-in source [4 :return-type] :bool) impls)
        {:keys [entry original] :as data} (prepare module source impls)]
    (is (= {:type :types/check-failed :reason :return-type-mismatch} (compile-error omitted)))
    (is (not= :authored-source-equivalent (get-in wrong [:entry :verification])))
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= 1 (count (get-in entry [:captured-inputs :initializers]))))
    (is (= #{[:left :state] [:right :state]} (set (map :public-path (get-in entry [:captured-inputs :readers])))))
    (when (= :authored-source-equivalent (:verification entry))
      (doseq [invoke (cons original (map #(fn [] ((:invoke %) {} {})) (:all (fixtures/programs data))))]
        (reset! calls 0)
        (is (= "result" (invoke)))
        (is (= 1 @calls))))))


(deftest provisional-read-needs-the-same-typed-edge-and-a-closed-static-proof
  (let [owner (random-uuid) field (random-uuid) id (random-uuid)
        scope [owner []] path [field] address [scope path] target (random-uuid)
        variable (variables/type-in-scope scope 't)
        contracts {:frames {[] owner [id] target}
                   :contracts {owner {:argument-paths {:x path} :root-entry {:args {:x 't}}}}
                   :donor-signatures {target {:return :text}}}
        check {:id [address :value-type :field-read] :scope scope :path path :address address
               :trigger :field-read :kind :value-type :expected-type variable}
        binding {:binding-id id :origin-fn-id owner :dispatch-type variable :expected-type variable
                 :expression {:kind :ref :fn-id target} :reference {:mode :value :actual-type variable}}
        before {:scopes {[] {:fn-id owner :bindings {address binding}} [id] {:fn-id target}}}
        final (-> before (assoc :substitution {variable :text})
                  (assoc-in [:scopes [] :bindings address :expected-type] :text)
                  (assoc-in [:scopes [] :bindings address :reference :actual-type] :text)
                  (assoc-in [:scopes [] :proofs address :status] :checked))]
    (is (direct/checked-provisional-read? contracts before final check))
    (is (not (direct/checked-provisional-read? (assoc-in contracts [:donor-signatures target :return] :int) before final check)))
    (is (not (direct/checked-provisional-read? (assoc-in contracts [:contracts owner :root-entry :args :x] :any) before final check)))
    (doseq [changed [(assoc check :expected-type :int) (assoc check :additional-types [:int])
                     (assoc check :trigger :container-materialization)]]
      (is (not (direct/checked-provisional-read? contracts before final changed))))
    (doseq [changed [(assoc-in final [:scopes [] :proofs address :status] :deferred)
                     (assoc-in final [:scopes [] :bindings address :binding-id] (random-uuid))
                     (assoc-in final [:scopes [] :bindings address :reference :actual-type] :any)
                     (assoc-in final [:scopes [] :bindings address :reference :actual-type] :int)]]
      (is (not (direct/checked-provisional-read? contracts before changed check))))))
