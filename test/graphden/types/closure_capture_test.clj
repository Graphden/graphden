(ns graphden.types.closure-capture-test
  "Check the service input boundary and capture values across deferred calls."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.structured-run :as run]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.executor.interface :as exec]
    [graphden.input.analysis :as analysis]
    [graphden.input.compile :as compile]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.types.check :as check]))


(use-fixtures :once exec/with-isolated-rich-types)


(defbase keep-callback [callback]
  callback)


(defbase decorate [prefix item]
  (str prefix item))


(defn- definitions
  [prefix]
  {:root {:input {:callback [:fn {:item :text} :text #{}] :prefix :text}
          :return [:fn {:item :text} :text #{}]
          :bindings (cond-> {[:callback] {:ref :decorate}}
                      prefix (assoc [:prefix] {:value prefix}))}
   :decorate {:input {:prefix :text :item :text} :return :text
              :field-origins {[:prefix] :root} :lambda-params [:item]}})


(deftest deferred-calls-retain-their-own-capture
  (let [defs (-> (definitions "A")
                 (assoc-in [:root :bindings [:callback] :id] :use)
                 (update :decorate dissoc :field-origins))
        {:keys [context]} (fixture/model defs :root)
        id (fixture/id :projection)
        root (fixture/id :root)
        context (assoc-in context [:bindings id] {:id id :fn-id root
                                                  :scope-path [(fixture/id :use)]
                                                  :target-path (fixture/field-path :decorate [:prefix])
                                                  :expression-kind "projection"
                                                  :projection-scope-path [] :projection-path (fixture/field-path :root [:prefix])})
        checked (analysis/analyze-effective-input context root {:check-expression check/check-input-binding})
        invoke (compile/compile-named checked
                                      {:context context :detached-closures? true
                                       :implementations (fixture/implementations defs {:root keep-callback :decorate decorate})})
        callback (invoke {} {})]
    (is (= "A1" (callback "1")))
    (is (= "A2" (callback "2")))))


(deftest public-fields-exclude-callback-parameters
  (let [facts (fn [value]
                (#'run/field-facts (get-in (fixture/model (definitions value) :root) [:analysis :public-input])))
        [entry :as entries] (:entries (facts nil))]
    (is (= [:prefix] (mapv :ext-name entries)))
    (is (= (first (fixture/field-path :root [:prefix] {})) (:slot-id entry)))
    (is (false? (:optional? entry)))
    (is (empty? (:entries (facts "fixed"))))))


(deftest schedule-exposes-its-configuration-and-process-effect
  (let [{:keys [input-types effects]} (linked/signature :schedule)]
    (testing "a service supplies both the schedule and the deferred target"
      (is (contains? input-types :cron))
      (is (contains? input-types :fn))
      (is (contains? (set effects) :process)))))
