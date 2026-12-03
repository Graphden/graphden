(ns ^:serial graphden.input.source-callback-correspondence-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.analysis :as analysis]
    [graphden.input.compile :as input]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.input-rows :as stored-rows]))


(defn fixture
  ([] (fixture false))
  ([input?]
   (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
     (let [module "callback-correspondence"
           uuid (partial ids/fn-id module)
           calls (atom 0)
           value [{:label "keep" :unused "a"} {:label "drop" :unused "b"} {:label "keep" :unused "c"}]
           data (atom value)
           forms (vec (concat (fixtures/declarations "packages/core/hof/fns.edn" #{:filter})
                              (map #(assoc % :namespace module)
                                   [{:name :rows :args {} :return-type [:list {:label :text :unused :text}]}
                                    {:name :mark
                                     :args (cond (= :optional input?) {:selected {:type [:union :null :text] :required false}}
                                                 (and input? (not= :local input?)) {:selected :text}
                                                 :else {})
                                     :return-type :text}
                                    {:name :predicate :args {:row {:type {:label :text :unused :text}} :mark :text} :return-type :bool}
                                    {:name :callback :parent :predicate :lambda-params [:row]
                                     :args (when (= :local input?) {:mark :mark})}
                                    {:name :root :parent :filter
                                     :args (cond-> {:pred :callback :coll :rows}
                                             (not= :local input?) (assoc :mark :mark))}])))
           custom {:rows (fn [_ _] @data)
                   :mark (fn [args _]
                           (swap! calls inc) (if (and input? (not= :local input?))
                                               (let [selected (runtime/resolve-arg args :selected)]
                                                 (if (= :optional input?) (or selected "keep") selected))
                                               "keep"))
                   :predicate (fn [args _] (= (:label (runtime/resolve-arg args :row)) (runtime/resolve-arg args :mark)))}
           natives (into {:filter (:filter @fixtures/web-base-definitions)}
                         (for [{:keys [name] :as form} forms :when (custom name)] [name (assoc form :impl (custom name))]))
           _ (doseq [[name {module-ns :namespace :as form}] natives]
               (registry/record-rich-types! (ids/fn-id module-ns name) name form))
           prepared (parse/prepare-module forms {} {})
           rows (parse/parse-prepared-module prepared)
           by-kind (group-by :kind rows)
           raw (lookups/build-lookups {:fns (:fn by-kind) :slots (:slot by-kind) :fn-slots (:fn-slot by-kind)
                                       :bindings (:binding by-kind) :list-items (:binding-list-item by-kind)})
           raw (assoc raw ::writers/incoming (delay (writers/incoming-uses raw)))
           signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
           impls (into {} (map (fn [[name {module-ns :namespace :keys [impl]}]] [(ids/fn-id module-ns name) impl])) natives)
           result (cert/verify-plan prepared forms {:definitions [] :legacy-graph raw} signatures)
           root (uuid :root)
           entry (first (filter #(= root (:identity %)) (get-in result [:plan :definitions])))
           _ (is (= :authored-source-equivalent (:verification entry)))
           program (execution/compile-package (:package result) root signatures impls)
           frozen (:context (snapshot/freeze-invocation (:package result) root signatures))
           records (vec (concat (map #(assoc % :kind :fn) (vals (:fns frozen)))
                                (map #(assoc % :kind :slot) (vals (:fields frozen)))
                                (map #(assoc % :kind :fn-slot) (mapcat val (:members frozen)))
                                (map #(assoc % :kind :input-binding) (vals (:bindings frozen)))))
           cold (stored-rows/collect records root (constantly nil))
           trusted (update-vals signatures (fn [signature] {:signature signature :impl (get impls (:fn-id signature))}))
           stored (input/compile-stored cold root trusted)]
       {:source program :cold stored :context cold :frozen frozen :owner root :calls calls :value value :data data
        :trusted trusted :records records}))))


(deftest original-unary-record-readers-retain-a-shared-captured-writer
  (let [{:keys [source cold context calls value]} (fixture)]
    (is (nil? (:source-scoped-references context)))
    (doseq [[kind api] [[:source source] [:cold cold]]]
      (reset! calls 0)
      (is (= [(first value) (last value)] (vec ((:invoke api) {} {}))))
      (is (= 1 @calls) (str kind)))))


(defn- failure
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest lexical-initializers-retain-caller-inputs-and-laziness
  (let [{:keys [source cold calls value data]} (fixture true)]
    (doseq [api [source cold]]
      (reset! calls 0)
      (is (= [(second value)] (vec ((:invoke api) {:pred {:mark {:selected "drop"}}} {}))))
      (is (= 1 @calls))
      (is (some? (failure #(vec ((:invoke api) {} {})))))
      (reset! data [])
      (reset! calls 0)
      (is (= [] (vec ((:invoke api) {:pred {:mark {:selected "drop"}}} {}))))
      (is (zero? @calls))
      (reset! data value)))
  (let [{:keys [source cold calls value]} (fixture :optional)]
    (doseq [api [source cold]
            supplied [{:pred {:mark {}}} {:pred {:mark {:selected nil}}}]]
      (reset! calls 0)
      (is (= [(first value) (last value)] (vec ((:invoke api) supplied {}))))
      (is (= 1 @calls)))
    (doseq [api [source cold]]
      (is (some? (failure #(vec ((:invoke api) {:pred {:mark {:selected false}}} {}))))))))


(deftest callback-owned-local-initializers-keep-their-invocation-cells
  (let [{:keys [source cold calls value]} (fixture :local)]
    (doseq [api [source cold]]
      (reset! calls 0)
      (is (= [(first value) (last value)] (vec ((:invoke api) {} {}))))
      (is (= 3 @calls)))))


(deftest lexical-ownership-requires-the-exact-visible-stored-row
  (let [{:keys [context owner]} (fixture)
        row (some #(when (and (= owner (:fn-id %)) (seq (:scope-path %)) (= "ref" (:expression-kind %))) %)
                  (vals (:bindings context)))
        scope [owner (:scope-path row)]
        binding (assoc row :origin-fn-id owner :origin-use-path [])
        prove (fn [ctx use-scope entry] (#'analysis/lexical-value-owner ctx use-scope entry))]
    (is (some? row))
    (is (= [owner []] (prove context scope binding)))
    (doseq [changed [(assoc binding :id (random-uuid))
                     (assoc binding :origin-fn-id (random-uuid))
                     (assoc binding :origin-use-path [(random-uuid)])
                     (assoc binding :target-path [(random-uuid)])
                     (assoc binding :ref-fn-id (random-uuid))]]
      (is (nil? (prove context scope changed))))
    (is (nil? (prove context [owner [(random-uuid)]] binding)))
    (is (nil? (prove (update context :fns dissoc owner) scope binding)))
    (is (nil? (prove (assoc-in context [:fns owner :input-type-fn-id] (random-uuid)) scope binding)))
    (is (nil? (prove (update context :fns dissoc (:ref-fn-id row)) scope binding)))
    (is (nil? (prove (update context :bindings dissoc (first (:scope-path row))) scope binding)))
    (is (nil? (prove (assoc context :bindings {}) scope binding)))))
