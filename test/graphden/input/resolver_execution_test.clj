(ns ^:serial graphden.input.resolver-execution-test
  (:require
    [clojure.edn :as edn]
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compile]
    [graphden.input.context :as context]
    [graphden.input.runtime :as input]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as types]
    [graphden.types.validator :as validator]))


(defn- id
  [name]
  (ids/fn-id "resolver-test" name))


(defn- add-input
  [graph owner fields]
  (let [record (if (= owner :row) (id owner) (id (keyword (str (name owner) "-input"))))]
    (reduce (fn [g [position [field type]]]
              (let [slot (ids/slot-id (id owner) field)
                    target (types/resolve-type-ref type {:row (id :row)})]
                (-> g
                    (update :fns into (map (juxt :id identity) (types/inline-fn-type-rows-from-form type)))
                    (assoc-in [:fields slot] {:id slot :name (name field) :required true :type-fn-id target})
                    (update-in [:members record] conj {:id (ids/fn-slot-id record slot)
                                                       :fn-id record :slot-id slot :position position}))))
            (cond-> (-> graph
                        (assoc-in [:fns record] {:id record :parent-ids []})
                        (assoc-in [:members record] []))
              (not= owner :row) (assoc-in [:fns (id owner) :input-type-fn-id] record))
            (map-indexed vector fields))))


(defn- prepared-rows
  [value declarations]
  (let [owners (merge {:observe {:input {:left :any :right :any :item :any :read :bool} :return :any}
                       :view {:parent :observe}} declarations)
        rows (reduce-kv (fn [g owner {:keys [input return parent params]}]
                          (let [row (cond-> {:id (id owner) :name (name owner) :parent-ids (if parent [(id parent)] [])}
                                      return (assoc :return-type-fn-id (ids/primitive-fn-id return))
                                      params (assoc :lambda-params params))]
                            (add-input (assoc-in g [:fns (id owner)] row) owner input)))
                        {} owners)
        bind (fn [g owner parent field expression]
               (let [slot (ids/slot-id (id parent) field)
                     key-id (ids/binding-id (id owner) slot)]
                 (assoc-in g [:bindings key-id] (merge {:id key-id :fn-id (id owner) :scope-path [] :target-path [slot]}
                                                       expression))))
        literal {:expression-kind "value" :resolver-fn-id (id :lookup) :value-present true :value value}]
    (cond-> (-> rows (bind :view :observe :left literal) (bind :view :observe :right literal))
      (:callback declarations) (bind :lookup :apply-one :func {:expression-kind "ref" :ref-fn-id (id :callback)}))))


(defn- prepared
  [resolver-args value]
  (prepared-rows value {:lookup {:input resolver-args :return :any}}))


(defn- natives
  [args calls]
  (let [native (fn [name args effects impl]
                 [(id name) {:signature {:fn-id (id name) :name name :args args :return :any :effects effects}
                             :impl impl}])]
    (into {} [(native :lookup args #{:network}
                      (fn [arguments _]
                        (let [value (if (contains? arguments :item) (runtime/resolve-arg arguments :item) :no-arg)]
                          (swap! calls conj value)
                          value)))
              (native :observe {:left :any :right :any :item :any :read :bool} #{}
                      (fn [arguments _]
                        (when (runtime/resolve-arg arguments :read)
                          (mapv #(runtime/resolve-arg arguments %) [:left :left :right]))))])))


(deftest resolver-calls-have-their-own-stored-arguments-and-effects
  (doseq [[args stored expected] [[{} "ignored" :no-arg] [{:item :any} nil nil] [{:item :any} false false]
                                  [{:item :text} "same value" "same value"]]]
    (let [rows (prepared args stored)
          calls (atom [])
          trusted (natives args calls)
          root (id :view)
          context (context/build-context rows)
          {:keys [analysis implementations]} (compile/analyze-stored context root trusted)
          programs [(compile/compile-named analysis {:context context :implementations implementations})
                    (:invoke (compile/compile-stored (context/build-context (edn/read-string (pr-str rows))) root trusted))]]
      (is (contains? (get-in analysis [:scopes [] :signature :effects]) :network))
      (doseq [invoke programs]
        (reset! calls [])
        (executor/with-fresh-call-cache
          (fn []
            (is (nil? (invoke {:item "caller" :read false} {})))
            (is (empty? @calls))
            (is (= [expected expected expected] (invoke {:item "caller" :read true} {})))
            (is (= [expected expected] @calls))))))))


(defn- checked-failure
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest resolver-read-guards-and-lowering-evidence
  (let [rows (prepared {:item :text} "path")
        ctx (context/build-context rows)
        owner (id :view)
        trusted (natives {:item :text} (atom []))
        {:keys [analysis implementations]} (compile/analyze-stored ctx owner trusted)
        opts {:context ctx :implementations implementations}
        [address input] (first (:resolver-arguments analysis))
        from (:source-address input)
        binding (get-in analysis [:scopes (second (first from)) :bindings from :binding-id])
        bad-proof (assoc-in analysis [:resolver-arguments address :value] "different")
        stale (assoc-in opts [:context :bindings binding :resolver-fn-id] (random-uuid))
        cross-scope (update analysis :input-routes conj
                            {:from address :source [(:root-scope analysis) [(ids/slot-id (id :observe) :item)]]})
        wrong (context/build-context (assoc-in rows [:bindings binding :value] false))
        expect (fn [graph opts]
                 (:code (checked-failure #(compile/compile-named graph opts))))]
    (is (= :resolver-argument-evidence-required (expect bad-proof opts)))
    (is (= :resolver-call-evidence-required (expect analysis stale)))
    (is (= :resolver-boundary-required (expect cross-scope opts)))
    (let [f (checked-failure #(compile/compile-stored wrong owner trusted))]
      (is (= :types/check-failed (:type f)) (pr-str (select-keys f [:code :type]))))
    (let [field (ids/slot-id (id :observe) :left)
          ctx (context/build-context (assoc-in rows [:fields field :type-fn-id] (ids/primitive-fn-id :text)))
          calls (atom 0)
          trusted (-> trusted
                      (assoc-in [(id :observe) :signature :args :left] :text)
                      (assoc-in [(id :lookup) :impl] (fn [_ _] (swap! calls inc) false)))
          {:keys [invoke]} (compile/compile-stored ctx owner trusted)]
      (is (nil? (invoke {:item "ignored" :read false} {})))
      (is (zero? @calls))
      (is (= :execution-error/type-mismatch (:type (checked-failure #(invoke {:item "ignored" :read true} {})))))
      (is (= 1 @calls)))))


(defn- programs
  [rows trusted]
  (let [root (id :view)
        ctx (context/build-context rows)
        {:keys [analysis implementations]} (compile/analyze-stored ctx root trusted)]
    [(compile/compile-named analysis {:context ctx :implementations implementations})
     (:invoke (compile/compile-stored (context/build-context (edn/read-string (pr-str rows))) root trusted))]))


(deftest resolver-record-routes-leaves-through-lazy-field-cells
  (let [shape {:flag :bool :payload :text}
        rows (prepared-rows {:flag false :payload "valid"}
                            {:row {:input shape} :lookup {:input {:item :row} :return :any}})
        seen (atom [])
        trusted (assoc-in (natives {:item shape} seen) [(id :lookup) :impl]
                          (fn [args _]
                            (let [row (runtime/resolve-arg args :item)]
                              (swap! seen conj [(input/record-view? row) (set (keys row))])
                              (:flag row))))]
    (doseq [invoke (programs rows trusted)]
      (reset! seen [])
      (is (nil? (invoke {:item "caller" :read false} {})))
      (is (empty? @seen))
      (is (= [false false false] (invoke {:item "caller" :read true} {})))
      (is (= [[true #{:flag :payload}] [true #{:flag :payload}]] @seen)))))


(deftest nested-resolver-callback-gets-only-its-invocation-argument
  (let [contract [:fn {:n :text} :text #{} :unknown]
        rows (prepared-rows "stored" {:apply-one {:input {:func contract :item :text} :return :any}
                                      :echo {:input {:n :text} :return :text}
                                      :callback {:parent :echo :params ["n"]}
                                      :lookup {:parent :apply-one}})
        seen (atom [])
        trusted (-> (natives {} seen)
                    (dissoc (id :lookup))
                    (assoc (id :apply-one)
                           {:signature {:fn-id (id :apply-one) :name :apply-one :args {:func contract :item :text} :return :any :effects #{}}
                            :impl (fn [args _] ((runtime/resolve-arg args :func) (runtime/resolve-arg args :item)))}
                           (id :echo)
                           {:signature {:fn-id (id :echo) :name :echo :args {:n :text} :return :text :effects #{}}
                            :impl (fn [args _] (let [n (runtime/resolve-arg args :n)] (swap! seen conj n) n))}))]
    (doseq [invoke (programs rows trusted)]
      (reset! seen [])
      (is (nil? (invoke {:item "caller" :read false} {})))
      (is (empty? @seen))
      (is (= ["stored" "stored" "stored"] (invoke {:item "caller" :read true} {})))
      (is (= ["stored" "stored"] @seen)))))


(deftest resolver-record-checks-only-the-selected-leaf
  (let [shape {:flag :bool :payload :text}
        declarations {:row {:input shape} :lookup {:input {:item :row} :return :any}}
        rows (prepared-rows {:flag false :payload "leaf-probe"} declarations)
        wrong (prepared-rows {:flag false :payload 1} declarations)
        selected (atom :flag)
        checked (atom 0)
        build validator/build
        tracked (fn [t]
                  (let [validate (build t)]
                    (fn [value]
                      (when (and (string? value) (= "leaf-probe" value)) (swap! checked inc))
                      (validate value))))
        trusted (assoc-in (natives {:item shape} (atom [])) [(id :lookup) :impl]
                          (fn [args _] (get (runtime/resolve-arg args :item) @selected)))]
    (is (= :types/check-failed (:type (checked-failure #(programs wrong trusted)))))
    (doseq [invoke (with-redefs [validator/build tracked] (programs rows trusted))]
      (reset! selected :flag)
      (reset! checked 0)
      (is (= [false false false] (invoke {:item "caller" :read true} {})))
      (is (zero? @checked))
      (reset! selected :payload)
      (is (= ["leaf-probe" "leaf-probe" "leaf-probe"] (invoke {:item "caller" :read true} {})))
      (is (pos? @checked)))))
