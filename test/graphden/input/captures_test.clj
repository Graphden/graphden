(ns graphden.input.captures-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.analysis :as analysis]
    [graphden.input.captures :as captures]
    [graphden.input.context :as context]
    [graphden.packages.records.ids :as ids]))


(defn- fixture
  []
  (let [[owner target root target-input callable body item config edge] (repeatedly 9 random-uuid)
        primitives (ids/primitive-fn-ids)]
    {:owner owner :target target :root root :target-input target-input :callable callable
     :body body :item item :config config :edge edge
     :context (context/build-context
                {:fns {owner {:input-type-fn-id root}
                       target {:input-type-fn-id target-input :lambda-params [:item]}}
                 :type-bodies {callable [:fn {:item :int} :text #{}]}
                 :signatures {target {:return :text :effects #{} :args {:item :int :config :text}}}
                 :members {root [{:slot-id body :position 0} {:slot-id config :position 1}]
                           target-input [{:slot-id item :position 0} {:slot-id config :position 1}]}
                 :fields {body {:id body :name "body" :required true :type-fn-id callable}
                          item {:id item :name "item" :required true :type-fn-id (:int primitives)}
                          config {:id config :name "config" :required true :type-fn-id (:text primitives)}}
                 :bindings {edge {:id edge :fn-id owner :scope-path [] :target-path [body]
                                  :expression-kind "ref" :ref-fn-id target}}})}))


(deftest callable-parameters-and-stable-identity-captures-have-distinct-routes-test
  (let [{:keys [owner body item config edge context]} (fixture)
        graph (analysis/analyze-effective-input context owner)
        closure (get-in graph [:closures [[owner []] [body]]])]
    (is (= [:item] (:parameters closure)))
    (is (= [{:target [[owner [edge]] [item]] :value-path [] :parameter :item}] (:call-sites closure)))
    (is (= [[owner []] [config]] (:source (first (:captures closure)))))
    (is (= [[[owner []] [config]]] (:required-addresses graph)))
    (is (= {:config :text} (get-in graph [:public-input :root :type])))
    (is (true? (get-in graph [:coverage :recursive-availability])))))


(deftest explicit-empty-parameters-capture-even-a-structural-name-match-test
  (let [{:keys [owner target body item edge context]} (fixture)
        graph (analysis/analyze-effective-input (assoc-in context [:fns target :lambda-params] []) owner)]
    (is (= [] (get-in graph [:closures [[owner []] [body]] :parameters])))
    (is (contains? (set (:required-addresses graph)) [[owner [edge]] [item]]))
    (is (= {:item :int} (get-in graph [:public-input :root :type :body])))))


(deftest positional-inference-excludes-a-capture-by-identity-test
  (let [{:keys [owner target callable body context]} (fixture)
        ctx (-> context (update-in [:fns target] dissoc :lambda-params)
                (assoc-in [:type-bodies callable] [:fn {:argument :int} :text #{}]))
        graph (analysis/analyze-effective-input ctx owner)]
    (is (= [:item] (get-in graph [:closures [[owner []] [body]] :parameters])))))


(deftest same-name-different-origin-capture-needs-an-explicit-migration-projection-test
  (let [{:keys [owner target-input config edge context]} (fixture)
        other (random-uuid)
        ctx (-> context
                (assoc-in [:fields other] (assoc (get-in context [:fields config]) :id other))
                (assoc-in [:members target-input 1 :slot-id] other))
        native (analysis/analyze-effective-input ctx owner)
        projection (random-uuid)
        lowered (assoc-in ctx [:bindings projection]
                          {:id projection :fn-id owner :scope-path [edge] :target-path [other]
                           :expression-kind "projection" :projection-scope-path [] :projection-path [config]})
        migrated (analysis/analyze-effective-input lowered owner)]
    (is (contains? (set (:required-addresses native)) [[owner [edge]] [other]]))
    (is (= {:config :text} (get-in native [:public-input :root :type :body])))
    (is (= [[[owner []] [config]]] (:required-addresses migrated)))
    (is (= {:config :text} (get-in migrated [:public-input :root :type])))))


(deftest ambiguous-positional-candidates-require-authored-parameters-test
  (let [{:keys [owner target root callable context]} (fixture)
        ctx (-> context (update-in [:fns target] dissoc :lambda-params)
                (assoc-in [:type-bodies callable] [:fn {:argument :int} :text #{}])
                (update-in [:members root] #(vec (take 1 %))))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Ambiguous"
          (analysis/analyze-effective-input ctx owner)))))


(deftest invocation-parameters-flow-through-shared-identity-value-references-test
  (let [{:keys [owner target target-input item config edge context]} (fixture)
        [helper helper-input helper-field helper-edge] (repeatedly 4 random-uuid)
        ctx (-> context
                (assoc-in [:fns helper] {:input-type-fn-id helper-input})
                (assoc-in [:signatures helper] {:return :text :effects #{}})
                (assoc-in [:members helper-input] [{:slot-id item :position 0} {:slot-id config :position 1}])
                (update-in [:members target-input] conj {:slot-id helper-field :position 2})
                (assoc-in [:fields helper-field] {:id helper-field :name "helper" :required true
                                                  :type-fn-id (:text (ids/primitive-fn-ids))})
                (assoc-in [:bindings helper-edge] {:id helper-edge :fn-id target :scope-path []
                                                   :target-path [helper-field] :expression-kind "ref" :ref-fn-id helper}))
        graph (analysis/analyze-effective-input ctx owner)
        routes (into {} (map (juxt :from :source)) (:input-routes graph))]
    (is (= [[owner [edge]] [item]] (get routes [[owner [edge helper-edge]] [item]])))
    (is (= [[[owner []] [config]]] (:required-addresses graph)))
    (is (= {:config :text} (get-in graph [:public-input :root :type])))))


(deftest fix-style-self-is-an-invocation-parameter-without-a-graph-cycle-test
  (let [{:keys [owner target root callable item config body edge context]} (fixture)
        self-type (random-uuid)
        self [:fn {:argument :any} :any #{}]
        ctx (-> context
                (assoc-in [:type-bodies self-type] self)
                (assoc-in [:type-bodies callable] [:fn {:self self} :text #{}])
                (assoc-in [:fields item :name] "self")
                (assoc-in [:fields item :type-fn-id] self-type)
                (assoc-in [:fns target :lambda-params] [:self])
                (assoc-in [:signatures target :args] {:self self :config :text})
                (update-in [:members root] #(vec (take 1 %))))
        graph (analysis/analyze-effective-input ctx owner)]
    (is (= [:self] (get-in graph [:closures [[owner []] [body]] :parameters])))
    (is (= [[[owner [edge]] [config]]] (:required-addresses graph)))
    (is (= {:body {:config :text}} (get-in graph [:public-input :root :type])))))


(deftest nullable-lookup-parameters-need-every-original-reader
  (let [[root binding-id target body headers] (repeatedly 5 random-uuid)
        wide '[:union :null [:list :any] [:map a :any]]
        narrow '[:union :null [:map b :any]]
        field (fn [scope id type] {:address [[root [scope]] [id]] :type type :name :request :whole-bindable? true})
        matches [(field (random-uuid) body wide) (field (random-uuid) headers narrow) (field (random-uuid) body wide)]
        params {:parameters [:request] :positional {body :request headers :request}}
        row {:id binding-id :ref-fn-id target}
        domain (fn [evidence fields]
                 (#'captures/lookup-domain {:source-scoped-references {binding-id {:row row :original-parameters evidence}}}
                                           {:target-fn-id target :binding-id binding-id} [:request] fields))]
    (is (= narrow (domain params matches)))
    (doseq [evidence [nil (assoc params :parameters [:other])
                      (update params :positional dissoc headers) (assoc-in params [:positional (random-uuid)] :request)]]
      (is (nil? (domain evidence matches))))
    (is (nil? (domain params (assoc-in matches [1 :whole-bindable?] false))))
    (is (nil? (domain params (assoc-in matches [1 :fields] [{:name :extra}]))))))


(deftest a-partial-parameter-route-cannot-use-the-nullable-list-reader-proof
  (let [[owner slot edge] (repeatedly 3 random-uuid)
        first-read {:type '[:union :null [:list a]] :address [[owner []] [slot]] :whole-bindable? true}
        second-read {:type '[:list b] :address [[owner [edge]] [slot]] :whole-bindable? true}]
    (is (#'captures/inferred-unary-readers? [first-read second-read]))
    (is (not (#'captures/inferred-unary-readers? [first-read (assoc second-read :whole-bindable? false)])))
    (is (not (#'captures/inferred-unary-readers? [first-read (update-in second-read [:address 1] conj slot)])))))


(deftest a-value-initializer-cannot-implicitly-capture-its-own-output
  (let [[owner parent child owner-input parent-input text-field edge nested-edge field-id]
        (repeatedly 9 random-uuid)
        text (:text (ids/primitive-fn-ids))
        value-field {:id field-id :name "result" :type-fn-id text :required false}
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id owner-input} parent {:input-type-fn-id parent-input}
                     child {:input-type-fn-id owner-input}}
               :members {owner-input [{:slot-id field-id :position 0}]
                         parent-input [{:slot-id field-id :position 0} {:slot-id text-field :position 1}]}
               :fields {field-id value-field text-field {:id text-field :name "nested" :type-fn-id text :required true}}
               :bindings {edge {:id edge :fn-id owner :scope-path [] :target-path [field-id] :expression-kind "ref" :ref-fn-id parent}
                          nested-edge {:id nested-edge :fn-id parent :scope-path [] :target-path [text-field]
                                       :expression-kind "ref" :ref-fn-id child}}
               :signatures {parent {:args {:result :text :nested :text} :return :text :effects #{}}
                            child {:args {:result :text} :return :text :effects #{}}}})
        graph (analysis/analyze-effective-input ctx owner)
        reads (into {} (map (juxt :from :source)) (:input-routes graph))]
    (is (nil? (reads [[owner [edge]] [field-id]])))
    (is (= [[owner [edge]] [field-id]] (reads [[owner [edge nested-edge]] [field-id]])))
    (is (= :text (get-in graph [:public-input :root :type :result :result])))
    (let [[outer call value] (repeatedly 3 random-uuid)
          nested (-> ctx
                     (assoc-in [:fns outer] {:input-type-fn-id parent-input})
                     (assoc-in [:signatures owner] {:args {:result :text} :return :text :effects #{}})
                     (assoc-in [:bindings call] {:id call :fn-id outer :scope-path [] :target-path [text-field]
                                                 :expression-kind "ref" :ref-fn-id owner})
                     (assoc-in [:bindings value] {:id value :fn-id outer :scope-path [] :target-path [field-id]
                                                  :expression-kind "value" :value-present true :value "other"}))
          routes (:input-routes (analysis/analyze-effective-input nested outer))]
      (is (some #(and (= [[outer [call edge]] [field-id]] (:from %))
                      (= [[outer []] [field-id]] (:source %))) routes)))))


(deftest nearest-resolver-boundary-is-inclusive-only-for-its-children
  (let [[owner outer inner edge field] (repeatedly 5 random-uuid)
        contract {:configured-contract {:fields [{:id field}]}}
        address (fn [path] [[owner path] [field]])
        graph {:scopes {[] contract [outer] contract [outer inner] contract}
               :lexical-boundaries #{[outer] [outer inner] [inner edge]}}
        read-source (fn [g path] (#'captures/source-address g (address path)))
        child [outer inner edge]
        hidden (update graph :scopes dissoc [outer inner])]
    (is (= (address [outer inner]) (read-source graph child)))
    (is (nil? (read-source graph [outer inner])))
    (is (nil? (read-source hidden child)))
    (is (= (address [outer]) (read-source (update hidden :lexical-boundaries disj [outer inner]) child)))
    (is (nil? (read-source (assoc-in graph [:scopes [outer inner] :bindings (address [outer inner])]
                                     {:reference {:mode :value} :binding-id edge}) child)))))


(deftest wide-callable-infers-only-the-uncaptured-parameter
  (let [{:keys [owner target root target-input callable body config context]} (fixture)
        extra (vec (repeatedly 256 random-uuid))
        members (mapv (fn [position id] {:slot-id id :position (+ 2 position)}) (range) extra)
        fields (map-indexed (fn [i id]
                              [id (assoc (get-in context [:fields config]) :id id :name (str "field" i))])
                            extra)
        ctx (-> context
                (update-in [:fns target] dissoc :lambda-params)
                (assoc-in [:type-bodies callable] [:fn {:argument :int} :text #{}])
                (update :fields into fields)
                (update-in [:members root] into members)
                (update-in [:members target-input] into members))
        graph (analysis/analyze-effective-input ctx owner)
        closure (get-in graph [:closures [[owner []] [body]]])]
    (is (= [:item] (:parameters closure)))
    (is (empty? (:external-captures closure)))
    (is (= (into #{[[owner []] [config]]} (map #(vector [owner []] [%])) extra)
           (set (map :source (:captures closure)))))))
