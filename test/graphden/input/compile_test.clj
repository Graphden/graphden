(ns graphden.input.compile-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.executor.interface :as interface]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.analysis :as analysis]
    [graphden.input.browser :as browser]
    [graphden.input.compile :as compile]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.input.frame :as frame]
    [graphden.input.host-callable :as host]
    [graphden.input.ir :as ir]
    [graphden.input.memo :as memo]
    [graphden.input.obligations :as obligations]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.runtime :as input]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check :as check]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [test-fn]
    (binding [registry/*rich-types-override* (atom {})
              eager/*always-fresh-fn-ids* (atom #{})]
      (test-fn))))


(defbase pair [left right]
  [left right])


(defbase read-user [user]
  (let [{:keys [name]} user]
    [name (count user) (set (keys user))]))


(defbase echo [x]
  x)


(defn- execute-context
  [root closure]
  {:compiled-registry (atom {(fixture/id root) closure})
   :graph-cache (atom {:fns [{:id (fixture/id root) :name (name root) :parent-ids []}]
                       :slots [] :fn-slots [] :bindings [] :list-items []})
   :base-fns {}})


(deftest ordinary-executor-uses-the-compiled-named-input
  (let [definitions {:root {:input {:x :text} :return :text}}
        {:keys [analysis context]} (fixture/model definitions :root)
        closure (compile/compile-named analysis {:context context
                                                 :implementations (fixture/implementations definitions {:root echo})})
        ctx (execute-context :root closure)
        root (fixture/id :root)
        callable (executor/make-single-arg-callable ctx root)]
    (is (= [:x] (executor/free-arg-ext-names ctx root)))
    (is (= #{:x} (executor/free-arg-accepted-names ctx root)))
    (is (= "named" (interface/execute-with-named-args ctx root {:x "named"})))
    (is (= "positional" (callable "positional")))
    (is (= :execution-error/unknown-arg-name
           (try (interface/execute-with-named-args ctx root {:other "invalid"})
                (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))


(deftest prepared-roots-never-infer-inputs-from-slot-lookups
  (let [root (fixture/id :root)
        closed (executor/named-input-closure (fn [args _] args) [])
        ctx {::executor/named-root [root closed]}]
    (is (= [] (executor/free-arg-ext-names ctx root)))
    (is (= #{} (executor/free-arg-accepted-names ctx root)))
    (is (= {} (executor/execute ctx root {})))
    (is (= {} ((executor/make-single-arg-callable ctx root) :ignored)))
    (doseq [invoke [executor/free-arg-ext-names executor/free-arg-accepted-names
                    executor/make-single-arg-callable #(executor/execute %1 %2 {})]]
      (is (= :execution-error/missing-input-surface
             (try (invoke {::executor/named-root [root identity]} root)
                  (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))))


(deftest structured-owner-never-uses-an-archived-slot-closure
  (let [root (fixture/id :root)
        invoked (atom false)
        ctx (execute-context :root (fn [_ _] (reset! invoked true)))]
    (swap! (:graph-cache ctx) assoc-in [:fns 0 :input-type-fn-id] (random-uuid))
    (doseq [invoke [executor/free-arg-ext-names executor/free-arg-accepted-names
                    executor/make-single-arg-callable #(executor/execute %1 %2 {})
                    #(interface/execute-with-named-args %1 %2 {:old true})]]
      (is (= :execution-error/missing-input-surface
             (try (invoke ctx root)
                  (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))
    (is (false? @invoked))
    (let [prepared (executor/named-input-closure (fn [args _] (:new args)) [:new])
          ready (assoc ctx ::executor/named-root [root prepared])]
      (is (= [:new] (executor/free-arg-ext-names ready root)))
      (is (= "ok" (interface/execute-with-named-args ready root {:new "ok"}))))))


(defn- compiled
  [definitions functions]
  (let [{:keys [context analysis]} (fixture/model definitions :root)]
    {:analysis analysis :context context
     :closure (compile/compile-checked analysis
                                       {:context context
                                        :implementations (fixture/implementations definitions functions)})}))


(defn- legacy-closure
  "Independent legacy compilation over the same FLAT declarations. Never
   shares a runtime context or memo with the canonical compiler under test."
  ([definitions functions] (legacy-closure definitions functions {}))
  ([definitions functions {:keys [extra-bindings extra-refs]}]
   (let [{:keys [context]} (fixture/model definitions :root)
         graph {:fns (into (mapv (fn [[name id]] {:id id :name (clojure.core/name name)})
                                 (ids/primitive-fn-ids)) (vals (:fns context)))
                :slots (vec (vals (:fields context)))
                :fn-slots (vec (mapcat (fn [[fn-id row]]
                                         (map #(assoc % :id (random-uuid) :fn-id fn-id)
                                              (get-in context [:members (:input-type-fn-id row)]))) (:fns context)))
                :bindings (into (mapv #(assoc % :slot-id (first (:target-path %))) (vals (:bindings context)))
                                extra-bindings)
                :list-items []}
         lookup (assoc (lookups/build-lookups graph) :base-fns functions)
         registry (atom {})]
     (letfn [(build
               [owner]
               (let [id (fixture/id owner)]
                 (or (get @registry id)
                     (let [children (into {} (keep (fn [expression]
                                                     (when-let [target (:ref expression)]
                                                       [(fixture/id target) (build target)])))
                                          (concat (vals (get-in definitions [owner :bindings]))
                                                  (for [target (get extra-refs owner)] {:ref target})))
                           closure (eager/compile-fn id lookup children)]
                       (swap! registry assoc id closure)
                       closure))))]
       (build :root)))))


(defn- invoke
  ([closure] (invoke closure {} {}))
  ([closure supplied extra-context]
   (executor/execute (merge (execute-context :root closure) extra-context)
                     (fixture/id :root) supplied)))


(defn- rejection-code
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo failure (:code (ex-data failure)))))


(deftest nullary-callable-keeps-undeclared-target-inputs-as-external-captures
  (let [definitions {:root {:input {:body [:fn {} :text #{}]} :return :text
                            :bindings {[:body] {:ref :child :id :body-use}}}
                     :child {:input {:left :text :right :text} :return :text}}
        calls (atom [])
        functions {:root (fn [args _] ((runtime/resolve-arg args :body)))
                   :child (fn [args _]
                            (let [left (runtime/resolve-arg args :left)
                                  right (runtime/resolve-arg args :right)]
                              (swap! calls conj [left right])
                              (str left right)))}
        {:keys [analysis context]} (fixture/model definitions :root)
        closure (compile/compile-named analysis {:context context :implementations (fixture/implementations definitions functions)})
        plan (get-in analysis [:closures (fixture/address :root [] :root [:body])])]
    (is (= [] (:parameters plan) (:call-sites plan)))
    (is (= #{(fixture/address :root [:body-use] :child [:left])
             (fixture/address :root [:body-use] :child [:right])}
           (set (map :target (:external-captures plan)))))
    (is (= "ab" (invoke closure {:body {:left "a" :right "b"}} {})))
    (is (= [["a" "b"]] @calls))))


(deftest a-root-projection-keeps-enclosing-nullary-callbacks-in-the-invocation
  (let [body [:fn {} :text #{}]
        definitions {:root {:input {:body body :source :text} :return :text
                            :bindings {[:body] {:ref :outer :id :outer-use}}}
                     :outer {:input {:body body} :return :text
                             :bindings {[:body] {:ref :child :id :child-use}}}
                     :child {:input {:read :text} :return :text}}
        {:keys [context]} (fixture/model definitions :root)
        row {:id (fixture/id :capture-source) :fn-id (fixture/id :root)
             :scope-path (mapv fixture/id [:outer-use :child-use])
             :target-path (fixture/field-path :child [:read])
             :expression-kind "projection" :projection-scope-path []
             :projection-path (fixture/field-path :root [:source])}
        context (assoc-in context [:bindings (:id row)] row)
        graph (analysis/analyze-effective-input context (fixture/id :root)
                                                {:check-expression (requiring-resolve 'graphden.types.check/check-input-binding)})
        retained (atom [])
        call (fn [args _]
               (let [callback (runtime/resolve-arg args :body)]
                 (swap! retained conj callback)
                 (callback)))
        functions {:root call :outer call :child (fn [args _] (runtime/resolve-arg args :read))}
        closure (compile/compile-named graph {:context context :implementations (fixture/implementations definitions functions)
                                              :detached-closures? true})]
    (is (= "root value" (invoke closure {:source "root value"} {})))
    (is (= 2 (count @retained)))
    (doseq [callback @retained]
      (is (= :callback-outside-invocation (rejection-code callback))))))


(deftest exception-handler-inputs-have-fresh-nonforcing-memo-keys
  (let [definitions {:root {:input {:handler [:fn {:exception :any} :text #{}]} :return [:list :text]
                            :bindings {[:handler] {:ref :explain :id :on-error}}}
                     :explain {:input {:exception :any} :return :text}}
        first-error (proxy [Exception] ["first"]
                      (hashCode [] (throw (AssertionError. "Hashed a callback exception"))))
        second-error (ex-info "second" {})
        calls (atom [])
        functions {:root (fn [args _]
                           (let [handler (runtime/resolve-arg args :handler)]
                             [(handler first-error) (handler second-error)]))
                   :explain (fn [args _]
                              (let [e (runtime/resolve-arg args :exception)]
                                (swap! calls conj e)
                                (ex-message e)))}
        {:keys [closure]} (compiled definitions functions)]
    (is (= ["first" "second"] (invoke closure)))
    (is (= 2 (count @calls)))
    (is (identical? first-error (first @calls)))
    (is (identical? second-error (second @calls)))))


(deftest a-walk-callback-receives-the-original-map-entry-without-forcing-its-value
  (let [definitions {:root {:input {:visit [:fn {:node :any} :bool #{}]} :return [:list :bool]
                            :bindings {[:visit] {:ref :classify :id :walk-node}}}
                     :classify {:input {:node :any} :return :bool}}
        forced (atom 0)
        head [:key 1]
        entry (first {:key 1})
        delayed (first {:key (lazy-seq (swap! forced inc) [1])})
        seen (atom [])
        functions {:root (fn [args _] (mapv (runtime/resolve-arg args :visit) [head entry delayed]))
                   :classify (fn [args _]
                               (let [node (runtime/resolve-arg args :node)]
                                 (swap! seen conj node)
                                 (map-entry? node)))}
        {:keys [closure]} (compiled definitions functions)]
    (is (= head entry))
    (is (= [false true true] (invoke closure)))
    (is (every? true? (map identical? [head entry delayed] @seen)))
    (is (zero? @forced))))


(deftest native-callback-continuations-keep-their-opaque-identity
  (let [definitions {:root {:input {:handler [:fn {:next :any} :text #{}]} :return :text
                            :bindings {[:handler] {:ref :route :id :handler-use}}}
                     :route {:input {:next :any} :return :text}}
        calls (atom 0)
        continuation (proxy [clojure.lang.AFunction] []
                       (invoke [value] (swap! calls inc) value)

                       (hashCode [] (throw (AssertionError. "Continuation was hashed"))))
        functions {:root (fn [args _] ((runtime/resolve-arg args :handler) continuation))
                   :route (fn [args _]
                            (let [next-handler (runtime/resolve-arg args :next)]
                              (is (identical? continuation next-handler))
                              (next-handler "ok")))}
        {:keys [closure]} (compiled definitions functions)]
    (is (= "ok" (invoke closure)))
    (is (= 1 @calls))))


(deftest authored-callable-parameter-can-be-read-inside-a-reference
  (let [definitions {:root {:input {:callback [:fn {:item :text} :text #{}]} :return :text
                            :bindings {[:callback] {:ref :child :id :callback-use}}}
                     :child {:input {:body :text} :return :text :lambda-params [:item]
                             :bindings {[:body] {:ref :reader :id :read-item}}}
                     :reader {:input {:item :text} :return :text}}
        functions {:root (fn [args _] ((runtime/resolve-arg args :callback) "through the reference"))
                   :child (fn [args _] (runtime/resolve-arg args :body))
                   :reader (fn [args _] (runtime/resolve-arg args :item))}
        {:keys [analysis context closure]} (compiled definitions functions)
        address (fixture/address :root [] :root [:callback])
        item (fixture/address :root [:callback-use :read-item] :reader [:item])
        competing (-> definitions
                      (assoc :other {:input {:item :int} :return :text})
                      (assoc-in [:child :input :other] :text)
                      (assoc-in [:child :bindings [:other]] {:ref :other}))]
    (is (= "through the reference" (invoke closure)))
    (let [{inferred :closure} (compiled (update definitions :child dissoc :lambda-params) functions)]
      (is (= "through the reference" (invoke inferred))))
    (is (= [{:parameter :item :target item :value-path []}]
           (get-in analysis [:closures address :call-sites])))
    (let [replay (fn [type]
                   (let [checked (obligations/separate
                                   (assoc analysis :diagnostics [{:code :runtime-type-obligation
                                                                  :address address :expected-type type}]))]
                     (compile/compile-checked checked
                                              {:context context
                                               :implementations (fixture/implementations definitions functions)})))]
      (is (= "through the reference" (invoke (replay [:fn {:arg :text} :text #{} :unknown]))))
      (is (= :runtime-obligations-required (rejection-code #(replay [:fn {:arg :int} :text #{} :unknown])))))
    (is (= :invalid-lambda-params (rejection-code #(fixture/model competing :root))))
    (let [compatible (assoc-in competing [:other :input :item] :any)
          compatible-functions (assoc functions :other (fn [args _] (runtime/resolve-arg args :item)))
          {:keys [analysis closure]} (compiled compatible compatible-functions)]
      (is (= "through the reference" (invoke closure)))
      (is (= 2 (count (get-in analysis [:closures address :call-sites]))))
      (is (= {:item :text} (types/fn-args (get-in analysis [:closures address :callable-type])))))))


(deftest authored-record-parameter-feeds-each-nested-reader
  (let [item-type {:name :text :verified :bool}
        definitions {:root {:input {:callback [:fn {:item item-type} :any #{}]} :return :any
                            :bindings {[:callback] {:ref :child :id :callback-use}}}
                     :child {:input {:left :text :right :text} :return :any :lambda-params [:item]
                             :bindings {[:left] {:ref :reader :id :read-left}
                                        [:right] {:ref :reader :id :read-right}}}
                     :reader {:input {:item item-type} :return :text}}
        functions {:root (fn [args _]
                           ((runtime/resolve-arg args :callback) {:name "Ada" :verified true}))
                   :child (fn [args _]
                            [(runtime/resolve-arg args :left)
                             (runtime/resolve-arg args :right)])
                   :reader (fn [args _]
                             (let [{:keys [name verified]} (runtime/resolve-arg args :item)]
                               (str name " " verified)))}
        mixed-readers (-> definitions
                          (assoc :opaque-reader {:input {:item :any} :return :text})
                          (assoc-in [:child :bindings [:right] :ref] :opaque-reader))
        {:keys [closure]} (compiled definitions functions)
        {:keys [context analysis]} (fixture/model mixed-readers :root)
        mixed-analysis (assoc-in analysis [:scopes [(fixture/id :callback-use)] :signature :lambda-params] [:item])
        mixed-impls (fixture/implementations mixed-readers (assoc functions :opaque-reader (:reader functions)))]
    (is (= ["Ada true" "Ada true"] (invoke closure)))
    (is (= ["Ada true" "Ada true"]
           (invoke (compile/compile-checked mixed-analysis {:context context :implementations mixed-impls}))))))


(deftest authored-callable-parameter-can-feed-two-nested-readers
  (let [definitions {:root {:input {:callback [:fn {:item :text} :any #{}]} :return :any
                            :bindings {[:callback] {:ref :child :id :callback-use}}}
                     :child {:input {:left :text :right :text} :return :any :lambda-params [:item]
                             :bindings {[:left] {:ref :reader :id :read-left}
                                        [:right] {:ref :reader :id :read-right}}}
                     :reader {:input {:item :text} :return :text}}
        functions {:root (fn [args _]
                           (let [callback (runtime/resolve-arg args :callback)]
                             [(callback "first") (callback "second")]))
                   :child (fn [args _]
                            [(runtime/resolve-arg args :left)
                             (runtime/resolve-arg args :right)])
                   :reader (fn [args _] (runtime/resolve-arg args :item))}]
    (doseq [source [definitions (update definitions :child dissoc :lambda-params)]]
      (let [{:keys [closure]} (compiled source functions)]
        (is (= [["first" "first"] ["second" "second"]] (invoke closure)))))))


(deftest graph-callable-reuses-captured-cells-and-freshens-equal-call-inputs
  (let [events (atom [])
        definitions {:root {:input {:callback [:fn {:item :any} :any #{}] :config :any} :return :any
                            :bindings {[:callback] {:ref :child :id :callback-use}
                                       [:config] {:ref :source}}}
                     :child {:input {:item :any :config :any :computed :any} :return :any
                             :field-origins {[:config] :root}
                             :bindings {[:computed] {:ref :local}}}
                     :local {:input {:item :any} :return :any :field-origins {[:item] :child}}
                     :source {:input {} :return :any}}
        functions {:root (fn [args _]
                           (let [callback (runtime/resolve-arg args :callback)]
                             (swap! events conj :ready)
                             [(select-keys (meta callback)
                                           [:graphden.executor/fn-id :graphden.executor/lambda-params])
                              (mapv callback [nil false false])]))
                   :child (fn [args _]
                            [(runtime/resolve-arg args :config)
                             (runtime/resolve-arg args :item)
                             (runtime/resolve-arg args :computed)
                             (runtime/resolve-arg args :computed)])
                   :local (fn [args _]
                            (let [item (runtime/resolve-arg args :item)]
                              (swap! events conj [:callback item]) item))
                   :source (fn [_ _] (swap! events conj :capture) false)}
        {:keys [analysis context closure]} (compiled definitions functions)
        [metadata values] (invoke closure)]
    (is (= {:graphden.executor/fn-id (fixture/id :child) :graphden.executor/lambda-params [:item]} metadata))
    (is (= [[false nil nil nil] [false false false false] [false false false false]] values))
    (is (= [:ready :capture [:callback nil] [:callback false] [:callback false]] @events))
    (is (= :unsupported-browser-primitive
           (rejection-code #(browser/export-named analysis
                                                  {:snapshot-id (:snapshot-id context)
                                                   :allow-fn? (constantly true)
                                                   :implementations (fixture/implementations definitions functions)}))))))


(deftest a-nested-callable-retains-the-creating-frame-and-its-lifetime
  (let [inner-type [:fn {:item :text} :text #{}]
        definitions {:root {:input {:outer [:fn {:prefix :text} :text #{}]} :return :any
                            :bindings {[:outer] {:ref :outer :id :outer-use}}}
                     :outer {:input {:prefix :text :inner inner-type} :return :text :lambda-params [:prefix]
                             :bindings {[:inner] {:ref :inner :id :inner-use}}}
                     :inner {:input {:prefix :text :item :text} :return :text :lambda-params [:item]
                             :field-origins {[:prefix] :outer}}}
        retained (atom [])
        functions {:root (fn [args _]
                           (let [outer (runtime/resolve-arg args :outer)]
                             (outer "a")
                             (outer "b")
                             (let [[a b] @retained] [(b "1") (a "2") (b "3")])))
                   :outer (fn [args _]
                            (swap! retained conj (runtime/resolve-arg args :inner))
                            (runtime/resolve-arg args :prefix))
                   :inner (fn [args _] (str (runtime/resolve-arg args :prefix) (runtime/resolve-arg args :item)))}
        {:keys [closure analysis context]} (compiled definitions functions)]
    (is (= ["b1" "a2" "b3"] (invoke closure)))
    (is (= :callback-outside-invocation (rejection-code #((first @retained) "outside"))))
    ;; Nested frames are supported. These fixture implementations, however,
    ;; have no browser primitive, so the exporter must still reject them.
    (let [error (try
                  (browser/export-named analysis {:snapshot-id (:snapshot-id context)
                                                  :allow-fn? (constantly true)
                                                  :implementations (fixture/implementations definitions functions)})
                  nil
                  (catch clojure.lang.ExceptionInfo failure (ex-data failure)))]
      (is (= :unsupported-browser-primitive (:code error)))
      (is (contains? (set (map fixture/id (keys definitions))) (:base-fn-id error))))))


(deftest exposed-callback-capture-keeps-its-scope-and-surrounding-invocation
  (let [definitions {:root {:input {:style {:callback [:fn {:item :text} :text #{}] :mark :text}}
                            :return :any :bindings {[:style :callback] {:ref :child :id :callback-use}}}
                     :child {:input {:item :text :mark :text} :return :text}}
        functions {:root (fn [args _]
                           (let [callback (:callback (runtime/resolve-arg args :style))]
                             [(callback "Ada") (callback "Ben")]))
                   :child (fn [args _]
                            (str (runtime/resolve-arg args :item)
                                 (runtime/resolve-arg args :mark)))}
        {:keys [analysis context]} (fixture/model definitions :root)
        callback (compile/compile-named analysis {:context context
                                                  :implementations (fixture/implementations definitions functions)})
        arguments (fn [mark] {:style {:mark "independent outer field" :callback {:mark mark}}})]
    (is (= ["Ada!" "Ben!"] (invoke callback (arguments "!") {})))
    (is (= ["Ada?" "Ben?"] (invoke callback (arguments "?") {})))
    (is (= ["Ada!" "Ben!"] (invoke callback (arguments "!") {})))
    (is (= :missing-required-input
           (rejection-code #(invoke callback {:style {:mark "not a capture"}} {}))))))


(deftest a-nested-callable-reads-only-its-addressed-external-field
  (let [definitions {:root {:input {:result :text :label :text} :return :text :bindings {[:result] {:ref :middle :id :middle-use}}}
                     :middle {:input {:callback [:fn {:item :text} :text #{}]} :return :text
                              :bindings {[:callback] {:ref :child :id :callback-use}}}
                     :child {:input {:item :text :suffix :text} :return :text :bindings {[:suffix] {:ref :suffix :id :suffix-use}}}
                     :suffix {:input {:label :text} :return :text}}
        functions {:root (fn [args _] (runtime/resolve-arg args :result))
                   :middle (fn [args _] ((runtime/resolve-arg args :callback) "child"))
                   :child (fn [args _] (str (runtime/resolve-arg args :item) (runtime/resolve-arg args :suffix)))
                   :suffix (fn [args _] (runtime/resolve-arg args :label))}
        {:keys [context analysis]} (fixture/model definitions :root)
        options {:context context :implementations (fixture/implementations definitions functions)}
        callback (fixture/address :root [:middle-use] :middle [:callback])
        closure (compile/compile-named analysis options)
        arguments {:label "root" :result {:callback {:suffix {:label "!"}}}}]
    (is (= "child!" (invoke closure arguments {})))
    (is (= :missing-required-input (rejection-code #(invoke closure (dissoc arguments :result) {}))))
    (doseq [changed [(assoc-in analysis [:closures callback :external-captures 0 :value-path] [:other])
                     (assoc-in analysis [:public-input :routes [:result :callback :suffix] :target-fn-id] (random-uuid))]]
      (is (= :unsupported-closure-scope (rejection-code #(compile/compile-named changed options)))))))


(deftest callback-routes-a-single-record-argument-by-declared-fields
  (let [item {:value :any :unused :any :details {:flag :any :note :any}}
        definitions {:root {:input {:callback [:fn {:item item} :any #{}]} :return :any
                            :bindings {[:callback] {:ref :child}}}
                     :child {:input {:item item} :return :any
                             :optional #{[:item :unused] [:item :details] [:item :details :note]}}}
        {:keys [closure]} (compiled definitions
                                    {:root (fn [args _]
                                             (let [callback (runtime/resolve-arg args :callback)]
                                               [(callback {:value nil})
                                                (callback {:value false :details {:flag nil :note false}})
                                                (callback {:value "next" :details {:flag true}})
                                                (callback (input/record-view
                                                            {:value (input/value-cell "lazy")
                                                             :unused (input/field-cell #(throw (ex-info "Unused field" {})))}))
                                                (rejection-code #(callback {:details {:flag true}}))
                                                (rejection-code #(callback {:value nil :details {}}))
                                                (rejection-code #(callback {:value nil :details {:extra 1}}))
                                                (rejection-code #(callback {:value nil :details nil}))
                                                (rejection-code #(callback 1))]))
                                     :child (fn [args _]
                                              (let [{:keys [value details] :as item} (runtime/resolve-arg args :item)]
                                                [value (contains? item :details) (:flag details)
                                                 (contains? details :note) (:note details)]))})]
    (is (= [[nil false nil false nil]
            [false true nil true false]
            ["next" true true false nil]
            ["lazy" false nil false nil]
            :missing-required-input :missing-required-input :missing-required-input
            :record-input-required :record-input-required]
           (invoke closure)))))


(deftest only-omitted-captures-allow-an-independent-callback
  (let [address [(random-uuid) [(random-uuid)]]
        omitted? #(#'frame/omitted-captures? % #{address})]
    (is (omitted? {:present {address false}}))
    (is (not (omitted? {:present {address true}})))
    (is (not (omitted? {:supplied {address nil}})))
    (is (not (omitted? {:supplied {address false}})))
    (is (not (omitted? {:input-sources {address (delay nil)}})))))


(deftest callback-map-presence-and-lifetime-remain-explicit
  (let [definitions {:root {:input {:callback [:fn {:item :any :flag :any} :any #{}]} :return :any
                            :bindings {[:callback] {:ref :child}}}
                     :child {:input {:item :any :flag :any} :optional #{[:flag]} :return :any}}
        {:keys [closure]} (compiled definitions
                                    {:root (fn [args _]
                                             (let [callback (runtime/resolve-arg args :callback)]
                                               [callback [(callback {:item nil})
                                                          (callback {:item false :flag nil})
                                                          (callback {:item nil :flag false})
                                                          (rejection-code #(callback {:flag false}))
                                                          (rejection-code #(callback {:item true :extra 1}))]]))
                                     :child (fn [args _]
                                              [(runtime/resolve-arg args :item)
                                               (contains? args :flag)
                                               (runtime/resolve-arg args :flag)])})
        [callback results] (invoke closure)]
    (is (= [[nil false nil] [false true nil] [nil true false]
            :missing-required-input :unknown-callback-parameter] results))
    (is (= :callback-outside-invocation (rejection-code #(callback {:item false}))))))


(deftest zero-argument-callback-uses-the-legacy-variadic-call-shape
  (let [definitions {:root {:input {:callback [:fn {} :any #{}] :config :any} :return :any
                            :bindings {[:callback] {:ref :child} [:config] {:value nil}}}
                     :child {:input {:config :any} :return :any :lambda-params []
                             :field-origins {[:config] :root}}}
        {:keys [closure]} (compiled definitions
                                    {:root (fn [args _]
                                             (let [callback (runtime/resolve-arg args :callback)]
                                               [(callback) (callback false)
                                                @(future (rejection-code callback))]))
                                     :child (fn [args _]
                                              [(contains? args :config) (runtime/resolve-arg args :config)])})]
    (is (= [[true nil] [true nil] :callback-outside-invocation] (invoke closure)))))


(deftest returned-callback-record-retains-only-supplied-fields
  (let [item {:name :text :kind :text :private :any}
        definitions {:root {:input {:callback [:fn {:item item} :any #{}]} :return :any
                            :bindings {[:callback] {:ref :child}}}
                     :child {:input {:item item} :return :any}}
        {:keys [closure]} (compiled definitions
                                    {:root (fn [args _]
                                             ((runtime/resolve-arg args :callback)
                                              {:name "int" :kind "primitive" :private false}))
                                     :child (fn [args _] (dissoc (runtime/resolve-arg args :item) :private))})]
    (is (= {:name "int" :kind "primitive"} (invoke closure)))))


(deftest unopened-callback-local-cell-cannot-run-after-the-root-returns
  (let [runs (atom 0)
        definitions {:root {:input {:callback [:fn {:item :any} :any #{}]} :return :any
                            :bindings {[:callback] {:ref :child}}}
                     :child {:input {:item :any :payload {:late :int}} :return :any
                             :bindings {[:payload :late] {:ref :local}}}
                     :local {:input {} :return :int}}
        {:keys [closure]} (compiled definitions
                                    {:root (fn [args _] ((runtime/resolve-arg args :callback) true))
                                     :child (fn [args _] (runtime/resolve-arg args :payload))
                                     :local (fn [_ _] (swap! runs inc))})
        payload (invoke closure)]
    (is (= :callback-outside-invocation (rejection-code #(:late payload))))
    (is (zero? @runs))))


(deftest nested-fields-remain-lazy-through-real-base-abi
  (let [reads (atom [])
        definitions {:root {:input {:user {:name :text :unused :text}} :return :any
                            :bindings {[:user :name] {:ref :name} [:user :unused] {:ref :unused}}}
                     :name {:input {} :return :text}
                     :unused {:input {} :return :text}}
        functions {:root read-user
                   :name (fn [_ _] (swap! reads conj :name) "Ada")
                   :unused (fn [_ _] (swap! reads conj :unused) (throw (Exception. "unread")))}
        {:keys [closure]} (compiled definitions functions)]
    (is (= ["Ada" 2 #{:name :unused}] (invoke closure)))
    (is (= [:name] @reads))
    (is (= ["Ada" 2 #{:name :unused}] (invoke closure)))
    (is (= [:name :name] @reads))))


(deftest named-shared-ref-keeps-value-based-memo-across-use-scopes
  (let [definitions {:root {:input {:left :text :right :text} :return :any
                            :bindings {[:left] {:ref :child :id :left-use}
                                       [:right] {:ref :child :id :right-use}}}
                     :child {:input {:x :text} :return :text}}
        run-new (fn [a b]
                  (let [calls (atom [])
                        {:keys [closure]} (compiled definitions
                                                    {:root pair :child (fn [args _]
                                                                         (let [x (runtime/resolve-arg args :x)]
                                                                           (swap! calls conj x) x))})]
                    [(invoke closure {(fixture/address :root [:left-use] :child [:x]) a
                                      (fixture/address :root [:right-use] :child [:x]) b} {}) @calls]))
        run-old (fn [x]
                  (let [calls (atom [])
                        closure (legacy-closure definitions
                                                {:root pair :child (fn [args _]
                                                                     (let [x (runtime/resolve-arg args :x)]
                                                                       (swap! calls conj x) x))})]
                    [(invoke closure {:x x} {}) @calls]))]
    (binding [eager/*always-fresh-fn-ids* (atom #{})]
      (is (= (run-old "same") (run-new "same" "same") [["same" "same"] ["same"]]))
      (is (= [["one" "two"] ["one" "two"]] (run-new "one" "two"))))))


(deftest checked-effects-control-freshness-without-a-rich-registry
  (let [definitions {:root {:input {:left :int :right :int} :return :any
                            :bindings {[:left] {:ref :wrapper :id :left-use}
                                       [:right] {:ref :wrapper :id :right-use}}}
                     :wrapper {:input {:x :int} :return :int :bindings {[:x] {:ref :source}}}
                     :source {:input {} :return :int}}
        {:keys [context]} (fixture/model definitions :root)
        source (fixture/id :source)
        wrapper (fixture/id :wrapper)
        left (fixture/id :left-use)
        right (fixture/id :right-use)]
    (doseq [[effects expected] [[#{:time} [1 2]] [#{:random} [1 2]] [#{:state} [1 1]] [#{} [1 1]]]]
      (let [calls (atom 0)
            implementations (-> (fixture/implementations definitions {:root pair :wrapper echo
                                                                      :source (fn [_ _] (swap! calls inc))})
                                (assoc-in [source :root-entry :effects] effects))
            checked (analysis/analyze-effective-input context (fixture/id :root)
                                                      {:implementations implementations
                                                       :check-expression check/check-input-binding
                                                       :infer-signature check/infer-input-signature})
            local-compiled (compile/compile-checked checked {:context context :implementations implementations})]
        (is (= [effects effects] (mapv #(get-in checked [:scopes [%] :signature :effects]) [left right])))
        ;; A stale global entry must not make a checked pure use fresh.
        (binding [eager/*always-fresh-fn-ids* (atom (if (seq effects) #{} #{source wrapper}))]
          (is (= expected (invoke local-compiled))))))))


(deftest ref-results-are-not-dereferenced-or-called-twice
  (let [definitions {:root {:input {:left :any :right :any} :return :any
                            :bindings {[:left] {:ref :atom} [:right] {:ref :callable}}}
                     :atom {:input {} :return :any}
                     :callable {:input {} :return :any}}
        run (fn [compiler]
              (let [reads (atom 0)
                    value (atom :payload)
                    callable (runtime/thunk #(swap! reads inc))
                    functions {:root pair :atom (fn [_ _] value) :callable (fn [_ _] callable)}
                    closure (compiler definitions functions)
                    result (invoke closure)]
                [(identical? value (first result)) (identical? callable (second result)) @reads]))]
    (is (= [true true 0] (run legacy-closure)
           (run #(-> (compiled %1 %2) :closure))))))


(deftest shared-parent-with-an-authored-computed-input-still-fires-once
  (let [definitions {:root {:input {:left :text :right :text} :return :any
                            :bindings {[:left] {:ref :child} [:right] {:ref :child}}}
                     :child {:input {:x :text} :return :text :bindings {[:x] {:ref :source}}}
                     :source {:input {} :return :text}}
        run (fn [compiler]
              (let [calls (atom [])
                    functions {:root pair
                               :child (fn [args _]
                                        (swap! calls conj :child)
                                        (runtime/resolve-arg args :x))
                               :source (fn [_ _] (swap! calls conj :source) "value")}]
                [(invoke (compiler definitions functions)) @calls]))]
    (doseq [fresh? [false true]]
      (binding [eager/*always-fresh-fn-ids* (atom (if fresh? #{(fixture/id :source)} #{}))]
        (is (= [["value" "value"] [:child :source]]
               (run legacy-closure) (run #(-> (compiled %1 %2) :closure))))))))


(deftest literal-dictionaries-and-explicit-nil-false-stay-opaque
  (doseq [value [nil false {:ref :unknown :value {:nested :payload}}]]
    (let [definitions {:root {:input {:x :any} :return :any :bindings {[:x] {:value value}}}}
          {:keys [closure]} (compiled definitions {:root echo})]
      (is (= value (invoke closure)))
      (is (= value (invoke (legacy-closure definitions {:root echo})))))))


(deftest trace-capture-does-not-consume-a-returned-lazy-record
  (let [reads (atom 0)
        definitions {:root {:input {:x :any} :return :any :bindings {[:x] {:ref :child}}}
                     :child {:input {} :return :any}}
        record (input/record-view {:safe (input/value-cell 1)
                                   :unread (input/field-cell #(do (swap! reads inc)
                                                                  (throw (Exception. "unread"))))})
        {:keys [closure context]} (compiled definitions {:root echo :child (fn [_ _] record)})
        trace (eager/new-path-trace {:capture-values? true})]
    (binding [executor/*path-trace* trace eager/*traced-fn-ids* (atom eager/trace-all)
              registry/*rich-types-override* (atom {:by-id (:signatures context)})]
      (is (identical? record (invoke closure))))
    (is (zero? @reads))
    (is (= 1 (count (:entries @trace))))
    (is (true? (:value-truncated? (first (:entries @trace)))))
    (is (= 1 (:safe record)))
    (is (zero? @reads))))


(deftest trace-rendering-keeps-a-fully-realized-map-result
  (let [value (doall (map inc [1 2 3]))
        captured (eager/render-captured-value value)]
    (is (identical? value (:value captured)))
    (is (= [2 3 4] (:value captured)))
    (is (not (:value-truncated? captured)))))


(deftest existing-secret-and-missing-type-trace-policy-stays-fail-closed
  (let [secret [:secret :text]
        definitions {:root {:input {:x secret} :return secret :bindings {[:x] {:ref :child}}}
                     :child {:input {} :return secret}}
        {:keys [closure context]} (compiled definitions {:root echo :child (fn [_ _] "private-value")})]
    (doseq [entries [{} (:signatures context)]]
      (let [trace (eager/new-path-trace {:capture-values? true})]
        (binding [executor/*path-trace* trace eager/*traced-fn-ids* (atom eager/trace-all)
                  registry/*rich-types-override* (atom {:by-id entries})]
          (is (= "private-value" (invoke closure))))
        (is (= 1 (count (:entries @trace))))
        (is (some? (:hidden (first (:entries @trace)))))
        (is (not-any? #(contains? % :value) (:entries @trace)))))))


(deftest request-cache-override-and-cacheless-handler-policy-use-existing-seam
  (let [calls (atom 0)
        definitions {:root {:input {:left :text :right :text} :return :any
                            :bindings {[:left] {:ref :child} [:right] {:ref :child}}}
                     :child {:input {} :return :text}}
        {:keys [closure]} (compiled definitions {:root pair :child (fn [_ _] (str (swap! calls inc)))})
        cache (java.util.HashMap.)]
    (binding [eager/*request-call-cache* cache]
      (is (= ["1" "1"] (invoke closure)))
      (is (= ["1" "1"] (invoke closure))))
    (is (= 1 @calls))
    (is (= #{(fixture/id :child)} (set (map first (java.util.Map/.keySet cache)))))
    (is (= ["2" "3"] (invoke closure {} (eager/defer-handler-call-cache {}))))
    (binding [eager/*always-fresh-fn-ids* (atom #{(fixture/id :child)})]
      (is (= ["4" "5"] (invoke closure))))))


(deftest free-input-validation-and-execute-guards-are-retained
  (let [calls (atom 0)
        definitions {:root {:input {:x :text} :return :text}}
        {:keys [closure]} (compiled definitions {:root (fn [args _]
                                                         (executor/record-effect! :state)
                                                         (swap! calls inc)
                                                         (runtime/resolve-arg args :x))})
        supplied {(fixture/address :root [] :root [:x]) "valid"}]
    (is (thrown? clojure.lang.ExceptionInfo (invoke closure)))
    (is (thrown? clojure.lang.ExceptionInfo (invoke closure supplied
                                                    {:execute-guard (fn [_ _] (throw (ex-info "denied" {})))})))
    (is (thrown? clojure.lang.ExceptionInfo (invoke closure supplied {:allowed-effects #{}})))
    (binding [executor/*cancel-check* #(throw (InterruptedException. "cancelled"))]
      (is (thrown? InterruptedException (invoke closure supplied {}))))
    (is (zero? @calls))
    (is (= "valid" (invoke closure supplied {})))
    (is (= 1 @calls))))


(deftest primitive-obligations-run-on-field-read-and-cache-failures
  (let [calls (atom 0)
        definitions {:root {:input {:x :text} :return :text :bindings {[:x] {:ref :child}}}
                     :child {:input {} :return :any}}
        functions {:root (fn [args _]
                           (mapv (fn [_]
                                   (try (runtime/resolve-arg args :x)
                                        (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
                                 (range 2)))
                   :child (fn [_ _] (swap! calls inc) 42)}
        {:keys [closure analysis]} (compiled definitions functions)]
    (is (= :checked (:status analysis)))
    (is (= :field-read (:trigger (first (:obligations analysis)))))
    (is (= [:execution-error/type-mismatch :execution-error/type-mismatch] (invoke closure)))
    (is (= 1 @calls))))


(deftest required-list-and-nullable-list-obligations-keep-their-intersection
  (let [{:keys [analysis]} (fixture/model {:root {:input {:x [:list :any]} :return :any}} :root)
        address (fixture/address :root [] :root [:x])
        checks (fn [types]
                 (obligations/separate
                   (assoc analysis :diagnostics
                          (mapv #(hash-map :address address :code :runtime-type-obligation :expected-type %) types))))
        nullable [:union :null [:list :int]]]
    (doseq [carrier [[:list :any] :sequence]
            order [[carrier nullable] [nullable carrier]]]
      (is (= [[:list :int]] (mapv :expected-type (:obligations (checks order))))))
    (doseq [incompatible [[[:list :text] nullable]
                          [[:list :any] [:union :null :text [:list :int]]]
                          [[:list :any] '[:union :null [:list a]]]]]
      (is (= :conflicting-runtime-obligations (rejection-code #(checks incompatible)))))))


(deftest a-selected-host-call-validates-both-return-contracts-on-one-invocation
  (let [native (ids/fn-id "core.system" :call)
        field (ids/slot-id native :func)
        root (random-uuid)
        source-scope [(random-uuid)]
        at [[root []] [field]]
        source [[root source-scope] [(random-uuid)]]
        declared [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]
        inferred [:fn {:arg :jsonb} [:union :null [:list [:map :keyword :any]]] :any :unknown]
        diagnostic {:address at :code :runtime-type-obligation}
        graph {:diagnostics [(assoc diagnostic :expected-type declared) (assoc diagnostic :expected-type inferred)]
               :scopes {[] {:signature-source {:base-fn-id native
                                               :argument-paths {:func [field] :arg [(ids/slot-id native :arg)]}
                                               :root-entry {:fn-id native :namespace "core.system" :name :call
                                                            :control-op :apply-one :effects #{}
                                                            :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b}}
                            :configured-contract {:fields [{:id field :name :func :type declared}]}
                            :bindings {at {:reference {:mode :projection :source source :actual-type declared}}}}
                        source-scope {:bindings {source {:host-selector? true :reference {:mode :callable-producer}}}}}}
        {:keys [expected-type additional-types]} (first (:obligations (obligations/separate graph)))
        check (#'compile/field-validator graph {} at (cons expected-type additional-types))
        calls (atom [])
        good (check (fn [query] (swap! calls conj query) [{:id 1}]))
        scalar (check (constantly [42]))
        absent (check (constantly nil))]
    (is (= [declared inferred] (into [expected-type] additional-types)))
    (is (= [{:id 1}] (good {:select [:id]})))
    (is (= [{:select [:id]}] @calls))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type" (scalar {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type" (absent {})))
    (is (= :conflicting-runtime-obligations
           (rejection-code #(obligations/separate (assoc-in graph [:scopes [] :signature-source :root-entry :control-op]
                                                            :invoke-one)))))
    (is (= :conflicting-runtime-obligations
           (rejection-code #(obligations/separate (assoc-in graph [:scopes source-scope :bindings source :host-selector?] false)))))))


(deftest an-authenticated-dictionary-with-a-host-function-uses-its-call-cell
  (let [[root usage field] (repeatedly 3 random-uuid)
        scope [root [usage]]
        address [scope [field]]
        type [:map :any :any]
        frame {:ir {:expressions {address {:op :supplied :type type}}
                    :scopes {scope {:argument-paths {:arg [field]}}}
                    :closures {[[root []] [field]] {:raw-envelope-parameters [:storage-query]
                                                    :call-sites [{:address address :name :arg}]}}}
               :supplied {address {:storage-query identity}}
               :present {address true}
               :cells {address (Object.)}}
        key (memo/scope-keys frame)]
    (is (= {:arg [:cell type (get-in frame [:cells address])]} (get key scope)))
    (is (not= key (memo/scope-keys (assoc-in frame [:cells address] (Object.)))))
    (is (= :opaque-input-key-required
           (rejection-code #(memo/scope-keys (assoc-in frame [:ir :closures] {})))))))


(deftest dictionary-selector-memo-preserves-fallbacks-and-guards
  (let [[root parent-id left-id right-id left-field right-field fallback-field] (repeatedly 7 random-uuid)
        scope [root [parent-id]]
        left [scope [left-field]]
        right [scope [right-field]]
        left-child [root [parent-id left-id]]
        right-child [root [parent-id right-id]]
        left-fallback [left-child [fallback-field]]
        right-fallback [right-child [fallback-field]]
        selection (ids/fn-id "core.collections" :_callback-envelope-value)
        operation (fn [id child]
                    {:op :invoke :binding-id id :scope child :target-id selection :type :text
                     :memo-value-owner [root []]})
        frame {:ir {:expressions {left (operation left-id left-child)
                                  right (operation right-id right-child)
                                  left-fallback {:op :supplied :type :text}
                                  right-fallback {:op :supplied :type :text}}
                    :scopes {scope {:argument-paths {:left [left-field] :right [right-field]}}
                             left-child {:argument-paths {:fallback [fallback-field]}}
                             right-child {:argument-paths {:fallback [fallback-field]}}}
                    ::raw-ring/dictionary-selections #{left right}}
               :present (zipmap [left right left-fallback right-fallback] (repeat true))
               :cells {left (Object.) right (Object.)}
               :supplied {left-fallback "same" right-fallback "same"}}
        keys-equal? (fn [frame]
                      (let [{:keys [left right]} (get (memo/scope-keys frame) scope)]
                        (= left right)))]
    (is (keys-equal? frame))
    (is (not (keys-equal? (assoc-in frame [:supplied right-fallback] "different"))))
    (is (not (keys-equal? (assoc-in frame [:ir :value-obligations right] [:text]))))
    (is (not (keys-equal? (update-in frame [:ir ::raw-ring/dictionary-selections] disj right))))))


(deftest checked-dictionary-lookups-canonicalize-only-proved-memo-types
  (let [[root usage lookup-field dictionary-field] (repeatedly 4 random-uuid)
        lookup (ids/fn-id "core.collections" :get)
        args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
        implementation {:base-fn-id lookup
                        :root-entry {:fn-id lookup :namespace "core.collections" :name :get :lookup-mode :key
                                     :args args :return :any :effects #{}}
                        :argument-paths (into {} (map #(vector % [(ids/slot-id lookup %)])) (keys args))}
        lookup-scope [root [usage]]
        at [[root []] [lookup-field]]
        dictionary [[root []] [dictionary-field]]
        operand (fn [key] [lookup-scope (get-in implementation [:argument-paths key])])
        coll (operand :coll)
        result-type (variables/type-in-scope lookup-scope '[:union :null t])
        coll-type (variables/type-in-scope lookup-scope (:coll args))
        expressions {at {:op :invoke :type result-type :scope lookup-scope}
                     coll {:op :read :type coll-type :source dictionary}
                     (operand :key) {:op :literal :value :id}
                     (operand :default) {:op :literal :value nil}}
        analysis {:scopes {[usage] {:signature-source implementation}}}
        checks {:value-obligations {coll [[:union :null [:list :any] [:map :any :any] [:set :any]]]}
                :container-obligations {}
                ::raw-ring/dictionary-selections #{dictionary}}
        mark #(raw-ring/dictionary-read-memo-types analysis expressions {lookup-scope implementation} %)
        marked (mark checks)]
    (is (= (variables/canonical-value-binders result-type) (get-in marked [at :memo-type])))
    (is (= (variables/canonical-value-binders coll-type) (get-in marked [coll :memo-type])))
    (is (= (get-in checks [:value-obligations coll]) (get-in marked [coll :memo-read-checks])))
    (is (= expressions (mark (assoc-in checks [:value-obligations coll] [[:map :keyword :text]]))))
    (is (= expressions (mark (dissoc checks ::raw-ring/dictionary-selections))))))


(deftest wider-implementation-obligation-keeps-the-narrow-field-read-validator
  (let [definitions {:root {:input {:x :text} :return :text}}
        {:keys [context analysis]} (fixture/model definitions :root)
        address (fixture/address :root [] :root [:x])
        field-check {:address address :code :runtime-type-obligation}
        abi-check (assoc field-check :expected-type :any)
        implementations (fixture/implementations definitions {:root echo})]
    (doseq [diagnostics [[field-check abi-check] [abi-check field-check]]]
      (let [graph (obligations/separate (assoc analysis :diagnostics diagnostics))
            closure (compile/compile-checked graph {:context context :implementations implementations})]
        (is (= "valid" (invoke closure {address "valid"} {})))
        (is (= :execution-error/type-mismatch
               (try (invoke closure {address 42} {})
                    nil
                    (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))))


(deftest a-native-lookup-keeps-the-narrow-dictionary-check
  (let [id (ids/fn-id "core.collections" :get)
        field (ids/slot-id id :coll)
        scope [(random-uuid) []]
        address [scope [field]]
        declared '[:union :null [:list :any] [:map a :any]]
        implementation (variables/implementation-scope id scope)
        variable (variables/type-in-scope implementation 'a)
        narrow [:union :null [:map :text :text]]
        check {:address address :code :runtime-type-obligation}
        checks [(assoc check :expected-type narrow)
                (assoc check :expected-type (variables/type-in-scope implementation declared))]
        source {:base-fn-id id :argument-paths {:coll [field]}
                :root-entry {:fn-id id :name :get :lookup-mode :key :namespace "core.collections" :effects #{}
                             :args {:coll declared :key :any :default :any} :return :any}}
        graph {:diagnostics checks :substitution {}
               :scopes {[] {:signature-source source :signature {:return :any}
                            :configured-contract {:fields [{:id field :name :coll :type narrow}]}}}}]
    (doseq [ordered [checks (reverse checks)]]
      (is (= [narrow] (mapv :expected-type (:obligations (obligations/separate (assoc graph :diagnostics ordered)))))))
    (doseq [changed [(assoc graph :substitution {variable :keyword})
                     (assoc-in graph [:scopes [] :signature :return] variable)
                     (assoc-in graph [:scopes [] :signature-source :argument-paths :coll] [(random-uuid)])]]
      (is (= :conflicting-runtime-obligations (rejection-code #(obligations/separate changed)))))))


(deftest a-literal-text-enum-keeps-its-value-read-constraint
  (let [type [:union :null [:refine :text [:in ["innerHTML" "outerHTML"]]]]
        run (fn [literal]
              (let [definitions {:root {:input {:x :text} :return :text :bindings {[:x] {:value literal}}}}
                    {:keys [context analysis]} (fixture/model definitions :root)
                    address (fixture/address :root [] :root [:x])
                    graph (obligations/separate
                            (assoc analysis :diagnostics [{:address address :code :runtime-type-obligation :expected-type type}]))
                    closure (compile/compile-checked graph {:context context
                                                            :implementations (fixture/implementations definitions {:root echo})})]
                (invoke closure)))]
    (is (= "outerHTML" (run "outerHTML")))
    (is (= :execution-error/type-mismatch
           (try (run "replace") (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))


(deftest a-checked-row-list-validator-runs-at-the-value-read
  (let [rows [:list [:map :keyword :any]]
        definitions {:root {:input {:x rows} :return :any :bindings {[:x] {:ref :child}}}
                     :child {:input {} :return rows}}
        {:keys [analysis context]} (fixture/model definitions :root)
        address (fixture/address :root [] :root [:x])
        result (atom [{:a nil}])
        functions {:root echo :child (fn [_ _] @result)}
        options {:context context :implementations (fixture/implementations definitions functions)}
        graph (obligations/separate (assoc analysis :diagnostics [{:address address :code :runtime-type-obligation}]))
        closure (compile/compile-checked graph options)]
    (is (= [{:a nil}] (invoke closure)))
    (doseq [invalid [[{"a" 1}] [42] nil]]
      (reset! result invalid)
      (is (= :execution-error/type-mismatch
             (try (invoke closure) nil (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))
    (is (= :runtime-obligations-required
           (rejection-code #(compile/compile-checked
                              (assoc-in graph [:scopes [] :bindings address :reference :actual-type] [:list :any]) options))))))


(deftest a-gradual-list-producer-checks-each-requested-numeric-value
  (let [definitions {:root {:input {:x [:list :numeric]} :return :any :bindings {[:x] {:ref :child}}}
                     :child {:input {} :return [:list :any]}}
        items (atom [1 2.5])
        {:keys [analysis closure]} (compiled definitions {:root echo :child (fn [_ _] @items)})]
    (is (= [:list :numeric] (:expected-type (first (:obligations analysis)))))
    (is (= @items (invoke closure)))
    (reset! items [1 "2"])
    (is (= :execution-error/type-mismatch
           (try (invoke closure) nil (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))


(deftest computed-list-retains-a-field-read-validator-for-its-union-arm
  (let [collection-type '[:union :null [:list :any] [:map a :any]]
        root {:input {:x collection-type} :return :any :bindings {[:x] {:ref :child}}}
        definitions {:root root :child {:input {} :return [:list :any]}}
        result (atom [1 "two"])
        calls (atom 0)
        functions {:root echo :child (fn [_ _] (swap! calls inc) @result)}
        {:keys [closure analysis]} (compiled definitions functions)
        address (fixture/address :root [] :root [:x])]
    (is (= :field-read (:trigger (first (:obligations analysis)))))
    (is (= address (:address (first (:obligations analysis)))))
    (is (zero? @calls))
    (is (= [1 "two"] (invoke closure)))
    (doseq [invalid [nil {:key "value"} 42]]
      (reset! result invalid)
      (is (= :execution-error/type-mismatch
             (try (invoke closure) nil
                  (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))
    (is (= 4 @calls))
    (is (= :runtime-obligations-required
           (try (compiled (assoc-in definitions [:child :return] :any) functions) nil
                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
    (let [literal (assoc-in definitions [:root :bindings [:x]] {:value []})]
      (is (= [] (invoke (:closure (compiled literal functions))))))))


(deftest computed-keyword-dictionary-keys-are-validated-when-consumed
  (let [dictionary [:map :keyword :any]
        collection '[:union :null [:map :keyword :any] [:list :any]]
        result (atom {:child nil})
        calls (atom 0)
        functions {:root echo :child (fn [_ _] (swap! calls inc) @result)}]
    (doseq [expected [dictionary collection]]
      (reset! result {:child nil})
      (let [definitions {:root {:input {:x expected} :return :any :bindings {[:x] {:ref :child}}}
                         :child {:input {} :return dictionary}}
            {:keys [closure analysis]} (compiled definitions functions)
            before @calls]
        (is (some #(= :field-read (:trigger %)) (:obligations analysis)))
        (is (= before @calls))
        (is (= {:child nil} (invoke closure)))
        (reset! result {"child" nil})
        (is (= :execution-error/type-mismatch
               (try (invoke closure) nil
                    (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))))


(deftest computed-null-retains-a-field-read-validator-for-its-union-arm
  (let [definitions {:root {:input {:x '[:union :null [:map a :any]]}
                            :return :any :bindings {[:x] {:ref :child}}}
                     :child {:input {} :return :null}}
        result (atom nil)
        functions {:root echo :child (fn [_ _] @result)}
        {:keys [closure]} (compiled definitions functions)]
    (is (nil? (invoke closure)))
    (reset! result {:key :value})
    (is (= :execution-error/type-mismatch
           (try (invoke closure) nil
                (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))


(deftest optional-absence-remains-distinct-from-explicit-nil
  (let [definitions {:root {:input {:x :any} :optional #{[:x]} :return :any}}
        {:keys [closure]} (compiled definitions {:root (fn [args _]
                                                         [(contains? args :x) (runtime/resolve-arg args :x)])})]
    (is (= [false nil] (invoke closure)))
    (is (= [true nil] (invoke closure {(fixture/address :root [] :root [:x]) nil} {})))))


(deftest deferred-inputs-keep-call-identity-without-consuming-them
  (let [reads (atom 0)
        definitions {:root {:input {:x :any} :return :any}}
        {:keys [closure]} (compiled definitions {:root echo})
        run #(invoke closure {(fixture/address :root [] :root [:x]) %} {})
        first-value (lazy-seq (swap! reads inc) [1])
        second-value (lazy-seq (swap! reads inc) [2])]
    (is (identical? first-value (run first-value)))
    (is (identical? second-value (run second-value)))
    (is (= :opaque-input-key-required (rejection-code #(run {:nested first-value}))))
    (is (zero? @reads))))


(deftest typed-callable-producer-preserves-the-produced-function
  (let [callable-type [:fn {:item :int} :int #{}]
        definitions {:root {:input {:x callable-type} :return callable-type :bindings {[:x] {:ref :child}}}
                     :child {:input {} :return callable-type}}
        calls (atom 0)
        callable (fn [x] (swap! calls inc) (inc x))
        {:keys [closure analysis]} (compiled definitions {:root echo :child (fn [_ _] callable)})]
    (is (= :callable-producer (get-in analysis [:scopes [] :bindings
                                                (fixture/address :root [] :root [:x]) :reference :mode])))
    (is (identical? callable (invoke closure)))
    (is (zero? @calls))
    (is (= 4 ((invoke closure) 3)))
    (is (= 1 @calls))))


(deftest forward-projection-shares-one-producer-cell
  (let [definitions {:root {:input (array-map :left :text :right :text) :return :any
                            :bindings {[:right] {:ref :child}}}
                     :child {:input {} :return :text}}
        {:keys [context]} (fixture/model definitions :root)
        row {:id (random-uuid) :fn-id (fixture/id :root) :scope-path []
             :target-path (fixture/field-path :root [:left])
             :expression-kind "projection" :projection-scope-path []
             :projection-path (fixture/field-path :root [:right])}
        context (assoc-in context [:bindings (:id row)] row)
        plan (analysis/analyze-effective-input context (fixture/id :root)
                                               {:check-expression (requiring-resolve 'graphden.types.check/check-input-binding)})
        reads (atom 0)
        closure (compile/compile-checked plan
                                         {:context context
                                          :implementations (fixture/implementations
                                                             definitions {:root pair :child (fn [_ _] (swap! reads inc) "one")})})]
    (is (= ["one" "one"] (invoke closure)))
    (is (= 1 @reads))))


(defn- captured-computation-closure
  [definitions functions]
  (let [{:keys [context]} (fixture/model definitions :root)
        row {:id (fixture/id :capture) :fn-id (fixture/id :root)
             :scope-path [(fixture/id :child-use)]
             :target-path (fixture/field-path :child [:source])
             :expression-kind "projection" :projection-scope-path []
             :projection-path (fixture/field-path :root [:source])}
        context (assoc-in context [:bindings (:id row)] row)
        plan (analysis/analyze-effective-input context (fixture/id :root)
                                               {:check-expression (requiring-resolve 'graphden.types.check/check-input-binding)})
        implementations (-> (fixture/implementations definitions functions)
                            (assoc-in [(fixture/id :root) :argument-paths] {:x (fixture/field-path :root [:x])})
                            (assoc-in [(fixture/id :root) :root-entry :args] {:x :int}))]
    (compile/compile-checked plan {:context context :implementations implementations})))


(deftest computed-capture-does-not-reuse-an-earlier-invocation-in-request-cache
  (let [definitions {:root {:input {:source :int :x :int} :return :int
                            :bindings {[:source] {:ref :source} [:x] {:ref :child :id :child-use}}}
                     :child {:input {:source :int} :return :int}
                     :source {:input {} :return :int}}
        old-compiler (fn [definitions functions]
                       (legacy-closure
                         (-> definitions (update-in [:root :input] dissoc :source)
                             (update-in [:root :bindings] dissoc [:source])) functions
                         {:extra-refs {:root [:source]}
                          :extra-bindings [{:id (fixture/id :legacy-env) :fn-id (fixture/id :root)
                                            :slot-id (first (fixture/field-path :child [:source]))
                                            :ref-fn-id (fixture/id :source)}]}))
        run (fn [compiler]
              (let [reads (atom 0)
                    closure (compiler definitions {:root echo
                                                   :child (fn [args _] (runtime/resolve-arg args :source))
                                                   :source (fn [_ _] (swap! reads inc))})]
                (binding [eager/*request-call-cache* (java.util.HashMap.)
                          eager/*always-fresh-fn-ids* (atom #{(fixture/id :source)})]
                  [[(invoke closure) (invoke closure)] @reads])))]
    (is (= [[1 2] 2] (run old-compiler) (run captured-computation-closure)))))


(deftest nested-closure-uses-the-exact-enclosing-parameter
  (let [root (fixture/id :root)
        path (mapv fixture/id [:outer-callback :owner :inner-callback :initializer :reader])
        outer [root (subvec path 0 1)]
        declaring [root (subvec path 0 2)]
        inner [root (subvec path 0 3)]
        initializer [root (subvec path 0 4)]
        target [[root path] (fixture/field-path :reader [:item])]
        callback-scopes #{outer inner}
        expressions {target {:op :supplied}}
        owned? (fn [owners initializers scope]
                 (#'ir/enclosing-parameter? callback-scopes owners initializers expressions scope {:target target}))]
    (is (owned? {target [{:frame outer}]} {initializer declaring} inner))
    (is (not (owned? {target [{:frame outer} {:frame inner}]} {initializer declaring} inner)))
    (is (not (owned? {target [{:frame outer}]} {initializer inner} inner)))
    (is (not (owned? {target [{:frame outer}]} {initializer declaring} [root [(fixture/id :sibling)]])))))


(deftest named-invocation-preserves-explicit-input-cells
  (let [definitions {:root {:input {:selected :any :unused :any} :return :any}}
        {:keys [analysis context]} (fixture/model definitions :root)
        impl (fn [args _] [(runtime/resolve-arg args :selected) (runtime/resolve-arg args :selected)])
        closure (compile/compile-named analysis {:context context :implementations (fixture/implementations definitions {:root impl})})
        calls (atom [])
        value (atom :opaque)
        record (input/record-view {:selected (input/field-cell #(do (swap! calls conj :selected) value))
                                   :unused (input/field-cell #(throw (ex-info "Unused argument forced" {})))})
        actual (invoke closure record {})]
    (is (= [:selected] @calls))
    (is (= 2 (count actual)))
    (is (every? #(identical? value %) actual))))


(deftest a-callback-default-is-evaluated-in-its-own-invocation
  (let [domain [:union :null :bool]
        definitions {:root {:input {:callback [:fn {:item domain} :any #{}]} :return :any
                            :bindings {[:callback] {:ref :child :id :callback-use}}}
                     :child {:input {:item domain :mark domain :fallback domain} :return :any :lambda-params [:item]
                             :bindings {[:fallback] {:ref :source :id :source-use}}}
                     :source {:input {:value domain} :return domain}}
        observed (atom [])
        requested (atom [true false])
        functions {:root (fn [args _] (mapv (runtime/resolve-arg args :callback) @requested))
                   :child (fn [args _] [(runtime/resolve-arg args :mark) (runtime/resolve-arg args :mark)])
                   :source (fn [args _] (let [v (runtime/resolve-arg args :value)] (swap! observed conj v) v))}
        context (:context (fixture/model definitions :root))
        field (fn [name] (fixture/field-path :child [name] nil))
        default-id (fixture/id :mark-default)
        projection-id (fixture/id :callback-item)
        ctx (-> context
                (assoc-in [:bindings default-id] {:id default-id :fn-id (fixture/id :child) :scope-path [] :target-path (field :mark)
                                                  :expression-kind nil :value-present false :projection-scope-path [] :projection-path (field :fallback)})
                (assoc-in [:bindings projection-id] {:id projection-id :fn-id (fixture/id :child) :scope-path [(fixture/id :source-use)]
                                                     :target-path (fixture/field-path :source [:value] nil) :expression-kind "projection"
                                                     :projection-scope-path [] :projection-path (field :item)}))
        checked (analysis/analyze-effective-input ctx (fixture/id :root) {:check-expression (requiring-resolve 'graphden.types.check/check-input-binding)})
        opts {:context ctx :implementations (fixture/implementations definitions functions)}
        callable (compile/compile-named checked opts)]
    (is (= [[true true] [false false]] (invoke callable {} {})))
    (is (= [true false] @observed))
    (reset! observed [])
    (doseq [value [nil false true]]
      (is (= (repeat 2 [value value]) (invoke callable {:callback {:mark value}} {}))))
    (is (empty? @observed))
    (let [reads (atom 0)
          argument {:callback (input/record-view {:mark (input/field-cell #(do (swap! reads inc) false))})}]
      (reset! requested [])
      (is (= [] (invoke callable argument {})))
      (is (zero? @reads))
      (reset! requested [true false])
      (is (= [[false false] [false false]] (invoke callable argument {})))
      (is (= 1 @reads)))
    (reset! requested [])
    (is (= [] (invoke callable {:callback {:mark "wrong"}} {})))
    (reset! requested [false])
    (is (= :execution-error/type-mismatch
           (try (invoke callable {:callback {:mark "wrong"}} {}) nil
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
    (is (empty? @observed))))


(deftest delegated-record-checks-the-actual-argument-of-the-host-callable
  (let [[owner alias-id] (repeatedly 2 random-uuid)
        native (ids/fn-id "core.system" :invoke)
        scope [owner []]
        field (ids/slot-id native :func)
        arg (ids/slot-id native :arg)
        record {:name :text}
        source {:base-fn-id native :root-entry {:fn-id native :namespace "core.system" :name :invoke :control-op :invoke-one
                                                :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b :effects #{}}
                :argument-paths {:arg [arg] :func [field]}}
        binding {:expected-type [:fn {:arg record} :text :any :unknown]
                 :expression {:kind :projection :scope scope :path [alias-id]}}
        check (fn [signature row]
                (#'ir/delegated-record? {:scopes {[] {:signature-source signature :bindings {[scope [field]] row}}}}
                                        {scope signature} [scope [arg]] record))]
    (is (check source binding))
    (is (not (check (assoc source :base-fn-id (random-uuid)) binding)))
    (is (not (check source (assoc-in binding [:expected-type 1 :arg] {:name :int}))))
    (is (not (check source (assoc-in binding [:expected-type 3] #{}))))
    (is (not (check source (assoc-in binding [:expression :kind] :ref))))
    (is (not (check source (assoc-in binding [:expression :scope] [owner [(random-uuid)]]))))))


(deftest direct-unary-call-needs-an-unchanged-public-argument
  (let [id (ids/fn-id "core.system" :call)
        root (random-uuid)
        scope [root []]
        paths {:arg [(ids/slot-id id :arg)] :func [(ids/slot-id id :func)]}
        func [scope (:func paths)]
        argument [scope (:arg paths)]
        supplied [scope [(random-uuid)]]
        a 'a b 'b
        expected [:fn {:arg a} b :any :unknown]
        native {:base-fn-id id :argument-paths paths
                :root-entry {:fn-id id :namespace "core.system" :name :call :control-op :apply-one :effects #{}
                             :args {:func expected :arg a} :return b}}
        analysis {:fn-id root :substitution {}
                  :scopes {[] {:signature-source native :signature {:return b}}}}
        expressions {argument {:op :read :source supplied :type a} supplied {:op :supplied :type a}}
        domain (fn [model plan contract]
                 (#'ir/supplied-unary-call model plan {supplied a} func contract))]
    (is (= [:fn {:arg :any} :any :any :unknown] (domain analysis expressions expected)))
    (doseq [changed [(assoc-in analysis [:substitution a] :int)
                     (assoc-in analysis [:substitution b] :text)
                     (assoc-in analysis [:scopes [] :signature :return] a)
                     (assoc-in analysis [:scopes [] :signature-source :root-entry :effects] #{:db})
                     (assoc analysis :fn-id (random-uuid))]]
      (is (nil? (domain changed expressions expected))))
    (doseq [changed [(assoc-in expressions [argument :nil-when-absent?] true)
                     (assoc-in expressions [argument :type] :int)
                     (assoc-in expressions [supplied :optional-native-read?] true)
                     (assoc-in expressions [supplied :op] :value)]]
      (is (nil? (domain analysis changed expected))))
    (is (nil? (domain analysis expressions [:fn {:arg a} a :any :unknown])))
    (is (nil? (domain analysis expressions [:fn {:arg a} b #{} :unknown])))))


(deftest projected-invocation-validates-the-computed-argument-before-calling
  (let [native (ids/fn-id "core.system" :invoke)
        owner (random-uuid)
        edge (random-uuid)
        root [owner []]
        paths {:arg [(ids/slot-id native :arg)] :func [(ids/slot-id native :func)]}
        func [root (:func paths)]
        arg [root (:arg paths)]
        state {:depth :int}
        expected [:fn {:arg state} 'b :any :unknown]
        source {:base-fn-id native :argument-paths paths
                :root-entry {:fn-id native :namespace "core.system" :name :invoke :control-op :invoke-one :effects #{}
                             :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b}}
        node {:signature-source source :signature {:return 'b}
              :bindings {arg {:expected-type state :reference {:mode :value :actual-type state}}}}
        analysis {:fn-id owner :substitution {}
                  :scopes {[] node [edge] {:signature {:return state}}}}
        expr {:op :invoke :type state :scope [owner [edge]] :binding-id edge}
        domain (fn [model plan contract]
                 (#'ir/projected-host-domain model {arg plan} {} func contract))
        checked (domain analysis expr expected)
        calls (atom [])
        callback ((host/build-check checked) (fn [x] (swap! calls conj x) :done))]
    (is (= [:fn {:arg state} :any :any :unknown] checked))
    (is (= :done (callback {:depth 1})))
    (is (thrown? clojure.lang.ExceptionInfo (callback {:depth "wrong"})))
    (is (thrown? clojure.lang.ExceptionInfo (callback)))
    (is (= [{:depth 1}] @calls))
    (doseq [changed [(assoc-in analysis [:substitution 'b] :int)
                     (assoc-in analysis [:scopes [] :signature :return] :int)
                     (assoc-in analysis [:scopes [] :bindings arg :reference :mode] :callable)
                     (assoc-in analysis [:scopes [edge] :signature :return] :any)
                     (assoc-in analysis [:scopes [] :signature-source :root-entry :effects] #{:db})
                     (assoc analysis :fn-id (random-uuid))]]
      (is (nil? (domain changed expr expected))))
    (doseq [changed [(assoc expr :type :any) (assoc expr :op :read)
                     (assoc expr :scope [owner []]) (assoc expr :binding-id (random-uuid))]]
      (is (nil? (domain analysis changed expected))))
    (is (nil? (domain analysis expr (assoc expected 2 :text))))
    (is (nil? (domain analysis expr (assoc expected 3 #{}))))))


(deftest optional-map-alias-honors-present-nil-without-opening-the-callback
  (let [domain [:union :null [:map :keyword :any]]
        definitions {:root {:input {:callback [:fn {:item domain} :any #{}]} :return :any
                            :bindings {[:callback] {:ref :child :id :callback-use}}}
                     :child {:input {:row domain :item domain} :return :any :optional #{[:item]}}}
        functions {:root (fn [args _] ((runtime/resolve-arg args :callback) {:n 1}))
                   :child (fn [args _] (runtime/resolve-arg args :row))}
        inherited (fixture/field-path :child [:row])
        source (fixture/field-path :child [:item])
        edge (fixture/id :row-default)
        ctx (-> (:context (fixture/model definitions :root))
                (assoc-in [:fields (first source) :source-slot-id] (first inherited))
                (assoc-in [:bindings edge] {:id edge :fn-id (fixture/id :child) :scope-path [] :target-path inherited
                                            :value-present false :projection-scope-path [] :projection-path source}))
        options {:context ctx :implementations (fixture/implementations definitions functions)}
        analyze #(analysis/analyze-effective-input ctx (fixture/id %) {:check-expression check/check-input-binding})
        child (analyze :child)
        direct (compile/compile-named child options)
        parent (analyze :root)]
    (is (= [[:item false] [:row false]]
           (mapv (juxt :name :required-now?) (get-in child [:public-input :root :fields]))))
    (is (= {:n 1} (invoke direct {:item {:n 1}} {})))
    (is (= {:n 2} (invoke direct {:item {:n 1} :row {:n 2}} {})))
    (is (nil? (invoke direct {:item {:n 1} :row nil} {})))
    (is (nil? (invoke direct {} {})))
    (is (empty? (get-in parent [:public-input :root :fields])))
    (is (= {:n 1} (invoke (compile/compile-named parent options) {} {})))))


(deftest free-result-can-leave-a-conditional-but-cannot-satisfy-a-narrower-consumer
  (let [[owner outer inner] (repeatedly 3 random-uuid)
        native (ids/fn-id "core.logic" :if)
        path [(ids/slot-id native :else)]
        consumer [[owner []] [(random-uuid)]]
        arm [[owner [outer]] path]
        nested [owner [outer inner]]
        result [:union 'b :text]
        source {:base-fn-id native
                :argument-paths {:else path :then [(ids/slot-id native :then)] :test [(ids/slot-id native :test)]}
                :root-entry {:fn-id native :namespace "core.logic" :name :if :control-op :choose
                             :args '{:test :any :then a :else b} :return '[:union a b] :effects #{}}}
        model {:scopes {[] {:bindings {consumer {:binding-id outer :expected-type :any
                                                 :reference {:mode :value :actual-type result}}}}
                        [outer] {:signature-source source :signature {:return result}
                                 :bindings {arm {:binding-id inner :expected-type 'b
                                                 :reference {:mode :value :actual-type 'b}}}}}}
        calls {arm {:op :invoke :scope nested :binding-id inner :type 'b}
               consumer {:op :invoke :scope [owner [outer]] :binding-id outer :type :any}}
        accepts? #(#'ir/unconstrained-result? %1 %2 nested 'b)]
    (is (accepts? model calls))
    (is (not (accepts? (update-in model [:scopes [outer] :signature-source :root-entry] dissoc :control-op) calls)))
    (is (not (accepts? (assoc-in model [:scopes [outer] :signature-source :argument-paths :then] path) calls)))
    (is (not (accepts? (assoc-in model [:scopes [] :bindings consumer :expected-type] :text)
                       (assoc-in calls [consumer :type] :text))))
    (is (not (accepts? model (dissoc calls arm))))
    (is (not (accepts? (assoc-in model [:scopes [outer] :signature :return] :text) calls)))
    (is (not (accepts? (assoc-in model [:scopes [outer] :bindings arm :reference :mode] :callable) calls)))))
