(ns ^:serial graphden.input.joint-writer-cells-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.bindings :as old-bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as old-surface]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.input-rows :as stored]))


(defn fixture
  ([] (fixture "joint.writers.fixture"))
  ([module] (fixture module {}))
  ([module options]
   (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
             registry/*per-org-rich-override* (atom {})]
     (let [calls (atom 0)
           value (atom "computed")
           consume-ref? (atom true)
           ordered [:a :b :c :d :e :f :g :h]
           declarations (mapv #(assoc % :namespace module)
                              (concat
                                [{:name :produce :args (if-let [type (:external-type options)] {:external {:type type :required false}} {}) :return-type :any}
                                 {:name :read :args {:value :any} :return-type :any}
                                 {:name :pass :args {:value :any} :return-type :any}
                                 {:name :quad :args (zipmap ordered (repeat :any)) :return-type [:list :any]}
                                 {:name :consumer :parent :read :args {:value {:as :state}}}]
                                (for [[name exposed-name] [[:nil-reader :nil-state] [:false-reader :false-state]
                                                           [:text-reader :text-state] [:ref-reader :ref-state]]]
                                  {:name name :parent :read :args {:value {:as exposed-name}}})
                                [{:name :root :parent :quad
                                  :args {:a :nil-reader :b :false-reader :c :text-reader :d :ref-reader
                                         :e :nil-reader :f :false-reader :g :text-reader :h :ref-reader
                                         :nil-state {:value nil} :false-state {:value false}
                                         :text-state {:value "literal"} :ref-state :produce}}]))
           impls-by-name {:produce (fn [args _] (swap! calls inc) (if (:external-type options) (runtime/resolve-arg args :external) @value))
                          :read (fn [args _] (runtime/resolve-arg args :value))
                          :pass (fn [args _] (runtime/resolve-arg args :value))
                          :quad (fn [args _] (mapv #(if (and (not @consume-ref?) (#{:d :h} %)) ::unused (runtime/resolve-arg args %)) ordered))}
           natives (into {} (keep (fn [{:keys [name] :as definition}]
                                    (when-let [impl (impls-by-name name)] [name (assoc definition :impl impl)]))) declarations)
           _ (doseq [[name definition] natives] (registry/record-rich-types! (ids/fn-id module name) name definition))
           prepared (parse/prepare-module declarations {} {})
           rows (parse/parse-prepared-module prepared)
           grouped (group-by :kind rows)
           source {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
                   :bindings (:binding grouped) :list-items (:binding-list-item grouped)}
           raw (lookups/build-lookups source)
           signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
           impls (into {} (map (fn [[name impl]] [(ids/fn-id module name) impl])) impls-by-name)
           root (ids/fn-id module :root)
           _ (eager/reset-compile-all-cache!)
           legacy (eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map natives)))
           result (cert/verify-plan prepared declarations {:definitions [] :legacy-graph raw} signatures)
           entry (first (filter #(= root (:identity %)) (get-in result [:plan :definitions])))]
       {:root root :calls calls :value value :consume-ref? consume-ref? :declarations declarations :prepared prepared :raw raw :signatures signatures
        :impls impls :result result :entry entry
        :legacy (fn [args] (executor/execute {:compiled-registry (atom legacy) :graph-cache (atom source)} root args))}))))


(defn programs
  [{:keys [root entry signatures impls result]}]
  (let [normal (execution/compile-package (:package result) root signatures impls)
        frozen (:context (snapshot/freeze-invocation (:package result) root signatures))
        records (concat (map #(assoc % :kind :fn) (vals (:fns frozen)))
                        (map #(assoc % :kind :slot) (vals (:fields frozen)))
                        (map #(assoc % :kind :fn-slot) (mapcat val (:members frozen)))
                        (map #(assoc % :kind :input-binding) (vals (:bindings frozen))))
        cold-context (stored/collect records root (constantly nil))
        trusted (update-vals signatures #(hash-map :signature % :impl (get impls (:fn-id %))))
        cold (compiled/compile-stored cold-context root trusted)
        original {:namespace (get-in entry [:source :namespace]) :fns [(dissoc (:source entry) :namespace :source-file)]}
        text (pr-str (assoc original :input-format 2 :fns [(dissoc (:proposed entry) :namespace :source-file)]))
        staged (execution/compile-staged-module (:package result) root signatures impls
                                                {:legacy-module original :bytes (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
                                                 :sha256 (ids/digest-hex "SHA-256" text)
                                                 :visible-fn-ids (set (keys (get-in result [:package :declarations])))})]
    {:all [normal cold staged] :frozen frozen}))


(deftest all-writers-transfer-together-with-the-original-shared-reader-and-cells
  (let [{:keys [root entry calls value signatures result legacy raw prepared] :as data} (fixture)]
    (is (= :authored-source-equivalent (:verification entry)) (pr-str (:blocked result)))
    (is (seq (get-in entry [:captured-inputs :joint-writers])))
    (is (= (into #{} (map #(get-in raw [:binding-by-fn-slot [root (:slot-id %)] :id]))
                 (old-bindings/collect-env-bindings root raw))
           (get-in entry [:captured-inputs :joint-writers :writer-binding-ids])))
    (is (= 4 (count (get-in entry [:captured-inputs :initializers]))))
    (is (= 8 (count (get-in entry [:captured-inputs :readers]))))
    (is (= 4 (count (set (map #(get-in % [:row :target-path]) (get-in entry [:captured-inputs :readers]))))))
    (when (= :authored-source-equivalent (:verification entry))
      (let [{:keys [all]} (programs data)]
        (let [complete (:context (snapshot/freeze-source-analysis (:package result) (mapv :fn-id (:fn-defs prepared)) signatures))]
          (doseq [[id row] (:slot-map raw)] (is (= row (get-in complete [:fields id])))))
        (is (= #{} (:accepted (old-surface/surface-names root raw))))
        (doseq [program all]
          (is (= :unknown-input-field
                 (try ((:invoke program) {:not-a-public-input :unused} {}) nil
                      (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))
        (doseq [computed [nil false "computed"]
                args [{}]]
          (reset! value computed)
          (let [expected [nil false "literal" computed nil false "literal" computed]]
            (reset! calls 0)
            (is (= expected (legacy args)))
            (is (= 1 @calls))
            (doseq [program all]
              (reset! calls 0)
              (is (= expected ((:invoke program) args {})))
              (is (= 1 @calls)))))))))


(deftest open-initializers-share-only-the-proved-public-input-and-retain-guards
  (let [{:keys [entry calls consume-ref? result legacy] :as data}
        (fixture "joint.writers.open" {:external-type [:union :null :text]})]
    (is (= :authored-source-equivalent (:verification entry)) (pr-str (:blocked result)))
    (is (seq (get-in entry [:captured-inputs :joint-writers])))
    (when (= :authored-source-equivalent (:verification entry))
      (let [{:keys [all]} (programs data)]
        (doseq [args [{} {:external nil} {:external "provided"}]
                :let [value (:external args) expected [nil false "literal" value nil false "literal" value]]]
          (reset! calls 0)
          (is (= expected (legacy args)))
          (is (= 1 @calls))
          (doseq [program all]
            (reset! calls 0)
            (is (= expected ((:invoke program) args {})))
            (is (= 1 @calls))))
        (doseq [program all]
          (is (= :execution-error/type-mismatch
                 (try ((:invoke program) {:external false} {}) nil
                      (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))
        (reset! consume-ref? false)
        (let [expected [nil false "literal" ::unused nil false "literal" ::unused]]
          (doseq [program all]
            (reset! calls 0)
            (is (= expected ((:invoke program) {:external false} {})))
            (is (zero? @calls))))))))


(deftest consistent-reader-and-literal-tampering-is-not-source-authority
  (let [{:keys [entry result calls]} (fixture "joint.writers.tampering")
        capture (:captured-inputs entry)
        readers (:readers capture)
        first-reader (first readers)
        other-reader (first (remove #(= (:source-names first-reader) (:source-names %)) readers))
        swapped (assoc first-reader :source-names (:source-names other-reader)
                       :row (assoc (:row first-reader) :projection-path (get-in other-reader [:row :projection-path])))
        proposal (fn [capture]
                   (source/captured-input-proposal (get-in capture [:baseline :proposed]) (:anchors capture) (:readers capture) (:public-cells capture)))
        candidates [(assoc capture :readers (assoc readers 0 swapped))
                    (update capture :readers pop)]
        prepared (get-in result [:package :prepared])
        verify (fn [candidate]
                 (first (:definitions (source/verify-module {:definitions [(assoc entry :captured-inputs candidate :proposed (proposal candidate))]} prepared))))]
    (is (seq (:joint-writers capture)))
    (is (some? other-reader))
    (doseq [changed candidates]
      (let [checked (verify changed)]
        (is (not= :authored-source-equivalent (:verification checked)))
        (is (= :captured-input-source-mismatch (get-in checked [:blockers 0 :code])))))
    (let [field (:field (first (filter #(= [:value nil] (:expression %)) (:anchors capture))))
          change-anchor (fn [anchor] (if (= field (:field anchor)) (assoc anchor :type :bool :expression [:value false] :authored {:value false}) anchor))
          change-initializer (fn [initializer] (if (= field (:field initializer)) (-> initializer (assoc :type :bool) (assoc-in [:row :value] false)) initializer))
          changed (-> capture
                      (update :anchors #(mapv change-anchor %))
                      (update :initializers #(mapv change-initializer %)))
          changed (assoc changed :initializer (first (:initializers changed)))
          checked (verify changed)]
      (is (not= :authored-source-equivalent (:verification checked)))
      (is (= :captured-input-source-mismatch (get-in checked [:blockers 0 :code]))))
    (is (zero? @calls))))
