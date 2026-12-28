(ns ^:serial graphden.input.optional-get-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as compiled]
    [graphden.input.optional-get :as optional-get]
    [graphden.input.rows :as rows]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.input-rows :as stored-rows]
    [graphden.test-infra.native-packages :as fixtures]
    [graphden.types.core :as types]))


(def ^:private core (delay (:base-fn-defs (fixtures/load-native ["core"]))))


(defn- base-source
  []
  (let [module (fixtures/module-source "core" "collections")
        declaration (first (filter #(= :get (:name %)) (:fns module)))]
    {:module (assoc (select-keys module [:namespace :input-format]) :fns [declaration])
     :input (-> (update-vals (:input declaration) #(merge {:required true} %))
                (assoc-in [:coll :type] '[:union :null [:list :any] [:map a :any] [:set :any]]))}))


(defn- forward-seed
  [data owner type]
  (let [seed (ids/slot-id owner :seed)
        raw (ids/slot-id owner :raw)]
    (conj (stored-rows/add-field data owner :seed type false)
          (rows/normalize {:kind :input-binding :id (ids/binding-id owner raw)
                           :fn-id owner :scope-path [] :target-path [raw]
                           :expression-kind "projection" :value-present false
                           :projection-scope-path [] :projection-path [seed]}))))


(defn- fixture
  ([] (fixture [:list :text] false))
  ([type forwarded?]
   (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
             types/*type-aliases-override* (atom {})]
     (let [n "optional-get-probe"
           carrier (if forwarded? :any type)
           get-id (ids/fn-id "core.collections" :get)
           native (:get @core)
           _ (registry/record-rich-types! get-id :get native)
           {:keys [module input]} (base-source)
           originals (stored-rows/parse-module module)
           signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) originals)
           root (ids/fn-id n :reader)
           input (assoc input :raw {:type carrier :description nil :required false})
           source {:input-format 2 :namespace n
                   :fns [{:name :reader :parent :get :input input
                          :configure (if (= carrier :any) {} {[:default] {:type carrier}})
                          :bind {:coll [:value {}] :key [:value nil] :default [:project [:raw]]}}]}
           reader (stored-rows/parse-module originals {:get get-id} source)
           all-rows (cond-> (into (vec originals) reader)
                      forwarded? (forward-seed root type))
           cold (stored-rows/collect all-rows root (constantly nil))
           trusted (update-vals signatures (fn [s] {:signature s :impl (:impl native)}))
           program (compiled/compile-stored cold root trusted)]
       {:program program :rows all-rows :root root :context cold :trusted trusted}))))


(deftest a-fixed-missing-lookup-preserves-optional-rich-values-in-cold-storage
  (let [{:keys [program]} (fixture)
        signature (get-in program [:analysis :scopes [] :signature])
        invoke #((:invoke program) % {})]
    (is (= [:union :null [:list :text]] (:return signature)))
    (is (= [:list :text] (get-in signature [:graphden.input.signatures/optional-identity :type])))
    (is (nil? (invoke {})))
    (is (= ["x"] (invoke {:raw ["x"]})))
    (doseq [value [nil false ["x" 1]]]
      (is (thrown? clojure.lang.ExceptionInfo (invoke {:raw value}))))))


(deftest optional-lookup-proof-rejects-changed-native-abi-and-missing-lookup-facts
  (let [{:keys [program root context]} (fixture)
        graph (:analysis program)
        scope [root []]
        node (get-in graph [:scopes []])
        implementation (assoc (:signature-source node) :argument-declarations {:default {:id (ids/slot-id (ids/fn-id "core.collections" :get) :default) :required false}})
        declaration (get-in context [:fns root])
        prove #(optional-get/input graph scope %1 %2 declaration)
        paths (:argument-paths implementation)]
    (is (some? (prove implementation node)))
    (let [id (ids/fn-id "custom" :find-value)
          paths (into {} (for [port [:coll :key :default]] [port [(ids/slot-id id port)]]))
          custom (-> implementation
                     (assoc :base-fn-id id :argument-paths paths)
                     (update :root-entry assoc :fn-id id :namespace "custom" :name :find-value)
                     (assoc-in [:argument-declarations :default :id] (first (:default paths))))
          bindings (into {} (for [[port target] paths]
                              [[scope target] (get-in node [:bindings [scope (get-in implementation [:argument-paths port])]])]))]
      (is (some? (optional-get/input graph scope custom (assoc node :bindings bindings) (assoc declaration :parent-ids [id])))))
    (doseq [changed [(update implementation :root-entry dissoc :lookup-mode)
                     (assoc-in implementation [:root-entry :lookup-mode] :path)
                     (assoc-in implementation [:root-entry :effects] #{:io})
                     (assoc-in implementation [:root-entry :return] :text)
                     (assoc-in implementation [:root-entry :args :default] :text)
                     (assoc-in implementation [:root-entry :namespace] "foreign")
                     (assoc-in implementation [:argument-declarations :default :required] true)
                     (assoc-in implementation [:argument-declarations :default :id] (random-uuid))]]
      (is (nil? (prove changed node))))
    (doseq [changed [(assoc-in node [:bindings [scope (:coll paths)] :expression :value] {:present true})
                     (assoc-in node [:bindings [scope (:key paths)] :expression :value] :present)
                     (assoc-in node [:bindings [scope (:default paths)] :reference :mode] :value)]]
      (is (nil? (prove implementation changed))))))


(deftest an-opaque-carrier-preserves-a-checked-callable-source
  (let [type [:fn {:item :text} :text :any :unknown]
        {:keys [program]} (fixture type true)
        signature (get-in program [:analysis :scopes [] :signature])
        calls (atom 0)
        value (fn [& _] (swap! calls inc) "called")
        invoke #((:invoke program) % {})]
    (is (= type (get-in signature [:graphden.input.signatures/optional-identity :type])))
    (is (= (types/make-union [:null type]) (:return signature)))
    (is (nil? (invoke {})))
    (let [returned (invoke {:seed value})]
      (is (fn? returned))
      (is (zero? @calls))
      (is (= "called" (returned "valid")))
      (is (= 1 @calls))
      (is (thrown? clojure.lang.ExceptionInfo (returned false)))
      (is (= 1 @calls)))
    (is (thrown? clojure.lang.ExceptionInfo ((invoke {:seed (fn [_] false)}) "valid")))
    (doseq [bad [nil false ["x"]]]
      (is (thrown? clojure.lang.ExceptionInfo (invoke {:seed bad}))))))
