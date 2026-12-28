(ns ^:serial graphden.input.browser-callback-default-test
  (:require
    [clojure.test :refer [deftest is]]
    [clojure.walk :as walk]
    [graphden.executor.browser-plan :as wire]
    [graphden.input.analysis :as analysis]
    [graphden.input.browser :as browser]
    [graphden.input.compile :as compiled]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.input.ir :as ir]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.browser-plan :refer [run-browser]]
    [graphden.test-infra.native-packages :as packages]
    [graphden.types.check :as check]))


(def ^:private core-definitions (delay (:base-fn-defs (packages/load-native ["core"]))))


(defn- program
  []
  (let [domain [:union :null :bool]
        definitions {:root {:input {:func [:fn {:item domain} domain #{}] :coll [:list domain]} :return [:list domain]
                            :bindings {[:func] {:ref :child :id :callback-use}}}
                     :child {:input {:item domain :mark domain :fallback domain :coll [:map :any :any] :key :keyword :default domain}
                             :return domain :lambda-params [:item]
                             :bindings {[:fallback] {:ref :source :id :source-use} [:coll] {:value {}} [:key] {:value :missing}}}
                     :source {:input {:value domain} :return domain}}
        {:keys [context]} (fixture/model definitions :root)
        field #(fixture/field-path :child [%] nil)
        default-id (fixture/id :mark-default)
        projection-id (fixture/id :callback-item)
        result-id (fixture/id :mark-result)
        context (-> context
                    (assoc-in [:bindings default-id] {:id default-id :fn-id (fixture/id :child) :scope-path [] :target-path (field :mark)
                                                      :expression-kind nil :value-present false :projection-scope-path [] :projection-path (field :fallback)})
                    (assoc-in [:bindings projection-id] {:id projection-id :fn-id (fixture/id :child) :scope-path [(fixture/id :source-use)]
                                                         :target-path (fixture/field-path :source [:value] nil) :expression-kind "projection"
                                                         :projection-scope-path [] :projection-path (field :item)})
                    (assoc-in [:bindings result-id] {:id result-id :fn-id (fixture/id :child) :scope-path [] :target-path (field :default)
                                                     :expression-kind "projection" :projection-scope-path [] :projection-path (field :mark)}))
        checked (analysis/analyze-effective-input context (fixture/id :root) {:check-expression check/check-input-binding})
        natives @core-definitions
        observed (atom [])
        functions {:root (get-in natives [:map :impl]) :child (get-in natives [:get :impl])
                   :source (fn [args ctx] (let [v ((get-in natives [:const :impl]) args ctx)] (swap! observed conj v) v))}
        base-ids {:root ["core.hof" :map] :child ["core.collections" :get] :source ["core.logic" :const]}
        implementations (reduce-kv (fn [out owner [n name]] (assoc-in out [(fixture/id owner) :base-fn-id] (ids/fn-id n name)))
                                   (fixture/implementations definitions functions) base-ids)
        options {:context context :snapshot-id (:snapshot-id context) :implementations implementations :allow-fn? (constantly true)}]
    {:analysis checked :options options :observed observed :invoke (compiled/compile-named checked options)
     :plan (browser/export-named checked options)}))


(deftest callback-defaults-use-fresh-frames-and-captured-raw-overrides
  (let [{:keys [analysis options plan invoke observed]} (program)
        ir (ir/lower-checked analysis options)
        inputs [{:coll [true false nil]} {:coll [true false] :func {:mark nil}}
                {:coll [true false] :func {:mark false}} {:coll [true false] :func {:mark true}}
                {:coll [] :func {:mark "unused invalid input"}}]
        expected [[true false nil] [nil nil] [false false] [true true] []]
        outputs (run-browser plan inputs)]
    (is (= 1 (count (get-in ir [:frame-layouts (:root-scope ir) :local-default-inputs]))))
    (doseq [[input expected output] (map vector inputs expected outputs)]
      (reset! observed [])
      (is (= expected (vec (invoke input {}))))
      (is (= {:value (wire/encode-value expected) :sequence true} output))
      (is (= (if (contains? (:func input) :mark) [] (:coll input)) @observed)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type" (vec (invoke {:coll [false] :func {:mark "wrong"}} {}))))
    (is (= "Value does not match the required graph input type"
           (:error (first (run-browser plan [{:coll [false] :func {:mark "wrong"}}])))))))


(deftest callback-defaults-retain-local-source-and-value-checks
  (let [{:keys [plan invoke]} (program)
        invalid {:coll ["wrong parameter"]}]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type" (vec (invoke invalid {}))))
    (is (= "Value does not match the required graph input type"
           (:error (first (run-browser plan [invalid])))))
    (doseq [source [(get-in plan [:entries "root"]) "missing-default-source" nil]]
      (let [changed (walk/postwalk (fn [value]
                                     (if (and (map? value) (= "supplied-reference-default" (:kind value)))
                                       (assoc value :source source) value)) plan)
            [result] (run-browser changed [{:coll [false]}])]
        (is (= "Unsupported browser expression" (:error result)))))))
