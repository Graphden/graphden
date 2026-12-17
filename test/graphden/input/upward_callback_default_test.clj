(ns graphden.input.upward-callback-default-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.runtime :as runtime]
    [graphden.input.analysis :as analysis]
    [graphden.input.compile :as compiled]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.input.ir :as ir]
    [graphden.types.check :as check]))


(defn- program
  [params]
  (let [domain [:union :null :bool]
        state-count (atom 0) outer-count (atom 0)
        state? (atom true) outer? (atom true)
        outer-value (atom false)
        requested (atom [{:y false} {:y nil} {:y true} {} {:x false} {}])
        history (atom [])
        escaped (atom nil)
        args (select-keys {:x :any :y domain} params)
        definitions {:root {:input {:callback [:fn args [:list :any]] :ambient domain :other [:fn {} domain]} :return [:list :any]
                            :bindings {[:callback] {:ref :child :id :callback-use} [:ambient] {:ref :outer :id :outer-use}
                                       [:other] {:ref :sibling :id :sibling-use}}}
                     :child {:input {:x :any :y domain :state :text} :return [:list :any]
                             :optional #{[:x] [:y]} :lambda-params params
                             :bindings {[:state] {:ref :source :id :state-use}}}
                     :sibling {:input {:fallback domain} :return domain :lambda-params []
                               :bindings {[:fallback] {:ref :outer :id :sibling-value}}}
                     :source {:input {} :return :text}
                     :outer {:input {} :return domain}}
        functions {:root (fn [args _]
                           (let [callback (runtime/resolve-arg args :callback)]
                             (reset! escaped callback)
                             (mapv (fn [value]
                                     (let [result (case (count params) 0 (callback) 1 (callback (get value :y false)) (callback value))]
                                       (swap! history conj [@state-count @outer-count]) result)) @requested)))
                   :child (fn [args _]
                            [(when @state? (runtime/resolve-arg args :state))
                             (when @state? (runtime/resolve-arg args :state))
                             (when @outer? (runtime/resolve-arg args :y))])
                   :sibling (fn [args _] (runtime/resolve-arg args :fallback))
                   :source (fn [_ _] (swap! state-count inc) "LOCAL")
                   :outer (fn [_ _] (swap! outer-count inc) @outer-value)}
        {:keys [context]} (fixture/model definitions :root)
        target (fixture/field-path :child [:y])
        default-row {:id (fixture/id :outer-default) :fn-id (fixture/id :root)
                     :scope-path [(fixture/id :callback-use)] :target-path target
                     :expression-kind nil :value-present false
                     :projection-scope-path [] :projection-path (fixture/field-path :root [:ambient])}
        context (assoc-in context [:bindings (:id default-row)] default-row)
        checked (analysis/analyze-effective-input context (fixture/id :root) {:check-expression check/check-input-binding})
        options {:context context :implementations (fixture/implementations definitions functions)}
        invoke (compiled/compile-named checked options)]
    {:invoke #(invoke {} {}) :checked checked :options options :context context :default-row default-row
     :state-count state-count :outer-count outer-count :history history :state? state? :outer? outer?
     :outer-value outer-value :requested requested :escaped escaped}))


(deftest defaults-share-the-enclosing-cell-and-preserve-parameter-presence
  (doseq [params [[] [:x] [:x :y]]]
    (let [{:keys [invoke state-count outer-count history]} (program params)
          result (invoke)]
      (is (= 6 @state-count))
      (is (= 1 @outer-count))
      (is (every? #(= ["LOCAL" "LOCAL"] (subvec % 0 2)) result))
      (if (= 2 (count params))
        (do (is (= [false nil true false false false] (mapv #(nth % 2) result)))
            (is (= [[1 0] [2 0] [3 0] [4 1] [5 1] [6 1]] @history)))
        (is (= (repeat 6 false) (map #(nth % 2) result)))))))


(deftest unused-and-supplied-inputs-do-not-demand-the-fallback
  (let [{:keys [invoke state-count outer-count state? outer? requested outer-value]} (program [:x :y])]
    (reset! requested [{:y false} {:y nil} {:y true}])
    (is (= [false nil true] (mapv #(nth % 2) (invoke))))
    (is (zero? @outer-count))
    (reset! state? false)
    (reset! outer? false)
    (reset! requested [{:y "bad but unvisited"} {} {}])
    (reset! outer-value "bad fallback but unvisited")
    (is (= (repeat 3 [nil nil nil]) (invoke)))
    (is (= 3 @state-count))
    (is (zero? @outer-count))
    (reset! outer? true)
    (is (= :execution-error/type-mismatch
           (try (invoke) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
    (is (zero? @outer-count))
    (reset! requested [{}])
    (is (= :execution-error/type-mismatch
           (try (invoke) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
    (is (= 1 @outer-count))))


(deftest enclosing-defaults-cannot-escape-their-creating-frame
  (let [{:keys [checked options escaped]} (program [:x :y])
        plan (ir/lower-checked checked {:snapshot-id (get-in options [:context :snapshot-id])
                                        :implementations (:implementations options)
                                        :detached-closures? true})
        callback (get-in plan [:closures (fixture/address :root [] :root [:callback])])]
    (is (= [:x :y] (:parameters callback)))
    (is (not (:detachable? callback)))
    ((compiled/compile-named checked (assoc options :detached-closures? true)) {} {})
    (is (= :callback-outside-invocation
           (try (@escaped {:x false :y nil}) nil
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))


(deftest explicit-root-literal-projection-survives-the-creating-frame
  (let [callback [:fn {:request :text} :text]
        definitions {:root {:input {:callback callback :suffix :text} :return callback
                            :bindings {[:callback] {:ref :child :id :callback-use} [:suffix] {:value "!"}}}
                     :child {:input {:request :text :suffix :text} :return :text :lambda-params [:request]}}
        functions {:root (fn [args _] (runtime/resolve-arg args :callback))
                   :child (fn [args _]
                            (str (runtime/resolve-arg args :request)
                                 (runtime/resolve-arg args :suffix)))}
        {:keys [context]} (fixture/model definitions :root)
        root (fixture/id :root)
        id (fixture/id :suffix-projection)
        path (fixture/field-path :root [:suffix])
        context (assoc-in context [:bindings id] {:id id :fn-id root
                                                  :scope-path [(fixture/id :callback-use)]
                                                  :target-path (fixture/field-path :child [:suffix])
                                                  :expression-kind "projection"
                                                  :projection-scope-path [] :projection-path path})
        checked (analysis/analyze-effective-input context root {:check-expression check/check-input-binding})
        options {:context context :implementations (fixture/implementations definitions functions)
                 :detached-closures? true}
        plan (ir/lower-checked checked (assoc options :snapshot-id (:snapshot-id context)))
        closure (get-in plan [:closures (fixture/address :root [] :root [:callback])])
        escaped ((compiled/compile-named checked options) {} {})]
    (is (:detachable? closure))
    (is (= #{[[root []] path]} (:literal-addresses closure)))
    (is (= ["Ada!" "Bea!"] (mapv escaped ["Ada" "Bea"])))))


(deftest a-default-cannot-read-an-unrelated-callback-invocation
  (let [{:keys [context options default-row]} (program [:x :y])
        context (-> context
                    (assoc-in [:bindings (:id default-row) :projection-scope-path] [(fixture/id :sibling-use)])
                    (assoc-in [:bindings (:id default-row) :projection-path] (fixture/field-path :sibling [:fallback])))
        checked (analysis/analyze-effective-input context (fixture/id :root) {:check-expression check/check-input-binding})]
    (is (= :cross-frame-expression
           (try (compiled/compile-named checked (assoc options :context context)) nil
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))


(deftest a-default-source-cannot-address-another-owner
  (let [{:keys [checked options]} (program [:x :y])
        target (first (fixture/field-path :child [:y]))
        foreign [[(fixture/id :foreign-owner) []] (fixture/field-path :root [:ambient])]
        checked (update-in checked [:scopes [(fixture/id :callback-use)] :configured-contract :fields]
                           (fn [fields] (mapv #(if (= target (:id %)) (assoc % :default-source foreign) %) fields)))]
    (is (= :invalid-default-source
           (try (compiled/compile-named checked options) nil
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))
