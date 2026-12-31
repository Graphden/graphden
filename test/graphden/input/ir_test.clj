(ns ^:serial graphden.input.ir-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.runtime :as runtime]
    [graphden.input.arguments :as arguments]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.captures :as captures]
    [graphden.input.collection-results :as collection-results]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.input.frame :as frame]
    [graphden.input.ir :as ir]
    [graphden.input.list-builder :as lists]
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.mapped-sequence :as mapped]
    [graphden.input.materialized-record :as materialized-record]
    [graphden.input.migration :as migration]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.ring-arguments :as ring]
    [graphden.input.runtime :as input]
    [graphden.input.surface :as surface]
    [graphden.input.text-record :as text-record]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.input.variables :as variables]
    [graphden.input.zipmap-abi :as zipmap]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.lookup :as lookup-fixture]
    [graphden.types.reference :as reference]
    [graphden.types.validator :as validator]))


(deftest only-the-checked-pure-cohort-selector-uses-local-memoization
  (let [id (ids/fn-id "web.crud" :_project-graph-cohort)
        scope [(random-uuid) []]
        cohort {:rows [:list {:id :uuid :name [:union :null :text]
                              :namespace-id [:union :null :uuid] :description [:union :null :text]}]
                :paths [:map :uuid :text] :limit [:refine :int [:>= 0]]}
        pure [:fn {:cohort cohort} {:ids [:list :uuid] :truncated? :bool} #{} :unknown]
        args {:selector pure :namespaces? :bool :capped? :bool}
        abi {:base-fn-id id
             :root-entry {:fn-id id :namespace "web.crud" :name :_project-graph-cohort :eager-callbacks #{:selector}
                          :args args :return {:fns [:list [:map :keyword :any]] :truncated? :bool}
                          :effects #{:db}}
             :argument-paths (into {} (map (fn [name] [name [(ids/slot-id id name)]])) (keys args))}
        analysis {:scopes {[] {:signature-source abi}}}
        proved? (fn [model path callable]
                  (#'ir/local-eager-callback? model {scope abi} [scope path] callable))
        selection [(ids/slot-id id :selector)]]
    (is (proved? analysis selection pure))
    (is (not (proved? analysis selection (assoc pure 3 #{:db}))))
    (is (not (proved? analysis [(ids/slot-id id :namespaces?)] pure)))
    (is (not (proved? (assoc-in analysis [:scopes [] :signature-source :base-fn-id] (random-uuid))
                      selection pure)))))


(deftest a-native-filter-memoizes-each-whole-positional-reader-by-cell
  (let [owner (random-uuid)
        scope [owner []]
        native (ids/fn-id "core.hof" :filter)
        pred [(ids/slot-id native :pred)]
        abi {:base-fn-id native
             :root-entry {:fn-id native :namespace "core.hof" :name :filter :collection-op :filter-items
                          :args '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                          :return '[:list a] :effects #{}}
             :argument-paths {:pred pred :coll [(ids/slot-id native :coll)]}}
        analysis {:scopes {[] {:signature-source abi}}}
        readers (mapv (fn [_] [[owner [(random-uuid)]] [(random-uuid)]]) (range 2))
        sites (mapv #(hash-map :target % :parameter :item :value-path []) readers)
        callback [:fn {:item :any} :bool #{} :unknown]
        prove (fn [type call-sites]
                (#'ir/opaque-walk-arguments analysis {scope abi} [scope pred] type [:item] call-sites))]
    (is (= readers (prove callback sites)))
    (is (nil? (prove (assoc callback 3 #{:db}) sites)))
    (is (nil? (prove callback (assoc-in sites [1 :value-path] [:nested]))))))


(deftest native-projections-retain-the-invocation-cell-for-large-pure-callback-inputs
  (doseq [[module op slot data args result]
          [["core.hof" :map :func :coll
            '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b]]
           ["core.collections" :update-vals :f :m
            '{:f [:fn {:value v} w :any :unknown] :m [:union :null [:map a :any]]} :any]]]
    (let [owner (random-uuid)
          scope [owner []]
          native (ids/fn-id module op)
          argument [(ids/slot-id native slot)]
          abi {:base-fn-id native
               :root-entry {:fn-id native :namespace module :name op :collection-op ({:map :transform-items :update-vals :transform-values} op) :args args :return result :effects #{}}
               :argument-paths {slot argument data [(ids/slot-id native data)]}}
          analysis {:scopes {[] {:signature-source abi}}}
          reader [[owner [(random-uuid)]] [(random-uuid)]]
          call-sites [{:target reader :parameter :item :value-path []}]
          callback [:fn {:item [:map :keyword :any]} :any #{} :unknown]
          prove (fn [model callable]
                  (#'ir/opaque-walk-arguments model {scope abi} [scope argument] callable [:item] call-sites))]
      (is (= [reader] (prove analysis callback)))
      (is (nil? (prove analysis (assoc callback 3 #{:db}))))
      (is (nil? (prove (assoc-in analysis [:scopes [] :signature-source :base-fn-id] (random-uuid))
                       callback))))))


(deftest type-defaults-cross-only-the-checked-immediate-callback-argument
  (let [[owner callback-id field source-id] (repeatedly 4 random-uuid)
        scope [owner []]
        child [owner [callback-id]]
        source [scope [source-id]]
        target [child [field]]
        native (ids/fn-id "core.hof" :filter)
        body [scope [(ids/slot-id native :pred)]]
        collection [scope [(ids/slot-id native :coll)]]
        type [:union :keyword :text [:list :any] [:map :keyword :any]]
        aliases {:id field :type type :type-id (ids/fn-id "core.refinements" :type-expression) :required false}
        signature {:base-fn-id native :root-entry {:namespace "core.hof" :name :filter :collection-op :filter-items :fn-id native
                                                   :args '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                                                   :return '[:list a] :effects #{}}
                   :argument-paths {:pred (second body) :coll (second collection)}}
        analysis {:scopes {[] {:signature-source signature}
                           [callback-id] {:configured-contract {:fields [aliases]}}}}
        expressions {source {:op :invoke :type type}
                     target {:op :supplied :type type :default-source source}}
        check #(#'ir/immediate-default-reader? %1 %2 %3 target)]
    (is (check analysis expressions body))
    (is (not (check analysis expressions collection)))
    (is (not (check (assoc-in analysis [:scopes [] :signature-source :root-entry :effects] #{:db}) expressions body)))
    (is (not (check (assoc-in analysis [:scopes [callback-id] :configured-contract :fields 0 :required] true)
                    expressions body)))
    (is (not (check analysis (assoc-in expressions [target :default] nil) body)))
    (is (not (check analysis (assoc-in expressions [source :type] :any) body)))))


(deftest external-capture-follows-only-a-checked-synchronous-callback
  (let [[owner binding-id field callback] (repeatedly 4 random-uuid)
        parent [owner []]
        inner [owner [binding-id]]
        target [inner [field]]]
    (doseq [[ns-label native arm args returned]
            [["core.system" :try :body '{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]} '[:union a b]]
             ["core.system" :try :on-throw '{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]} '[:union a b]]
             ["core.hof" :map :func '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b]]
             ["core.hof" :filter :pred '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]} '[:list a]]
             ["core.system" :call :func '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b]]]
      (let [id (ids/fn-id ns-label native)
            argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
            signature {:base-fn-id id :argument-paths argument-paths
                       :root-entry {:namespace ns-label :name native :fn-id id :effects #{} :args args :return returned
                                    :control-op ({:try :catch-error :call :apply-one} native)
                                    :collection-op ({:map :transform-items :filter :filter-items} native)}}
            address [parent (argument-paths arm)]
            routes {[:handler arm] {:kind :reference-inputs :reference-mode :graph-callable
                                    :result-address address :input-scope inner
                                    :target-fn-id callback :reference-binding-id binding-id}}
            expressions {address {:op :closure :scope inner :target-id callback :binding-id binding-id}}
            analysis {:scopes {[] {:signature-source signature}}
                      :closures {address {:external-captures [{:target target :value-path []}]}}}
            follow #(#'ir/external-reader-scope % routes expressions [:handler] [:handler arm :payload] parent target)]
        (is (= inner (follow analysis)))
        (is (nil? (follow (assoc-in analysis [:closures address :external-captures] []))))
        (is (nil? (follow (assoc-in analysis [:scopes [] :signature-source :root-entry :effects] #{:db}))))))))


(deftest nested-record-readers-use-only-declared-inputs
  (let [[owner handler callback reader field] (repeatedly 5 random-uuid)
        frame [owner [handler]]
        scope [owner [handler callback]]
        target [[owner [handler callback reader]] [field]]
        request-type [:union :null {:query-string [:union :null :text]}]
        published (random-uuid)
        alternate (random-uuid)
        analysis {::ir/declarations {published {:id published} alternate {:id alternate}} :scopes {[handler callback reader]
                                                                                                   {:configured-contract {:fields [{:id field :name :payload :type request-type}]}}}}
        owners {target [{:frame frame :parameter :payload :value-path []}]}
        expressions {target {:op :supplied :type request-type}}
        capture {:target target :value-path [:payload]}
        check (fn [id owners]
                (#'ir/enclosing-record-reader
                 (assoc-in analysis [:scopes [handler callback reader] :configured-contract :fields 0 :type-id] id)
                 owners expressions {} scope capture))]
    (is (= [target frame] (check published owners)))
    (is (= [target frame] (check alternate owners)))
    (is (nil? (check (random-uuid) owners)))
    (is (nil? (check published (update owners target conj {:frame frame :parameter :payload :value-path []}))))))


(deftest a-whole-parameter-remains-in-its-supplying-callback-frame
  (let [[root outer inner reader-id field sibling] (repeatedly 6 random-uuid)
        frame [root [outer]]
        callback [root [outer inner]]
        reader [root [outer inner reader-id]]
        target [reader [field]]
        analysis {:scopes {(second reader) {:configured-contract {:fields [{:id field :name :item :type :any}]}}}}
        owner {:frame frame :parameter :item :value-path []}
        owners {target [owner]}
        expressions {target {:op :supplied :type :any}}
        capture {:target target :value-path [:value :item]}
        check (fn [owners expressions exposed scope capture]
                (#'ir/enclosing-supplied-parameter analysis owners expressions exposed scope capture))]
    (is (= [target frame] (check owners expressions {} callback capture)))
    (is (= [target frame] (check owners expressions {} reader capture)))
    (is (nil? (check (update owners target conj owner) expressions {} callback capture)))
    (is (nil? (check owners (assoc-in expressions [target :default-source] target) {} callback capture)))
    (is (nil? (check owners expressions {target [[[:item] {:kind :input-field}]]} callback capture)))
    (is (nil? (check owners expressions {} [root [outer sibling]] capture)))
    (is (nil? (check owners expressions {} callback (assoc capture :value-path [:other]))))))


(deftest routed-reference-index-checks-require-the-original-input-and-value-edge
  (let [[owner invocation reader field target relay] (repeatedly 6 random-uuid)
        scope [owner []]
        source [scope [field]]
        child [owner [invocation]]
        reader-scope [owner [reader]]
        address [reader-scope [field]]
        relayed [reader-scope [relay]]
        analysis {:input-routes [{:from address :source source :role :capture :via reader}]
                  :scopes {[] {:bindings {source {:binding-id invocation
                                                  :expression {:kind :ref :fn-id target}
                                                  :reference {:mode :value}}}}
                           [invocation] {:fn-id target}}}
        expressions {source {:op :invoke :scope child :target-id target :binding-id invocation}
                     address {:op :read :source source}}
        check #'ir/routed-reference-index-read
        dictionary [:map :uuid :any]
        ids [:list :uuid]
        dict-expressions (assoc-in expressions [address :type] dictionary)
        list-expressions (assoc-in expressions [address :type] ids)]
    (is (= dictionary (check analysis dict-expressions address dictionary)))
    (is (= ids (mapped/computed-list-type (check analysis list-expressions address ids))))
    (let [projection {:expression {:kind :projection :scope reader-scope :path [field]}
                      :expected-type ids
                      :reference {:mode :projection :source address :actual-type ids}}
          checked (assoc-in analysis [:scopes [reader] :bindings relayed] projection)
          expressions (assoc list-expressions relayed {:op :read :source address :type ids})]
      (is (= ids (mapped/computed-list-type (check checked expressions relayed ids))))
      (is (nil? (check analysis expressions relayed ids))))
    (is (nil? (check (assoc-in analysis [:input-routes 0 :via] invocation) dict-expressions address dictionary)))
    (is (nil? (check (assoc-in analysis [:scopes [] :bindings source :reference :mode] :identity)
                     list-expressions address ids)))
    (is (nil? (check analysis (assoc-in dict-expressions [address :nil-when-absent?] true) address dictionary)))))


(deftest routed-reference-index-recognizes-the-active-original-capture
  (let [[owner handler edge invocation reader field target carrier] (repeatedly 8 random-uuid)
        scope [owner [edge]]
        source [scope [field]]
        child [owner [edge invocation]]
        reader-scope [owner [edge reader]]
        address [reader-scope [field]]
        type [:list :uuid]
        id (migration/derived-id :callback-envelope-original-read handler [reader] [field])
        receipt (callback-map/declaration edge owner carrier #{id} {})
        row {:id id :fn-id handler :expression-kind "projection" :scope-path [reader]
             :target-path [field] :value-present false :projection-path [field] :projection-scope-path []}
        checking {:binding-id id :origin-fn-id handler :expected-type type
                  :expression {:kind :projection :scope scope :path [field]}
                  :reference {:mode :projection :source source :actual-type [:list :any]}}
        analysis {:graphden.input.ir/input-bindings {id row}
                  :graphden.input.ir/declarations {handler {:constraint receipt}}
                  :projections [{:from address :source source :actual-type [:list :any]}]
                  :scopes {[edge] {:bindings {source {:binding-id invocation
                                                      :expression {:kind :ref :fn-id target}
                                                      :reference {:mode :value}}}}
                           [edge invocation] {:fn-id target}
                           [edge reader] {:bindings {address checking}}}}
        expressions {source {:op :invoke :scope child :target-id target :binding-id invocation}
                     address {:op :read :source source :type type}}
        check (fn [analysis]
                (mapped/computed-list-type
                  (#'ir/routed-reference-index-read analysis expressions address type)))]
    (is (= type (check analysis)))
    (is (nil? (check (dissoc analysis :projections))))
    (is (nil? (check (assoc-in analysis [:projections 0 :actual-type] :any))))
    (is (nil? (check (dissoc analysis :graphden.input.ir/declarations))))
    (is (nil? (check (assoc-in analysis [:graphden.input.ir/input-bindings id :scope-path] [invocation]))))))


(deftest merge-checks-generated-maps-as-the-elements-are-demanded
  (let [[owner edge] (repeatedly 2 random-uuid)
        scope [owner []]
        child [owner [edge]]
        merge-id (ids/fn-id "demo" :combine)
        path [(ids/slot-id merge-id :inputs)]
        address [scope path]
        analysis {:dependencies [{:from address :to child :mode :value}]
                  :scopes {[] {:signature-source {:base-fn-id merge-id
                                                  :root-entry {:fn-id merge-id :namespace "demo" :name :combine :effects #{} :map-merge-arg :inputs
                                                               :args '{:inputs [:list [:union :null [:map k :any]]]}
                                                               :return [:map :any :any]}
                                                  :argument-paths {:inputs path}}}
                           [edge] {:signature-source {:generated-list {:owner-id owner}}}}}
        type '[:list [:union :null [:map a :any]]]
        checked [:list [:union :null [:map :any :any]]]
        read-type #'ir/open-map-read]
    (is (= checked (mapped/computed-list-type (read-type analysis {} address type :invoke))))
    (is (= checked (read-type (dissoc analysis :dependencies) {} address type :invoke)))))


(deftest native-materialized-record-list-keeps-its-element-validator
  (let [[owner edge field] (repeatedly 3 random-uuid)
        native (ids/fn-id "fixture" :rows)
        address [[owner []] [field]]
        producer [owner [edge]]
        expected [:list {:path :text :actual :any}]
        abi {:base-fn-id native :argument-paths {}
             :root-entry {:fn-id native :namespace "fixture" :name :rows :args {} :effects #{}
                          :return expected :materialized-result? true}}
        binding {:binding-id edge :expression {:kind :ref :fn-id native} :expected-type expected
                 :reference {:mode :value :actual-type expected}}
        analysis {:scopes {[] {:bindings {address binding}}
                           [edge] {:fn-id native :signature-source abi :signature {:return expected}}}}
        expressions {address {:op :invoke :scope producer :target-id native :binding-id edge :type expected}}
        proof #(#'ir/invoked-materialized-record-type % expressions %2 address expected)
        check (validator/build (proof analysis {producer abi}))]
    (is (= [{:path "items[0]" :actual 3}] (check [{:path "items[0]" :actual 3}])))
    (is (thrown? clojure.lang.ExceptionInfo (check [{:path 4 :actual 3}])))
    (is (nil? (proof (update-in analysis [:scopes [edge] :signature-source :root-entry] dissoc :materialized-result?)
                     {producer (update abi :root-entry dissoc :materialized-result?)})))))


(deftest computed-hiccup-children-keep-a-lazy-element-check
  (let [owner (random-uuid)
        native (ids/fn-id "web.html" :hiccup)
        path [(ids/slot-id native :children)]
        address [[owner []] path]
        expected [:list [:union :null :text [:list :any]]]
        analysis {:scopes {[] {:declared-contract {:fields [{:id (first path) :type expected}]}
                               :signature-source {:base-fn-id native :argument-paths {:children path}
                                                  :root-entry {:fn-id native :namespace "web.html" :name :hiccup
                                                               :args {:children [:list :hiccup-node]}}}
                               :bindings {address {:reference {:mode :value :actual-type expected}}}}}}
        check #(#'ir/field-read-type % {} address expected :invoke)]
    (is (= expected (mapped/computed-list-type (check analysis))))
    (is (= expected (check (assoc-in analysis [:scopes [] :bindings address :reference :actual-type] [:list :any]))))
    (let [id (ids/fn-id "core.collections" :list)
          edge (random-uuid)
          child [owner [edge]]
          abi {:base-fn-id id :argument-paths {:items [(ids/slot-id id :items)]}
               :root-entry {:fn-id id :namespace "core.collections" :name :list :collection-op :build-list
                            :args {:items [:list :any]} :return [:list :any] :effects #{}}}
          producer (-> analysis
                       (assoc-in [:scopes [] :bindings address]
                                 {:binding-id edge :expression {:kind :ref :fn-id id}
                                  :reference {:mode :value :actual-type [:list :any]}})
                       (assoc-in [:scopes [edge]] {:fn-id id :signature-source abi}))
          expressions {address {:op :invoke :scope child :target-id id :binding-id edge :type expected}}
          proof #(#'ir/hiccup-list-read producer % {child abi} address expected)
          guard (mapped/build-check (proof expressions))
          children (guard (cons "hello" (lazy-seq (list {:bad true}))))]
      (is (= "hello" (first children)))
      (is (thrown? clojure.lang.ExceptionInfo (second children)))
      (is (nil? (proof (assoc-in expressions [address :binding-id] (random-uuid))))))))


(deftest captured-request-keeps-extra-keys-at-the-native-nested-lookup
  (let [[owner invocation request key-param] (repeatedly 4 random-uuid)
        root [owner []]
        scope [owner [invocation]]
        get-in-id (ids/fn-id "core.collections" :get-in)
        paths (into {} (map (fn [port] [port [(ids/slot-id get-in-id port)]])) [:map :path :default])
        address [scope (:map paths)]
        source [root [request]]
        domain {:uri :text}
        native {:base-fn-id get-in-id :argument-paths paths
                :root-entry {:fn-id get-in-id :namespace "core.collections" :name :get-in :lookup-mode :path
                             :args '{:map [:union :null [:map a :any]]
                                     :path [:list [:union :int :keyword :text]] :default :any}
                             :return :any :effects #{}}}
        args {:expression {:kind :projection :scope root :path [request]}
              :reference {:mode :projection :source source}}
        analysis {:scopes {[] {:bindings {source {:expression {:kind :ref}
                                                  :reference {:mode :value}}}}
                           [invocation] {:signature-source native :bindings {address args}}}}
        expressions {source {:op :invoke :type domain} address {:op :read :source source :type domain}}
        obligation {:kind :container-type :trigger :container-materialization :address address
                    :expected-type [:union :null [:map (variables/type-in-scope scope 'a) :any]]}
        check #'ir/selected-lookup-record?]
    (is (check analysis expressions {scope native} #{source} obligation))
    (is (check analysis expressions {scope native} #{source} (assoc obligation :expected-type domain)))
    (is (not (check analysis expressions {scope native} #{} obligation)))
    (is (not (check analysis expressions {scope native} #{source}
                    (assoc obligation :expected-type [:union :null [:map :text :any]]))))
    (is (not (check analysis (assoc-in expressions [address :source] [root [key-param]])
                    {scope native} #{source} obligation)))
    (let [request {:uri "/api/entities/fn" :path-params {:type "fn"}}]
      (is (identical? request ((validator/build domain) request))))))


(deftest captured-form-data-keeps-the-declared-collection-check
  (let [address [[(random-uuid) []] [(random-uuid)]]
        domain [:union :null [:list :any] [:map :any :any] [:set :any]]
        check (validator/build domain)
        unread (lazy-seq (throw (ex-info "Form-data elements were forced" {})))]
    (is (= domain (#'ir/field-read-type {} {} address domain :read)))
    (is (identical? unread (check unread)))
    (is (= #{:selected} (check #{:selected})))
    (is (thrown? clojure.lang.ExceptionInfo (check "not form data")))))


(deftest projected-defaults-read-one-cell-on-demand
  (let [root [:root []]
        child [:root [:producer]]
        source [root [:source]]
        left [root [:left]]
        right [root [:right]]
        expressions {source {:op :invoke :scope child :target-id :producer :type :text}
                     left {:op :supplied :type :text :default-source source}
                     right {:op :supplied :type :text :default-source source}}
        calls (atom 0)
        scopes {root {:argument-paths {:left [:left] :right [:right]}
                      :impl (fn [args _] [(runtime/resolve-arg args :left) (runtime/resolve-arg args :right)])}
                child {:argument-paths {} :impl (fn [_ _] (swap! calls inc) "computed")}}
        program (ir/presence-program {:expressions expressions :root-scope root})
        plan {:root-scope root :expressions expressions :scopes scopes
              :frame-layouts {root {:scopes [root child] :presence-program program :parameters #{left right}}}}
        instantiate (fn [supplied captures] (frame/instantiate plan {} supplied captures {}))]
    (let [invocation (instantiate {} {})]
      (is (zero? @calls))
      (is (= ["computed" "computed"] (frame/invoke-root invocation {})))
      (is (= 1 @calls)))
    (let [invocation (instantiate {left nil right nil} {right (input/value-cell "captured")})]
      (is (= [nil "captured"] (frame/invoke-root invocation {})))
      (is (= 1 @calls)))))


(deftest forwarded-supplied-dictionaries-retain-the-precise-port-check
  (let [[owner field port binding-id] (repeatedly 4 random-uuid)
        scope [owner []] source [scope [field]] target [scope [port]]
        domain [:union :null [:map :text :text]]
        expressions {source {:op :supplied :type domain :default nil}
                     target {:op :read :type domain :source source}}
        binding {:binding-id binding-id :expected-type domain
                 :expression {:kind :projection :scope scope :path [field]}
                 :reference {:mode :projection :source source :actual-type domain}}
        analysis {:scopes {[] {:declared-contract {:fields [{:id field :type domain}]}
                               :bindings {target binding}}}}
        read-type (fn [[graph cells at expected]] (#'ir/projected-checked-read-type graph cells {} at expected))
        check (read-type [analysis expressions target domain])]
    (is (= domain check))
    (doseq [value [nil {} {"X-Header" "value"}]]
      (is (= value (validator/validate! check value))))
    (doseq [value [false {"X-Header" 42} {:X-Header "value"}]]
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! check value))))
    (doseq [changed [(assoc-in expressions [source :op] :record)
                     (assoc-in expressions [source :type] :any)
                     (assoc-in expressions [source :optional-native-read?] true)
                     (assoc-in expressions [target :source] [[owner [binding-id]] [field]])]]
      (is (nil? (read-type [analysis changed target domain]))))
    (doseq [changed [(assoc-in analysis [:scopes [] :bindings target :reference :actual-type] :any)
                     (assoc-in analysis [:scopes [] :bindings target :reference :source] target)
                     (assoc-in analysis [:scopes [] :bindings target :expression :path] [port])
                     (assoc-in analysis [:scopes [] :declared-contract :fields 0 :type] :any)]]
      (is (nil? (read-type [changed expressions target domain]))))
    (let [reader [[owner [binding-id]] [(random-uuid)]]
          path [:scopes [binding-id] :bindings reader]
          projected (-> binding
                        (assoc-in [:expression :path] [port])
                        (assoc-in [:reference :source] target))
          graph (assoc-in analysis path projected)
          cells (assoc expressions reader {:op :read :type domain :source target})]
      (is (= domain (read-type [graph cells reader domain])))
      (is (nil? (read-type [(assoc-in graph (conj path :expected-type) :any) cells reader domain])))
      (is (nil? (read-type [graph (assoc-in cells [target :op] :record) reader domain]))))))


(deftest projected-stored-list-invocations-retain-element-checks
  (let [[owner target writer field port] (repeatedly 5 random-uuid)
        root [owner []]
        producer [owner [writer]]
        source [root [field]]
        reader [root [port]]
        list-type [:list :text]
        optional-list [:union :null list-type]
        binding {:id writer :fn-id owner :target-path [field] :expression-kind "ref" :ref-fn-id target}
        expressions {source {:op :invoke :type list-type :target-id target :binding-id writer :scope producer}
                     reader {:op :read :type optional-list :source source}}
        analysis {::ir/input-bindings {writer binding}
                  :scopes {[] {:declared-contract {:fields [{:id field :type list-type}]}
                               :bindings {source {:binding-id writer :origin-fn-id owner :expected-type list-type
                                                  :expression {:kind :ref :fn-id target}
                                                  :reference {:mode :value :actual-type list-type}}
                                          reader {:expression {:kind :projection :scope root :path [field]}
                                                  :reference {:mode :projection :source source}}}}
                           [writer] {:fn-id target :signature {:return list-type}
                                     :signature-source {:root-entry {:args {}}}}}}
        check (fn [graph expected]
                (let [cells (assoc-in expressions [reader :type] expected)]
                  (get (#'ir/projected-stored-list-read graph cells {} reader expected) :type)))]
    (let [id (ids/fn-id "core.collections" :vec)
          abi {:base-fn-id id :argument-paths {:coll [(ids/slot-id id :coll)]}
               :root-entry {:fn-id id :namespace "core.collections" :name :vec :collection-op :realize-vector :effects #{}
                            :args '{:coll [:list a]} :return '[:list a]}}
          graph (-> analysis
                    (assoc-in [:scopes [] :bindings source :expected-type] :any)
                    (assoc-in [:scopes [writer] :signature-source] abi))
          cells (assoc-in expressions [source :type] :any)
          read-vector #(#'ir/projected-vector-read %1 %2 {producer abi} reader optional-list)]
      (is (= list-type (read-vector graph cells)))
      (is (nil? (read-vector graph (assoc-in cells [source :binding-id] (random-uuid)))))
      (is (nil? (read-vector (assoc-in graph [:scopes [writer] :signature :return] [:list :int]) cells)))
      (is (nil? (read-vector (assoc-in graph [:scopes [writer] :signature-source :root-entry :effects] #{:db}) cells))))
    (let [domain [:list :jsonb]
          model (-> analysis
                    (assoc-in [:scopes [] :declared-contract :fields 0 :type] :sequence)
                    (assoc-in [:scopes [] :bindings source :expected-type] :sequence)
                    (assoc-in [:scopes [] :bindings source :reference :actual-type] :any)
                    (assoc-in [:scopes [writer] :signature :return] :any)
                    (assoc-in [:scopes [] :bindings reader :expected-type] domain)
                    (assoc-in [:scopes [] :bindings reader :reference :actual-type] [:list :any]))
          cells (-> expressions (assoc-in [source :type] :sequence) (assoc-in [reader :type] domain))
          proof #(#'ir/projected-sequence-result %1 %2 reader source domain)]
      (is (= :jsonb (:type (proof model cells))))
      (is (nil? (proof (assoc-in model [:scopes [writer] :signature :return] :text) cells)))
      (is (nil? (proof model (assoc-in cells [reader :type] :any))))
      (is (nil? (proof (assoc-in model [:scopes [] :bindings reader :reference :actual-type] [:list :text]) cells))))
    (doseq [input-alias [:sequence optional-list]]
      (let [model (-> analysis
                      (assoc-in [:scopes [] :bindings reader :reference :actual-type] list-type)
                      (assoc-in [:scopes [] :bindings source :expected-type] input-alias)
                      (assoc-in [:scopes [] :declared-contract :fields 0 :type] input-alias))
            cells (assoc-in expressions [source :type] input-alias)
            proof #(#'ir/projected-sequence-result %1 %2 reader source list-type)]
        (is (= :text (:type (proof model cells))))
        (is (nil? (proof model (assoc-in cells [source :binding-id] (random-uuid)))))
        (is (nil? (proof (assoc-in model [:scopes [writer] :signature :return] [:list :int]) cells)))
        (is (nil? (proof (assoc-in model [:scopes [] :bindings reader :reference :actual-type] :any) cells)))))
    (doseq [expected [list-type optional-list]]
      (is (= :text (check analysis expected)))
      (is (nil? (check (assoc-in analysis [:scopes [writer] :signature :return] [:list :int]) expected)))
      (is (nil? (check (assoc-in analysis [:scopes [] :bindings reader :reference :source] reader) expected))))))


(deftest stored-path-vectors-retain-their-shallow-element-contract
  (let [[owner writer field] (repeatedly 3 random-uuid)
        address [[owner []] [field]]
        expected [:list [:union :int :keyword :text]]
        check (fn [value row-value]
                (let [row {:id writer :fn-id owner :target-path [field] :expression-kind "value"
                           :value-present true :value row-value}
                      bound {:binding-id writer :origin-fn-id owner :expected-type expected
                             :reference {:mode :literal :actual-type [:list :any]}}
                      analysis {::ir/input-bindings {writer row} :scopes {[] {:bindings {address bound}}}}]
                  (#'ir/stored-list-read analysis {address {:op :literal :type expected :value value}} {} address expected)))]
    (is (= expected (check [:headers "Connection"] [:headers "Connection"])))
    (is (nil? (check [:headers nil] [:headers nil])))
    (is (nil? (check [:headers "Connection"] [:headers "Accept"])))))


(deftest materialized-keyword-map-list-retains-its-complete-element-check
  (let [domain [:list [:map :keyword :any]]
        nested (lazy-seq (throw (ex-info "Unexpected force" {})))
        check #(#'ir/checked-stored-list-literal? % domain)]
    (is (check [{:a 1 :nested nested} {:b "x"}]))
    (is (nil? (check (lazy-seq (list {:a 1})))))
    (is (nil? (check [{:a 1} nil])))
    (is (false? (check [{:a 1} {"b" 2}])))
    (is (not (realized? nested)))))


(deftest projected-hiccup-literals-retain-the-complete-list-validator
  (let [[owner writer field port] (repeatedly 4 random-uuid)
        root [owner []]
        source [root [field]]
        reader [root [port]]
        domain [:list [:union :bool :float :hiccup-raw-string :int :null :text [:list :any]]]
        check (fn [value row-value path]
                (let [row {:id writer :fn-id owner :target-path [field] :expression-kind "value"
                           :value-present true :value row-value}
                      expressions {source {:op :literal :type domain :value value}
                                   reader {:op :read :type domain :source source}}
                      bindings {source {:binding-id writer :origin-fn-id owner :expected-type domain
                                        :expression {:kind :value :value value}
                                        :reference {:mode :literal :actual-type [:list :any]}}
                                reader {:expression {:kind :projection :scope root :path path}
                                        :reference {:mode :projection :source source}}}
                      model {::ir/input-bindings {writer row} :scopes {[] {:bindings bindings}}}]
                  (#'ir/projected-stored-list-read model expressions {} reader domain)))
        deferred (lazy-seq (throw (ex-info "Unexpected force" {})))
        custom (reify clojure.lang.IPersistentVector
                 (seq [_] (throw (ex-info "Unexpected traversal" {})))

                 (count [_] (throw (ex-info "Unexpected count" {}))))
        head [[:meta {:charset "utf-8"}] nil 1.0 "title" [:span deferred]]
        validated (check head head [field])]
    (is (= domain validated))
    (is (identical? head (validator/validate! validated head)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! validated (conj head :invalid))))
    (doseq [value [deferred custom [deferred] [custom] (conj head :invalid)]]
      (is (nil? (check value value [field]))))
    (is (nil? (check head (assoc head 4 [:span []]) [field])))
    (is (nil? (check head head [port])))
    (is (not (realized? deferred)))))


(deftest native-lookup-checks-a-dictionary-selected-from-a-typed-record
  (let [[owner writer] (repeatedly 2 random-uuid)
        root [owner []]
        producer [owner [writer]]
        native (ids/fn-id "core.collections" :get)
        paths (into {} (map #(vector % [(ids/slot-id native %)])) [:coll :key :default])
        address [root (:coll paths)]
        source [producer (:coll paths)]
        key [producer (:key paths)]
        dict [:map :any :any]
        expected [:union :null [:list :any] [:map :any :any] [:set :any]]
        abi {:base-fn-id native :argument-paths paths
             :root-entry {:fn-id native :namespace "core.collections" :name :get :lookup-mode :key :effects #{} :return :any
                          :args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}}}
        call {:kind :ref :fn-id native}
        analysis {:scopes {[] {:signature-source abi
                               :bindings {address {:binding-id writer :expression call :expected-type expected
                                                   :reference {:mode :value :actual-type dict}}}}
                           [writer] {:fn-id native :signature-source abi :signature {:return dict}
                                     :bindings {source {:reference {:mode :projection :actual-type {:headers dict}}}}}}}
        expressions {address {:op :invoke :type expected :scope producer :target-id native :binding-id writer}
                     key {:op :literal :value :headers}}
        check #(collection-results/lookup-map-result %1 %2 {root abi producer abi} address expected)]
    (is (= dict (check analysis expressions)))
    (is (nil? (check analysis (assoc-in expressions [key :value] :body))))
    (is (= [:union :null dict]
           (check (assoc-in analysis [:scopes [writer] :bindings source :reference :actual-type :headers]
                            [:union :null dict]) expressions)))
    (is (nil? (check (assoc-in analysis [:scopes [writer] :bindings source :reference :actual-type :headers]
                               [:union :text dict]) expressions)))))


(deftest native-containment-checks-the-map-materialized-by-zipmap
  (let [[owner writer] (repeatedly 2 random-uuid)
        root [owner []]
        producer [owner [writer]]
        native (ids/fn-id "core.collections" :contains?)
        zipper (ids/fn-id "core.collections" :zipmap)
        host-abi (fn [id name args result]
                   {:base-fn-id id :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
                    :root-entry {:fn-id id :namespace "core.collections" :name name :collection-op (when (= name :contains?) :has-key) :lookup-mode (when (= :get name) :key)
                                 :args args :return result :effects #{}}})
        reader (host-abi native :contains? '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any} :bool)
        zip (assoc-in (host-abi zipper :zipmap '{:keys [:list k] :vals [:list v]} '[:map k v]) [:root-entry :collection-op] :pair-lists)
        address [root (get-in reader [:argument-paths :coll])]
        dict [:map :any :any]
        expected [:union :null [:list :any] dict [:set :any]]
        bound {:binding-id writer :expression {:kind :ref :fn-id zipper} :expected-type expected
               :reference {:mode :value :actual-type dict}}
        analysis {:scopes {[] {:signature-source reader :bindings {address bound}}
                           [writer] {:fn-id zipper :signature-source zip :signature {:return dict}}}}
        expressions {address {:op :invoke :type expected :scope producer :target-id zipper :binding-id writer}}
        check #(collection-results/lookup-map-result %1 expressions %2 address expected)
        scopes {root reader producer zip}]
    (let [getter (host-abi (ids/fn-id "core.collections" :get) :get
                           '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any)
          port [root (get-in getter [:argument-paths :coll])]
          actual [:map :keyword [:union :numeric [:list [:map :keyword :any]]]]
          domain [:union :null [:list :any] [:map :keyword :any] [:set :any]]
          graph (-> analysis
                    (assoc-in [:scopes [] :signature-source] getter)
                    (assoc-in [:scopes [] :bindings] {port (-> bound (assoc :expected-type domain)
                                                               (assoc-in [:reference :actual-type] actual))})
                    (assoc-in [:scopes [writer] :signature :return] actual))
          cells {port (assoc (expressions address) :type domain)}
          read-map #(collection-results/lookup-map-result % cells {root getter producer zip} port domain)]
      (is (= [:map :keyword :any] (read-map graph)))
      (is (nil? (read-map (assoc-in graph [:scopes [writer] :signature :return] dict))))
      (is (nil? (read-map (assoc-in graph [:scopes [] :bindings port :binding-id] (random-uuid)))))
      (is (nil? (read-map (assoc-in graph [:scopes [writer] :signature-source :root-entry :effects] #{:db})))))
    (is (= dict (check analysis scopes)))
    (is (= {"editor.js" "editor.js"} (validator/validate! dict {"editor.js" "editor.js"})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! dict #{"editor.js"})))
    (is (nil? (check (assoc-in analysis [:scopes [writer] :signature :return] :any) scopes)))
    (is (nil? (check analysis (assoc-in scopes [producer :root-entry :effects] #{:db}))))))


(deftest native-identity-consumes-an-exact-forwarded-public-record
  (let [[owner parent writer field member] (repeatedly 5 random-uuid)
        native (ids/fn-id "core.logic" :const)
        scope [owner [writer]]
        path [(ids/slot-id native :value)]
        address [scope path]
        relayed [scope [field]]
        source [[owner [parent]] [field]]
        leaf [[owner [parent]] [field member]]
        type {:value [:union :text [:map :keyword :any]]}
        abi {:base-fn-id native :argument-paths {:value path}
             :root-entry {:fn-id native :namespace "core.logic" :name :const :constructor-kind :reference
                          :args '{:value a} :return 'a :effects #{}}}
        projection (fn [[scope path :as source]]
                     {:expected-type type :expression {:kind :projection :scope scope :path path}
                      :reference {:mode :projection :actual-type type :source source}})
        node {:signature-source abi :signature {:return type} :configured-contract {:fields [{:id field :type type}]}
              :bindings {address (projection relayed) relayed (projection source)}}
        expressions {address {:op :read :type type :source relayed} relayed {:op :read :type type :source source}
                     source {:op :record :type type :fields [[:value leaf]]}
                     leaf {:op :supplied :type (:value type)}}
        analysis {:scopes {[writer] node}
                  :public-input {:routes {[:dispatch] {:address source :kind :input-field :whole-bindable? true}}}}
        proof (fn [graph cells]
                (#'ir/container-validator graph cells {scope abi} #{}
                                          {:address address :expected-type type :trigger :container-materialization}))]
    (is (= {:source source :required [:value] :key-type :any} (proof analysis expressions)))
    (is (thrown? clojure.lang.ExceptionInfo
          (proof (assoc-in analysis [:scopes [writer] :bindings relayed :reference :actual-type] :any) expressions)))
    (is (thrown? clojure.lang.ExceptionInfo (proof analysis (assoc-in expressions [relayed :nil-when-absent?] true))))
    (is (thrown? clojure.lang.ExceptionInfo (proof analysis (assoc-in expressions [leaf :type] :any))))))


(deftest a-projected-stored-constant-retains-the-nullable-record-check
  (let [[owner target writer literal-writer field port] (repeatedly 6 random-uuid)
        root [owner []]
        producer [owner [writer]]
        source [root [field]]
        reader [root [port]]
        native (ids/fn-id "core.logic" :const)
        operand [producer [(ids/slot-id native :value)]]
        value {:status 200}
        actual {:status :int}
        expected [:union :null {:status :int}]
        abi {:base-fn-id native
             :root-entry {:fn-id native :namespace "core.logic" :name :const :constructor-kind :reference
                          :args '{:value a} :return 'a :effects #{}}
             :argument-paths {:value (second operand)}}
        source-binding {:binding-id writer :expected-type expected
                        :expression {:kind :ref :fn-id target}
                        :reference {:mode :value :actual-type actual}}
        reader-binding {:expected-type expected
                        :expression {:kind :projection :scope root :path [field]}
                        :reference {:mode :projection :source source :actual-type expected}}
        value-binding {:binding-id literal-writer :expression {:kind :value :value value}
                       :reference {:mode :literal :actual-type actual}}
        analysis {:scopes {[] {:bindings {source source-binding reader reader-binding}}
                           [writer] {:fn-id target :signature-source abi :signature {:return actual}
                                     :bindings {operand value-binding}}}}
        expressions {source {:op :invoke :type expected :scope producer :binding-id writer :target-id target}
                     reader {:op :read :type expected :source source}
                     operand {:op :literal :type actual :value value}}
        check #'ir/projected-checked-read-type]
    (is (= expected (check analysis expressions {producer abi} reader expected)))
    (is (= value (validator/validate! expected value)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! expected {:status "200"})))
    (is (nil? (check analysis (assoc-in expressions [operand :op] :supplied) {producer abi} reader expected)))
    (is (nil? (check analysis expressions {producer (assoc-in abi [:root-entry :effects] #{:rd})} reader expected)))
    (is (nil? (check (assoc-in analysis [:scopes [writer] :bindings operand :expression :value] {:status "200"})
                     expressions {producer abi} reader expected)))))


(deftest projected-nullable-record-keeps-validation-from-a-whole-public-input
  (let [[owner usage field leaf port] (repeatedly 5 random-uuid)
        root [owner []]
        source [root [field]]
        child [root [field leaf]]
        address [[owner [usage]] [port]]
        record {:uri :text}
        expected [:union :null record]
        binding {:expected-type expected
                 :expression {:kind :projection :scope root :path [field]}
                 :reference {:mode :projection :source source :actual-type record}}
        graph {:scopes {[usage] {:bindings {address binding}}}}
        expressions {source {:op :record :type record :fields [[:uri child]]}
                     child {:op :supplied :type :text}
                     address {:op :read :type expected :source source}}
        check #(#'ir/projected-checked-read-type graph % {} address expected)]
    (is (= expected (check expressions)))
    (is (nil? (validator/validate! expected nil)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! expected {:uri 12})))
    (is (nil? (check (assoc-in expressions [child :op] :invoke))))
    (is (nil? (check (assoc-in expressions [address :source] child))))))


(deftest a-null-predicate-retains-the-check-through-an-enclosing-dependency
  (let [[owner outer inner field] (repeatedly 4 random-uuid)
        pred (ids/fn-id "fixture.logic" :present)
        predicate-scope [owner [outer inner]]
        reader [predicate-scope [(ids/slot-id pred :value)]]
        local [predicate-scope [field]]
        source [[owner [outer]] [field]]
        expected [:union :null {:name :text} {:synthetic :bool}]
        abi {:base-fn-id pred :argument-paths {:value (second reader)}
             :root-entry {:fn-id pred :namespace "fixture.logic" :name :present :control-op :test-presence
                          :args '{:value a} :return :bool :effects #{}}}
        route {:from local :source source :role :dependency-input :via inner :actual-type expected}
        projection {:expected-type expected
                    :expression {:kind :projection :scope predicate-scope :path [field]}
                    :reference {:mode :projection :source local :actual-type expected}}
        result {:expected-type expected :reference {:mode :value :actual-type expected}}
        analysis {:scopes {[outer inner] {:signature-source abi :bindings {reader projection}}
                           [outer] {:bindings {source result}}}
                  :input-routes [route]}
        expressions {reader {:op :read :type expected :source local}
                     local {:op :read :type expected :source source}
                     source {:op :invoke :type expected}}
        check #'ir/projected-null-test-type]
    (is (= expected (check analysis expressions reader expected)))
    (is (nil? (check (update-in analysis [:scopes [outer inner] :signature-source :root-entry] dissoc :control-op)
                     expressions reader expected)))
    (is (= expected (check analysis expressions local expected)))
    (is (nil? (check (assoc-in analysis [:input-routes 0 :via] (random-uuid)) expressions reader expected)))
    (is (nil? (check (assoc-in analysis [:input-routes 0 :actual-type] :any) expressions reader expected)))
    (is (nil? (check (assoc-in analysis [:scopes [outer] :bindings source :reference :mode] :graph-callable)
                     expressions reader expected)))))


(deftest a-literal-empty-map-can-inhabit-an-open-map-arm-without-binding-its-key-type
  (let [address [[(random-uuid) []] [(random-uuid)]]
        expected '[:union :null [:list :any] [:map k$fixture :any]]
        original {:expression {:kind :value :value {}} :reference {:mode :literal :actual-type :empty-map}}
        read-type (fn [binding domain op]
                    (#'ir/field-read-type {:scopes {[] {:bindings {address binding}}}} {} address domain op))
        check (read-type original expected :literal)]
    (is (= [:refine [:map :any :any] [:= {}]] check))
    (is (= {} (validator/validate! check {})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! check {"extra" 7})))
    (is (nil? (read-type (assoc-in original [:expression :value] {:key :value}) expected :literal)))
    (is (nil? (read-type original expected :supplied)))
    (is (nil? (read-type original '[:union :null {:id :uuid}] :literal)))))


(deftest jsonb-read-of-a-mapped-list-preserves-the-sequence-for-serialization
  (let [[owner binding-id sink-use field] (repeatedly 4 random-uuid)
        scope [owner []]
        producer [owner [binding-id]]
        serializer [owner [sink-use]]
        mapper-id (ids/fn-id "core.hof" :map)
        serializer-id (ids/fn-id "sample" :serialize)
        origin [scope [field]]
        sink [serializer [(ids/slot-id serializer-id :data)]]
        list-type [:list {:name :text}]
        expressions {origin {:op :invoke :type :jsonb :target-id mapper-id :binding-id binding-id :scope producer}
                     sink {:op :read :type :jsonb :source origin}}
        abi (fn [module native args returned]
              (let [id (ids/fn-id module native)]
                {:base-fn-id id :root-entry {:fn-id id :namespace module :name native :args args :return returned :effects #{}}
                 :argument-paths (into {} (map (fn [name] [name [(ids/slot-id id name)]])) (keys args))}))
        scopes {scope {:argument-paths {}}
                producer (assoc-in (abi "core.hof" :map '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b]) [:root-entry :collection-op] :transform-items)
                serializer (assoc-in (abi "sample" :serialize {:data :jsonb} :text) [:root-entry :control-op] :encode-json)}
        binding {:binding-id binding-id :expected-type :jsonb :expression {:kind :ref :fn-id mapper-id}
                 :reference {:mode :value :actual-type list-type}}
        analysis {:scopes {[] {:bindings {origin binding}}
                           [binding-id] {:fn-id mapper-id :signature {:return list-type} :signature-source (scopes producer)}
                           [sink-use] {:signature-source (scopes serializer)}}}
        read-type #(#'ir/serialized-map-list-type analysis %1 %2 %3 :jsonb)]
    (is (= [:list :any] (read-type expressions scopes origin)))
    (is (= [:list :any] (read-type expressions scopes sink)))
    (is (nil? (read-type (assoc expressions origin {:op :supplied :type :jsonb}) scopes sink)))
    (is (nil? (read-type (assoc expressions [scope [(random-uuid)]] (expressions sink)) scopes origin)))
    (is (nil? (read-type expressions (assoc-in scopes [scope :argument-paths :value] [field]) origin)))
    (is (nil? (read-type expressions (assoc-in scopes [serializer :root-entry :return] :any) sink)))))


(deftest coalesce-keeps-projected-list-element-checks
  (let [[owner binding-id] (repeatedly 2 random-uuid)
        scope [owner []]
        child [owner [binding-id]]
        abi (fn [module name args returned]
              (let [id (ids/fn-id module name)]
                {:base-fn-id id :root-entry {:fn-id id :namespace module :name name :args args :return returned :effects #{}}
                 :argument-paths (into {} (map (fn [arg] [arg [(ids/slot-id id arg)]])) (keys args))}))
        consumer (assoc-in (abi "core.logic" :coalesce '{:value [:union :null a] :default b} '[:union a b]) [:root-entry :nil-fallback?] true)
        prefix (assoc-in (abi "core.collections" :take '{:count [:refine :int [:>= 0]] :coll [:list a]} '[:list a]) [:root-entry :collection-op] :take-items)
        target (:base-fn-id prefix)
        reader [scope (get-in consumer [:argument-paths :value])]
        source [scope [(random-uuid)]]
        row [:map :keyword :any]
        rows [:list row]
        expected [:union :null rows]
        cells {source {:op :invoke :type expected :scope child :target-id target :binding-id binding-id}
               reader {:op :read :type expected :source source}}
        bindings {source {:binding-id binding-id :expression {:kind :ref :fn-id target}
                          :reference {:mode :value :actual-type rows}}
                  reader {:expression {:kind :projection :scope scope :path (second source)}
                          :reference {:mode :projection :source source :actual-type rows}}}
        analysis {:scopes {[] {:signature-source consumer :bindings bindings}
                           [binding-id] {:fn-id target :signature-source prefix :signature {:return rows}}}}
        scopes {scope consumer child prefix}
        check #(#'ir/projected-coalesce-list %1 %2 %3 reader expected)
        result (check analysis cells scopes)]
    (let [selector-abi (assoc-in (abi "core.collections" :_callback-envelope-value
                                      {:envelope :any :preferred :any :secondary :any :fallback :any} :any) [:root-entry :collection-op] :select-envelope)
          domain [:union :null [:list :keyword]]
          expr {reader (assoc (cells source) :type domain :target-id callback-map/selector-id)}
          graph (-> analysis
                    (assoc-in [:scopes [binding-id]] {:fn-id callback-map/selector-id :signature-source selector-abi})
                    (assoc-in [:scopes [] :bindings reader]
                              (-> (bindings source)
                                  (assoc :expected-type domain :callback-selector? true)
                                  (assoc-in [:expression :fn-id] callback-map/selector-id)
                                  (assoc-in [:reference :actual-type] :any))))
          check #(#'ir/selected-coalesce-keywords % expr {scope consumer child selector-abi} reader domain)
          validate (mapped/build-check (check graph))]
      (is (nil? (validate nil)))
      (is (= [:ok] (validate [:ok])))
      (is (thrown? clojure.lang.ExceptionInfo (doall (validate ["wrong"]))))
      (is (nil? (check (update-in graph [:scopes [] :bindings reader] dissoc :callback-selector?)))))
    (let [domain [:list :jsonb]
          optional [:union :null domain]
          producer (random-uuid)
          graph (-> analysis
                    (assoc-in [:scopes [binding-id]] {:fn-id producer :signature {:return domain :primary-parent :list}})
                    (assoc-in [:scopes [] :bindings source :expression :fn-id] producer)
                    (assoc-in [:scopes [] :bindings source :reference :actual-type] domain)
                    (assoc-in [:scopes [] :bindings reader :reference :actual-type] domain))
          expressions (-> cells
                          (assoc-in [source :target-id] producer)
                          (assoc-in [source :type] [:union :null [:list :any]])
                          (assoc-in [reader :type] optional))
          receipt #(#'ir/projected-coalesce-list % expressions {scope consumer} reader optional)
          validate (mapped/build-check (receipt graph))]
      (is (= optional (mapped/computed-list-type (receipt graph))))
      (is (nil? (validate nil)))
      (is (= [{:a false} {}] (validate [{:a false} {}])))
      (is (thrown? clojure.lang.ExceptionInfo (validate [identity])))
      (is (nil? (receipt (assoc-in graph [:scopes [binding-id] :signature :return] [:list :any]))))
      (is (nil? (receipt (assoc-in graph [:scopes [] :bindings source :reference :actual-type] rows))))
      (is (nil? (receipt (assoc-in graph [:scopes [binding-id] :signature :primary-parent] :take)))))
    (is (:nullable? result))
    (is (= row (:type result)))
    (is (nil? (check (assoc-in analysis [:scopes [] :bindings source :reference :actual-type] [:list :any]) cells scopes)))
    (is (nil? (check analysis (assoc-in cells [reader :source] reader) scopes)))
    (is (nil? (check analysis cells (assoc-in scopes [child :root-entry :effects] #{:db}))))))


(deftest native-take-prefix-keeps-the-mappers-element-check
  (let [[owner binding-id] (repeatedly 2 random-uuid)
        scope [owner []]
        child [owner [binding-id]]
        abi (fn [module name args returned]
              (let [id (ids/fn-id module name)]
                {:base-fn-id id :root-entry {:fn-id id :namespace module :name name :args args :return returned :effects #{}}
                 :argument-paths (into {} (map (fn [arg] [arg [(ids/slot-id id arg)]])) (keys args))}))
        mapper (assoc-in (abi "core.hof" :map '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b]) [:root-entry :collection-op] :transform-items)
        prefix (assoc-in (abi "core.collections" :take '{:count [:refine :int [:>= 0]] :coll [:list a]} '[:list a]) [:root-entry :collection-op] :take-items)
        target (:base-fn-id prefix)
        address [scope (get-in mapper [:argument-paths :coll])]
        rows [:list {:n :int}]
        expected [:union :null rows]
        expression {:op :invoke :type expected :scope child :target-id target :binding-id binding-id}
        binding {:binding-id binding-id :expected-type expected :expression {:kind :ref :fn-id target}
                 :reference {:mode :value :actual-type [:list :any]}}
        scopes {scope mapper child prefix}
        analysis {:scopes {[] {:signature-source mapper :bindings {address binding}}
                           [binding-id] {:fn-id target :signature-source prefix :signature {:return [:list :any]}}}}
        read-type #(collection-results/bounded-read-type %1 {address %2} scopes address expected)
        check (read-type analysis expression)]
    (clojure.test/testing "a producer without a native entry cannot establish a mapped element type"
      (is (nil? (collection-results/read-type analysis {address expression} {scope mapper} {} address
                                              [:list [:union :null :text]] (constantly false)))))
    (is (= rows check))
    (is (= [{:n 4}] (validator/validate! check [{:n 4}])))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! check [{:n "invalid"}])))
    (let [typed-result (-> analysis
                           (assoc-in [:scopes [] :bindings address :reference :actual-type] rows)
                           (assoc-in [:scopes [binding-id] :signature :return] rows))
          typed-check (read-type typed-result expression)]
      (is (= rows typed-check))
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! typed-check nil))))
    (is (nil? (read-type analysis (assoc expression :binding-id (random-uuid)))))
    (is (nil? (read-type (assoc-in analysis [:scopes [binding-id] :signature-source :root-entry :effects] #{:db})
                         expression)))))


(deftest take-can-check-a-flat-row-list-selected-from-a-native-materialized-record
  (let [[owner get-edge page-edge] (repeatedly 3 random-uuid)
        scope [owner []]
        getter [owner [get-edge]]
        page [owner [get-edge page-edge]]
        list-type [:list {:n :int}]
        page-type [:union :null {:rows list-type}]
        native (fn [module name args return effects]
                 (let [id (ids/fn-id module name)]
                   {:base-fn-id id :root-entry {:fn-id id :namespace module :name name :lookup-mode (when (= :get name) :key) :args args :return return :effects effects}
                    :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))}))
        retained (assoc-in (native "core.collections" :take '{:count [:refine :int [:>= 0]] :coll [:list a]} '[:list a] #{}) [:root-entry :collection-op] :take-items)
        get-row (native "core.collections" :get '{:coll [:union :null [:list :any] [:map a :any]]
                                                  :key :any :default :any} :any #{})
        load-page (update (native "app.editor" :_load-fn-change-page {:limit :int} page-type #{:db})
                          :root-entry assoc :materialized-result? true)
        scopes {scope retained getter get-row page load-page}
        port (fn [at name] [at (get-in scopes [at :argument-paths name])])
        address (port scope :coll)
        collection (port getter :coll)
        reference (fn [edge target type]
                    {:binding-id edge :expected-type type
                     :expression {:kind :ref :fn-id (:base-fn-id target)}
                     :reference {:mode :value :actual-type type}})
        invoke (fn [at edge target type]
                 {:op :invoke :type type :scope at
                  :target-id (:base-fn-id target) :binding-id edge})
        expressions {address (invoke getter get-edge get-row list-type)
                     collection (invoke page page-edge load-page page-type)
                     (port getter :key) {:op :literal :value :rows}
                     (port getter :default) {:op :literal :value []}}
        analysis {:scopes {[] {:signature-source retained :bindings {address (reference get-edge get-row list-type)}}
                           [get-edge] {:fn-id (:base-fn-id get-row) :signature-source get-row :signature {:return list-type}
                                       :bindings {collection (reference page-edge load-page page-type)}}
                           [get-edge page-edge] {:fn-id (:base-fn-id load-page)
                                                 :signature-source load-page :signature {:return page-type}}}}
        check #(collection-results/bounded-read-type %1 %2 scopes address list-type)]
    (is (= list-type (check analysis expressions)))
    (is (nil? (check analysis (assoc-in expressions [(port getter :key) :value] :other))))
    (is (nil? (check (assoc-in analysis [:scopes [get-edge page-edge] :signature-source :root-entry :materialized-result?] false)
                     expressions)))))


(deftest nullable-lists-from-eager-filters-check-element-shapes-without-reading-their-items
  (let [[owner binding-id field] (repeatedly 3 random-uuid)
        child [owner [binding-id]]
        address [[owner []] [field]]
        target (ids/fn-id "core.hof" :filter)
        abi {:base-fn-id target
             :root-entry {:fn-id target :namespace "core.hof" :name :filter :collection-op :filter-items :effects #{}
                          :args '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                          :return '[:list a]}
             :argument-paths {:pred [(ids/slot-id target :pred)] :coll [(ids/slot-id target :coll)]}}
        result [:list [:list :any]]
        expected [:union :null result]
        expression {:op :invoke :type expected :scope child :target-id target :binding-id binding-id}
        binding {:binding-id binding-id :expected-type expected :expression {:kind :ref :fn-id target}
                 :reference {:mode :value :actual-type result}}
        graph {:scopes {[] {:bindings {address binding}}
                        [binding-id] {:fn-id target :signature-source abi :signature {:return result}}}}
        proof (fn [analysis invocation native]
                (list-domain/nullable-realized-list-type analysis {address invocation} {child native} address expected))
        checked (proof graph expression abi)
        inner (lazy-seq (throw (ex-info "Nested list was forced" {})))
        rows [inner]]
    (is (= expected checked))
    (is (identical? rows (validator/validate! checked rows)))
    (is (nil? (validator/validate! checked nil)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! checked [42])))
    (is (nil? (proof graph (assoc expression :binding-id (random-uuid)) abi)))
    (is (nil? (proof graph expression (assoc-in abi [:root-entry :effects] #{:io}))))
    (is (nil? (proof (assoc-in graph [:scopes [binding-id] :signature :return] :any) expression abi)))))


(deftest native-map-enumeration-preserves-an-explicit-null-arm
  (doseq [[name element op] [[:keys 'k :map-keys] [:vals 'v :map-values]]]
    (let [[owner edge] (repeatedly 2 random-uuid)
          scope [owner []]
          child [owner [edge]]
          id (ids/fn-id "core.collections" name)
          abi {:base-fn-id id :root-entry {:fn-id id :namespace "core.collections" :name name :collection-op op
                                           :args '{:map [:map k v]} :return [:list element] :effects #{}}
               :argument-paths {:map [(ids/slot-id id :map)]}}
          address [scope [(random-uuid)]]
          result [:list :keyword]
          expected '[:union :null :text [:list :any] [:map a :any]]
          check (fn [domain source]
                  (let [binding {:binding-id edge :expected-type domain :expression {:kind :ref :fn-id id}
                                 :reference {:mode :value :actual-type result}}
                        analysis {:scopes {[] {:bindings {address binding}}
                                           [edge] {:fn-id id :signature-source abi :signature {:return result}}}}
                        expr {address {:op :invoke :type domain :scope child :target-id id :binding-id edge}}]
                    (list-domain/nullable-map-sequence analysis expr {child source} address domain)))
          checked (check expected abi)]
      (is (= [:union :null [:list :any]] checked))
      (is (nil? (validator/validate! checked nil)))
      (is (= [:a] (validator/validate! checked [:a])))
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! checked {})))
      (is (nil? (check [:list :any] abi)))
      (is (nil? (check [:union :text [:list :any]] abi)))
      (is (nil? (check [:union :null [:list :keyword]] abi)))
      (is (nil? (check expected (assoc-in abi [:root-entry :effects] #{:io})))))))


(deftest native-vec-accepts-the-empty-map-result-from-native-keys
  (let [[owner edge] (repeatedly 2 random-uuid)
        scope [owner []]
        child [owner [edge]]
        native (fn [name args returned]
                 (let [id (ids/fn-id "core.collections" name)]
                   {:base-fn-id id
                    :root-entry {:fn-id id :namespace "core.collections" :name name
                                 :args args :return returned :effects #{}}
                    :argument-paths (into {} (map (fn [key] [key [(ids/slot-id id key)]])) (keys args))}))
        vec-entry (assoc-in (native :vec '{:coll [:list a]} '[:list a]) [:root-entry :collection-op] :realize-vector)
        keys-entry (assoc-in (native :keys '{:map [:map k v]} '[:list k]) [:root-entry :collection-op] :map-keys)
        keys-id (:base-fn-id keys-entry)
        address [scope (get-in vec-entry [:argument-paths :coll])]
        expected [:list :any]
        result [:list :any]
        binding {:binding-id edge :expected-type expected :expression {:kind :ref :fn-id keys-id}
                 :reference {:mode :value :actual-type result}}
        analysis {:scopes {[] {:bindings {address binding} :signature-source vec-entry}
                           [edge] {:fn-id keys-id :signature-source keys-entry :signature {:return result}}}}
        expressions {address {:op :invoke :type expected :scope child :target-id keys-id :binding-id edge}}
        scopes {scope vec-entry child keys-entry}
        checked (list-domain/empty-keys-vector-type analysis expressions scopes address expected)]
    (is (nil? (validator/validate! checked nil)))
    (is (= [:a] (validator/validate! checked [:a])))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! checked {:a 1})))
    (is (nil? (list-domain/empty-keys-vector-type analysis expressions
                                                  (assoc-in scopes [child :root-entry :effects] #{:io}) address expected)))
    (is (nil? (list-domain/empty-keys-vector-type analysis expressions scopes address [:list :keyword])))
    (is (nil? (list-domain/empty-keys-vector-type analysis expressions
                                                  (assoc-in scopes [scope :root-entry :effects] #{:io}) address expected)))))


(deftest native-sort-accepts-the-empty-map-result-from-native-keys
  (let [[owner edge] (repeatedly 2 random-uuid)
        scope [owner []]
        child [owner [edge]]
        native (fn [name args returned]
                 (let [id (ids/fn-id "core.collections" name)]
                   {:base-fn-id id
                    :root-entry {:fn-id id :namespace "core.collections" :name name :collection-op (when (= name :sort) :natural-order)
                                 :args args :return returned :effects #{}}
                    :argument-paths (into {} (map (fn [key] [key [(ids/slot-id id key)]])) (keys args))}))
        sort-entry (native :sort '{:coll [:union [:list a] [:set a]]} '[:list a])
        keys-entry (assoc-in (native :keys '{:map [:map k v]} '[:list k]) [:root-entry :collection-op] :map-keys)
        keys-id (:base-fn-id keys-entry)
        address [scope (get-in sort-entry [:argument-paths :coll])]
        expected [:union [:list :any] [:set :any]]
        result [:list :keyword]
        binding {:binding-id edge :expected-type expected :expression {:kind :ref :fn-id keys-id}
                 :reference {:mode :value :actual-type result}}
        analysis {:scopes {[] {:bindings {address binding} :signature-source sort-entry}
                           [edge] {:fn-id keys-id :signature-source keys-entry :signature {:return result}}}}
        expressions {address {:op :invoke :type expected :scope child :target-id keys-id :binding-id edge}}
        scopes {scope sort-entry child keys-entry}
        checked (list-domain/empty-keys-sort-type analysis expressions scopes address expected)]
    (is (nil? (validator/validate! checked nil)))
    (is (= [:a] (validator/validate! checked [:a])))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! checked {:a 1})))
    (is (nil? (list-domain/empty-keys-sort-type analysis expressions
                                                (assoc-in scopes [child :root-entry :effects] #{:io}) address expected)))
    (doseq [[source wanted] [['item :any] [:keyword :keyword]]]
      (let [carrier [:union [:list source] [:set source]]]
        (is (= [:union :null [:list wanted] [:set wanted]]
               (list-domain/empty-keys-sort-type (assoc-in analysis [:scopes [] :bindings address :expected-type] carrier)
                                                 (assoc-in expressions [address :type] carrier) scopes address carrier)))))))


(deftest equality-preserves-the-value-domain-of-a-proven-dictionary-lookup
  (let [scope [(random-uuid) []]
        picked (random-uuid)
        getter [(first scope) [picked]]
        entry (fn [module name args return]
                (let [id (ids/fn-id module name)]
                  {:base-fn-id id :root-entry {:fn-id id :namespace module :name name :collection-op (when (= name :first) :first-item) :lookup-mode (when (= :get name) :key) :args args :return return :effects #{}}
                   :argument-paths (into {} (map (fn [arg] [arg [(ids/slot-id id arg)]])) (keys args))}))
        comparison (assoc-in (entry "core.logic" :equal? '{:a a :b a} :bool) [:root-entry :control-op] :compare-equal)
        lookup (entry "core.collections" :get '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any} :any)
        at (fn [scope abi name] [scope (get-in abi [:argument-paths name])])
        address (at scope comparison :a)
        peer (at scope comparison :b)
        coll (at getter lookup :coll)
        fallback (at getter lookup :default)
        source [getter [(random-uuid)]]
        target (random-uuid)
        map-type [:map :keyword :any]
        fields (fn [& entries] {:fields (mapv (fn [[address type]] {:id (first (second address)) :type type}) entries)})
        literal (fn [type value] {:reference {:mode :literal :actual-type type} :expression {:kind :value :value value}})
        graph {:substitution {(variables/type-in-scope scope 'a) :keyword}
               :scopes {[] {:configured-contract (fields [address :keyword] [peer :keyword])
                            :signature-source comparison
                            :bindings {address {:address address :binding-id picked :expected-type :keyword
                                                :reference {:mode :value :actual-type :any}
                                                :expression {:kind :ref :fn-id target}}
                                       peer (literal :keyword :known)}}
                        [picked] {:fn-id target :signature {:return :any} :signature-source lookup
                                  :configured-contract (fields [coll map-type] [source map-type])
                                  :bindings {coll {:address coll :binding-id (random-uuid) :expected-type map-type
                                                   :expression {:kind :projection :scope getter :path (second source)}
                                                   :reference {:mode :projection :actual-type map-type :source source}}
                                             (at getter lookup :key) (literal :keyword :field)
                                             fallback (literal :null nil)}}}}
        scopes {scope comparison getter lookup}
        expressions {address {:op :invoke}}
        check #(#'ir/literal-lookup-comparison-read-type % expressions scopes address :keyword)]
    (is (= :any (check graph)))
    (is (= [nil "error" :known] (mapv (validator/build (check graph)) [nil "error" :known])))
    (is (nil? (check (assoc-in graph [:scopes [picked] :bindings fallback] (literal :text "")))))
    (is (nil? (check (assoc-in graph [:scopes [] :metadata-proofs] {:proof {:address address}}))))
    (is (nil? (check (assoc-in graph [:scopes [picked] :bindings coll :reference :source] coll))))
    (let [head (entry "core.collections" :first '{:coll [:union :null [:list a]]} '[:union :null a])
          analysis (assoc-in graph [:scopes [picked] :signature-source] head)
          expressions {address {:op :invoke :scope getter :binding-id picked :target-id target}}
          model (assoc scopes getter head)
          comparison-read #(#'ir/literal-lookup-comparison-read-type %1 %2 model address :keyword)]
      (is (= :any (comparison-read analysis expressions)))
      (is (nil? (comparison-read (assoc-in analysis [:scopes [picked] :signature :return] :text) expressions)))
      (is (nil? (comparison-read analysis (assoc-in expressions [address :binding-id] (random-uuid))))))
    (let [constant (assoc-in (entry "core.logic" :const '{:value a} 'a) [:root-entry :constructor-kind] :reference)
          analysis (-> graph
                       (assoc-in [:scopes [picked] :signature-source] constant)
                       (assoc-in [:scopes [] :bindings peer] (literal :keyword :keep)))
          expressions {address {:op :invoke :scope getter :binding-id picked :target-id target}}
          check #(#'ir/untyped-sentinel-operand? % expressions (assoc scopes getter constant) address :keyword)]
      (is (check analysis))
      (is (not (check (assoc-in analysis [:scopes [] :bindings peer] (literal :keyword :other)))))
      (is (not (check (assoc-in analysis [:scopes [] :metadata-proofs] {:proof {:address address}}))))
      (is (not (check (assoc-in analysis [:scopes [picked] :signature :return] :keyword)))))
    (doseq [[domain value] [[:text "known"] [:bool true] [:int 7] [:uuid (random-uuid)]]]
      (let [typed (-> graph
                      (assoc-in [:substitution (variables/type-in-scope scope 'a)] domain)
                      (assoc-in [:scopes [] :configured-contract] (fields [address domain] [peer domain]))
                      (assoc-in [:scopes [] :bindings address :expected-type] domain)
                      (assoc-in [:scopes [] :bindings peer] (literal domain value)))
            read-type #(#'ir/literal-lookup-comparison-read-type % expressions scopes address domain)]
        (is (= :any (read-type typed)))
        (is (= [nil false 42 "known"] (mapv (validator/build (read-type typed)) [nil false 42 "known"])))
        (when (= :bool domain)
          (let [boolean-type (read-type (assoc-in typed [:scopes [picked] :bindings fallback] (literal :bool false)))
                guard (validator/build boolean-type)]
            (is (= [:union :null :bool] boolean-type))
            (is (= [nil false true] (mapv guard [nil false true])))
            (is (thrown? clojure.lang.ExceptionInfo (guard "not a boolean")))))
        (is (nil? (read-type (assoc-in typed [:scopes [picked] :bindings fallback] (literal :text "")))))
        (is (nil? (read-type (assoc-in typed [:scopes [] :metadata-proofs] {:proof {:address address}}))))
        (is (nil? (read-type (assoc-in typed [:scopes [] :bindings peer] (literal domain {:not-a-scalar value})))))))))


(deftest projected-materialized-native-record-retains-its-field-checks
  (let [owner (random-uuid)
        writer (random-uuid)
        reader (random-uuid)
        native (ids/fn-id "app.layout" :_load-graph-cached)
        type {:nodes [:list :jsonb]}
        source [[owner []] [(random-uuid)]]
        address [[owner [reader]] [(random-uuid)]]
        producer [owner [writer]]
        abi {:base-fn-id native :argument-paths {}
             :root-entry {:fn-id native :namespace "app.layout" :name :_load-graph-cached
                          :args {} :return type :effects #{:db} :materialized-result? true}}
        invocation {:op :invoke :type type :binding-id writer :target-id native :scope producer}
        projection {:op :read :type type :source source}
        source-binding {:binding-id writer :expected-type type :expression {:kind :ref :fn-id native}
                        :reference {:mode :value :actual-type type}}
        projected-binding {:expected-type type
                           :expression {:kind :projection :scope (first source) :path (second source)}
                           :reference {:mode :projection :source source :actual-type type}}
        bindings {:scopes {[] {:bindings {source source-binding}}
                           [writer] {:fn-id native :signature-source abi :signature {:return type}}
                           [reader] {:bindings {address projected-binding}}}}
        expressions {source invocation address projection}
        proof #(materialized-record/proof %1 %2 %3 {:address address :expected-type type :trigger :container-materialization})
        scopes {producer abi}
        receipt (proof bindings expressions scopes)
        check (materialized-record/build-check receipt)]
    (is (= type (:type receipt)))
    (is (= [{"id" "a"}] (:nodes (check {:nodes [{"id" "a"}]}))))
    (is (thrown? clojure.lang.ExceptionInfo (check {})))
    (is (nil? (proof (assoc-in bindings [:scopes [reader] :bindings address :reference :actual-type] :any)
                     expressions scopes)))
    (is (nil? (proof bindings (assoc-in expressions [address :source] address) scopes)))
    (is (nil? (proof bindings expressions (update-in scopes [producer :root-entry] dissoc :materialized-result?))))))


(deftest native-call-result-retains-the-checked-host-record-domain
  (let [[owner writer field host-port] (repeatedly 4 random-uuid)
        native (ids/fn-id "core.system" :call)
        root [owner []]
        producer [owner [writer]]
        address [root [field]]
        host [producer [host-port]]
        paths (into {} (map #(vector % [(ids/slot-id native %)])) [:func :arg])
        callable [producer (:func paths)]
        argument [producer (:arg paths)]
        expected {:status [:refine :int [:and [:>= 100] [:<= 599]]] :headers [:union :null [:map :any :any]] :body :any}
        request {:uri :text}
        callable-type [:fn {:request request} expected :any :unknown]
        abi {:base-fn-id native :argument-paths paths
             :root-entry {:fn-id native :namespace "core.system" :name :call :control-op :apply-one :effects #{}
                          :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b}}
        expressions {address {:op :invoke :type expected :binding-id writer :target-id native :scope producer}
                     callable {:op :read :type callable-type :source host}
                     host {:op :supplied :type callable-type}
                     argument {:op :read :type request}}
        analysis {:scopes {[] {:bindings {address {:binding-id writer :expected-type expected
                                                   :expression {:kind :ref :fn-id native}
                                                   :reference {:mode :value :actual-type expected}}}}
                           [writer] {:fn-id native :signature-source abi :signature {:return expected}
                                     :bindings {callable {:expression {:kind :projection :scope producer :path [host-port]}
                                                          :expected-type callable-type
                                                          :reference {:mode :projection :actual-type callable-type :source host}}}}}}
        proof #(materialized-record/proof analysis %1 %2 {:address address :expected-type expected
                                                          :trigger :container-materialization})
        check (materialized-record/build-check (proof expressions {producer abi}))
        outer [root [host-port]]
        forwarded (assoc expressions host {:op :read :type callable-type :source outer}
                         outer {:op :supplied :type callable-type})
        bind-host (assoc-in analysis [:scopes [writer] :bindings host]
                            {:expression {:kind :projection :scope root :path [host-port]}
                             :expected-type callable-type
                             :reference {:mode :projection :actual-type callable-type :source outer}})
        return-proof #(materialized-record/proof % forwarded {producer abi}
                                                 {:address address :expected-type expected :trigger :container-materialization})]
    (is (= 200 (:status (check {:status 200 :headers nil :body "ok"}))))
    (is (thrown? clojure.lang.ExceptionInfo (:status (check {:status 600 :headers nil :body "ok"}))))
    (is (nil? (proof (assoc-in expressions [host :optional-native-read?] true) {producer abi})))
    (is (nil? (proof (assoc-in expressions [argument :type] :any) {producer abi})))
    (is (nil? (proof expressions {producer (assoc-in abi [:root-entry :effects] #{:db})})))
    (is (= expected (:type (return-proof bind-host))))
    (is (nil? (return-proof (assoc-in bind-host [:scopes [writer] :bindings host :reference :source] host))))))


(deftest pinned-identity-record-checks-the-selected-domain-at-materialization-and-read
  (let [[owner writer field fk] (repeatedly 4 random-uuid)
        native (ids/fn-id "core.logic" :const)
        address [[owner []] [field]]
        producer [owner [writer]]
        expected {:id :uuid :attrs [:map :text :any]}
        actual [:union expected {:error :text}]
        abi {:base-fn-id native :argument-paths {:value [(ids/slot-id native :value)]}
             :root-entry {:fn-id native :namespace "core.logic" :name :const :constructor-kind :reference :args '{:value a} :return 'a :effects #{}}}
        expression {:op :invoke :type expected :binding-id writer :target-id native :scope producer}
        binding {:address address :binding-id writer :origin-fn-id owner :expected-type expected
                 :expression {:kind :ref :fn-id native} :reference {:mode :value :actual-type actual}}
        proof {:address address :binding-id writer :status :checked :type-policy :accepted
               :asserted-type expected :type-override-fn-id fk
               :policy-row {:id writer :fn-id owner :origin-fn-id owner :scope-path [] :target-path [field] :type-override-fn-id fk}}
        caller {:fn-id owner :bindings {address binding} :metadata-proofs {writer proof}
                :configured-contract {:fields [{:id field :type-id fk :type expected}]}}
        callee {:fn-id native :signature-source abi :signature {:return actual}}
        receipt (fn [node impl]
                  (materialized-record/proof {:scopes {[] node [writer] callee}} {address expression} {producer impl}
                                             {:address address :trigger :container-materialization :expected-type expected}))
        check (materialized-record/build-check (receipt caller abi))
        missing (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:errors (ex-data e)))))
        id (random-uuid)
        value (check {:id id :attrs {1 false} :other "kept"})]
    (is (= id (:id value)))
    (is (= "kept" (:other value)))
    (is (= [:attrs] (take 1 (:path (first (missing #(:attrs value)))))))
    (is (= #{[:id] [:attrs]} (set (map :path (missing #(check {:error "invalid"}))))))
    (is (nil? (receipt (update-in caller [:metadata-proofs writer] dissoc :type-policy) abi)))
    (is (nil? (receipt (assoc-in caller [:metadata-proofs writer :policy-row :fn-id] (random-uuid)) abi)))
    (is (nil? (receipt (assoc-in caller [:metadata-proofs writer :policy-row :target-path] [(random-uuid)]) abi)))
    (is (nil? (receipt (assoc-in caller [:configured-contract :fields 0 :type-id] (random-uuid)) abi)))
    (is (nil? (receipt caller (assoc-in abi [:root-entry :effects] #{:io}))))))


(deftest materializing-a-projected-native-record-requires-its-exact-argument-identity
  (let [owner (random-uuid)
        native (ids/fn-id "fixture" :inspect)
        use-id (random-uuid)
        argument [(ids/slot-id native :request)]
        source [[owner []] [(random-uuid)]]
        address [[owner [use-id]] argument]
        leaf [(first source) (conj (second source) (random-uuid))]
        type {:uri :text}
        expressions {source {:op :record :fields [[:uri leaf]] :type type}
                     leaf {:op :supplied :type :text}
                     address {:op :read :source source}}
        entry {:fn-id native :namespace "fixture" :name :inspect :args {:request type}}
        abi {:base-fn-id native :root-entry entry :argument-paths {:request argument}}
        binding {:expression {:kind :projection} :expected-type type
                 :reference {:mode :projection :actual-type type}}
        analysis {:scopes {[use-id] {:bindings {address binding}}}}
        check (fn [impl]
                (try (#'ir/container-validator analysis expressions {(first address) impl} #{}
                                               {:address address :expected-type type :trigger :container-materialization})
                     (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (is (= {:source source :required [:uri] :key-type :any} (check abi)))
    (doseq [other [(assoc-in abi [:root-entry :args :request] {:uri :any})
                   (assoc-in abi [:root-entry :name] :other)
                   (assoc-in abi [:argument-paths :request] [(random-uuid)])]]
      (is (= :runtime-obligations-required (check other))))
    (let [direct-leaf [(first address) (conj argument (random-uuid))]
          record {address {:op :record :fields [[:uri direct-leaf]] :type type}
                  direct-leaf {:op :supplied :type :text}}
          obligation {:address address :expected-type type :trigger :container-materialization}]
      (is (= {:source address :required [:uri] :key-type :any}
             (#'ir/container-validator analysis record {(first address) abi} #{} obligation)))
      (is (thrown? clojure.lang.ExceptionInfo
            (#'ir/container-validator analysis (assoc-in record [direct-leaf :op] :literal)
                                      {(first address) abi} #{} obligation))))
    (let [field-type [:union :null :uuid]
          nullable-record {:uri field-type}
          supplied (-> expressions
                       (assoc-in [source :type] nullable-record)
                       (assoc-in [address :type] nullable-record)
                       (assoc-in [leaf :type] field-type))
          projected (assoc binding :expression {:kind :projection :scope (first source) :path (second source)}
                           :reference {:mode :projection :actual-type nullable-record :source source}
                           :expected-type nullable-record)
          impl (assoc-in abi [:root-entry :args :request] nullable-record)
          obligation {:address address :expected-type nullable-record :trigger :container-materialization}
          check #(#'ir/container-validator (assoc-in analysis [:scopes [use-id] :bindings address] %1)
                                           %2 {(first address) impl} #{} obligation)]
      (is (= {:source source :required [:uri] :key-type :any} (check projected supplied)))
      (is (thrown? clojure.lang.ExceptionInfo
            (check projected (assoc-in supplied [leaf :optional-native-read?] true))))
      (is (thrown? clojure.lang.ExceptionInfo
            (check (assoc-in projected [:reference :source] address) supplied))))))


(deftest record-materialization-requires-a-proven-input-and-supplied-fields
  (doseq [callback? [false true]]
    (let [scope [(random-uuid) (if callback? [(random-uuid)] [])]
          path [(random-uuid)]
          address [scope path]
          body [scope (conj path (random-uuid))]
          domain [:union :input-stream :jsonb]
          type {:body domain}
          route {:kind :input-field :address address :whole-bindable? true}
          analysis (if callback? {} {:public-input {:routes {[:request] route}}})
          callbacks (if callback? #{address} #{})
          expressions {address {:op :record :type type :fields [[:body body]]}
                       body {:op :supplied :type domain}}
          obligation {:address address :expected-type type :trigger :container-materialization}
          check #(#'ir/container-validator %1 %2 {} %3 obligation)]
      (is (= {:source address :required [:body] :key-type :any}
             (check analysis expressions callbacks)))
      (is (thrown? clojure.lang.ExceptionInfo
            (check (assoc-in analysis [:public-input :routes [:request] :whole-bindable?] false)
                   expressions #{})))
      (is (thrown? clojure.lang.ExceptionInfo
            (check analysis (assoc-in expressions [body :op] :invoke) callbacks)))
      (let [reader-scope [(first scope) (conj (second scope) (random-uuid))]
            reader [reader-scope [(random-uuid)]]
            row {:expected-type type :expression {:kind :projection :scope scope :path path}
                 :reference {:mode :projection :source address :actual-type type}}
            binding-path [:scopes (second reader-scope) :bindings reader]
            graph (assoc-in analysis binding-path row)
            cells (assoc expressions reader {:op :read :source address :type type})
            obligation (assoc obligation :address reader)]
        (is (= {:source address :required [:body] :key-type :any}
               (#'ir/container-validator graph cells {} callbacks obligation)))
        (is (thrown? clojure.lang.ExceptionInfo
              (#'ir/container-validator (assoc-in graph (conj binding-path :reference :source) reader)
                                        cells {} callbacks obligation)))))))


(deftest projected-lookup-records-keep-nested-supplied-validators
  (let [owner (random-uuid)
        lookup (ids/fn-id "core.collections" :get)
        argument [(ids/slot-id lookup :coll)]
        scope [owner [(random-uuid)]]
        address [scope argument]
        source [scope [(random-uuid)]]
        nested [scope (conj (second source) (random-uuid))]
        leaf [scope (conj (second nested) (random-uuid))]
        mode-type [:refine :text [:in #{"step" "end"}]]
        type {:inputs {:mode mode-type}}
        binding {:expression {:kind :projection} :expected-type type
                 :reference {:mode :projection :actual-type type}}
        analysis {:scopes {(second scope) {:bindings {address binding}}}}
        lookup-entry {:fn-id lookup :namespace "core.collections" :name :get :lookup-mode :key :effects #{}
                      :args '{:coll [:union :null [:list :any] [:map a :any]]
                              :key :any :default :any}
                      :return :any}
        abi {:base-fn-id lookup :root-entry lookup-entry :argument-paths {:coll argument}}
        expressions {address {:op :read :source source :type type}
                     source {:op :record :fields [[:inputs nested]] :type type}
                     nested {:op :record :fields [[:mode leaf]] :type (:inputs type)}
                     leaf {:op :supplied :type mode-type}}
        obligation {:address address :expected-type type :trigger :container-materialization}
        check #(#'ir/container-validator analysis % {scope abi} #{} obligation)]
    (is (= {:source source :required [:inputs] :key-type :any} (check expressions)))
    (doseq [unproved [(assoc-in expressions [leaf :type] :text)
                      (assoc-in expressions [leaf :optional-native-read?] true)
                      (assoc-in expressions [nested :fields] [])]]
      (is (thrown? clojure.lang.ExceptionInfo (check unproved))))))


(defn- choice-implementation
  []
  (let [id (ids/fn-id "fixture.control" :branch)
        args '{:test :any :then a :else b}]
    {:base-fn-id id
     :root-entry {:fn-id id :namespace "fixture.control" :name :branch :control-op :choose
                  :effects #{} :args args :return '[:union a b]}
     :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]])) (keys args))}))


(deftest computed-conditional-records-keep-the-closed-branch-validator
  (let [scope [(random-uuid) []]
        source (choice-implementation)
        type {:status [:refine :int [:and [:>= 100] [:<= 599]]] :headers [:map :text :text] :body :any}
        read-type (fn [argument actual op]
                    (let [address [scope (get-in source [:argument-paths argument])]
                          graph {:scopes {[] {:signature-source source
                                              :bindings {address {:reference {:mode :value :actual-type actual}}}}}}]
                      (#'ir/field-read-type graph {scope source} address type op)))]
    (doseq [argument [:then :else]]
      (let [check (read-type argument type :invoke)]
        (is (= type check))
        (is (= {:status 204 :headers {} :body nil}
               (validator/validate! check {:status 204 :headers {} :body nil})))
        (is (thrown? clojure.lang.ExceptionInfo
              (validator/validate! check {:status 700 :headers {} :body nil})))))
    (is (nil? (read-type :then (assoc type :status :int) :invoke)))
    (is (nil? (read-type :then type :supplied)))
    (is (nil? (read-type :test type :invoke)))))


(deftest a-stored-conditional-record-keeps-its-branch-validator
  (let [owner (random-uuid)
        binding-id (random-uuid)
        scope [owner []]
        source (choice-implementation)
        paths (:argument-paths source)
        value {:materialized 0 :created-namespaces []}
        type {:materialized :int :created-namespaces [:list :never]}
        read-type (fn [argument row-value]
                    (let [path (paths argument)
                          address [scope path]
                          bound {:binding-id binding-id :origin-fn-id owner :expected-type type
                                 :expression {:kind :value :value value} :reference {:mode :literal :actual-type type}}
                          row {:id binding-id :fn-id owner :target-path path
                               :expression-kind "value" :value-present true :value row-value}
                          analysis {:scopes {[] {:signature-source source :bindings {address bound}}}
                                    ::ir/input-bindings {binding-id row}}]
                      (#'ir/stored-record-operand-type analysis {address {:op :literal :value value :type type}}
                                                       {scope source} address type)))]
    (doseq [argument [:then :else]]
      (let [check (read-type argument value)]
        (is (= type check))
        (is (= value (validator/validate! check value)))
        (is (thrown? clojure.lang.ExceptionInfo (validator/validate! check (assoc value :created-namespaces ["x"]))))
        (is (thrown? clojure.lang.ExceptionInfo (validator/validate! check (assoc value :materialized "zero"))))))
    (is (nil? (read-type :test value)))
    (is (nil? (read-type :then (assoc value :materialized 1))))))


(deftest a-fixed-keyword-list-producer-requires-the-complete-zipmap-key-list
  (let [abi (fn [module name args result]
              (let [id (ids/fn-id module name)]
                {:base-fn-id id :root-entry {:fn-id id :namespace module :name name :args args :return result :effects #{}}
                 :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))}))
        filter-abi (assoc-in (abi "core.hof" :filter '{:coll [:union :null [:list a]] :pred [:fn {:item a} :bool #{} :unknown]} '[:list a]) [:root-entry :collection-op] :filter-items)
        map-abi (assoc-in (abi "core.hof" :map '{:coll [:union :null [:list a]] :func [:fn {:item a} b :any :unknown]} '[:list b]) [:root-entry :collection-op] :transform-items)
        zip-abi (assoc-in (abi "core.collections" :zipmap '{:keys [:list k] :vals [:list v]} '[:map k v]) [:root-entry :collection-op] :pair-lists)
        root [(random-uuid) []]
        rows [(first root) [(random-uuid)]]
        item [(first root) (conj (second rows) (random-uuid))]
        address [root (get-in filter-abi [:argument-paths :coll])]
        expected [:list [:map :keyword :any]]
        type {:label :text}
        evidence [{:value-present true :type :keyword :value :label}]
        scopes {root filter-abi rows map-abi item zip-abi}
        graph {:scopes {[] {:signature-source filter-abi
                            :bindings {address {:expected-type expected :reference {:actual-type [:list type]}}}}
                        (second rows) {:signature-source map-abi :signature {:return [:list type]}}
                        (second item) {:signature-source zip-abi :signature {:return type :resolved-bindings {:keys {:list-elements evidence}}}}}}
        expressions {address {:op :invoke :scope rows}}
        closures {[root (get-in filter-abi [:argument-paths :pred])] {:parameters [:item] :type [:fn {:item (second expected)} :bool #{} :unknown]}
                  [rows (get-in map-abi [:argument-paths :func])] {:scope item :parameters [:item] :type [:fn {:item :any} type :any :unknown]}}
        validate #(lookup/lookup-item-list-type %1 expressions %2 closures address expected)
        proof [:scopes (second item) :signature :resolved-bindings :keys :list-elements]]
    (is (= expected (validate graph scopes)))
    (doseq [elements [nil [] [{:value-present false :type :keyword}] [{:value-present true :value "label" :type :text}]]]
      (is (nil? (validate (assoc-in graph proof elements) scopes))))
    (is (nil? (validate graph (assoc-in scopes [item :root-entry :return] :any))))))


(defn- zipmap-list-fixture
  [argument binder expected]
  (let [owner (random-uuid)
        zip [owner []]
        zipper (ids/fn-id "core.collections" :zipmap)
        slot (ids/slot-id zipper argument)
        address [zip [slot]]
        {:keys [builder-id binding-id tail-id]} (lists/origin owner slot)
        child [owner [binding-id]]
        tail [child [tail-id]]
        native {:base-fn-id zipper
                :root-entry {:fn-id zipper :namespace "core.collections" :name :zipmap :collection-op :pair-lists :effects #{}
                             :args '{:keys [:list k] :vals [:list v]} :return '[:map k v]}
                :argument-paths {:keys [(ids/slot-id zipper :keys)] :vals [(ids/slot-id zipper :vals)]}}
        generated {:base-fn-id builder-id
                   :root-entry {:fn-id builder-id :args {:tail [:list binder] :item-0 'operand-0 :item-1 'operand-1}
                                :return [:list binder] :effects #{}}
                   :generated-list {:owner-id owner :operands [:item-0 :item-1] :infer-return? true}
                   :argument-paths {:tail [tail-id] :item-0 [(ids/slot-id builder-id :item-0)]
                                    :item-1 [(ids/slot-id builder-id :item-1)]}}
        key-facts (mapv #(hash-map :value-present true :type :keyword :value %) [:name :payload])
        keys-path [:scopes [] :signature :resolved-bindings :keys :list-elements]
        binding {:binding-id binding-id :expected-type expected :reference {:mode :value :actual-type expected}
                 :expression {:kind :ref :fn-id builder-id}}
        analysis {:scopes {[] {:fn-id owner :signature-source native :bindings {address binding}
                               :signature {:resolved-bindings {:keys {:list-elements key-facts}}}}
                           [binding-id] {:fn-id builder-id :signature-source generated :signature {:return expected}}}}
        scopes {zip native child generated}
        expressions {address {:scope child :op :invoke :target-id builder-id :binding-id binding-id :type expected}
                     tail {:op :literal :value [] :type [:list :never]}}
        item-paths (select-keys (:argument-paths generated) [:item-0 :item-1])]
    {:analysis analysis :scopes scopes :expressions expressions :address address
     :owner owner :zipper zipper :tail tail :keys-path keys-path
     :items (into {} (map (fn [[name path]] [name [child path]]) item-paths))}))


(deftest zipmap-realizes-a-checked-values-list-only-with-complete-fixed-keys
  (let [expected [:list [:union :text {:id :uuid}]]
        {:keys [analysis scopes expressions address owner zipper tail keys-path]}
        (zipmap-list-fixture :vals 'v expected)
        proof #(zipmap/closed-values-read-type %1 %2 scopes address expected)]
    (is (= expected (proof analysis expressions)))
    (let [descendant (random-uuid)
          origin-path [:scopes [] :bindings address :origin-fn-id]
          order-path [:scopes [] :declaration-order]
          inherited (-> analysis
                        (assoc-in [:scopes [] :fn-id] descendant)
                        (assoc-in origin-path owner)
                        (assoc-in order-path [zipper owner descendant]))]
      (is (= expected (proof inherited expressions)))
      (is (nil? (proof (assoc-in inherited origin-path descendant) expressions)))
      (is (nil? (proof (assoc-in inherited order-path [zipper descendant]) expressions))))
    (is (nil? (proof (update-in analysis keys-path pop) expressions)))
    (is (nil? (proof (assoc-in analysis (into keys-path [0 :value-present]) false) expressions)))
    (is (nil? (proof analysis (assoc expressions tail {:op :supplied :type expected}))))
    (is (nil? (proof analysis (assoc-in expressions [address :binding-id] (random-uuid)))))))


(deftest a-closed-zipmap-checks-shallow-collection-unions-on-demand
  (let [domain [:union :text [:list :any]]
        expected {:name :text :payload domain}
        {:keys [analysis scopes expressions owner tail]} (zipmap-list-fixture :vals 'v [:list domain])
        writer (random-uuid)
        invocation [[owner []] [(random-uuid)]]
        scope (fn [[root path]] [root (into [writer] path)])
        address (fn [[usage path]] [(scope usage) path])
        producer (scope [owner []])
        checked-binding {:binding-id writer :expected-type expected
                         :expression {:kind :ref :fn-id owner}
                         :reference {:mode :value :actual-type expected}}
        source (assoc-in analysis [:scopes [] :signature :return] expected)
        nodes (into {[] {:bindings {invocation checked-binding}}}
                    (map (fn [[path node]]
                           [(into [writer] path)
                            (update node :bindings #(into {} (map (fn [[at entry]] [(address at) entry])) %))]))
                    (:scopes source))
        lowered (into {invocation {:op :invoke :type expected :binding-id writer :target-id owner :scope producer}}
                      (map (fn [[at expression]]
                             [(address at) (cond-> expression (:scope expression) (update :scope scope))]))
                      expressions)
        natives (into {} (map (fn [[usage abi]] [(scope usage) abi])) scopes)
        obligation {:address invocation :expected-type expected :trigger :container-materialization}
        proof #(materialized-record/proof {:scopes nodes} % natives obligation)
        receipt (proof lowered)
        check (materialized-record/build-check receipt)
        relay [[owner []] [(random-uuid)]]
        projected (assoc lowered relay {:op :read :source invocation :type expected})
        relay-proof (assoc-in nodes [[] :bindings relay]
                              {:expression {:kind :projection :scope (first invocation) :path (second invocation)}
                               :reference {:mode :projection :source invocation}})
        deferred #(#'ir/zipmap-record-read-type {:scopes relay-proof} % natives relay expected)
        payload (lazy-seq (throw (ex-info "Unexpected realization" {})))]
    (is (= expected (:type receipt)))
    (is (identical? payload (:payload (check {:name "example" :payload payload}))))
    (is (thrown? clojure.lang.ExceptionInfo (:payload (check {:name "example" :payload false}))))
    (is (nil? (proof (assoc lowered (address tail) {:op :supplied :type [:list domain]}))))
    (let [optional-name (assoc expected :name [:union :null :text])
          consumer (assoc-in nodes [[] :bindings invocation :expected-type] optional-name)
          inferred (assoc-in lowered [invocation :type] optional-name)
          wider-obligation (assoc obligation :expected-type optional-name)
          wider-proof (materialized-record/proof {:scopes consumer} inferred natives wider-obligation)
          check-wider (materialized-record/build-check wider-proof)
          incompatible (assoc optional-name :name [:union :null :uuid])]
      (is (= optional-name (:type wider-proof)))
      (is (identical? payload (:payload (check-wider {:name "example" :payload payload}))))
      (is (nil? (materialized-record/proof
                  {:scopes (assoc-in consumer [[] :bindings invocation :expected-type] incompatible)}
                  (assoc-in inferred [invocation :type] incompatible) natives
                  (assoc obligation :expected-type incompatible))))
      (is (nil? (materialized-record/proof {:scopes consumer}
                                           (assoc inferred (address tail) {:op :supplied :type [:list domain]})
                                           natives wider-obligation))))
    (let [untyped (assoc-in lowered [invocation :type] :any)
          consumer (assoc-in nodes [[] :bindings invocation :expected-type] :any)
          verify #(#'ir/zipmap-record-read-type {:scopes %} untyped natives invocation expected)]
      (is (= expected (verify consumer)))
      (is (nil? (verify (assoc-in consumer [[] :bindings invocation :reference :actual-type] :any))))
      (is (nil? (verify (assoc-in consumer [[writer] :signature :return] :any)))))
    (is (= expected (#'ir/zipmap-record-read-type {:scopes nodes} lowered natives invocation expected)))
    (is (= expected (deferred projected)))
    (is (nil? (deferred (assoc-in projected [relay :nil-when-absent?] true))))
    (is (nil? (deferred (assoc projected (address tail) {:op :supplied :type [:list domain]}))))))


(deftest prefixed-zipmap-keys-check-text-at-the-original-supplied-tail
  (let [expected [:list [:union :keyword :text]]
        {:keys [analysis scopes expressions address tail items]} (zipmap-list-fixture :keys 'k expected)
        first-item (:item-0 items)
        prefix (assoc expressions
                      first-item {:op :literal :value :class :type :keyword}
                      (:item-1 items) {:op :literal :value :method :type :keyword}
                      tail {:op :supplied :type [:list :text]})
        proof #(zipmap/literal-key-prefix-read-type analysis % scopes address expected)]
    (is (= [:list :any] (proof prefix)))
    (doseq [unproved [(assoc-in prefix [tail :type] [:list :any])
                      (assoc-in prefix [tail :optional-native-read?] true)
                      (assoc prefix first-item {:op :supplied :type :keyword})]]
      (is (nil? (proof unproved))))))


(deftest supplied-read-obligations-retain-the-same-validator
  (doseq [type [[:list :text] [:map :keyword :any]]]
    (let [supplied {:op :supplied :type type}
          read-type #(#'ir/supplied-read-type % type)]
      (is (= type (read-type supplied)))
      (is (nil? (read-type (assoc supplied :optional-native-read? true))))
      (is (nil? (read-type (assoc supplied :type :any))))
      (is (nil? (read-type (assoc supplied :op :invoke))))))
  (is (nil? (#'ir/supplied-read-type {:op :supplied :type 'a} 'a))))


(deftest computed-native-record-validates-the-full-declared-value-at-the-invocation
  (let [owner (random-uuid) binding (random-uuid) field (random-uuid)
        root [owner []] source [owner [binding]] address [root [field]]
        target (ids/fn-id "fixture" :receipt)
        shape {:ok :bool :value [:union :null [:map :keyword :any]]}
        native {:base-fn-id target :root-entry {:fn-id target :namespace "fixture" :name :receipt :return shape}}
        bound {:binding-id binding :expression {:kind :ref :fn-id target} :expected-type shape
               :reference {:mode :value :actual-type shape}}
        expr {:op :invoke :scope source :binding-id binding :target-id target :type shape}
        obligation {:kind :container-type :trigger :container-materialization :address address :expected-type shape}
        analysis {:scopes {[] {:bindings {address bound}}
                           [binding] {:fn-id target :signature-source native :signature {:return shape}}}
                  :obligations [obligation]}
        plan (#'ir/read-obligations analysis {address expr} {source native} {})
        [read-type] (get-in plan [:value-obligations address])
        lookup (ids/fn-id "core.collections" :get)
        call [owner [(random-uuid)]]
        alias-field [call [(random-uuid)]]
        native-path [(ids/slot-id lookup :coll)]
        input [call native-path]
        lookup-abi {:base-fn-id lookup :argument-paths {:coll native-path}
                    :root-entry {:fn-id lookup :namespace "core.collections" :name :get :lookup-mode :key :effects #{} :return :any
                                 :args '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any}}}
        project (fn [[scope path :as addr]]
                  {:expected-type shape :expression {:kind :projection :scope scope :path path}
                   :reference {:source addr :mode :projection :actual-type shape}})
        analysis (assoc-in analysis [:scopes (second call)] {:signature-source lookup-abi
                                                             :bindings {input (project alias-field) alias-field (project address)}})
        expressions {input {:op :read :source alias-field :type shape} alias-field {:op :read :source address :type shape} address expr}
        materialize #(#'ir/lookup-native-record? analysis % {call lookup-abi source native} (assoc obligation :address %2))]
    (is (= shape read-type))
    (is (materialize expressions input))
    (is (materialize expressions alias-field))
    (is (not (materialize (assoc-in expressions [alias-field :source] input) input)))
    (is (not (materialize (assoc-in expressions [address :op] :record) input)))
    (is (= {:ok false :value nil :extra 1} (validator/validate! read-type {:ok false :value nil :extra 1})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! read-type {:ok true})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! read-type {:ok true :value {"bad" 1}})))
    (doseq [[changed-expr changed-native changed-check]
            [[(assoc expr :op :record) native obligation]
             [(assoc expr :binding-id (random-uuid)) native obligation]
             [expr (assoc-in native [:root-entry :return] :any) obligation]
             [expr native (assoc obligation :additional-types [:jsonb])]]]
      (is (not (#'ir/computed-native-record? analysis {address changed-expr} {source changed-native} changed-check))))))


(deftest pairs-to-map-record-retains-a-validator-at-the-consuming-address
  (let [owner (random-uuid)
        edge (random-uuid)
        target (random-uuid)
        pairs (ids/fn-id "core.collections" :pairs->map)
        source [owner [edge]]
        address [[owner []] [(random-uuid)]]
        shape {:method :keyword :body [:union :input-stream :jsonb]}
        native {:base-fn-id pairs :argument-paths {:entries [(ids/slot-id pairs :entries)]}
                :root-entry {:fn-id pairs :namespace "core.collections" :name :pairs->map :collection-op :collect-pairs
                             :args {:entries [:list :any]} :return [:map :any :any] :effects #{}}}
        expression {:op :invoke :scope source :binding-id edge :target-id target :type shape}
        obligation {:kind :container-type :trigger :container-materialization :address address :expected-type shape}
        analysis {:scopes {[] {:bindings {address {:binding-id edge :expression {:kind :ref :fn-id target}
                                                   :expected-type shape :reference {:mode :value :actual-type shape}}}}
                           [edge] {:fn-id target :signature-source native :signature {:return shape}}}
                  :obligations [obligation]}
        checked (get-in (#'ir/read-obligations analysis {address expression} {source native} {})
                        [:value-obligations address])]
    (is (= [shape] checked))
    (is (= {:method :get :body "text"}
           (validator/validate! (first checked) {:method :get :body "text"})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! (first checked) {:body "text"})))
    (is (not (#'ir/computed-native-record? analysis {address expression}
                                           {source (assoc-in native [:root-entry :effects] #{:db})} obligation)))))


(deftest computed-map-checks-retain-their-native-read-boundary
  (let [owner (random-uuid)
        read-type (fn [module native field expected actual & [declared]]
                    (let [id (ids/fn-id module native)
                          source (case native
                                   :get (lookup-fixture/implementation :key)
                                   :contains? {:base-fn-id id :root-entry {:fn-id id :namespace module :name native
                                                                           :args (quote {:coll [:union :null [:list :any] [:map a :any]] :key :any})
                                                                           :effects #{} :return :bool :collection-op :has-key}
                                               :argument-paths (into {} (for [k [:coll :key]] [k [(ids/slot-id id k)]]))}
                                   :if {:base-fn-id id :root-entry {:fn-id id :namespace module :name native
                                                                    :args '{:test :any :then a :else b} :effects #{}
                                                                    :return '[:union a b] :control-op :choose}
                                        :argument-paths (into {} (for [k [:test :then :else]] [k [(ids/slot-id id k)]]))}
                                   (:map :filter)
                                   (let [[op k callback result]
                                         (if (= native :map)
                                           [:transform-items :func '[:fn {:item a} b :any :unknown] '[:list b]]
                                           [:filter-items :pred '[:fn {:item a} :bool #{} :unknown] '[:list a]])]
                                     {:base-fn-id id :argument-paths {:coll [(ids/slot-id id :coll)] k [(ids/slot-id id k)]}
                                      :root-entry {:fn-id id :namespace module :name native :collection-op op
                                                   :effects #{} :return result
                                                   :args {:coll '[:union :null [:list a]] k callback}}})
                                   :assert-eq {:base-fn-id id :root-entry {:fn-id id :namespace module :name native
                                                                           :control-op :assert-equal :effects #{}
                                                                           :args '{:actual a :expected a} :return 'a}
                                               :argument-paths (into {} (for [k [:actual :expected]] [k [(ids/slot-id id k)]]))}
                                   (:vec :distinct) {:base-fn-id id :root-entry {:fn-id id :namespace module :name native
                                                                                 :collection-op (if (= native :vec) :realize-vector :unique-items) :effects #{}
                                                                                 :args '{:coll [:list a]} :return '[:list a]}
                                                     :argument-paths {:coll [(ids/slot-id id :coll)]}}
                                   {:base-fn-id id :root-entry {:fn-id id :namespace module :name native}
                                    :argument-paths {field [(ids/slot-id id field)]}})
                          address [[owner []] (get-in source [:argument-paths field])]
                          node {:signature-source source :bindings {address {:expected-type declared :reference {:mode :value :actual-type actual}}}}]
                      (#'ir/field-read-type {:scopes {[] node}} {[owner []] source} address expected :invoke)))
        record {:name :text :required :bool}
        dictionary [:map [:union :keyword :text] :any]
        lookup [:union :null [:list :any] dictionary]
        asserted (read-type "core.logic" :assert-eq :actual record [:map :any :any])]
    (is (= record asserted))
    (is (= {:name "one" :required false :extra nil}
           (validator/validate! asserted {:name "one" :required false :extra nil})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! asserted {:name "one"})))
    (is (nil? (read-type "core.logic" :assert-eq :expected record [:map :any :any])))
    (doseq [branch [:then :else]]
      (is (= [:map :any :any] (read-type "core.logic" :if branch [:map :any :any] [:map :any :any]))))
    (is (nil? (read-type "core.logic" :if :test [:map :any :any] [:map :any :any])))
    (doseq [native [:get :contains?]]
      (is (= lookup (read-type "core.collections" native :coll lookup dictionary))))
    (is (nil? (read-type "core.collections" :get :key lookup dictionary)))
    (let [domain [:union :null [:list [:union :jsonb :uuid]]]
          checked (read-type "core.hof" :map :coll domain :any domain)]
      (is (= domain checked))
      (is (nil? (validator/validate! checked nil)))
      (let [xs [(random-uuid) "one"]]
        (is (= xs (validator/validate! checked xs))))
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! checked [:not-json])))
      (is (nil? (read-type "core.hof" :map :func domain :any domain)))
      (is (nil? (read-type "core.hof" :filter :coll domain :any)))
      (is (nil? (read-type "core.hof" :map :coll domain :any)))
      (let [other [:union :null [:list [:union :jsonb :fn]]]]
        (is (nil? (read-type "core.hof" :map :coll other :any other)))))
    (let [items [:list [:union :jsonb :keyword :uuid]]]
      (doseq [branch [:then :else]]
        (let [check (mapped/build-check (read-type "core.logic" :if branch items items items))
              checked (check (lazy-seq (list :first (Object.))))]
          (is (= :first (first checked)))
          (is (thrown? clojure.lang.ExceptionInfo (second checked)))))
      (is (nil? (read-type "core.logic" :if :test items items items)))
      (is (nil? (read-type "core.logic" :if :then items :any items)))
      (doseq [[module native] [["core.collections" :vec] ["core.collections" :distinct]
                               ["core.hof" :filter] ["core.hof" :map]]]
        (is (= items (read-type module native :coll items items))))
      (is (nil? (read-type "core.collections" :first :coll items items))))))


(deftest invoked-dictionaries-retain-the-checked-text-key-boundary
  (let [[owner edge target field] (repeatedly 4 random-uuid)
        dictionary [:map :text :any]
        nullable [:union :null dictionary]
        source [owner [edge]]
        address [[owner []] [field]]
        analysis {:scopes {[] {:bindings {address {:binding-id edge
                                                   :expression {:kind :ref :fn-id target}
                                                   :expected-type nullable
                                                   :reference {:mode :value :actual-type dictionary}}}}
                           [edge] {:fn-id target :signature {:return dictionary}}}}
        expression {:op :invoke :scope source :binding-id edge :target-id target :type nullable}
        check (fn [model cell] (#'ir/shallow-invocation-read model {address cell} {} address nullable))
        value {"key" (lazy-seq (throw (ex-info "Unexpected realization" {})))}]
    (is (= nullable (check analysis expression)))
    (is (identical? value (validator/validate! nullable value)))
    (is (nil? (validator/validate! nullable nil)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! nullable {:key 1})))
    (is (nil? (check (assoc-in analysis [:scopes [edge] :signature :return] :any) expression)))
    (is (nil? (check analysis (assoc expression :binding-id (random-uuid)))))))


(deftest optional-list-inputs-retain-the-computed-producers-nullability
  (let [[owner edge target field] (repeatedly 4 random-uuid)
        element [:union :null [:map :any :any]]
        list-type [:list element]
        nullable [:union :null list-type]
        address [[owner []] [field]]
        expression {:op :invoke :scope [owner [edge]] :binding-id edge :target-id target :type nullable}
        analysis {:scopes {[] {:bindings {address {:binding-id edge
                                                   :expression {:kind :ref :fn-id target}
                                                   :expected-type nullable
                                                   :reference {:mode :value :actual-type list-type}}}}
                           [edge] {:fn-id target :signature {:return list-type}}}}
        check (fn [model cell] (#'ir/shallow-invocation-read model {address cell} {} address nullable))
        receipt (check analysis expression)
        guard (mapped/build-check receipt)
        value [{:id 1} nil]
        tail (lazy-seq (list "invalid"))
        streamed (guard (cons {:id 1} tail))]
    (is (identical? value (guard value)))
    (is (= {:id 1} (first streamed)))
    (is (= [{:path [1] :code :type-mismatch}]
           (try (second streamed) (catch clojure.lang.ExceptionInfo e (:errors (ex-data e))))))
    (is (thrown? clojure.lang.ExceptionInfo (guard nil)))
    (is (nil? (check (assoc-in analysis [:scopes [edge] :signature :return] :any) expression)))
    (is (nil? (check analysis (assoc expression :binding-id (random-uuid)))))))


(deftest lookup-literal-keeps-the-private-key-domain-at-its-physical-reader
  (let [native (ids/fn-id "core.collections" :get)
        scope [(random-uuid) []]
        path [(ids/slot-id native :coll)]
        input [scope [(random-uuid)]]
        reader [scope path]
        args '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any}
        declared (variables/type-in-scope scope (:coll args))
        binder (variables/type-in-scope scope 'a)
        node {:signature-source {:base-fn-id native :argument-paths {:coll path}
                                 :root-entry {:fn-id native :name :get :lookup-mode :key :effects #{} :namespace "core.collections" :args args :return :any}}
              :bindings {reader {:expression {:kind :projection :scope scope :path (second input)}
                                 :reference {:mode :projection :source input} :expected-type declared}
                         input {:expression {:kind :value :value {:name "n"}} :reference {:mode :literal}}}}
        graph {:scopes {[] node}}
        domain #(lookup/collection-read-domain % input declared :literal)]
    (is (= [:union :null [:list :any] [:map :any :any]] (domain graph)))
    (is (nil? (domain (assoc graph :substitution {binder :keyword}))))
    (is (nil? (domain (assoc-in graph [:scopes [] :signature :return] binder))))
    (is (nil? (domain (assoc-in graph [:scopes [] :bindings reader :expression :path] [(random-uuid)]))))
    (is (nil? (domain (assoc-in graph [:scopes [] :bindings input :reference :mode] :value))))))


(deftest containment-literal-uses-the-native-collection-domain
  (let [native (ids/fn-id "core.collections" :contains?)
        scope [(random-uuid) []]
        path [(ids/slot-id native :coll)]
        address [scope path]
        args '{:coll [:union :null [:list :any] [:map a :any]] :key :any}
        expected (variables/type-in-scope scope (:coll args))
        node {:signature-source {:base-fn-id native :argument-paths {:coll path}
                                 :root-entry {:fn-id native :name :contains? :collection-op :has-key :namespace "core.collections"
                                              :args args :return :bool :effects #{}}}
              :bindings {address {:expression {:kind :value :value {:effects true}}
                                  :reference {:mode :literal}}}}
        domain #(lookup/collection-read-domain {:scopes {[] %}} address expected :literal)]
    (is (= [:union :null [:list :any] [:map :any :any]] (domain node)))
    (is (nil? (domain (assoc-in node [:signature-source :root-entry :args :key] 'a))))))


(deftest materialized-lookup-uses-the-domain-of-its-sole-projected-input
  (let [id (ids/fn-id "core.collections" :get)
        scope [(random-uuid) []]
        input [scope [(random-uuid)]]
        path [(ids/slot-id id :coll)]
        reader [scope path]
        args '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any}
        declared (variables/type-in-scope scope (:coll args))
        domain [:union :null [:list :any] [:map :any :any]]
        implementation {:base-fn-id id :argument-paths {:coll path}
                        :root-entry {:fn-id id :name :get :lookup-mode :key :effects #{} :namespace "core.collections" :args args :return :any}}
        graph {:scopes {[] {:bindings {reader {:expression {:kind :projection :scope scope :path (second input)}
                                               :reference {:mode :projection :source input :actual-type declared}
                                               :expected-type declared}}}}}
        expressions {reader {:op :read :source input} input {:op :supplied :type declared}}
        read-domain (fn [g e scopes]
                      (lookup/projected-read-type g (lookup/single-collection-inputs g e scopes) scopes reader declared))]
    (is (= domain (read-domain graph expressions {scope implementation})))
    (is (nil? (read-domain graph (assoc expressions [scope [(random-uuid)]] {:op :read :source input}) {scope implementation})))
    (is (nil? (read-domain graph expressions {scope (assoc implementation :base-fn-id (random-uuid))})))
    (is (nil? (read-domain (assoc-in graph [:scopes [] :signature :return] (variables/type-in-scope scope 'a))
                           expressions {scope implementation})))
    (is (nil? (lookup/projected-read-type graph expressions {scope implementation} reader declared)))))


(deftest computed-assoc-input-keeps-its-checked-key-domain
  (let [native (ids/fn-id "core.collections" :assoc)
        scope [(random-uuid) []]
        path [(ids/slot-id native :map)] address [scope path]
        args '{:map [:union :null [:map a :any]] :key :any :value :any}
        declared (variables/type-in-scope scope (:map args))
        actual [:union :null [:map :keyword :any]]
        node {:signature-source {:base-fn-id native :argument-paths {:map path}
                                 :root-entry {:fn-id native :name :assoc :map-key-arg :key :namespace "core.collections" :args args :effects #{} :return :any}}
              :bindings {address {:reference {:mode :value :actual-type actual}}}}
        domain #(lookup/collection-read-domain {:scopes {[] %}} address declared %2)]
    (is (= actual (domain node :invoke)))
    (is (nil? (domain node :read)))
    (is (nil? (domain (assoc-in node [:signature-source :root-entry :args :key] 'a) :invoke)))
    (is (nil? (domain (assoc-in node [:signature :return] (variables/type-in-scope scope 'a)) :invoke)))
    (is (nil? (domain (assoc-in node [:bindings address :reference :mode] :callable) :invoke)))))


(deftest native-get-checks-a-nullable-dictionary-projected-through-an-untyped-alias
  (let [[owner edge dictionary-id alias-id] (repeatedly 4 random-uuid)
        scope [owner [edge]]
        parent [owner []]
        id (ids/fn-id "core.collections" :get)
        args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
        paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
        reader [scope (:coll paths)]
        input-alias [scope [alias-id]]
        source [parent [dictionary-id]]
        dictionary [:union :null [:map :any :any]]
        expected [:union :null [:list :any] [:map :any :any] [:set :any]]
        abi {:base-fn-id id :root-entry {:fn-id id :name :get :lookup-mode :key :namespace "core.collections"
                                         :args args :return :any :effects #{}}
             :argument-paths paths}
        projection (fn [[source-scope source-path :as at] type]
                     {:expected-type :any :reference {:mode :projection :source at :actual-type type}
                      :expression {:kind :projection :scope source-scope :path source-path}})
        analysis {:scopes {[] {:configured-contract {:fields [{:id dictionary-id :type dictionary}]}}
                           [edge] {:signature-source abi
                                   :bindings {reader (projection input-alias :any)
                                              input-alias (projection source dictionary)}}}}
        expressions {reader {:op :read :type :any :source input-alias}
                     input-alias {:op :read :type :any :source source}
                     source {:op :supplied :type dictionary}}
        contract (fn [model expr implementation type]
                   (lookup/projected-nullable-dictionary-read-type model expr {scope implementation} reader type))]
    (is (= dictionary (contract analysis expressions abi expected)))
    (is (nil? (contract analysis expressions abi [:union :null [:map :text :int]])))
    (is (nil? (contract analysis (assoc-in expressions [input-alias :source] input-alias) abi expected)))
    (is (nil? (contract analysis expressions (assoc-in abi [:root-entry :effects] #{:network}) expected)))
    (is (nil? (contract (assoc-in analysis [:scopes [] :configured-contract :fields 0 :type] :any)
                        expressions abi expected)))))


(deftest native-call-retains-a-checked-whole-record-through-its-alias
  (let [[owner edge request-field uri-field alias-field] (repeatedly 5 random-uuid)
        scope [owner [edge]]
        parent [owner []]
        id (ids/fn-id "core.system" :call)
        abi {:base-fn-id id :root-entry {:fn-id id :namespace "core.system" :name :call :control-op :apply-one
                                         :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b :effects #{}}
             :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) [:func :arg])}
        argument [scope (get-in abi [:argument-paths :arg])]
        callable [scope (get-in abi [:argument-paths :func])]
        input-alias [scope [alias-field]]
        source [parent [request-field]]
        leaf [parent [request-field uri-field]]
        expected {:uri :text}
        project (fn [[source-scope source-path :as at]]
                  {:expected-type expected :reference {:mode :projection :source at :actual-type expected}
                   :expression {:kind :projection :scope source-scope :path source-path}})
        expressions {argument {:op :read :type expected :source input-alias}
                     input-alias {:op :read :type expected :source source}
                     callable {:op :supplied :type [:fn {:arg expected} :text :any :unknown]}
                     source {:op :record :type expected :fields [[:uri leaf]]}
                     leaf {:op :supplied :type :text}}
        obligation (fn [address] {:address address :kind :value-type :trigger :field-read :expected-type expected})
        analysis {:scopes {[edge] {:bindings {argument (project input-alias) input-alias (project source)}
                                   :signature-source abi}}
                  :public-input {:routes {[:request] {:address source :kind :input-field :whole-bindable? true}}}
                  :obligations (mapv obligation [argument input-alias])}
        obligations (#'ir/read-obligations analysis expressions {scope abi} {})]
    (is (= {argument [expected] input-alias [expected]} (:value-obligations obligations)))
    (is (= {source :any} (:whole-record-inputs obligations)))
    (is (nil? (#'ir/projected-call-record-source analysis (assoc-in expressions [input-alias :nil-when-absent?] true)
                                                 {scope abi} input-alias expected)))
    (is (nil? (#'ir/projected-call-record-source analysis (assoc-in expressions [leaf :op] :invoke)
                                                 {scope abi} input-alias expected)))))


(deftest computed-assoc-input-keeps-a-proved-text-key-a-text-key
  (let [native (ids/fn-id "core.collections" :assoc)
        [root target binding] (repeatedly 3 random-uuid)
        scope [root []]
        producer [root [binding]]
        paths (into {} (map #(vector % [(ids/slot-id native %)])) [:map :key :value])
        field (:map paths)
        input [scope field]
        args '{:map [:union :null [:map a :any]] :key :any :value :any}
        expected (variables/type-in-scope scope (:map args))
        abi {:base-fn-id native :argument-paths paths
             :root-entry {:fn-id native :name :assoc :map-key-arg :key :namespace "core.collections" :args args :return :any :effects #{}}}
        graph {:scopes {[] {:signature-source abi
                            :bindings {input {:binding-id binding :expression {:kind :ref :fn-id target}
                                              :reference {:mode :value :actual-type [:union :null [:map :keyword :any]]}}}}
                        [binding] {:signature-source abi :fn-id target}}}
        literal [producer (:key paths)]
        expressions {input {:op :invoke :binding-id binding :target-id target :scope producer}
                     literal {:op :literal :value "post"}
                     [producer field] {:op :literal :value {}}}
        check #(lookup/text-assoc-input-type graph % {scope abi producer abi} input expected)]
    (is (= [:map :text :any] (check expressions)))
    (is (= [:map :text :any]
           (lookup/text-assoc-input-type graph expressions {scope abi producer abi} input [:union :null [:map :keyword :any]])))
    (is (nil? (lookup/text-assoc-input-type (assoc-in graph [:scopes [] :metadata-proofs binding] {:address input})
                                            expressions {scope abi producer abi} input expected)))
    (is (nil? (check (assoc-in expressions [literal :value] :post))))
    (is (nil? (check (assoc-in expressions [[producer field] :value] {:other true}))))
    (is (nil? (check (assoc-in expressions [input :binding-id] (random-uuid)))))))


(deftest assoc-over-an-open-zipmap-retains-a-dictionary-check
  (let [[root assoc-use nested] (repeatedly 3 random-uuid)
        reader [root []] assoc-scope [root [assoc-use]] zip [root [assoc-use nested]]
        assoc-id (ids/fn-id "core.collections" :assoc)
        zip-id (ids/fn-id "core.collections" :zipmap)
        abi (fn [id name args return]
              {:base-fn-id id :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
               :root-entry {:fn-id id :name name :namespace "core.collections" :args args :return return :effects #{}}})
        assoc-abi (assoc-in (abi assoc-id :assoc '{:map [:union :null [:map a :any]] :key :any :value :any} :any) [:root-entry :map-key-arg] :key)
        zip-abi (assoc-in (abi zip-id :zipmap '{:keys [:list k] :vals [:list v]} '[:map k v]) [:root-entry :collection-op] :pair-lists)
        scopes {assoc-scope assoc-abi zip zip-abi}
        output [reader [(random-uuid)]]
        operand [assoc-scope (get-in assoc-abi [:argument-paths :map])]
        key-address [assoc-scope (get-in assoc-abi [:argument-paths :key])]
        zip-keys [zip (get-in zip-abi [:argument-paths :keys])]
        variable (variables/type-in-scope zip 'k)
        dictionary [:map [:union :keyword variable] :any]
        optional [:union :null dictionary]
        reference (fn [id target expected]
                    {:binding-id id :expression {:kind :ref :fn-id target}
                     :expected-type expected :reference {:mode :value :actual-type dictionary}})
        graph {:scopes {[] {:bindings {output (reference assoc-use assoc-id dictionary)}}
                        [assoc-use] {:fn-id assoc-id :signature-source assoc-abi :signature {:return dictionary}
                                     :bindings {operand (reference nested zip-id optional)
                                                key-address {:reference {:mode :literal :actual-type :keyword}}}}
                        [assoc-use nested] {:fn-id zip-id :signature-source zip-abi :signature {:return dictionary}}}}
        expressions {output {:op :invoke :binding-id assoc-use :scope assoc-scope :target-id assoc-id :type dictionary}
                     operand {:op :invoke :binding-id nested :scope zip :target-id zip-id :type optional}
                     key-address {:op :literal :value :body :type :any}
                     zip-keys {::zipmap/open-element-variable variable}}
        result-check #(lookup/assoc-dictionary-read-type graph % scopes output dictionary)]
    (is (= [:map :any :any] (result-check expressions)))
    (is (= [:map :any :any] (lookup/assoc-dictionary-read-type graph expressions scopes operand optional)))
    (is (nil? (result-check (assoc-in expressions [key-address :value] "body"))))
    (is (nil? (result-check (dissoc expressions zip-keys))))
    (is (nil? (result-check (assoc-in expressions [output :target-id] (random-uuid)))))))


(deftest generated-merge-operands-require-the-private-map-key-contract
  (let [owner (random-uuid) binding (random-uuid)
        merge-id (ids/fn-id "demo" :combine)
        input [(ids/slot-id merge-id :inputs)] item [(random-uuid)]
        scope [owner [binding]] operand [scope item]
        args '{:inputs [:list [:union :null [:map a :any]]]}
        contract {:fn-id merge-id :namespace "demo" :name :combine :effects #{} :map-merge-arg :inputs :args args :return [:map :any :any]}
        graph {:scopes {[] {:signature-source {:base-fn-id merge-id :root-entry contract :argument-paths {:inputs input}}}
                        [binding] {:signature-source {:generated-list {:operands [:item-0]} :argument-paths {:item-0 item}}
                                   :bindings {operand {:reference {:mode :value :actual-type [:union :empty-map {:name :text}]}}}}}
               :dependencies [{:from [[owner []] input] :to scope :mode :value}]}
        validator #(when-let [t (#'ir/field-read-type % {} operand '[:union :null [:map a$builder :any]] :invoke)] t)]
    (is (= [:union :null [:map :any :any]] (validator graph)))
    (is (= [:union :null [:map :any :any]]
           (validator (assoc-in graph [:scopes [binding] :bindings operand :reference :actual-type] :jsonb))))
    (is (nil? (validator (assoc-in graph [:scopes [] :signature-source :root-entry :return] '[:map a :any]))))
    (is (nil? (validator (update-in graph [:scopes [] :signature-source :root-entry] dissoc :map-merge-arg))))
    (is (nil? (validator (assoc graph :dependencies []))))
    (is (nil? (validator (assoc-in graph [:scopes [binding] :bindings operand :reference :actual-type] :text))))))


(def ^:private base-definitions
  {:root {:input {:user {:name :text :unused :text} :result :text}
          :return :text :bindings {[:user :name] {:value "Ada"} [:result] {:ref :child :id :use}}}
   :child {:input {:x :text} :return :text}})


(defn- structural-model
  ([] (structural-model base-definitions))
  ([definitions]
   ;; A deliberately explicit checker seam for pure BB lowering tests. These
   ;; assertions prove routing, not typing; compile-test uses the real checker.
   (fixture/model definitions :root
                  (fn [{:keys [substitution]}]
                    {:status :checked :substitution substitution}))))


(defn- lower
  ([model] (lower model base-definitions))
  ([{:keys [analysis context]} definitions]
   (ir/lower-checked analysis {:snapshot-id (:snapshot-id context)
                               :implementations (fixture/implementations definitions
                                                                         {:root (fn [_ _]) :child (fn [_ _])})})))


(deftest nullable-unconstrained-map-operands-keep-their-structural-check
  (let [check #(#'ir/field-read-type {} {} [[(random-uuid) []] []] % :read)]
    (doseq [shape [[:union :null [:map :keyword :any]]
                   [:union :null [:map :any :any]]
                   [:union [:map :any :any] [:list :any] :null]]]
      (is (= shape (check shape))))
    (is (nil? (check '[:union :null [:map a :any]])))
    (is (nil? (check [:union :null [:map :text :int]])))))


(deftest checked-plan-seam-lowers-with-free-required-parameters
  (let [model (structural-model)
        plan (lower model)]
    (is (= :checked (get-in model [:analysis :status])))
    (is (= :literal (get-in plan [:expressions (fixture/address :root [] :root [:user :name]) :op])))
    (is (= :invoke (get-in plan [:expressions (fixture/address :root [] :root [:result]) :op])))
    (is (= #{(fixture/address :root [] :root [:user :unused])
             (fixture/address :root [:use] :child [:x])} (:parameters plan)))
    (is (= (:parameters plan) (:required-addresses plan)))))


(deftest incomplete-checking-and-runtime-obligations-are-never-dropped
  (let [model (structural-model)
        code (fn [model] (try (lower model) (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (is (= :unchecked-plan (code (assoc-in model [:analysis :status] :incomplete))))
    (is (= :unchecked-plan (code (assoc-in model [:analysis :coverage :type-checker] false))))
    (is (= :snapshot-mismatch (code (assoc-in model [:context :snapshot-id] (random-uuid)))))
    (is (= :runtime-obligations-required (code (assoc-in model [:analysis :obligations] [{:kind :value-type}]))))
    (is (= :runtime-obligations-required (code (assoc-in model [:analysis :scopes [] :obligations] [{}]))))
    (is (= :closure-plan-mismatch (code (assoc-in model [:analysis :closures] {:x {}}))))))


(deftest checked-closure-partitions-public-inputs-from-invocation-parameters
  (let [definitions {:root {:input {:callback [:fn {:item :any} :any #{}] :config :any} :return :any
                            :bindings {[:callback] {:ref :child :id :callback-use}}}
                     :child {:input {:item :any :config :any} :return :any
                             :field-origins {[:config] :root}}}
        model (structural-model definitions)
        plan (lower model definitions)
        callback (fixture/address :root [] :root [:callback])
        configuration (fixture/address :root [] :root [:config])
        item (fixture/address :root [:callback-use] :child [:item])
        capture (fixture/address :root [:callback-use] :root [:config])
        closure (get-in plan [:closures callback])
        read-check {:address callback :kind :value-type :trigger :field-read :expected-type (:type closure)}
        code (fn [changed]
               (try (lower changed definitions)
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (is (= :closure (get-in plan [:expressions callback :op])))
    (is (= [[:item] [{:name :item :address item :required? true}]]
           ((juxt :parameters :call-sites) closure)))
    (is (= #{configuration} (:parameters plan)))
    (is (= #{item} (get-in plan [:frame-layouts (:scope closure) :required-addresses])))
    (is (= configuration (get-in plan [:expressions capture :source])))
    (is (= :callback-parameter-shape-required
           (code (assoc-in model [:analysis :closures callback :call-sites 0 :value-path] [:nested]))))
    (is (= :closure-capture-route-mismatch
           (code (assoc-in model [:analysis :closures callback :captures 0 :source] item))))
    (is (= :unsupported-closure-scope
           (code (assoc-in model [:analysis :closures callback :external-captures] [{:target item}]))))
    (is (= {} (:value-obligations (lower (assoc-in model [:analysis :obligations] [read-check]) definitions))))
    (is (= :runtime-obligations-required
           (code (assoc-in model [:analysis :obligations] [(assoc read-check :expected-type :any)]))))
    (is (= :unproved-closure-contract
           (code (assoc-in model [:analysis :closures callback :callable-type] [:fn {} :bool #{}]))))
    (is (= :cross-frame-expression
           (code (assoc-in model [:analysis :scopes [] :bindings configuration]
                           {:reference {:mode :projection :source item}}))))))


(deftest a-generated-list-operand-can-read-its-parent-callables-captured-initializer
  (let [id (random-uuid)
        root [id []]
        callback [id [(random-uuid)]]
        child (fn [parent] [id (conj (second parent) (random-uuid))])
        producer (child callback)
        builder (child callback)
        operand [(random-uuid)]
        source [callback [(random-uuid)]]
        reader [builder operand]
        creator [root [(random-uuid)]]
        scopes {root {} callback {} producer {}
                builder {:generated-list {:operands [:item-0]}
                         :argument-paths {:item-0 operand}}}
        expressions {source {:op :invoke :scope producer :lexical-value-owner root}
                     reader {:op :read :source source}}
        closures {creator {:scope callback :record-addresses #{}}}
        layouts #(#'ir/frame-layouts root %1 expressions %2 [] #{} nil)
        rejection (fn [scopes closures]
                    (try (layouts scopes closures)
                         (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (is (= #{root callback} (set (keys (layouts scopes closures)))))
    (is (= :cross-frame-expression (rejection (update scopes builder dissoc :generated-list) closures)))
    (is (= :cross-frame-expression (rejection (assoc-in scopes [builder :generated-list :operands] []) closures)))
    (is (= :cross-frame-expression (rejection scopes (assoc-in closures [creator :detachable?] true))))))


(deftest polymorphic-closure-contract-must-agree-for-every-substitution
  (let [actual '[:fn {:value b} [:union :null a b] #{} #{:jvm-server}]
        expected (assoc actual 3 :any 4 :unknown)
        fits? (fn [a b] (reference/checked-closure-subtype? a b false))]
    (is (fits? actual expected))
    (let [renamed (assoc expected 1 {:item 'b})]
      (is (not (fits? actual renamed)))
      (is (reference/checked-closure-subtype? actual renamed true))
      (is (not (reference/checked-closure-subtype? actual (assoc renamed 1 {:item 'a}) true))))
    (is (not (fits? actual (assoc-in expected [1 :value] 'a))))
    (is (not (fits? actual (assoc expected 2 'w))))
    (is (not (fits? actual (assoc expected 2 [:secret (nth actual 2)]))))
    (is (not (fits? (assoc actual 3 #{:io}) (assoc expected 3 #{}))))
    (is (not (fits? actual (assoc expected 4 #{:browser-main})))))
  (let [actual '[:fn {:item :any} [:list a] #{} #{:jvm-server}]
        expected '[:fn {:item :jsonb} [:list a] :any :unknown]
        fits? #(reference/checked-closure-subtype? %1 %2 true)]
    (is (fits? actual expected))
    (is (not (fits? (assoc actual 1 {:item :text}) expected)))
    (is (not (fits? actual (assoc expected 1 {:item 'a}))))
    (is (not (fits? actual (assoc expected 2 '[:list b]))))
    (is (not (fits? (assoc actual 3 #{:db}) (assoc expected 3 #{}))))))


(deftest only-verified-unary-collection-callback-fields-are-positional
  (doseq [[name arg callback ret] '[[:map :func [:fn {:item a} b :any :unknown] [:list b]]
                                    [:filter :pred [:fn {:item a} :bool #{} :unknown] [:list a]]
                                    [:sort-by :key-fn [:fn {:item a} b #{} :unknown] [:list a]]
                                    [:group-by :key-fn [:fn {:item a} b #{} :unknown] [:map b [:list a]]]]]
    (let [native (ids/fn-id "core.hof" name)
          scope [(random-uuid) []]
          paths (into {} (map (fn [k] [k [(ids/slot-id native k)]])) [arg :coll])
          abi {:base-fn-id native :argument-paths paths
               :root-entry {:fn-id native :name name :namespace "core.hof" :effects #{}
                            :args {:coll '[:union :null [:list a]] arg callback} :return ret}}
          verified? (fn [source path]
                      (lookup/positional-collection-callback? {:scopes {[] {:signature-source source}}}
                                                              {scope source} [scope path]))]
      (is (verified? abi (paths arg)))
      (is (not (verified? abi (paths :coll))))
      (doseq [changed [(assoc-in abi [:root-entry :args arg] :any)
                       (assoc-in abi [:root-entry :return] :any)
                       (assoc-in abi [:root-entry :effects] #{:io})
                       (assoc-in abi [:argument-paths arg] [(random-uuid)])]]
        (is (not (verified? changed (get-in changed [:argument-paths arg]))))))))


(deftest explicit-zero-parameter-closure-has-only-lexical-captures
  (let [definitions {:root {:input {:callback [:fn {} :any #{}] :config :any} :return :any
                            :bindings {[:callback] {:ref :child :id :callback-use} [:config] {:value nil}}}
                     :child {:input {:config :any} :return :any :lambda-params []
                             :field-origins {[:config] :root}}}
        plan (lower (structural-model definitions) definitions)
        callback (fixture/address :root [] :root [:callback])
        closure (get-in plan [:closures callback])
        capture (fixture/address :root [:callback-use] :root [:config])]
    (is (= [] (:parameters closure) (:call-sites closure)))
    (is (= #{} (get-in plan [:frame-layouts (:scope closure) :parameters])))
    (is (= (fixture/address :root [] :root [:config]) (get-in plan [:expressions capture :source])))))


(deftest structural-callbacks-route-multiple-names-through-nested-value-references
  (let [definitions
        {:root {:input {:callback [:fn {:request {:uri :text} :suffix :text} :text #{}]} :return :text
                :bindings {[:callback] {:ref :body :id :body-use}}}
         :body {:input {:left :text :right :text :end :text} :return :text
                :bindings {[:left] {:ref :read-request :id :left-use}
                           [:right] {:ref :read-request :id :right-use}
                           [:end] {:ref :read-suffix :id :suffix-use}}}
         :read-request {:input {:request {:uri :text}} :return :text}
         :read-suffix {:input {:suffix :text} :return :text}}
        lower-case (fn [defs]
                     (let [{:keys [context analysis]} (structural-model defs)
                           native (zipmap (keys defs) (repeat (fn [_ _])))]
                       (ir/lower-checked analysis {:snapshot-id (:snapshot-id context)
                                                   :implementations (fixture/implementations defs native)})))
        closure (first (vals (:closures (lower-case definitions))))
        values (arguments/route-values (:parameter-surface closure) {:request {:uri "/a"} :suffix "ok"})
        occurrence (fn [use-id owner fields] (fixture/address :root [:body-use use-id] owner fields))]
    (is (= #{:request :suffix} (set (:parameters closure))))
    (is (empty? (:external-addresses closure)))
    (is (= 2 (count (:record-addresses closure))))
    (is (= "/a" (get values (occurrence :left-use :read-request [:request :uri]))
           (get values (occurrence :right-use :read-request [:request :uri]))))
    (is (= "ok" (get values (occurrence :suffix-use :read-suffix [:suffix]))))
    (let [mismatched (-> definitions
                         (assoc :read-different-request {:input {:request {:uri :int}} :return :text})
                         (assoc-in [:body :bindings [:right] :ref] :read-different-request))]
      (is (= :unproved-closure-contract
             (try (lower-case mismatched) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))))


(deftest exposed-callback-captures-are-supplied-by-the-enclosing-frame
  (let [definitions {:root {:input {:style {:callback [:fn {:item :text} :text #{}]}} :return :text
                            :bindings {[:style :callback] {:ref :child :id :callback-use}}}
                     :child {:input {:item :text :mark :text} :return :text}}
        model (structural-model definitions)
        plan (lower model definitions)
        style (fixture/address :root [] :root [:style])
        callback (fixture/address :root [] :root [:style :callback])
        item (fixture/address :root [:callback-use] :child [:item])
        mark (fixture/address :root [:callback-use] :child [:mark])
        closure (get-in plan [:closures callback])
        fail (fn [changed]
               (try (lower changed definitions)
                    (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
    (is (= [:item] (:parameters closure)))
    (is (= #{mark} (:external-addresses closure) (:parameters plan) (:required-addresses plan)))
    (is (= {style {} mark "!"}
           (arguments/route-values (get-in model [:analysis :public-input]) {:style {:callback {:mark "!"}}})))
    (is (= #{item} (get-in plan [:frame-layouts (:scope closure) :parameters])))
    (is (= #{item} (get-in plan [:frame-layouts (:scope closure) :required-addresses])))
    (is (true? (get (ir/present-addresses (get-in plan [:frame-layouts (:root-scope plan) :presence-program])
                                          {mark "!"})
                    mark)))
    (is (= :unsupported-closure-scope
           (fail (assoc-in model [:analysis :closures callback :external-captures]
                           [{:target mark :value-path [:nested]}]))))
    (is (= :unsupported-closure-scope
           (fail (update-in model [:analysis :public-input :routes] dissoc [:style :callback :mark]))))))


(deftest special-base-semantics-and-missing-abi-provenance-reject
  (let [{:keys [analysis context]} (structural-model)
        impls (fixture/implementations base-definitions {:root (fn [_ _]) :child (fn [_ _])})
        target (fixture/id :child)
        code (fn [impls]
               (try (ir/lower-checked analysis {:snapshot-id (:snapshot-id context) :implementations impls})
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (is (= :resolved-implementation-required (code (update impls target dissoc :root-entry))))
    (is (= :implementation-abi-mismatch (code (assoc-in impls [target :argument-paths] {}))))
    (is (= :compile-time-value-compilation-required
           (code (assoc-in impls [target :root-entry :compile-time-value?] true))))
    (is (= :lazy-sequence-abi-required
           (code (assoc-in impls [target :root-entry :lazy-seq-args] #{:x}))))))


(deftest callback-record-uses-identity-stable-routes-and-explicit-presence
  (let [item {:value :any :details {:flag :any}}
        definitions {:root {:input {:callback [:fn {:item item} :any #{}]} :return :any
                            :bindings {[:callback] {:ref :child :id :use}}}
                     :child {:input {:item item} :optional #{[:item :details]} :return :any}}
        model (structural-model definitions)
        callback (fixture/address :root [] :root [:callback])
        address (partial fixture/address :root [:use] :child)
        item-address (address [:item])
        detail-address (address [:item :details])
        value-address (address [:item :value])
        flag-address (address [:item :details :flag])
        plan (lower model definitions)
        closure (get-in plan [:closures callback])
        layout (get-in plan [:frame-layouts (:scope closure)])]
    (is (= #{item-address} (:required-addresses layout)))
    (is (= #{item-address detail-address} (:record-inputs layout)))
    (is (= #{value-address flag-address} (:parameters layout)))
    (is (= {item-address {} value-address nil detail-address {} flag-address false}
           (arguments/route-values (:parameter-surface closure) {:item {:value nil :details {:flag false}}})))
    (is (= {item-address {} value-address nil}
           (arguments/route-values (:parameter-surface closure) {:item {:value nil}})))
    (is (false? (get (ir/present-addresses (:presence-program layout) {item-address {} value-address false})
                     detail-address)))
    (is (= :callback-parameter-shape-required
           (try
             (lower (update-in model [:analysis :closures callback :call-sites] pop) definitions)
             (catch clojure.lang.ExceptionInfo failure (:code (ex-data failure))))))))


(deftest a-nested-projection-can-read-an-ancestor-frame-cell-through-an-active-callback
  (let [[id outer edge key target] (repeatedly 5 random-uuid)
        root [id []]
        owner [id [outer]]
        callback [id [outer edge]]
        source [owner [key]]
        address [callback [target]]
        outer-creator [root [(random-uuid)]]
        creator [owner [(random-uuid)]]
        binding {:expression {:kind :projection :scope owner :path [key]} :reference {:mode :projection :source source}}
        enclosing (#'ir/enclosing-projection-scope #{callback} address binding)
        scopes {root {} owner {} callback {}}
        expressions {source {:op :supplied} address {:op :read :source source :enclosing-projection enclosing}}
        layouts (fn [expressions closures]
                  (try (set (keys (#'ir/frame-layouts root scopes expressions closures [] #{} nil)))
                       (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (is (= owner enclosing))
    (is (nil? (#'ir/enclosing-projection-scope #{} address binding)))
    (is (nil? (#'ir/enclosing-projection-scope #{owner} address binding)))
    (is (= owner (#'ir/enclosing-projection-scope #{owner callback} address binding)))
    (is (nil? (#'ir/enclosing-projection-scope #{callback} address (assoc-in binding [:expression :path] [(random-uuid)]))))
    (is (nil? (#'ir/enclosing-projection-scope #{callback} [[id [(random-uuid)]] [target]] binding)))
    (let [inner {creator {:scope callback :record-addresses #{}}}
          nested (assoc inner outer-creator {:scope owner :record-addresses #{} :detachable? true})
          detached (assoc-in nested [creator :detachable?] true)
          lifetime-input {:root-scope root :scopes {(second callback) {:bindings {address binding}}}}]
      (is (= #{root callback} (layouts expressions inner)))
      (is (= #{root owner callback} (layouts expressions nested)))
      (is (= #{callback} (:dependent (#'ir/projection-lifetimes lifetime-input expressions))))
      (is (= :cross-frame-expression (layouts expressions detached)))
      (is (= :cross-frame-expression (layouts (update expressions address dissoc :enclosing-projection) inner))))))


(deftest checked-value-input-keeps-its-ancestor-frame-across-a-callback
  (let [[id outer callback-id use-id field] (repeatedly 5 random-uuid)
        root [id []]
        owner [id [outer]]
        callback [id [outer callback-id]]
        reader [id [outer callback-id use-id]]
        source [owner [field]]
        address [reader [field]]
        route {:from address :source source :role :dependency-input :via use-id}
        edge {:to reader :binding-id use-id :mode :value}
        analysis {:root-scope root ::ir/callback-scopes #{callback} :dependencies [edge]}
        enclosing #(#'ir/enclosing-dependency-source % address route)
        expressions {source {:op :invoke}
                     address {:op :read :source source :enclosing-projection owner :enclosing-dependency-read? true}}]
    (is (= owner (enclosing analysis)))
    (is (= root (#'ir/enclosing-dependency-source analysis address (assoc route :source [root [field]]))))
    (is (nil? (#'ir/enclosing-dependency-source (assoc analysis ::ir/callback-scopes #{}) address
                                                (assoc route :source [root [field]]))))
    (is (nil? (enclosing (assoc-in analysis [:dependencies 0 :mode] :graph-callable))))
    (is (nil? (#'ir/enclosing-dependency-source analysis address (assoc route :via callback-id))))
    (is (nil? (#'ir/enclosing-dependency-source analysis address (assoc-in route [:source 1] [(random-uuid)]))))
    (is (contains? (:dependent (#'ir/projection-lifetimes analysis expressions)) callback))))


(deftest checks-can-be-omitted-only-for-unread-members-of-private-record-views
  (let [[root usage key] (repeatedly 3 random-uuid)
        scope [root [usage]]
        view [scope []]
        member [scope [key]]
        caller [[root []] [(random-uuid)]]
        expressions {view {:op :record :fields [[:request member]]}
                     member {:op :read :source caller}}
        private-members #'ir/unconsumed-record-members]
    (is (= #{member} (private-members {} expressions {} {})))
    (is (empty? (private-members {} expressions {scope {:argument-paths {:input []}}} {})))
    (is (empty? (private-members {} expressions {scope {:argument-paths {:request [key]}}} {})))
    (is (empty? (private-members {} (assoc expressions caller {:op :read :source view}) {} {})))
    (is (empty? (private-members {:public-input {:routes {[:request] {:address member}}}} expressions {} {})))
    (is (empty? (private-members {} expressions {} {caller {:external-addresses #{view}}})))))


(deftest generated-merge-reads-an-opaque-map-without-narrowing-its-keys
  (let [[root usage item] (repeatedly 3 random-uuid)
        native (ids/fn-id "demo" :combine)
        parent [root []]
        builder [root [usage]]
        maps [(ids/slot-id native :inputs)]
        address [builder [item]]
        expected [:union :null [:map :keyword :any]]
        native-entry {:fn-id native :namespace "demo" :name :combine :effects #{} :map-merge-arg :inputs
                      :args '{:inputs [:list [:union :null [:map a :any]]]}
                      :return [:map :any :any]}
        analysis {:dependencies [{:from [parent maps] :to builder :mode :value}]
                  :scopes {[] {:signature-source {:base-fn-id native :root-entry native-entry :argument-paths {:inputs maps}}}
                           [usage] {:signature-source {:generated-list {:operands [:item]} :argument-paths {:item [item]}}
                                    :bindings {address {:reference {:mode :value :actual-type :any}}}}}}]
    (is (= [:union :null [:map :any :any]] (#'ir/field-read-type analysis {} address expected :invoke)))
    (let [record-analysis (assoc-in analysis [:scopes [usage] :bindings address :reference :actual-type]
                                    {:get :any :middleware [:list :any]})
          check (#'ir/field-read-type record-analysis {} address expected :invoke)]
      (is (= [:union :null [:map [:union :keyword :text] :any]] check))
      (is (= {"get" {} :middleware []} ((validator/build check) {"get" {} :middleware []})))
      (is (thrown? clojure.lang.ExceptionInfo ((validator/build check) {42 {}}))))
    (is (= expected (#'ir/field-read-type (assoc-in analysis [:scopes [] :signature-source :base-fn-id] root) {}
                                          address expected :invoke)))))


(deftest route-handler-keeps-only-verified-supplied-cells-after-return
  (let [handler (random-uuid)
        association (ids/fn-id "core.collections" :assoc)
        root (random-uuid)
        scope [root [(random-uuid)]]
        argument-paths (into {} (map (fn [name] [name [(ids/slot-id association name)]])) [:map :key :value])
        abi {:target-id handler :base-fn-id association :argument-paths argument-paths
             :root-entry {:fn-id association :namespace "core.collections" :name :assoc :map-key-arg :key
                          :args '{:map [:union :null [:map a :any]] :key :any :value :any}
                          :return :any :effects #{}}}
        invocation [root (conj (second scope) (random-uuid))]
        nested [root (conj (second invocation) (random-uuid))]
        analysis {:scopes {(second scope) {:fn-id handler :signature-source abi}}
                  ::ir/callback-scopes #{invocation nested}}
        scopes {scope abi}
        argument (fn [name] [scope (argument-paths name)])
        address [scope [(random-uuid)]]
        supplied [invocation [(random-uuid)]]
        local-default [invocation [(random-uuid)]]
        nested-default [nested [(random-uuid)]]
        expressions {(argument :map) {:op :literal :value {}}
                     (argument :key) {:op :literal :value "handler"}
                     (argument :value) {:op :read :source address}
                     address {:op :closure :scope invocation}
                     local-default {:op :literal :value "local"}
                     nested-default {:op :literal :value "nested"}
                     supplied {:op :supplied :type :text}}
        proved? (fn [model plan]
                  (#'ir/returned-route-handler? model plan scopes address [] #{supplied}))]
    (is (proved? analysis expressions))
    (let [source [[root []] [(random-uuid)]]
          plan (assoc expressions source (expressions address) address {:op :read :source source}
                      supplied {:op :supplied :type [:union :null :text]})
          check #(#'ir/forwarded-route-handler? analysis %1 scopes (first source) source [:request] #{supplied} %2)]
      (is (check plan [address]))
      (is (#'ir/forwarded-route-handler? analysis plan scopes (first source) source [] #{supplied} [address]))
      (is (not (#'ir/forwarded-route-handler? analysis plan scopes (first source) source [:other] #{supplied} [address])))
      (is (not (check plan [address address])))
      (is (not (check (assoc-in plan [supplied :type] :any) [address])))
      (is (not (check (assoc-in plan [supplied :default-source] local-default) [address])))
      (is (not (check (assoc-in plan [address :source] supplied) [address]))))
    (is (proved? analysis (assoc-in expressions [supplied :default-source] local-default)))
    (is (not (proved? analysis (assoc-in expressions [supplied :default-source] nested-default))))
    (is (not (proved? analysis (assoc-in expressions [(argument :key) :value] "other"))))
    (is (not (proved? analysis (assoc-in expressions [supplied :default-source] (argument :map)))))
    (is (not (proved? (assoc-in analysis [:scopes (second scope) :fn-id] (random-uuid)) expressions)))))


(deftest assoc-materialization-retains-the-inserted-callable-contract
  (let [root (random-uuid) target (random-uuid) writer (random-uuid)
        scope [root []] child [root [writer]]
        at [scope [(random-uuid)]]
        base (ids/fn-id "core.collections" :assoc)
        paths (into {} (map #(vector % [(ids/slot-id base %)])) [:map :key :value])
        value [child (:value paths)]
        k [child (:key paths)]
        abi {:base-fn-id base :argument-paths paths
             :root-entry {:fn-id base :name :assoc :map-key-arg :key :namespace "core.collections" :effects #{}
                          :args '{:map [:union :null [:map a :any]] :key :any :value :any} :return :any}}
        t [:fn {:item :int} :text #{} :unknown]
        record {:callback t}
        analysis {:scopes {[] {:bindings {at {:binding-id writer :expression {:kind :ref :fn-id target}
                                              :reference {:mode :value :actual-type record} :expected-type record}}}
                           [writer] {:fn-id target :signature-source abi :signature {:return record}}}}
        expressions {at {:op :invoke :type record :scope child :target-id target :binding-id writer}
                     k {:op :literal :value :callback}}
        check {:address at :expected-type record :trigger :container-materialization}
        call (fn [expr impl closure obligation]
               (#'ir/assoc-callable-record-source analysis expr {child impl} closure obligation))
        closures {value {:type t}}]
    (let [source [child (:map paths)]
          expr (assoc expressions value {:op :closure :type t} source {:op :literal :value {}})
          proved? #(lookup/closure-record? analysis % {child abi} closures at record)]
      (is (proved? expr))
      (is (not (proved? (assoc-in expr [source :value] {:extra false}))))
      (is (not (proved? (assoc-in expr [value :op] :supplied))))
      (is (not (proved? (assoc-in expr [value :type] :any))))
      (is (not (proved? (assoc-in expr [k :value] :other)))))
    (is (= at (call expressions abi closures check)))
    (is (nil? (call expressions abi {} check)))
    (is (nil? (call expressions abi (assoc-in closures [value :type 3] :any) check)))
    (is (nil? (call expressions (assoc-in abi [:root-entry :effects] :any) closures check)))
    (is (nil? (call expressions (assoc-in abi [:argument-paths :value] (:key paths)) closures check)))
    (is (nil? (call (assoc-in expressions [k :value] :different) abi closures check)))
    (is (nil? (call expressions abi closures (assoc check :additional-types [[:map :keyword :any]]))))))


(deftest projected-vector-retains-the-consumer-domain-through-an-erased-alias
  (let [[owner writer field input-alias port] (repeatedly 5 random-uuid)
        root [owner []]
        source [root [field]]
        via [root [input-alias]]
        reader [root [port]]
        domain [:list {:a :int}]
        optional [:union :null domain]
        value [{:a 1}]
        row {:id writer :fn-id owner :target-path [field] :expression-kind "value"
             :value-present true :value value}
        expressions {source {:op :literal :type optional :value value}
                     via {:op :read :type :any :source source}
                     reader {:op :read :type domain :source via}}
        projection (fn [from]
                     {:expression {:kind :projection :scope root :path (second from)}
                      :reference {:mode :projection :source from}})
        bindings {source {:binding-id writer :origin-fn-id owner :expected-type optional
                          :expression {:kind :value :value value}
                          :reference {:mode :literal :actual-type domain}}
                  via (projection source) reader (projection via)}
        model {::ir/input-bindings {writer row} :scopes {[] {:bindings bindings}}}
        check #(#'ir/projected-stored-list-read %1 %2 {} reader domain)]
    (is (= domain (check model expressions)))
    (is (nil? (check (assoc-in model [::ir/input-bindings writer :value] nil) expressions)))
    (is (nil? (check (assoc-in model [:scopes [] :bindings source :reference :actual-type] :null) expressions)))
    (is (nil? (check model (assoc-in expressions [via :nil-when-absent?] true))))
    (is (nil? (check model (assoc-in expressions [via :source] reader))))))


(deftest filter-checks-projected-registry-rows-on-demand
  (let [id (ids/fn-id "core.hof" :filter)
        scope [(random-uuid) []]
        field [(random-uuid)]
        source [scope field]
        paths {:pred [(ids/slot-id id :pred)] :coll [(ids/slot-id id :coll)]}
        port [scope (:coll paths)]
        native {:base-fn-id id :argument-paths paths
                :root-entry {:fn-id id :namespace "core.hof" :name :filter :collection-op :filter-items :effects #{}
                             :args '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                             :return '[:list a]}}
        domain [:list [:list :any]]
        binding {:expected-type :sequence
                 :reference {:mode :projection :source source :actual-type [:list :any]}
                 :expression {:kind :projection :scope scope :path field}}
        model {:scopes {[] {:signature-source native :bindings {port binding}}}}
        expressions {port {:op :read :type :sequence :source source}
                     source {:op :supplied :type :sequence}}
        proof #(#'ir/typed-filter-input %1 %2 {scope native} port domain)
        guard (mapped/build-check (proof model expressions))
        rows (guard (lazy-seq (cons [:int "display"] (list 42))))]
    (is (= [:int "display"] (first rows)))
    (is (thrown? clojure.lang.ExceptionInfo (second rows)))
    (is (nil? (proof model (assoc-in expressions [source :type] :any))))
    (is (nil? (proof model (assoc-in expressions [port :type] :any))))
    (is (nil? (proof (assoc-in model [:scopes [] :bindings port :reference :source] port) expressions)))
    (is (nil? (proof (assoc-in model [:scopes [] :signature-source :root-entry :effects] #{:db}) expressions)))))


(deftest projected-call-argument-requires-the-actual-typed-producer
  (let [[owner binding field target] (repeatedly 4 random-uuid)
        call (ids/fn-id "core.system" :call)
        parent [owner []]
        child [owner [binding]]
        source [child [field]]
        consumer [child [target]]
        paths {:arg [(ids/slot-id call :arg)] :func [(ids/slot-id call :func)]}
        func [parent (:func paths)]
        arg [parent (:arg paths)]
        domain [:list {:names [:list :text]}]
        native {:base-fn-id call :argument-paths paths
                :root-entry {:fn-id call :name :call :namespace "core.system" :control-op :apply-one :effects #{}
                             :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b}}
        model {:scopes {[] {:signature-source native :bindings {arg {:reference {:mode :value :actual-type domain}}}}
                        [binding] {:bindings {consumer {:reference {:mode :projection :source source}
                                                        :expression {:kind :projection :scope child :path [field]}}}}}}
        expressions {consumer {:op :read :source source :type domain}
                     source {:op :supplied :type :sequence}
                     func {:op :closure :binding-id binding} arg {:op :invoke}}
        closure {func {:call-sites [{:address source}]}}
        check #(#'ir/projected-call-list %1 %2 {parent native} %3 consumer domain)]
    (is (= (second domain) (:type (check model expressions closure))))
    (is (nil? (check model expressions (assoc-in closure [func :call-sites 0 :address] consumer))))
    (is (nil? (check model (assoc-in expressions [func :binding-id] (random-uuid)) closure)))
    (is (nil? (check (assoc-in model [:scopes [] :bindings arg :reference :actual-type] [:list :any])
                     expressions closure)))))


(deftest native-keys-retains-its-map-check-with-unresolved-binders
  (let [id (ids/fn-id "core.collections" :keys)
        [owner writer target] (repeatedly 3 random-uuid)
        root [owner []]
        field [(ids/slot-id id :map)]
        address [root field]
        scope (variables/implementation-scope id root)
        declared (variables/type-in-scope scope '[:map k v])
        result [:union :empty-map {:field :text}]
        expected [:map :any :any]
        signature {:base-fn-id id :argument-paths {:map field}
                   :root-entry {:fn-id id :name :keys :collection-op :map-keys :namespace "core.collections"
                                :args '{:map [:map k v]} :return '[:list k] :effects #{}}}
        bound {:expected-type expected :binding-id writer :expression {:kind :ref :fn-id target}
               :reference {:mode :value :actual-type result}}
        graph {:substitution {} :scopes {[] {:signature-source signature :bindings {address bound}}
                                         [writer] {:fn-id target :signature {:return result}}}}
        expressions {address {:op :invoke :scope [owner [writer]] :binding-id writer :target-id target}}
        proof #(lookup/keys-result-input %1 %2 {root signature} address expected)]
    (is (lookup/open-keys-input? graph address declared))
    (is (= expected (proof graph expressions)))
    (doseq [binder (rest declared)]
      (is (nil? (proof (assoc-in graph [:substitution binder] :keyword) expressions))))
    (is (nil? (proof graph (assoc-in expressions [address :target-id] (random-uuid)))))
    (is (nil? (proof (assoc-in graph [:scopes [] :signature-source :root-entry :effects] #{:io}) expressions)))))


(deftest only-the-verified-loop-body-is-synchronous-under-a-worker
  (let [id (ids/fn-id "core.concurrency" :loop-until-interrupted)
        scope [(random-uuid) []]
        body [(ids/slot-id id :body)]
        entry {:fn-id id :namespace "core.concurrency" :name :loop-until-interrupted :control-op :synchronous-loop
               :args {:body [:fn {} :any :any :unknown]} :return :null :effects #{}}
        check (fn [native path]
                (#'ir/synchronous-callback-argument?
                 {:scopes {[] {:signature-source {:base-fn-id id :root-entry native :argument-paths {:body body}}}}}
                 [scope path]))]
    (is (check entry body))
    (is (not (check (dissoc entry :control-op) body)))
    (is (not (check entry [(random-uuid)])))
    (is (not (check (assoc entry :fn-id (random-uuid)) body)))
    (is (not (check (assoc entry :effects #{:process}) body)))
    (is (not (check (assoc entry :name :future) body)))))


(deftest only-the-native-fix-step-consumes-its-callback-synchronously
  (let [id (ids/fn-id "example.control" :recur-step)
        scope [(random-uuid) []]
        address [scope [(ids/slot-id id :step)]]
        step [:fn {:input :any :self [:fn {:arg :any} :any :any :unknown]} :any :any :unknown]
        native {:fn-id id :namespace "example.control" :name :recur-step :control-op :recursive-step :effects #{}
                :args {:step step :input :any} :return :any}
        graph {:scopes {[] {:signature-source {:root-entry native :base-fn-id id
                                               :argument-paths {:step (second address) :input [(ids/slot-id id :input)]}}
                            :declaration-order [id]}}}]
    (is (#'ir/synchronous-callback-argument? graph address))
    (is (not (#'ir/synchronous-callback-argument? graph [scope [(ids/slot-id id :input)]])))
    (is (not (#'ir/synchronous-callback-argument? (assoc-in graph [:scopes [] :declaration-order] []) address)))
    (is (not (#'ir/synchronous-callback-argument?
              (assoc-in graph [:scopes [] :signature-source :root-entry :effects] #{:io}) address)))))


(deftest physical-text-record-checks-preserve-the-original-map-and-list
  (let [record {:name :text :nested {:n :int}}
        domain [:union :empty-map record]
        fields {"name" :name "nested" :nested}
        read-one (text-record/build-check (text-record/->TextRecord domain fields false))
        read-list (text-record/build-check (text-record/->TextRecord [:list [:union :empty-map :text record]] fields true))
        item {"name" "test" "nested" {:n 1}}
        items ["prefix" {} item]]
    (is (identical? item (read-one item)))
    (is (identical? items (read-list items)))
    (is (= {} (read-one {})))
    (doseq [bad [(dissoc item "nested") (assoc-in item ["nested" :n] "wrong")]]
      (is (thrown? clojure.lang.ExceptionInfo (read-one bad)))
      (is (thrown? clojure.lang.ExceptionInfo (read-list ["prefix" bad]))))))


(deftest nullable-record-lists-check-scalar-fields-on-demand
  (let [[owner edge field target] (repeatedly 4 random-uuid)
        address [[owner []] [field]]
        child [owner [edge]]
        port [:refine :int [:and [:>= 1] [:<= 65535]]]
        proof (fn [item]
                (let [result [:list item]
                      expected [:union :null result]
                      binding {:binding-id edge :expression {:kind :ref :fn-id target} :expected-type expected
                               :reference {:mode :value :actual-type result}}
                      analysis {:scopes {[] {:bindings {address binding}} [edge] {:fn-id target :signature {:return result}}}}
                      cell {:op :invoke :scope child :target-id target :binding-id edge :type expected}]
                  (#'ir/shallow-invocation-read analysis {address cell} {} address expected)))
        item {:host [:union :null :text] :port [:union :null port]}]
    (is (= [:list item] (mapped/computed-list-type (proof item))))
    (let [seen (atom 0)
          versions (lazy-seq (swap! seen inc) (list 1))
          check (mapped/build-check (proof {:versions [:list :any] :count [:refine :int [:>= 0]]}))]
      (is (identical? versions (:versions (first (check [{:versions versions :count 1}])))))
      (is (thrown? clojure.lang.ExceptionInfo (check [{:versions {} :count 1}])))
      (is (thrown? clojure.lang.ExceptionInfo (check [{:versions versions :count -1}])))
      (is (zero? @seen)))
    (is (nil? (proof {:nested [:list :int]})))
    (is (nil? (proof {:rows {:value :text}})))))


(deftest nested-native-record-requires-materialized-result-and-exact-signature
  (let [[owner edge field] (repeatedly 3 random-uuid)
        address [[owner []] [field]]
        child [owner [edge]]
        id (ids/fn-id "fixture" :batch)
        result {:rows [:list {:id :int}]}
        abi {:base-fn-id id :argument-paths {}
             :root-entry {:fn-id id :namespace "fixture" :name :batch :args {} :effects #{:db}
                          :return result :materialized-result? true}}
        binding {:binding-id edge :expression {:kind :ref :fn-id id} :expected-type result
                 :reference {:mode :value :actual-type result}}
        graph {:scopes {[] {:bindings {address binding}}
                        [edge] {:fn-id id :signature-source abi :signature {:return result}}}}
        cell {:op :invoke :scope child :target-id id :binding-id edge :type result}
        proof (fn [analysis native expected]
                (#'ir/realized-native-record? analysis {address cell} {child native} address expected))
        untrusted (update abi :root-entry dissoc :materialized-result?)]
    (is (proof graph abi result))
    (is (not (proof graph abi {:rows [:list {:id :text}]})))
    (is (not (proof graph untrusted result)))
    (is (not (proof (assoc-in graph [:scopes [edge] :signature-source] untrusted) abi result)))
    (is (not (proof (assoc-in graph [:scopes [edge] :signature-source] untrusted) untrusted result)))))


(deftest projected-empty-dictionary-keeps-the-key-type-of-its-own-literal
  (let [[owner input-alias field] (repeatedly 3 random-uuid)
        scope [owner []]
        address [scope [field]]
        source [scope [input-alias]]
        expected [:map :text :any]
        projected {:expression {:kind :projection :scope scope :path [input-alias]}
                   :reference {:mode :projection :source source :actual-type :empty-map}
                   :expected-type expected}
        literal {:expression {:kind :value :value {}}
                 :reference {:mode :literal :actual-type :empty-map} :expected-type expected}
        checked (fn [a b]
                  (#'ir/projected-empty-map? {:scopes {[] {:bindings {source a address b}}}} address expected))]
    (is (checked literal projected))
    (is (not (checked (assoc-in literal [:expression :value] {:a 1}) projected)))
    (is (not (checked (assoc literal :expected-type :any) projected)))
    (is (not (checked literal (assoc-in projected [:reference :mode] :value))))))


(deftest computed-general-dictionaries-check-text-keys-at-the-reader
  (let [[owner edge field target] (repeatedly 4 random-uuid)
        scope [owner []]
        address [scope [field]]
        actual [:map :any :any]
        expected [:map :text :any]
        binding {:binding-id edge :expression {:kind :ref :fn-id target} :expected-type expected
                 :reference {:mode :value :actual-type actual}}
        graph {:scopes {[] {:bindings {address binding}} [edge] {:fn-id target :signature {:return actual}}}}
        cell {:op :invoke :type expected :scope [owner [edge]] :target-id target :binding-id edge}
        check (#'ir/shallow-invocation-read graph {address cell} {} address expected)]
    (is (= expected check))
    (is (= {"a" 1} (validator/validate! check {"a" 1})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! check {:a 1})))
    (is (nil? (#'ir/shallow-invocation-read graph {address (assoc cell :binding-id (random-uuid))} {} address expected)))))


(deftest supplied-uuid-fallback-stays-in-its-own-frame
  (let [scope [(random-uuid) []]
        source [scope [(random-uuid)]]
        target [scope [(random-uuid)]]
        expressions {source {:op :supplied :type [:union :null :uuid]}
                     target {:op :supplied :type :any :default-source source}}
        check (fn [cells]
                (try (#'ir/references! cells) :valid
                     (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
    (is (= :valid (check expressions)))
    (let [required (assoc-in expressions [source :type] :uuid)]
      (is (= :valid (check required)))
      (is (= :valid (check (assoc-in required [target :type] [:union :null :uuid]))))
      (is (= :invalid-default-source (check (assoc-in required [source :default] nil)))))
    (let [domain [:union :null [:map :keyword :any]]
          maps (-> expressions (assoc-in [source :type] domain) (assoc-in [target :type] domain))]
      (is (= :valid (check maps)))
      (is (= :invalid-default-source (check (assoc-in maps [target :type] :any))))
      (is (= :invalid-default-source (check (assoc-in maps [source :type] [:union :null [:map :text :any]]))))
      (is (= :invalid-default-source (check (assoc-in maps [source :default-source] target)))))
    (is (= :invalid-default-source (check (assoc-in expressions [source :default] nil))))
    (is (= :invalid-default-source (check (assoc-in expressions [source :type] :any))))
    (let [source-use [scope [(random-uuid)]]
          target-use [scope [(random-uuid)]]
          rows (assoc (assoc-in expressions [source :type] :any)
                      source-use {:op :read :type [:union :null [:map :keyword :any]] :source source}
                      target-use {:op :read :type :any :source target})]
      (is (= :valid (check rows)))
      (is (= :invalid-default-source (check (dissoc rows target-use))))
      (is (= :invalid-default-source (check (assoc-in rows [source-use :type] :any))))
      (is (= :invalid-default-source (check (assoc-in rows [target-use :type] :text)))))
    (is (= :invalid-default-source (check (assoc-in expressions [target :type] :text))))
    (let [foreign [[(random-uuid) []] (second source)]]
      (is (= :invalid-default-source
             (check (-> expressions (assoc foreign (expressions source)) (assoc-in [target :default-source] foreign))))))))


(deftest empty-vector-precision-is-local-to-the-stored-record
  (let [expected {:items [:list {:id :uuid}] :name :text}
        actual {:items [:list :never] :name :text}
        refine? #(#'ir/empty-vector-fields? % actual expected)]
    (is (refine? {:items [] :name "Example"}))
    (is (not (refine? {:items [{}] :name "Example"})))
    (is (not (refine? {:items '() :name "Example"})))
    (is (not (refine? {:items []})))
    (is (not (#'ir/empty-vector-fields? {:items [] :name 42} (assoc actual :name :int) expected)))))


(def ^:private identity-id (ids/fn-id "other.module" :carry))


(def ^:private identity-abi
  {:base-fn-id identity-id :argument-paths {:payload [(ids/slot-id identity-id :payload)]}
   :root-entry {:fn-id identity-id :namespace "other.module" :name :carry :constructor-kind :reference
                :args '{:payload t} :return 't :effects #{}}})


(deftest constant-record-keeps-its-checked-empty-vector-read
  (let [scope [(random-uuid) []]
        address [scope [(ids/slot-id identity-id :payload)]]
        actual {:name :text :items [:list :never]}
        declared {:name :text :items [:list {:id :uuid}]}
        check (fn [value result]
                (let [binding {:binding-id (random-uuid) :expression {:kind :value :value value}
                               :reference {:mode :literal :actual-type actual}}
                      node {:signature-source identity-abi :bindings {address binding} :signature {:return result}}]
                  (#'ir/constant-record-type {:scopes {[] node}}
                                             {address {:op :literal :value value :type actual}} {scope identity-abi} address)))]
    (is (= actual (check {:name "A" :items []} declared)))
    (is (nil? (check {:name "A" :items ["invalid"]} declared)))
    (is (nil? (check {:name "A" :items []} (assoc declared :name :int))))
    (is (nil? (check {:name "A" :items []} (assoc declared :items :text))))))


(deftest stored-constant-validates-empty-lists-at-the-typed-consumer
  (let [[owner target call] (repeatedly 3 random-uuid)
        scope [owner [call]]
        address [[owner []] [(random-uuid)]]
        operand [scope [(ids/slot-id identity-id :payload)]]
        actual {:items [:list :never]}
        expected {:items [:list {:id :uuid}]}
        value {:items []}
        consumer {:binding-id call :expression {:kind :ref :fn-id target} :expected-type expected
                  :reference {:mode :value :actual-type actual}}
        literal {:binding-id (random-uuid) :expression {:kind :value :value value}
                 :reference {:mode :literal :actual-type actual}}
        analysis {:scopes {[] {:bindings {address consumer}}
                           [call] {:fn-id target :signature-source identity-abi :signature {:return actual} :bindings {operand literal}}}
                  :obligations [{:address address :kind :container-type :trigger :container-materialization
                                 :expected-type expected}]}
        expressions {address {:op :invoke :scope scope :target-id target :binding-id call :type expected}
                     operand {:op :literal :type actual :value value}}]
    (let [plan (#'ir/read-obligations analysis expressions {scope identity-abi} {})]
      (is (= [expected] (get-in plan [:value-obligations address])))
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! expected {:items [{:id 1}]}))))
    (is (nil? (#'ir/stored-record-literal-read-type
               analysis (assoc-in expressions [operand :value] {:items [1]}) {scope identity-abi} address expected)))))


(deftest projected-union-checks-the-consumer-and-refuses-other-origins
  (let [left {:open :bool}
        right {:query :text}
        scope [(random-uuid) []]
        [source hop target] (repeatedly 3 #(vector scope [(random-uuid)]))
        expressions {source {:op :supplied :type [:union left right]}
                     hop {:op :read :type left :source source}
                     target {:op :read :type left :source hop}}
        obligation {:kind :container-type :trigger :container-materialization
                    :expected-type left :address target}
        plan (#'ir/read-obligations {:obligations [obligation]} expressions {} {})]
    (is (= {target [left]} (:value-obligations plan)))
    (is (thrown? clojure.lang.ExceptionInfo
          (validator/validate! (get-in plan [:value-obligations target 0]) {:query "q"})))
    (doseq [invalid [(assoc-in expressions [source :op] :invoke)
                     (assoc-in expressions [hop :type] right)
                     (assoc-in expressions [hop :source] target)
                     (assoc-in expressions [source :type] [:union left :null])]]
      (is (not (#'ir/projected-union-arm? invalid target left))))))


(deftest captured-record-defaults-stay-with-the-whole-external-record
  (let [scope [:owner [:callback]]
        field [scope [:inputs :resume]]
        member [scope [:inputs :resume :step]]
        fallback [scope [:fallback]]
        type {:step :int}
        expressions {field {:op :record :fields [[:step member]] :default-source fallback :type type}
                     fallback {:op :literal :value {:step 0} :type type}}
        closure {:external-addresses #{field member}}
        defaults (fn [cells plan] (@#'ir/captured-member-defaults cells {:creator plan}))
        independent (fn [plan] (set (@#'ir/independent-external-reads expressions plan)))]
    (is (= #{fallback} (defaults expressions closure)))
    (is (= #{field} (independent closure)))
    (is (= #{member} (independent {:external-addresses #{member}})))
    (is (= #{field member} (independent (assoc closure :detachable? true))))
    (is (empty? (defaults expressions (assoc closure :detachable? true))))
    (is (empty? (defaults (assoc-in expressions [fallback :op] :invoke) closure)))
    (is (empty? (defaults (assoc-in expressions [fallback :type] :any) closure)))))


(deftest nullable-invocation-results-check-record-fields-without-reading-nested-sequences
  (let [[owner edge field target] (repeatedly 4 random-uuid)
        address [[owner []] [field]]
        proof (fn [item]
                (let [expected [:union :null item]
                      binding {:binding-id edge :expression {:kind :ref :fn-id target} :expected-type expected
                               :reference {:mode :value :actual-type expected}}
                      graph {:scopes {[] {:bindings {address binding}} [edge] {:fn-id target :signature {:return expected}}}}
                      cell {:op :invoke :type expected :scope [owner [edge]] :target-id target :binding-id edge}]
                  (#'ir/shallow-invocation-read graph {address cell} {} address expected)))
        item {:count [:refine :int [:>= 0]] :label :text}
        check (proof item)
        value {:count 0 :label "item"}]
    (is (= [:union :null item] check))
    (is (nil? (validator/validate! check nil)))
    (is (= value (validator/validate! check value)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! check (assoc value :count -1))))
    (is (nil? (proof {:nested [:list :int]})))
    (is (nil? (proof {:rows {:value :text}})))))


(deftest only-pure-native-eager-collection-callbacks-use-local-memo
  (doseq [[op port args result] [[:map :func '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} '[:list b]]
                                 [:filter :pred '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]} '[:list a]]]]
    (let [id (ids/fn-id "core.hof" op)
          scope [(random-uuid) []]
          abi {:base-fn-id id
               :root-entry {:fn-id id :namespace "core.hof" :name op :args args :return result :effects #{} :eager-callbacks #{port}}
               :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))}
          check (fn [model argument effects]
                  (#'ir/local-eager-callback? {:scopes {[] {:signature-source model}}}
                                              {scope abi} [scope [(ids/slot-id id argument)]]
                                              [:fn {:item :keyword} :bool effects :unknown]))]
      (is (check abi port #{}))
      (is (not (check abi :coll #{})))
      (is (not (check abi port #{:db})))
      (is (not (check abi port :any)))
      (is (not (check (assoc-in abi [:root-entry :effects] #{:io}) port #{}))))))


(deftest only-pure-dictionary-projections-can-use-update-vals-local-cells
  (let [id (ids/fn-id "core.collections" :update-vals)
        scope [(random-uuid) []]
        dictionary [:map :keyword :any]
        pure [:fn {:entry dictionary} dictionary #{} :unknown]
        args '{:m [:union :null [:map a :any]] :f [:fn {:value v} w :any :unknown]}
        abi {:base-fn-id id
             :root-entry {:fn-id id :namespace "core.collections" :name :update-vals :collection-op :transform-values
                          :args args :return :any :effects #{}}
             :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))}
        analysis {:scopes {[] {:signature-source abi}}}
        check (fn [model argument callable]
                (#'ir/local-map-projection? model {scope abi} [scope [(ids/slot-id id argument)]] callable))]
    (is (check analysis :f pure))
    (is (not (check analysis :m pure)))
    (is (not (check analysis :f (assoc pure 3 #{:db}))))
    (is (not (check analysis :f (assoc pure 2 :any))))
    (is (not (check analysis :f (assoc pure 1 {:item dictionary :other :int}))))
    (is (not (check (assoc-in analysis [:scopes [] :signature-source :root-entry :effects] #{:io}) :f pure)))))


(deftest conditional-record-results-check-list-items-at-demand
  (let [[owner edge target] (repeatedly 3 random-uuid)
        native (choice-implementation)
        scope [owner []]
        address [scope (get-in native [:argument-paths :else])]
        expected (validator/checked-type [:union {:ok :bool :reason :text} {:ok :bool :items [:list {:name :keyword}]}])
        binding {:binding-id edge :expression {:kind :ref :fn-id target} :expected-type expected
                 :reference {:mode :value :actual-type expected}}
        graph {:scopes {[] {:bindings {address binding} :signature-source native}
                        [edge] {:fn-id target :signature {:return expected}}}}
        cell {:op :invoke :type expected :scope [owner [edge]] :target-id target :binding-id edge}
        proof #(#'ir/shallow-invocation-read % {address cell} {scope native} address expected)
        check (materialized-record/build-check (proof graph))
        failure {:ok false :reason "taken"}
        seen (atom 0)
        result (check {:ok true :items (lazy-seq (swap! seen inc) (cons {:name :x} (list {:name 1})))})]
    (is (identical? failure (check failure)))
    (is (true? (:ok result)))
    (is (zero? @seen))
    (is (= {:name :x} (first (:items result))))
    (is (thrown? clojure.lang.ExceptionInfo (second (:items result))))
    (is (= 1 @seen))
    (is (thrown? clojure.lang.ExceptionInfo (check {:ok false})))
    (is (nil? (proof (assoc-in graph [:scopes [edge] :signature :return] :any))))
    (is (nil? (proof (update-in graph [:scopes []] dissoc :signature-source))))
    (is (nil? (proof (assoc-in graph [:scopes [] :signature-source :argument-paths :else] [(random-uuid)]))))
    (is (nil? (proof (update-in graph [:scopes [] :signature-source :root-entry] dissoc :control-op))))
    (is (nil? (#'ir/record-choice [:union {:a [:list :text]} {:b [:list :int]}])))))


(deftest only-public-supplied-sibling-cells-can-keep-a-callback-attached
  (let [[id left right field target] (repeatedly 5 random-uuid)
        root [id []]
        owner [id [left]]
        callback [id [right]]
        source [owner [field]]
        address [callback [target]]
        analysis {:root-scope root
                  ::ir/callback-scopes #{callback}
                  :scopes {[right] {:bindings {address {:expression {:kind :projection :scope owner :path [field]}}}}}
                  :public-input {:routes {[:value] {:kind :input-field :address source}}}}
        expressions {source {:op :supplied} address {:op :read :source source}}
        creator [root [(random-uuid)]]
        layouts (fn [a e detachable?]
                  (let [reads (#'ir/public-projection-reads a e)
                        closures {creator {:scope callback :detachable? detachable? :record-addresses #{}}}]
                    (try (set (keys (#'ir/frame-layouts root {root {} owner {} callback {}} reads closures [] #{} nil)))
                         (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))]
    (is (= #{callback} (:dependent (#'ir/projection-lifetimes analysis (#'ir/public-projection-reads analysis expressions)))))
    (is (= #{root callback} (layouts analysis expressions false)))
    (is (= :cross-frame-expression (layouts analysis expressions true)))
    (let [child [owner [field (random-uuid)]]
          record {:op :record :fields [[:item child]] :type {:item :text}}
          routes {[:value] {:kind :input-field :address source :whole-bindable? true :completion-type (:type record)}
                  [:value :item] {:kind :input-field :address child}}
          a (assoc-in analysis [:public-input :routes] routes)
          e (assoc expressions source record child {:op :supplied :type :text})]
      (is (= #{root callback} (layouts a e false)))
      (is (= :cross-frame-expression (layouts a e true)))
      (is (= :cross-frame-expression (layouts (update-in a [:public-input :routes] dissoc [:value :item]) e false)))
      (is (= :cross-frame-expression (layouts a (assoc-in e [child :op] :invoke) false)))
      (is (= :cross-frame-expression (layouts a (assoc-in e [source :default] {}) false)))
      (is (= :cross-frame-expression (layouts a (assoc-in e [child :type] :any) false))))
    (is (= :cross-frame-expression (layouts (dissoc analysis :public-input) expressions false)))
    (is (= :cross-frame-expression (layouts (update analysis ::ir/callback-scopes conj owner) expressions false)))
    (is (= :cross-frame-expression (layouts analysis (assoc-in expressions [source :op] :literal) false)))
    (is (= :cross-frame-expression (layouts (assoc-in analysis [:scopes [right] :bindings address :expression :path] [target])
                                            expressions false)))))


(deftest list-operand-inference-keeps-native-and-substitution-evidence
  (let [root (random-uuid)
        scope [root []]
        producer [root [(random-uuid)]]
        native (fn [module name fields result]
                 (let [id (ids/fn-id module name)]
                   {:base-fn-id id
                    :root-entry {:fn-id id :namespace module :name name :collection-op (when (= name :list) :build-list) :args fields :return result :effects #{}}
                    :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]])) (keys fields))}))
        receiver (assoc-in (native "core.collections" :vec '{:coll [:list a]} '[:list a]) [:root-entry :collection-op] :realize-vector)
        built (native "core.collections" :list {:items [:list :any]} [:list :any])
        choice (choice-implementation)
        address [scope (get-in receiver [:argument-paths :coll])]
        scopes {scope receiver producer built}
        analysis {:scopes (into {} (map (fn [[[_ path] row]] [path {:signature-source row}])) scopes)}
        prove #(#'ir/inferred-list-operand? analysis %1 address producer '[:list a] [:list :text] %2)]
    (let [choice-analysis (assoc-in analysis [:scopes [] :signature-source] choice)
          branch (fn [port]
                   (#'ir/inferred-list-operand? choice-analysis (assoc scopes scope choice)
                                                [scope (get-in choice [:argument-paths port])] producer
                                                'b [:list :text] [:list :text]))]
      (is (branch :else))
      (is (not (branch :test))))
    (let [filter-entry (assoc-in (native "core.hof" :filter
                                         '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                                         '[:list a]) [:root-entry :collection-op] :filter-items)
          filtered (fn [port]
                     (#'ir/inferred-list-operand? (assoc-in analysis [:scopes [] :signature-source] filter-entry)
                                                  (assoc scopes scope filter-entry)
                                                  [scope (get-in filter-entry [:argument-paths port])] producer
                                                  '[:union :null [:list a]] [:list :text] [:list :text]))]
      (is (filtered :coll))
      (is (not (filtered :pred))))
    (is (prove scopes [:list :text]))
    (is (not (prove scopes [:list :int])))
    (is (not (prove (assoc-in scopes [producer :root-entry :effects] #{:db}) [:list :text])))
    (is (not (prove (assoc-in scopes [scope :argument-paths :coll] [(random-uuid)]) [:list :text])))))


(deftest exported-capture-checks-public-name-local-path-and-target
  (let [id (random-uuid)
        creator [[id []] [(random-uuid)]]
        scope [id [(random-uuid)]]
        path (conj (second scope) (random-uuid))
        field (random-uuid)
        target [[id path] [field]]
        leaf {:id field :public-root true :name :body}
        analysis {:scopes {[] {:bindings {creator {:reference {:mode :graph-callable}}}}
                           path {:remaining-contract {:fields [leaf]}}}}
        route {:kind :input-field :address target :whole-bindable? true :name :body}
        prove (fn [a r params]
                (with-redefs [surface/input-at-scope (fn [_ _] {:fields [{:name :items :fields [r]}]})]
                  (#'ir/exported-capture? a {creator {:scope scope}} creator scope params target [:body] [:body])))]
    (is (prove analysis route #{}))
    (is (not (prove analysis route #{:items})))
    (is (not (prove analysis (assoc route :address creator) #{})))
    (is (not (prove analysis (assoc route :name :other) #{})))
    (is (not (prove (assoc-in analysis [:scopes path :remaining-contract :fields 0 :public-root] false) route #{})))
    (is (not (prove (assoc-in analysis [:scopes path :remaining-contract :fields 0 :public-name] "other") route #{})))))


(deftest only-typed-form-roots-finish-lazy-children-before-closing-callbacks
  (let [renderer (random-uuid)
        hiccup [:union :bool :float :hiccup-raw-string :int :null :text [:list :any]]
        run (fn [id result-type]
              (let [open? (volatile! true)
                    seen (atom [])
                    deferred (fn [tag] (lazy-seq (swap! seen conj [tag @open?]) (list tag)))
                    result ["select" {"opaque" (deferred :attr)} [(deferred :child)]]
                    root [id []]
                    plan {:root-scope root :scopes {root {:argument-paths {} :impl (fn [_ _] result)}}}
                    analysis {:scopes {[] {:fn-id id :signature {:return result-type}}}}
                    invocation {:ir (frame/with-ui-boundaries plan analysis) :lifetime {:open? open?}}]
                (is (identical? result (frame/invoke-root invocation {})))
                (is (false? @open?))
                @seen))]
    (is (= [[:child true]] (run renderer hiccup)))
    (is (empty? (run renderer :any)))
    (is (= [[:child true]] (run (random-uuid) hiccup)))))


(deftest routing-wide-nested-records-preserves-each-lazy-cell
  (let [names (mapv #(keyword (str "field-" %)) (range 16))
        fields (mapv (fn [k] {:address [[] [(random-uuid)]] :name k}) names)
        address [[] [(random-uuid)]]
        node {:address address :kind :input-field :name :item :fields fields}
        cells (zipmap names (repeatedly #(input/field-cell (fn [] (throw (ex-info "forced" {}))))))
        [values sources] (arguments/route-sources {:root {:fields [node]}} {:item (input/record-view cells)})]
    (is (= (assoc (zipmap (map :address fields) (repeat nil)) address {}) values))
    (is (= (zipmap (map :address fields) (map cells names)) sources))))


(deftest projected-input-literals-keep-the-declared-read-validator
  (let [owner (random-uuid)
        id (random-uuid)
        scope [(random-uuid)]
        target [(random-uuid)]
        source [[owner scope] target]
        consumer [[owner scope] [(random-uuid)]]
        check (fn [value inferred expected change]
                (let [row {:id id :fn-id owner :scope-path scope :target-path target
                           :expression-kind "value" :value-present true :value value}
                      bound {:binding-id id :origin-fn-id owner :expected-type expected
                             :expression {:kind :value :value value} :reference {:mode :literal :actual-type inferred}}
                      projection {:expected-type expected
                                  :expression {:kind :projection :scope (first source) :path target}
                                  :reference {:mode :projection :source source :actual-type inferred}}
                      analysis {:scopes {scope {:bindings {consumer projection source bound}}}
                                ::ir/input-bindings {id row}}
                      expressions {consumer {:op :read :source source :type expected}
                                   source {:op :literal :value value :type expected}}
                      [a e] (change [analysis expressions])]
                  (#'ir/projected-input-literal? a e consumer expected)))
        uuid (random-uuid)
        record (partial check {:id uuid} {:id :uuid} {:id [:union :null :uuid]})]
    (is (record identity))
    (let [response {:status [:refine :int [:and [:>= 100] [:<= 599]]]}
          declared #(assoc-in % [0 :scopes scope :bindings consumer :reference :actual-type] response)]
      (is (check {:status 201} {:status :int} response declared))
      (is (not (check {:status 600} {:status :int} response declared))))
    (is (check {} :empty-map [:map :uuid [:list [:map :keyword :any]]] identity))
    (let [required {:id :uuid}
          nullable [:union :null required]
          narrow #(-> %
                      (assoc-in [0 :scopes scope :bindings source :expected-type] required)
                      (assoc-in [1 source :type] required))]
      (is (check {:id uuid} required nullable narrow))
      (is (not (check {:id "bad"} {:id :text} nullable narrow))))
    (is (check [] [:list :never] [:list [:map :keyword :any]] identity))
    (is (not (check [1] [:list :int] [:list :text] identity)))
    (is (not (check [1] [:list :never] [:list :text] identity)))
    (doseq [[path value] [[[0 ::ir/input-bindings id :scope-path] []]
                          [[0 ::ir/input-bindings id :target-path] []]
                          [[0 ::ir/input-bindings id :value] {:id (random-uuid)}]
                          [[0 ::ir/input-bindings id :fn-id] (random-uuid)]
                          [[0 :scopes scope :bindings consumer :reference :actual-type] :any]
                          [[0 :scopes scope :bindings consumer :reference :source] consumer]
                          [[1 consumer :nil-when-absent?] true]
                          [[1 source :op] :supplied]]]
      (is (not (record #(assoc-in % path value))) (str path)))))


(deftest empty-dictionary-lookup-preserves-its-list-result-check
  (let [owner (random-uuid)
        edge (random-uuid)
        child [owner [edge]]
        call [[owner []] [(random-uuid)]]
        lookup (ids/fn-id "core.collections" :get)
        args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
        paths (into {} (map #(vector % [(ids/slot-id lookup %)])) (keys args))
        native {:base-fn-id lookup :argument-paths paths
                :root-entry {:fn-id lookup :namespace "core.collections" :name :get :lookup-mode :key :args args :return :any :effects #{}}}
        coll [child (:coll paths)]
        fallback [child (:default paths)]
        source [child [(random-uuid)]]
        items [:list {:name :text}]
        dictionary [:map :text items]
        result [:union :null items]
        projection {:expected-type dictionary :expression {:kind :projection :scope child :path (second source)}
                    :reference {:mode :projection :source source :actual-type :empty-map}}
        literal {:expected-type dictionary :expression {:kind :value :value {}}
                 :reference {:mode :literal :actual-type :empty-map}}
        invoke {:binding-id edge :expression {:kind :ref :fn-id lookup} :reference {:mode :value}}
        analysis {:scopes {[] {:bindings {call invoke}}
                           [edge] {:fn-id lookup :signature-source native :bindings {coll projection source literal}}}}
        expressions {call {:op :invoke :type result :scope child :target-id lookup :binding-id edge}
                     coll {:op :read :type dictionary :source source}
                     source {:op :literal :value {} :type dictionary}
                     fallback {:op :literal :value []}}
        check #(#'ir/empty-dictionary-list-read analysis % {child native} call result)]
    (is (= result (check expressions)))
    (doseq [[path value] [[[source :value] {"a" []}] [[fallback :value] [1]] [[coll :source] fallback]
                          [[call :binding-id] (random-uuid)] [[coll :type] [:map :text [:list :int]]]]]
      (is (nil? (check (assoc-in expressions path value)))))))


(deftest saved-record-lookup-requires-an-exact-key-and-checked-literal
  (let [[owner target call literal] (repeatedly 4 random-uuid)
        root [owner []]
        address [root [(random-uuid)]]
        scope [owner [call]]
        id (ids/fn-id "core.collections" :get)
        args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
        paths (into {} (map (fn [k] [k [(ids/slot-id id k)]]) (keys args)))
        native {:base-fn-id id :argument-paths paths
                :root-entry {:fn-id id :name :get :lookup-mode :key :namespace "core.collections" :args args :return :any :effects #{}}}
        coll [scope (:coll paths)]
        key-cell [scope (:key paths)]
        path [(random-uuid)]
        source [scope path]
        expected {:rows [:list :text]}
        narrow {:rows [:list :never]}
        record {:input expected}
        actual {:input narrow}
        value {:input {:rows []}}
        row {:id literal :fn-id owner :scope-path [call] :target-path path
             :expression-kind "value" :value-present true :value value}
        invoked {:binding-id call :expression {:kind :ref :fn-id target} :expected-type expected
                 :reference {:mode :value :actual-type narrow}}
        projected {:expression {:kind :projection :scope scope :path path} :expected-type record
                   :reference {:mode :projection :source source :actual-type actual}}
        bound {:binding-id literal :origin-fn-id owner :expected-type record
               :expression {:kind :value :value value} :reference {:mode :literal :actual-type actual}}
        analysis {::ir/input-bindings {literal row}
                  :scopes {[] {:bindings {address invoked}}
                           [call] {:fn-id target :signature-source native :signature {:return narrow}
                                   :bindings {coll projected source bound}}}}
        expressions {address {:op :invoke :scope scope :binding-id call :target-id target :type expected}
                     coll {:op :read :source source :type record}
                     source {:op :literal :type record :value value}
                     key-cell {:op :literal :value :input}}
        check {:address address :expected-type expected :trigger :container-materialization}
        valid? (fn [[a e s o]] (#'ir/literal-record-lookup? a e s o))
        fixture [analysis expressions {scope native} check]]
    (is (valid? fixture))
    (doseq [[at changed] [[[0 ::ir/input-bindings literal :value] {}]
                          [[0 :scopes [call] :signature :return] expected]
                          [[1 key-cell :value] :other]
                          [[1 key-cell :op] :supplied]
                          [[1 coll :nil-when-absent?] true]
                          [[2 scope :root-entry :effects] #{:db}]
                          [[3 :additional-types] [:jsonb]]]]
      (is (not (valid? (assoc-in fixture at changed)))))))


(deftest projected-selection-keys-keep-the-narrow-read-check
  (let [[owner step slot alias-id] (repeatedly 4 random-uuid)
        root [owner []]
        scope [owner [step]]
        id (ids/fn-id "core.collections" :select-keys)
        abi {:base-fn-id id :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) [:m :ks])
             :root-entry {:fn-id id :namespace "core.collections" :name :select-keys :collection-op :select-fields :effects #{}
                          :args '{:m [:union :null [:map a :any]] :ks [:list :keyword]}
                          :return [:map :keyword :any]}}
        domain [:list :keyword]
        source [root [slot]]
        intermediate [scope [alias-id]]
        addr [scope [(ids/slot-id id :ks)]]
        read-from (fn [[at path :as src]]
                    {:expected-type domain :expression {:kind :projection :scope at :path path}
                     :reference {:mode :projection :source src}})
        analysis {:scopes {[step] {:signature-source abi :bindings {addr (read-from intermediate) intermediate (read-from source)}}}}
        expressions {source {:op :supplied :type :sequence}
                     intermediate {:op :read :type domain :source source}
                     addr {:op :read :type domain :source intermediate}}
        check (fn [a e s] (#'ir/projected-stored-list-read a e {scope s} addr domain))
        result (check analysis expressions abi)]
    (is (= domain result))
    (is (= [:a :b] (validator/validate! result [:a :b])))
    (is (thrown? clojure.lang.ExceptionInfo (doall (validator/validate! result [:a "b"]))))
    (is (nil? (check analysis (assoc-in expressions [source :type] :any) abi)))
    (is (nil? (check analysis (assoc-in expressions [source :optional-native-read?] true) abi)))
    (is (nil? (check analysis (assoc-in expressions [intermediate :nil-when-absent?] true) abi)))
    (is (nil? (check analysis (assoc-in expressions [addr :type] [:list :text]) abi)))
    (is (nil? (check analysis expressions (assoc-in abi [:root-entry :effects] #{:db}))))
    (is (nil? (check (assoc-in analysis [:scopes [step] :bindings intermediate :reference :source] addr) expressions abi)))))


(deftest coalesced-record-keeps-both-validators-on-their-own-reads
  (let [[owner left right reader fallback] (repeatedly 5 random-uuid)
        root [owner []]
        id (ids/fn-id "core.logic" :coalesce)
        paths {:value [(ids/slot-id id :value)] :default [(ids/slot-id id :default)]}
        abi {:base-fn-id id :argument-paths paths
             :root-entry {:fn-id id :namespace "core.logic" :name :coalesce :nil-fallback? true
                          :args '{:value [:union :null a] :default b} :return '[:union a b] :effects #{}}}
        value [root (:value paths)]
        default [root (:default paths)]
        record {:title :text :counts :jsonb}
        nullable [:union :null record]
        edge (fn [key target domain]
               {:binding-id key :expected-type domain :expression {:kind :ref :fn-id target}
                :reference {:mode :value :actual-type domain}})
        analysis {:scopes {[] {:signature-source abi
                               :bindings {value (edge left reader nullable) default (edge right fallback record)}}
                           [left] {:fn-id reader :signature {:return nullable}}
                           [right] {:fn-id fallback :signature {:return record}}}}
        expressions {value {:op :invoke :scope [owner [left]] :binding-id left :target-id reader :type nullable}
                     default {:op :invoke :scope [owner [right]] :binding-id right :target-id fallback :type record}}
        check (fn [a es addr] (#'ir/coalesced-record-read a es {root abi} addr (get-in es [addr :type])))]
    (is (= nullable (check analysis expressions value)))
    (is (= record (check analysis expressions default)))
    (is (nil? (validator/validate! (check analysis expressions value) nil)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! (check analysis expressions default) nil)))
    (is (nil? (check (assoc-in analysis [:scopes [right] :signature :return] :any) expressions value)))
    (is (nil? (check (assoc-in analysis [:scopes [] :signature-source :root-entry :effects] #{:io}) expressions default)))
    (is (nil? (check analysis (assoc-in expressions [value :binding-id] right) default)))
    (is (nil? (check analysis (assoc-in expressions [default :type] {:title :int}) value)))))


(deftest shared-public-input-requires-the-same-physical-read-in-both-calls
  (let [[owner left right field callee writer] (repeatedly 6 random-uuid)
        source [[owner [left]] [field]]
        address [[owner [right]] [field]]
        domain [:union :null {:title :text :counts :jsonb}]
        binding {:binding-id writer :origin-fn-id owner :expected-type domain
                 :expression {:kind :projection :scope (first source) :path [field]}
                 :reference {:mode :projection :source source :actual-type domain}}
        row {:id writer :fn-id owner :expression-kind "projection" :public-root true :value-present false
             :scope-path [(str right)] :projection-scope-path [left] :target-path [field] :projection-path [field]}
        entry {:kind :input-field :address source :type domain :whole-bindable? true}
        analysis {:fn-id owner ::ir/input-bindings {writer row} :public-input {:routes {[:diff] entry}}
                  :scopes {[left] {:fn-id callee :declared-contract {:fields [{:id field :type domain}]}}
                           [right] {:fn-id callee :bindings {address binding}}}}
        expressions {source {:op :supplied :type domain} address {:op :read :type domain :source source}}
        check #(#'ir/projected-checked-read-type %1 %2 {} address domain)]
    (is (= domain (check analysis expressions)))
    (doseq [changed [(assoc-in analysis [::ir/input-bindings writer :public-root] false)
                     (assoc-in analysis [::ir/input-bindings writer :projection-path] [(random-uuid)])
                     (assoc-in analysis [::ir/input-bindings writer :scope-path] [left])
                     (assoc-in analysis [:scopes [left] :fn-id] (random-uuid))
                     (assoc-in analysis [:public-input :routes [:diff] :type] :any)
                     (assoc-in analysis [:public-input :routes [:diff] :whole-bindable?] false)
                     (assoc analysis ::ir/callback-scopes #{(first source)})
                     (assoc analysis ::ir/callback-scopes #{(first address)})]]
      (is (nil? (check changed expressions))))
    (is (nil? (check analysis (assoc-in expressions [address :nil-when-absent?] true))))
    (is (nil? (check analysis (assoc-in expressions [source :optional-native-read?] true))))
    (is (nil? (check analysis (assoc-in expressions [source :type] :any))))))


(deftest direct-callback-export-requires-the-sole-local-leaf
  (let [[owner port edge field] (repeatedly 4 random-uuid)
        creator [[owner []] [port]]
        scope [owner [edge]]
        target [scope [field]]
        leaf {:id field :public-root true :name :url}
        analysis {:scopes {[] {:bindings {creator {:reference {:mode :graph-callable}}}}
                           [edge] {:remaining-contract {:fields [leaf]}}}}
        route {:kind :input-field :address target :whole-bindable? true :name :url}
        prove (fn [fields path params]
                (with-redefs [surface/input-at-scope (fn [_ _] {:fields fields})]
                  (#'ir/exported-capture? analysis {creator {:scope scope}} creator scope params target path [:url])))]
    (is (prove [route] [] #{}))
    (is (not (prove [route] nil #{})))
    (is (not (prove [route] [] #{:url})))
    (is (not (prove [route route] [] #{})))
    (is (not (prove [(assoc route :address creator)] [] #{})))
    (is (not (prove [(assoc route :name :other)] [] #{})))))


(deftest shared-optional-record-requires-equivalent-declarations
  (let [[owner left right a b writer nominal] (repeatedly 7 random-uuid)
        source [[owner [left]] [a]]
        address [[owner [right]] [b]]
        domain [:union :null {:name :text}]
        field {:name :request :type-id nominal :type domain :required false :default nil}
        binding {:binding-id writer :origin-fn-id owner :expected-type domain
                 :expression {:kind :projection :scope (first source) :path [a]}
                 :reference {:mode :projection :source source :actual-type domain}}
        row {:id writer :fn-id owner :expression-kind "projection" :public-root true :value-present false
             :scope-path [right] :projection-scope-path [left] :target-path [b] :projection-path [a]}
        entry {:kind :input-field :address source :type domain :whole-bindable? true}
        node (fn [id] {:fn-id (random-uuid) :declared-contract {:fields [(assoc field :id id)]}})
        analysis {:fn-id owner ::ir/input-bindings {writer row} :public-input {:routes {[:request] entry}}
                  :scopes {[left] (node a) [right] (assoc (node b) :bindings {address binding})}}
        expressions {source {:op :supplied :type domain :default nil} address {:op :read :type domain :source source}}
        check #(#'ir/projected-checked-read-type %1 %2 {} address domain)
        receiver [:scopes [right] :declared-contract :fields 0]]
    (is (= domain (check analysis expressions)))
    (let [published (random-uuid)
          derived (random-uuid)
          site [[owner []] [(random-uuid)]]
          call {:binding-id right :reference {:mode :graph-callable :capture-resolved? true}}
          shared (-> analysis
                     (assoc ::ir/declarations {published {:id published} derived {:id derived}})
                     (assoc-in [:scopes [left] :declared-contract :fields 0 :type-id] published)
                     (assoc-in (conj receiver :type-id) derived)
                     (assoc-in (conj receiver :description) nil))
          captured (-> shared
                       (assoc ::ir/callback-scopes #{(first address)})
                       (assoc-in [:scopes [] :bindings site] call)
                       (assoc-in [:closures site :parameters] []))]
      (is (= domain (check shared expressions)))
      (is (= domain (check captured expressions)))
      (doseq [changed [(assoc-in captured [:closures site :parameters] [:request])
                       (assoc-in captured [:scopes [] :bindings site :reference :capture-resolved?] false)
                       (assoc-in captured (conj receiver :type-id) (random-uuid))
                       (assoc-in captured (conj receiver :default) {})
                       (assoc-in captured (conj receiver :type) [:union :null {:name :int}])
                       (update captured ::ir/callback-scopes conj (first source))]]
        (is (nil? (check changed expressions)))))
    (doseq [[k v] [[:type-id (random-uuid)] [:name :other] [:default {}] [:required true] [:type :any] [:id a]]]
      (is (nil? (check (assoc-in analysis (conj receiver k) v) expressions))))
    (is (nil? (check (assoc-in analysis [::ir/input-bindings writer :target-path] [a]) expressions)))
    (is (nil? (check (assoc analysis ::ir/callback-scopes #{(first address)}) expressions)))
    (is (nil? (check analysis (update expressions source dissoc :default))))
    (is (nil? (check analysis (assoc-in expressions [source :default] {}))))))


(deftest forwarded-record-needs-the-same-producer-and-a-checked-native-child
  (let [[owner outer inner slot field] (repeatedly 5 random-uuid)
        source [[owner []] [field]]
        at [[owner [outer]] [slot]]
        child [[owner [outer inner]] [field]]
        record {:body :jsonb}
        entry {:kind :container-type :trigger :container-materialization :address at :expected-type record}
        consumer (assoc entry :address child)
        reads {at {:op :read :type record :source source}
               child {:op :read :type record :source at}}
        accepts (fn [expressions obligation producer checked?]
                  (with-redefs [ir/materialized-record-source (fn [_ _ address _] (if (= at address) source producer))
                                ir/projected-closed-record-argument? (fn [_ _ _ row] (and checked? (= consumer row)))]
                    (#'ir/forwarded-record-argument? {:obligations [obligation]} expressions {} entry)))]
    (is (accepts reads consumer source true))
    (is (not (accepts reads consumer at true)))
    (is (not (accepts reads consumer source false)))
    (is (not (accepts reads (assoc consumer :expected-type :any) source true)))
    (is (not (accepts (assoc-in reads [child :source] source) consumer source true)))
    (is (not (accepts (assoc-in reads [at :type] :any) consumer source true)))))


(deftest required-public-record-can-supply-its-nullable-form
  (let [[owner left right a b writer child] (repeatedly 7 random-uuid)
        source [[owner [left]] [a]]
        leaf [[owner [left]] [a child]]
        address [[owner [right]] [b]]
        record {:uri :text}
        domain [:union :null record]
        binding {:binding-id writer :origin-fn-id owner :expected-type domain
                 :expression {:kind :projection :scope (first source) :path [a]}
                 :reference {:mode :projection :source source :actual-type record}}
        row {:id writer :fn-id owner :expression-kind "projection" :public-root true :value-present false
             :scope-path [right] :projection-scope-path [left] :target-path [b] :projection-path [a]}
        entry {:kind :input-field :address source :type record :whole-bindable? true :required true :required-now? true}
        src {:name :request :id a :type record :required true}
        dst {:name :request :id b :type domain :required false :default nil}
        analysis {:fn-id owner ::ir/input-bindings {writer row} :public-input {:routes {[:request] entry}}
                  :scopes {[left] {:fn-id (random-uuid) :declared-contract {:fields [src]}}
                           [right] {:fn-id (random-uuid) :declared-contract {:fields [dst]} :bindings {address binding}}}}
        expressions {source {:op :record :type record :fields [[:uri leaf]]}
                     leaf {:op :supplied :type :text}
                     address {:op :read :type domain :source source}}
        check #(#'ir/projected-checked-read-type %1 %2 {} address domain)]
    (is (= domain (check analysis expressions)))
    (is (nil? (check analysis (assoc-in expressions [leaf :op] :invoke))))
    (is (nil? (check analysis (assoc-in expressions [leaf :type] :any))))
    (is (nil? (check (assoc-in analysis [:public-input :routes [:request] :required-now?] false) expressions)))
    (is (nil? (check (assoc-in analysis [:scopes [right] :declared-contract :fields 0 :default] {}) expressions)))
    (is (nil? (check (assoc-in analysis [:scopes [left] :declared-contract :fields 0 :name] :other) expressions)))
    (is (nil? (check (assoc analysis ::ir/callback-scopes #{(first source)}) expressions)))))


(deftest mapped-hiccup-children-finish-inside-their-callback-lifetime
  (let [hiccup [:union :bool :float :hiccup-raw-string :int :null :text [:list :any]]
        owner (random-uuid)
        root [owner []]
        mapper [owner [(random-uuid)]]
        callback [owner [(random-uuid) (random-uuid)]]
        vec-id (ids/fn-id "core.collections" :vec)
        map-id (ids/fn-id "core.hof" :map)
        input [root [(ids/slot-id vec-id :coll)]]
        run (fn [root-scope op callback-type root-type]
              (let [open? (volatile! true)
                    seen (atom [])
                    node (fn [k] (lazy-seq (swap! seen conj [k @open?]) (list k)))
                    result (lazy-seq (list ["option" {:attr (node :attr)} (node :child)]))
                    descriptor {:argument-paths {} :impl (fn [_ _] result)}
                    plan {:root-scope root-scope
                          :scopes {root (assoc descriptor :base-fn-id vec-id)
                                   mapper (assoc descriptor :base-fn-id map-id)}
                          :expressions {input {:op op :scope mapper}}
                          :closures {[mapper [(ids/slot-id map-id :func)]] {:scope callback}}}
                    signature (fn [t] {:signature {:return t}})
                    analysis {:scopes {[] (signature root-type)
                                       (second mapper) (signature [:list hiccup])
                                       (second callback) (signature callback-type)}}
                    invocation {:ir (frame/with-ui-boundaries plan analysis) :lifetime {:open? open?}}]
                (is (identical? result (frame/invoke-root invocation {})))
                (is (false? @open?))
                @seen))]
    (is (= [[:child true]] (run root :invoke hiccup [:list hiccup])))
    (is (= [[:child true]] (run mapper :invoke hiccup [:list hiccup])))
    (is (= [[:child true]] (run root :read hiccup hiccup)))
    (is (empty? (run root :read hiccup :any)))
    (is (= [[:child true]] (run root :read :any hiccup)))
    ;; The declared result controls realization even when the callback type is opaque.
    (is (= [[:child true]] (run root :read hiccup [:list hiccup])))
    (is (= [[:child true]] (run root :invoke :any [:list hiccup])))
    (is (= [[:child true]] (run mapper :invoke :any [:list hiccup])))))


(deftest nullable-identifier-is-checked-only-at-its-projected-reader
  (let [[owner target id port argument] (repeatedly 5 random-uuid)
        source [[owner []] [port]]
        path [(random-uuid)]
        address [[owner path] [argument]]
        actual {:id [:union :null :uuid]}
        expected {:id :uuid}
        analysis {:obligations [{:kind :container-type :trigger :container-materialization
                                 :expected-type expected :address address}]
                  :scopes {[] {:bindings {source {:expression {:kind :ref :fn-id target} :binding-id id
                                                  :reference {:mode :value :actual-type actual}}}}
                           path {:bindings {address {:reference {:mode :projection :source source}}}
                                 :signature-source {:argument-paths {:parsed [argument]}}
                                 :signature {:resolved-bindings {:parsed {:address address :type actual
                                                                          :reference-address source}}}}}}
        expressions {source {:op :invoke :type :any :binding-id id :target-id target}
                     address {:op :read :type expected :source source}}
        plan (#'ir/read-obligations analysis expressions {} {})]
    (is (= {address [expected]} (:value-obligations plan)))
    (is (thrown? clojure.lang.ExceptionInfo
          (validator/validate! (get-in plan [:value-obligations address 0]) {:id nil})))
    (doseq [other [{:key [:union :null :uuid]} {:id [:union :null :text]}
                   {:id [:union :null :uuid] :extra :text} {:id :uuid}]]
      (is (not (validator/nullable-id-read? expected other))))
    (doseq [invalid [(assoc-in expressions [source :binding-id] (random-uuid))
                     (assoc-in expressions [source :target-id] (random-uuid))
                     (assoc-in expressions [source :op] :supplied)
                     (assoc-in expressions [address :source] address)]]
      (is (not (#'ir/projected-record-read? analysis invalid address expected))))))


(deftest a-dependency-can-materialize-the-exact-supplied-record
  (let [[owner outer edge field leaf] (repeatedly 5 random-uuid)
        root [owner []]
        scope [owner [outer edge]]
        source [root [field]]
        target [scope [field]]
        child [root [field leaf]]
        expected {:value :text}
        expressions {source {:op :record :type expected :fields [[:value child]]}
                     child {:op :supplied :type :text}
                     target {:op :read :type expected :source source}}
        analysis {:root-scope root
                  :dependencies [{:from [[owner [outer]] [field]] :to scope :binding-id edge}]
                  :input-routes [{:from target :source source :role :dependency-input
                                  :via edge :required? true :actual-type expected}]
                  :public-input {:routes {[:arg] {:kind :input-field :address source :whole-bindable? true}}}}
        validate (fn [a es]
                   (#'ir/container-validator a es {} #{} {:address target :trigger :container-materialization
                                                          :expected-type expected}))]
    (is (= {:source source :required [:value] :key-type :any} (validate analysis expressions)))
    (doseq [[path v] [[[:input-routes 0 :actual-type] {:value :any}]
                      [[:input-routes 0 :via] outer]
                      [[:input-routes 0 :required?] false]
                      [[:input-routes 0 :role] :projection]
                      [[:dependencies 0 :binding-id] outer]
                      [[:public-input :routes [:arg] :whole-bindable?] false]]]
      (is (thrown? clojure.lang.ExceptionInfo (validate (assoc-in analysis path v) expressions))))
    (doseq [[path v] [[[child :op] :literal] [[target :nil-when-absent?] true] [[target :type] {:value :any}]]]
      (is (thrown? clojure.lang.ExceptionInfo (validate analysis (assoc-in expressions path v)))))))


(deftest exported-record-capture-requires-the-actual-child-of-the-export
  (let [id (random-uuid)
        creator [[id []] [(random-uuid)]]
        scope [id [(random-uuid)]]
        field (random-uuid)
        record [scope [field]]
        target [scope [field (random-uuid)]]
        route {:kind :input-field :address record :whole-bindable? true :name :parsed}
        analysis {:public-input {:routes {[:parsed] route}}
                  :scopes {[] {:bindings {creator {:reference {:mode :graph-callable}}}}
                           (second scope) {:remaining-contract {:fields [{:id field :public-root true :name :parsed}]}}}}
        expressions {creator {:scope scope} record {:op :record :fields [[:name target]]}}
        prove (fn [expr child params]
                (with-redefs [surface/input-at-scope (fn [_ _] {:fields [route]})]
                  (#'ir/exported-record-leaf? analysis expr creator scope params child [:name] [:parsed :name])))]
    (is (prove expressions target #{}))
    (is (not (prove expressions target #{:parsed})))
    (is (not (prove expressions (assoc target 0 [id []]) #{})))
    (is (not (prove expressions [scope [field (random-uuid)]] #{})))
    (is (not (prove (assoc-in expressions [record :fields] [[:other target]]) target #{})))))


(deftest projected-zipmap-requires-identical-producer-and-consumer-records
  (let [[root edge field target] (repeatedly 4 random-uuid)
        shape {:id :uuid :body :jsonb}
        source [[root []] [field]]
        scope [root [edge]]
        address [scope [field]]
        binding {:binding-id edge :expression {:kind :ref :fn-id target}
                 :reference {:mode :value :actual-type shape}}
        consumer {:expected-type shape :reference {:mode :projection :source source}
                  :expression {:kind :projection :scope [root []] :path [field]}}
        analysis {:scopes {[] {:bindings {source binding}}
                           [edge] {:fn-id target :signature {:return shape} :bindings {address consumer}}}}
        expressions {address {:op :read :source source :type shape}
                     source {:op :invoke :type :any :scope scope :binding-id edge :target-id target}}
        check (fn [a e] (#'ir/projected-zipmap-record? a e {} address shape))]
    (with-redefs [zipmap/closed-record-result? (constantly true)]
      (is (check analysis expressions))
      (is (not (check (assoc-in analysis [:scopes [edge] :signature :return] {:id :uuid}) expressions)))
      (is (not (check (assoc-in analysis [:scopes [] :bindings source :reference :actual-type] :any) expressions)))
      (is (not (check analysis (assoc-in expressions [address :nil-when-absent?] true)))))
    (with-redefs [zipmap/closed-record-result? (constantly false)]
      (is (not (check analysis expressions))))))


(deftest direct-ring-method-uses-the-mounts-optional-fields
  (let [address [(random-uuid) [(random-uuid)]]
        plan {:raw-ring-method? true :parameters [:request]
              :type [:fn {:arg @#'frame/ring-request} :any]
              :call-sites [{:name :request :address address}]}
        supply (fn [p r] (get (first (#'frame/callback-supplies p {:request r})) address))
        channel (Object.)
        request {:uri "/example" :request-method :get :headers {} :async-channel channel}
        complete (assoc request :query-string nil :body nil)]
    (is (= complete (supply plan request)))
    (is (identical? complete (supply plan complete)))
    (is (= (dissoc complete :uri) (supply plan (dissoc request :uri))))
    (is (= (assoc complete :query-string 1) (supply plan (assoc request :query-string 1))))
    (is (nil? (supply plan nil)))
    (is (identical? request (supply (dissoc plan :raw-ring-method?) request)))
    (is (identical? request (supply (assoc-in plan [:type 1 :arg] :any) request)))))


(deftest host-map-proof-requires-a-checked-call-and-a-fixed-key
  (let [owner (random-uuid)
        root [owner []]
        scope [owner [(random-uuid)]]
        id (ids/fn-id "fixture.control" :apply-host)
        invoke {:base-fn-id id
                :root-entry {:fn-id id :namespace "fixture.control" :name :apply-host :control-op :invoke-one
                             :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b :effects #{}}
                :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]])) [:func :arg])}
        lookup (lookup-fixture/implementation :key)
        graph {:scopes {[] {:signature-source invoke} (second scope) {:signature-source lookup}}}
        address [root (get-in invoke [:argument-paths :func])]
        host [:fn {:arg :any} :any :any :unknown]
        supplied [root [(random-uuid)]]
        arg #(vector scope (get-in lookup [:argument-paths %]))
        domain [:map :keyword :any]
        expressions {address {:op :invoke :scope scope :type host}
                     (arg :key) {:op :literal :value :handler}
                     (arg :default) {:op :literal :value nil}
                     (arg :coll) {:op :read :source supplied :type domain}
                     supplied {:op :supplied :type domain}}
        proof (fn [g es ts] (#'ir/guarded-host-maps g es {:value-obligations {address ts}}))]
    (is (= {supplied #{:handler}} (proof graph expressions [host])))
    (is (empty? (proof graph expressions [])))
    (is (empty? (proof (assoc-in graph [:scopes [] :signature-source :root-entry :control-op] :apply-one)
                       expressions [host])))
    (is (empty? (proof (update-in graph [:scopes [] :signature-source :argument-paths] dissoc :arg)
                       expressions [host])))
    (is (empty? (proof graph (assoc-in expressions [(arg :key) :op] :supplied) [host])))
    (is (empty? (proof graph (assoc-in expressions [(arg :coll) :source] (arg :coll)) [host])))
    (is (empty? (proof graph (assoc-in expressions [(arg :default) :value] :other) [host])))
    (is (empty? (proof (assoc-in graph [:scopes [] :signature-source :base-fn-id] (random-uuid)) expressions [host])))))


(deftest forwarded-sibling-default-requires-the-guarded-source-pair
  (let [[owner target source peer] (repeatedly 4 random-uuid)
        root [owner []]
        path [(random-uuid)]
        scope [owner path]
        fallback [root [source]]
        input [scope [peer]]
        project (fn [id type]
                  {:expression {:kind :projection :scope root :path [id]}
                   :reference {:mode :projection :source [root [id]] :actual-type type}})
        entry (project target :any)
        descriptor {:default-source input :type :any}
        binding (assoc (project source [:union :null :uuid]) :expected-type :uuid :disjunction-read-type :uuid)
        graph {:fn-id owner
               :scopes {[] {:configured-contract {:fields [{:id target :type :any :default-source fallback}]}}
                        path {:bindings {input binding}}}}
        accepts? #(#'ir/forwarded-sibling-default? % scope entry descriptor)]
    (is (accepts? graph))
    (is (not (accepts? (update-in graph [:scopes path :bindings input] dissoc :disjunction-read-type))))
    (is (not (accepts? (assoc-in graph [:scopes path :bindings input :reference :nil-when-absent?] true))))
    (is (not (accepts? (assoc-in graph [:scopes [] :configured-contract :fields 0 :default-source] [root [(random-uuid)]]))))))


(deftest only-an-explicitly-omitted-callback-field-stays-local
  (let [[owner binding field other] (repeatedly 4 random-uuid)
        id (migration/derived-id :omitted-callback-input owner binding field)
        scope [owner [binding]]
        target [scope [field]]
        route {:target target :value-path []}
        edge {:to scope :binding-id binding}
        plan {:external-captures [route] :hidden #{}}
        node {:id field :required false :terminal true :type :int}
        row {:id id :fn-id owner :scope-path [binding] :target-path [field]
             :value-present false :required false :terminal true}
        seal (fn [member marker]
               (#'captures/seal-omissions {:bindings {binding {:fn-id owner} id marker}}
                                          {:scopes {[binding] {:configured-contract {:fields [member]}}}}
                                          edge plan))]
    (is (= {:hidden #{target} :external-captures [] :omitted #{target}} (seal node row)))
    (doseq [patch [{:required true} {:terminal false} {:default nil} {:default-source [scope [other]]}]]
      (is (= plan (seal (merge node patch) row))))
    (doseq [patch [{:fn-id other} {:id other} {:scope-path [other]} {:target-path [other]}
                   {:required true} {:terminal false} {:expression-kind "value"} {:value-present true}]]
      (is (= plan (seal node (merge row patch)))))))


(deftest a-local-projection-of-the-captured-storage-input-can-outlive-the-factory
  (let [[id edge field target] (repeatedly 4 random-uuid)
        root [id []]
        scope [id [edge]]
        source [scope [field]]
        address [scope [target]]
        analysis {:root-scope root
                  ::ir/callback-scopes #{scope}
                  :scopes {[edge] {:bindings {address {:expression {:kind :projection :scope scope :path [field]}}}
                                   :remaining-contract {:fields [{:id field :public-root true}]}}}
                  :public-input {:routes {[:storage-query] {:kind :input-field :address source}}}}
        expressions {source {:op :supplied} address {:op :read :source source}}
        reads (#'ir/public-projection-reads analysis expressions)
        closures {[root [(random-uuid)]] {:scope scope :detachable? true :external-addresses #{source}
                                          :record-addresses #{}}}]
    (is (empty? (:dependent (#'ir/projection-lifetimes analysis reads))))
    (is (= #{root scope} (set (keys (#'ir/frame-layouts root {root {} scope {}} reads closures [] #{} nil)))))))


(deftest projected-root-sequences-keep-the-json-element-validator
  (let [[owner field input-alias port] (repeatedly 4 random-uuid)
        root [owner []]
        source [root [field]]
        via [root [input-alias]]
        reader [root [port]]
        domain [:list :jsonb]
        expressions {source {:op :supplied :type :sequence}
                     via {:op :read :type domain :source source}
                     reader {:op :read :type domain :source via}}
        projection (fn [from actual]
                     {:expected-type domain
                      :expression {:kind :projection :scope root :path (second from)}
                      :reference {:mode :projection :source from :actual-type actual}})
        model {:scopes {[] {:declared-contract {:fields [{:id field :type :sequence}]}
                            :bindings {via (projection source [:list :any])
                                       reader (projection via domain)}}}}
        check #(#'ir/projected-stored-list-read %1 %2 {} reader domain)
        guard (validator/build (check model expressions))]
    (is (= [{:rule "unused"}] (guard [{:rule "unused"}])))
    (is (thrown? clojure.lang.ExceptionInfo (doall (guard [:unused]))))
    (is (nil? (check (assoc-in model [:scopes [] :declared-contract :fields 0 :type] :any) expressions)))
    (is (nil? (check (assoc-in model [:scopes [] :bindings reader :reference :actual-type] [:list :string]) expressions)))
    (is (nil? (check model (assoc-in expressions [via :nil-when-absent?] true))))
    (is (nil? (check model (assoc-in expressions [source :type] :any))))))


(deftest dynamic-filter-keeps-null-and-validates-each-suppression-record
  (let [[owner target edge] (repeatedly 3 random-uuid)
        id (ids/fn-id "core.hof" :filter)
        scope [owner []]
        port [scope [(ids/slot-id id :coll)]]
        native {:base-fn-id id :argument-paths {:pred [(ids/slot-id id :pred)] :coll (second port)}
                :root-entry {:fn-id id :namespace "core.hof" :name :filter :collection-op :filter-items :effects #{}
                             :args '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]}
                             :return '[:list a]}}
        domain [:union :null [:list {:rule :any :fn-ids [:list :text]}]]
        cell {:op :invoke :type domain :scope [owner [edge]] :target-id target :binding-id edge}
        binding {:binding-id edge :expression {:kind :ref :fn-id target} :expected-type domain
                 :reference {:mode :value :actual-type :any}}
        model {:scopes {[] {:bindings {port binding} :signature-source native}
                        [edge] {:fn-id target :signature {:return :any}}}}
        proof #(#'ir/typed-filter-input %1 {port %2} {scope native} port domain)
        guard (mapped/build-check (proof model cell))
        row {:rule "unused" :fn-ids ["id"]}
        rows (guard (lazy-seq (cons row (list (assoc row :fn-ids [1])))))]
    (is (nil? (guard nil)))
    (is (= row (first rows)))
    (is (thrown? clojure.lang.ExceptionInfo (second rows)))
    (is (nil? (proof model (assoc cell :target-id (random-uuid)))))
    (is (nil? (proof (assoc-in model [:scopes [edge] :signature :return] :text) cell)))))


(deftest returned-component-keeps-only-plain-lookup-defaults
  (let [root (random-uuid)
        via [(random-uuid)]
        child (conj via (random-uuid))
        scope [root via]
        assoc-op (lookup-fixture/writer)
        get-op (lookup-fixture/implementation :key)
        fallback (get-in get-op [:argument-paths :default])
        source [scope fallback]
        reader [[root child] fallback]
        address [[root []] (get-in assoc-op [:argument-paths :value])]
        key-address [[root []] [(ids/slot-id (:base-fn-id assoc-op) :key)]]
        a {:scopes {[] {:signature-source assoc-op}
                    via {:configured-contract {:fields [{:id (first fallback) :name :default :required false}]}}
                    child {:signature-source get-op}}}
        expressions {key-address {:op :literal :value :update} source {:op :supplied}}
        accepts? (fn [analysis e readers retained]
                   (#'ir/component-lookup-default? analysis e {source readers} address scope retained))]
    (is (accepts? a expressions [reader] [source]))
    (is (accepts? a (assoc-in expressions [key-address :value] :view) [reader] [source]))
    (is (not (accepts? a (assoc-in expressions [key-address :value] :other) [reader] [source])))
    (is (not (accepts? a (assoc-in expressions [source :default-source] reader) [reader] [source])))
    (is (not (accepts? a expressions [reader address] [source])))
    (is (not (accepts? a expressions [reader] [source reader])))
    (is (not (accepts? (assoc-in a [:scopes child :signature-source] assoc-op) expressions [reader] [source])))))


(deftest shared-component-fallback-needs-two-checked-record-callbacks
  (let [root (random-uuid)
        association (lookup-fixture/writer)
        getter (lookup-fixture/implementation :key)
        fallback (get-in getter [:argument-paths :default])
        side (fn [key]
               (let [id (random-uuid)
                     via [(random-uuid)]
                     body (conj via (random-uuid))
                     child (conj body (random-uuid))
                     scope [root body]
                     target [scope fallback]
                     reader [[root child] fallback]
                     address [[root via] (get-in association [:argument-paths :value])]
                     key-port [[root via] [(ids/slot-id (:base-fn-id association) :key)]]]
                 {:id id :scope scope :target target :reader reader :address address
                  :nodes {via {:signature-source association}
                          body {:fn-id id :signature {:lambda-params ["input"]}
                                :configured-contract {:fields [{:id (first fallback) :name :default :required false}]}}
                          child {:signature-source getter}}
                  :expressions {key-port {:op :literal :value key} address {:op :closure :scope scope}}}))
        a (side :update)
        b (side :view)
        from (:target a)
        to (:target b)
        plan {:parameters [:input] :call-sites [{:value-path [:state]}]
              :callable-type [:fn {:input {:state :text}} :any :any #{}]}
        analysis {::ir/callback-scopes #{(:scope a) (:scope b)}
                  ::ir/declarations (into {} (map (fn [{:keys [id]}] [id {:id id :lambda-params ["input"]}])) [a b])
                  :scopes (merge (:nodes a) (:nodes b))
                  :closures {(:address a) (assoc plan :external-captures [{:target from}]) (:address b) plan}}
        expressions (merge (:expressions a) (:expressions b)
                           {from {:op :supplied} to {:op :read :source from :public-projection? true}})
        reads {from [(:reader a) to] to [(:reader b)]}
        accepted #'ir/shared-component-defaults]
    (is (= {to from} (accepted analysis expressions reads)))
    (is (empty? (accepted analysis (assoc-in expressions [from :default] nil) reads)))
    (is (empty? (accepted analysis (update expressions to dissoc :public-projection?) reads)))
    (is (empty? (accepted analysis expressions (update reads from conj (:address b)))))
    (is (empty? (accepted (assoc-in analysis [:closures (:address b) :captures] [{}]) expressions reads)))))


(deftest method-omission-matches-the-whole-local-binding-path
  (let [[owner parent edge field other] (repeatedly 5 random-uuid)
        id (migration/derived-id :omitted-callback-input owner edge field)
        path [parent edge]
        marker {:id id :fn-id owner :scope-path path :target-path [field]
                :required false :terminal true :value-present false}
        check (fn [via actual local]
                (let [scope [owner actual]]
                  (#'captures/omitted-capture?
                   {:bindings {edge {:fn-id owner :scope-path via} id (assoc marker :scope-path local)}}
                   {:scopes {actual {:configured-contract {:fields [{:id field :required false :terminal true}]}}}}
                   {:to scope :binding-id edge} {:target [scope [field]] :value-path []})))]
    (is (check [parent] path path))
    (is (check [parent] [other parent edge] path))
    (is (not (check [parent] [other edge] path)))
    (is (not (check [parent] path [edge])))
    (is (not (check [other] path path)))))


(deftest callback-record-relay-must-have-the-same-checked-type-at-both-ends
  (let [[owner via field] (repeatedly 3 random-uuid)
        source [[owner []] [field]]
        at [[owner [via]] [field]]
        shape {:uri :text}
        expressions {source {:op :invoke :type shape} at {:op :read :source source :type shape}}
        selection {:host-selector? true :expected-type shape :expression {:kind :ref} :reference {:mode :value}}
        relay {:expected-type shape :reference {:mode :projection :actual-type shape :source source}
               :expression {:kind :projection :scope (first source) :path [field]}}
        analysis {:scopes {[] {:bindings {source selection}} [via] {:bindings {at relay}}}}
        accepts? (fn [a selected]
                   (#'ir/projected-selector-record? a expressions {} selected at shape))]
    (let [step (random-uuid)
          end [[owner [via step]] [field]]
          graph (assoc-in analysis [:scopes [via step] :bindings end]
                          (-> relay
                              (assoc-in [:expression :scope] (first at))
                              (assoc-in [:reference :source] at)))
          cells (assoc expressions end {:op :read :source at :type shape})
          valid? #(#'ir/projected-selector-record? % cells {} #{source} end shape)]
      (is (valid? graph))
      (is (not (valid? (assoc-in graph [:scopes [via] :bindings at :expected-type] :any))))
      (is (not (valid? (assoc-in graph [:scopes [via] :bindings at :reference :source] end)))))
    (is (accepts? analysis #{source}))
    (is (not (accepts? analysis #{})))
    (is (not (accepts? (assoc-in analysis [:scopes [] :bindings source :host-selector?] false) #{source})))
    (is (not (accepts? (assoc-in analysis [:scopes [via] :bindings at :reference :actual-type] :any) #{source})))))


(deftest mandatory-request-can-feed-a-nil-default-of-the-same-field
  (let [[owner left right field] (repeatedly 4 random-uuid)
        domain [:union :null {:name :text}]
        nominal (random-uuid)
        request {:name :payload :id field :type domain :required false
                 :type-id nominal}
        port [:public-input :routes [:payload]]
        receiver [:scopes [right] :declared-contract :fields 0]
        analysis {::ir/declarations {nominal {:id nominal}} :fn-id owner :scopes {[left] {:declared-contract {:fields [request]}}
                                                                                  [right] {:declared-contract {:fields [(assoc request :default nil)]}}}
                  :public-input {:routes {[:payload] {:address [[owner [left]] [field]]
                                                      :required true :required-now? true}}}}
        cell {:op :supplied :type domain}
        matches? #(#'ir/matching-optional-records? %1 [right] [field] [left] [field] domain %2)]
    (is (matches? analysis cell))
    (is (matches? (update-in analysis receiver dissoc :default) cell))
    (is (not (matches? analysis (assoc cell :default nil))))
    (doseq [changed [(assoc-in analysis (conj port :required) false)
                     (assoc-in analysis (conj port :required-now?) false)
                     (assoc-in analysis (conj port :address) [[owner [right]] [field]])
                     (assoc-in analysis (conj receiver :default) {})
                     (assoc-in analysis (conj receiver :type-id) (random-uuid))]]
      (is (not (matches? changed cell))))))


(deftest whole-record-can-supply-its-nullable-port
  (let [[left right a b] (repeatedly 4 random-uuid)
        request (random-uuid)
        alternate (random-uuid)
        actual {:uri :text}
        domain [:union :null actual]
        source {:id a :name :payload :type-id request :type actual :required false}
        reader {:id b :name :payload :type-id alternate
                :type domain :required false}
        matches? (fn [from to]
                   (#'ir/required-public-record?
                    {::ir/declarations {request {:id request} alternate {:id alternate}}
                     :scopes {[left] {:declared-contract {:fields [from]}}
                              [right] {:declared-contract {:fields [to]}}}}
                    [right] [b] [left] [a] domain actual))]
    (is (matches? source reader))
    (is (matches? (assoc source :required true) reader))
    (is (not (matches? (assoc source :default nil) reader)))
    (is (not (matches? source (assoc reader :default {}))))
    (is (not (matches? source (assoc reader :type-id (random-uuid)))))
    (is (not (matches? (assoc source :type {:uri :keyword}) reader)))))


(deftest a-projected-parsed-record-checks-the-identifier-and-json-field-shapes-on-demand
  (let [expected {:id :uuid :payload :jsonb :delta :jsonb}
        actual {:payload :any :delta [:map :any :any] :id [:union :uuid :null]}
        id (random-uuid)
        valid {:id id :payload nil :delta {:tags ["a"]}}]
    (is (validator/nullable-id-read? expected actual))
    (is (= valid (validator/validate! expected valid)))
    (doseq [record [(assoc valid :id nil) (assoc valid :payload (Object.))
                    (assoc valid :delta (Object.)) (dissoc valid :payload)]]
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! expected record))))
    (doseq [other [(assoc actual :payload :text) (assoc actual :id [:union :null :text])
                   (assoc actual :delta :uuid) (dissoc actual :payload) (assoc actual :extra :any)]]
      (is (not (validator/nullable-id-read? expected other))))
    (is (not (validator/nullable-id-read? (assoc expected :payload :uuid)
                                          (assoc actual :payload [:union :null :uuid]))))))


(deftest detached-method-record-retains-only-its-supplied-children
  (let [scope [:owner [:handler]]
        record [scope [:request]]
        leaf [scope [:request :uri]]
        expressions {record {:op :record :fields [[:uri leaf]]} leaf {:op :supplied}}
        verify (fn [expr external] (#'ir/supplied-route-record? expr external scope record))]
    (is (verify expressions #{record leaf}))
    (is (not (verify expressions #{record})))
    (is (not (verify (assoc-in expressions [leaf :op] :invoke) #{record leaf})))
    (is (not (verify (assoc-in expressions [record :default-source] leaf) #{record leaf})))
    (is (not (verify (assoc-in expressions [record :fields] []) #{record leaf})))
    (is (not (#'ir/supplied-route-record? expressions #{record leaf} [:owner []] record)))))


(deftest only-an-actual-ring-producer-completes-the-literal-envelope
  (let [implementation (fn [module op args result]
                         (let [id (ids/fn-id module op)]
                           {:base-fn-id id :root-entry {:fn-id id :namespace module :name op :args args :return result :effects #{}}
                            :argument-paths (into {} (map (fn [key] [key [(ids/slot-id id key)]])) (keys args))}))
        invoke (assoc-in (implementation "core.system" :invoke '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b) [:root-entry :control-op] :invoke-one)
        handler (assoc-in (implementation "example.http" :wrap {:router :any :default-handler :any}
                                          [:fn {:request ring/request-type} :any :any :unknown])
                          [:root-entry :constructor-kind] :ring-handler)
        producer (random-uuid)
        request {:uri "/nope" :request-method :get :headers {} :body "supplied"}
        rows [{:target-path (get-in invoke [:argument-paths :func]) :expression-kind "ref" :ref-fn-id producer}
              {:target-path (get-in invoke [:argument-paths :arg]) :expression-kind "value" :value-present true :value request}]
        supply (fn [native rs] (ring/literal-call {producer native} invoke rs))]
    (is (= (assoc request :query-string nil :async-channel nil) (:value (second (supply handler rows)))))
    (is (= request (:value (second rows))))
    (is (= rows (supply (update handler :root-entry dissoc :constructor-kind) rows)))
    (is (= rows (supply (assoc handler :base-fn-id (random-uuid)) rows)))
    (is (= rows (supply (assoc-in handler [:root-entry :return 1] {:request :any}) rows)))
    (doseq [changed [(update-in rows [1 :value] dissoc :headers) (assoc-in rows [1 :resolver-fn-id] (random-uuid))
                     (conj rows (first rows)) (assoc-in rows [0 :expression-kind] "projection")]]
      (is (= changed (supply handler changed))))))


(deftest direct-record-lookup-keeps-the-supplied-field-validators
  (let [[owner target call] (repeatedly 3 random-uuid)
        root [owner []]
        address [root [(random-uuid)]]
        scope [owner [call]]
        id (ids/fn-id "core.collections" :get)
        args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
        paths (into {} (map (fn [k] [k [(ids/slot-id id k)]]) (keys args)))
        native {:base-fn-id id :argument-paths paths
                :root-entry {:fn-id id :name :get :lookup-mode :key :namespace "core.collections" :args args :return :any :effects #{}}}
        coll [scope (:coll paths)]
        keyed [scope (:key paths)]
        selected [scope [(random-uuid)]]
        leaf [scope [(random-uuid)]]
        expected {:rows [:list :text]}
        analysis {:scopes {[] {:bindings {address {:binding-id call :reference {:mode :value}
                                                   :expression {:kind :ref :fn-id target}}}}
                           [call] {:fn-id target :signature-source native
                                   :bindings {keyed {:expression {:kind :value :value :inputs}}}}}}
        expressions {address {:op :invoke :scope scope :binding-id call :target-id target :type expected}
                     coll {:op :record :type {:inputs expected} :fields [[:inputs selected]] :required-fields [selected]}
                     keyed {:op :literal :value :inputs}
                     selected {:op :record :type expected :fields [[:rows leaf]]}
                     leaf {:op :supplied :type [:list :text]}}
        entry {:kind :container-type :trigger :container-materialization :address address :expected-type expected}
        fixture [analysis expressions {scope native} entry]
        check #(apply #'ir/whole-record-lookup-source %)]
    (is (= selected (check fixture)))
    (doseq [[at changed] [[[1 coll :required-fields] []]
                          [[1 keyed :value] :other]
                          [[1 leaf :type] [:list :any]]
                          [[1 leaf :optional-native-read?] true]
                          [[1 address :binding-id] (random-uuid)]
                          [[2 scope :root-entry :effects] #{:db}]
                          [[3 :additional-types] [:jsonb]]]]
      (is (nil? (check (assoc-in fixture at changed)))))))


(deftest retained-handler-keeps-inner-projections-bound
  (let [root [:app []]
        handler [:app [:handler]]
        nested [:app [:handler :callback]]
        outer [root [:method]]
        source [[:app [:handler :body]] [:default]]
        read-at [nested [:value]]
        closure {:parameters [] :external-captures [{:target source}]}
        expressions {outer {:op :closure :scope handler}
                     source {:op :supplied}
                     read-at {:op :read :source source :public-projection? true}}
        dependent (fn [c e]
                    (:dependent (#'ir/projection-lifetimes {:root-scope root :closures {outer c}} e)))]
    (is (= #{nested} (dependent closure expressions)))
    (is (= #{handler nested} (dependent (assoc closure :parameters [:request]) expressions)))
    (is (= #{handler nested} (dependent closure (assoc-in expressions [source :default-source] [root [:fallback]]))))
    (is (= #{handler nested} (dependent (assoc closure :external-captures [{:target [root [:other]]}]) expressions)))
    (is (= #{handler nested} (dependent closure (assoc-in expressions [outer :scope] [:app [:other]]))))))


(deftest direct-query-completion-requires-every-consumer
  (let [root [:owner []]
        at [root [:request]]
        scope (fn [n] [:owner [n]])
        nodes {(scope 0) (lookup-fixture/implementation :key)
               (scope 1) (lookup-fixture/implementation :path)
               (scope 2) (lookup-fixture/implementation :path)}
        operand (fn [n field] [(scope n) (get-in nodes [(scope n) :argument-paths field])])
        analysis {:root-scope root :public-input {:routes {[:request] {:address at :required false}}}
                  :scopes (into {} (map (fn [[[_ path] native]] [path {:signature-source native}])) nodes)}
        read-request {:op :read :source at}
        null {:op :literal :value nil}
        pair {:generated-list {:operands [:item-0 :item-1]} :argument-paths {:item-0 [:head] :tail [:tail]}}
        plan {:scopes (assoc nodes (scope 3) pair)
              :expressions {at {:op :supplied}
                            (operand 0 :coll) read-request
                            (operand 0 :key) {:op :literal :value :query-string}
                            (operand 0 :default) null
                            (operand 1 :map) read-request
                            (operand 1 :path) {:op :invoke :scope (scope 3)}
                            (operand 1 :default) null
                            (operand 2 :map) read-request
                            (operand 2 :path) {:op :invoke :scope (scope 3)}
                            (operand 2 :default) null
                            [(scope 3) [:head]] {:op :literal :value :query-params}
                            [(scope 3) [:tail]] {:op :literal :value []}}}
        query? (partial raw-ring/query-only? analysis)]
    (is (query? plan))
    (is (not (query? (assoc-in plan [:expressions (operand 0 :key) :value] :uri))))
    (is (not (query? (assoc-in plan [:expressions [(scope 3) [:head]] :value] :headers))))
    (is (not (query? (assoc-in plan [:expressions [(scope 4) [:body]]] read-request))))
    (is (not (query? (assoc-in plan [:scopes (scope 1) :root-entry :effects] #{:db}))))
    (is (not (raw-ring/query-only? (assoc-in analysis [:public-input :routes [:request] :required] true) plan)))
    (let [request {:query-params {"x" "y"} :uri 42 :async-channel (Object.)}
          completed (ring/complete-query request)]
      (is (= request (select-keys completed (keys request))))
      (is (identical? completed (ring/complete-query completed))))))


(deftest projected-parser-fields-are-validated-on-read
  (let [expected {:key [:union :null :text] :payload :jsonb :limit :int}
        actual (assoc expected :payload :any :limit :any)
        valid {:key nil :payload {:ids [1]} :limit 100}]
    (is (validator/projected-record-read? expected actual))
    (is (= valid (validator/validate! expected valid)))
    (doseq [record [(assoc valid :limit "100") (assoc valid :payload (Object.))]]
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! expected record))))
    (doseq [other [(assoc actual :limit :text) (assoc actual :key :any)
                   (dissoc actual :key) (assoc actual :extra :any)]]
      (is (not (validator/projected-record-read? expected other))))
    (is (not (validator/projected-record-read? (assoc expected :limit [:list :int]) actual)))))


(deftest returned-request-envelope-retains-supplied-arguments-only
  (let [root [:app []]
        handler [:app [:handler]]
        nested [:app [:handler :nested]]
        outer [root [:method]]
        limit [[:app [:handler :body]] [:limit]]
        storage [[:app [:handler :body]] [:storage-query]]
        closure {:parameters [:arg] :raw-envelope-parameters [:request :default]
                 :external-captures [{:target limit} {:target storage}]}
        expressions {outer {:op :closure :scope handler}
                     limit {:op :supplied} storage {:op :supplied}
                     [nested [:value]] {:op :read :source limit :public-projection? true}}
        dependent (fn [c e] (:dependent (#'ir/projection-lifetimes {:root-scope root :closures {outer c}} e)))]
    (is (= #{nested} (dependent closure expressions)))
    (is (= #{handler nested} (dependent (dissoc closure :raw-envelope-parameters) expressions)))
    (is (= #{handler nested} (dependent closure (assoc-in expressions [storage :op] :invoke))))
    (is (= #{handler nested} (dependent closure (assoc-in expressions [limit :default-source] [root [:fallback]]))))))


(deftest projected-map-overrides-have-separate-fallbacks
  (let [id (random-uuid)
        root [id []]
        scope [id [(random-uuid)]]
        cell (fn [s] [s [(random-uuid)]])
        supplied (cell root)
        left (cell root)
        right (cell root)
        override (cell scope)
        fallback (cell scope)
        domain [:union :null [:map :keyword :any]]
        source {:op :supplied :type domain}
        cells {supplied source left source right source
               fallback {:op :read :source left :type domain}
               override {:op :read :source supplied :type domain :default-source fallback}}
        check (fn [expressions]
                (try (#'ir/references! expressions) :valid
                     (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
    (is (= :valid (check cells)))
    (is (= :valid (check (assoc-in cells [fallback :source] right))))
    (is (= :invalid-default-source (check (assoc-in cells [override :default-source] left))))
    (is (= :invalid-default-source (check (assoc-in cells [fallback :source] supplied))))
    (is (= :invalid-default-source (check (assoc-in cells [fallback :type] :any))))
    (is (= :expression-cycle (check (assoc-in cells [fallback :source] override))))))


(deftest direct-callback-exports-require-all-distinct-siblings
  (let [[owner port edge a b] (repeatedly 5 random-uuid)
        creator [[owner []] [port]]
        scope [owner [edge]]
        fields [{:id a :name :attrs :public-root true} {:id b :name :default :public-root true}]
        analysis {:scopes {[] {:bindings {creator {:reference {:mode :graph-callable}}}}
                           [edge] {:remaining-contract {:fields fields}}}}
        leaves (mapv (fn [{:keys [id name]}] {:address [scope [id]] :name name :kind :input-field :whole-bindable? true}) fields)
        routes (into {} (map (fn [leaf] [(:address leaf) [[[(get leaf :name)] leaf]]])) leaves)
        captures (mapv #(hash-map :target (:address %) :value-path []) leaves)
        check (fn [input exported params bound]
                (with-redefs [surface/input-at-scope (fn [_ _] {:fields input})]
                  (#'ir/exported-siblings? analysis exported {creator {:scope scope}} creator scope params bound)))]
    (is (check leaves routes #{} captures))
    (is (not (check leaves routes #{:attrs} captures)))
    (is (not (check (pop leaves) routes #{} captures)))
    (is (not (check (assoc-in leaves [0 :name] :default) routes #{} captures)))
    (is (not (check leaves (dissoc routes (:address (first leaves))) #{} captures)))
    (is (not (check leaves routes #{} (assoc-in captures [0 :value-path] [:nested]))))
    (is (not (check leaves routes #{} (assoc-in captures [0 :target] creator))))))


(deftest explicit-default-is-limited-to-the-original-sibling
  (let [scope [(random-uuid) []]
        path [(random-uuid)]
        descriptor {:default-source [scope path] :type :any}
        entry {:expression {:kind :projection :scope scope :path path}
               :reference {:mode :projection :source [scope path] :actual-type :any}
               :expected-type :any}
        accepts? #(#'ir/explicit-default-source? scope % descriptor)]
    (is (accepts? entry))
    (is (not (accepts? (assoc-in entry [:reference :source] [scope [(random-uuid)]]))))
    (is (not (accepts? (assoc-in entry [:expression :scope] [(random-uuid) []]))))
    (is (not (accepts? (assoc-in entry [:reference :presence-source] [scope path]))))
    (is (not (accepts? (assoc entry :expected-type :text))))))


(deftest shared-public-projections-need-their-exact-source-label
  (let [[owner via field from port] (repeatedly 5 random-uuid)
        anchor (random-uuid)
        row {:id (random-uuid)
             :scope-path [via] :target-path [field] :projection-scope-path [from] :projection-path [port]}
        label {:id anchor :fn-id owner :scope-path [from] :target-path [port]
               :public-name "request" :public-root true :value-present false}
        check #(#'ir/shared-public-reader? {::ir/public-markers (#'ir/public-markers %1)} owner %2)
        accepts? #(check {anchor %1} %2)
        other (random-uuid)]
    (is (accepts? label row))
    (is (not (accepts? (assoc label :public-root false) row)))
    (is (not (accepts? (assoc label :expression-kind "ref") row)))
    (is (not (check {anchor label other (assoc label :id other)} row)))
    (is (not (accepts? label (assoc row :projection-path [field]))))
    (is (not (accepts? label (assoc row :projection-scope-path [via]))))))


(deftest absent-json-option-needs-a-verified-optional-callback-selector
  (let [flag (random-uuid)
        scope [(random-uuid) []]
        child [(first scope) [(random-uuid)]]
        address [scope [flag]]
        analysis {:scopes {[] {:configured-contract {:fields [{:id flag :required false}]}
                               :bindings {address {:host-selector? true}}}}}
        scopes {scope {:argument-paths {:keywordize [flag]}} child {:argument-paths {:preferred [:p] :secondary [:s] :fallback [:f]}}}
        cells {address {:op :invoke}
               [child [:p]] {:op :literal :value :keywordize}
               [child [:s]] {:op :literal :value flag}
               [child [:f]] {:op :literal :value nil}}
        check #(#'ir/optional-json-flag %1 %2 scopes address :bool)]
    (with-redefs [list-domain/value-scope (constantly child)
                  list-domain/control-op? (fn [_ _ target op] (and (= scope target) (= :decode-json op)))
                  list-domain/collection-op? (fn [_ _ scope op] (and (= child scope) (= :select-envelope op)))]
      (is (= [:union :bool :null] (check analysis cells)))
      (is (nil? (check (assoc-in analysis [:scopes [] :configured-contract :fields 0 :required] true) cells)))
      (is (nil? (check (assoc-in analysis [:scopes [] :bindings address] {}) cells)))
      (is (nil? (check analysis (assoc-in cells [[child [:p]] :value] :other))))
      (is (nil? (check analysis (assoc-in cells [[child [:f]] :value] true)))))))


(deftest required-type-expression-cannot-be-read-as-optional
  (let [owner (ids/fn-id "app.forms" :_control-bounds)
        field (random-uuid)
        id (ids/binding-id owner field)
        at [[owner []] [field]]
        contract (ids/fn-id "core.refinements" :type-expression)
        type [:union :keyword :text [:list :any] [:map :keyword :any]]
        port {:id field :name :type-expr :type type :type-id contract :required true}
        row {:id id :fn-id owner :scope-path [] :target-path [field] :type-override-fn-id contract}
        proof {:binding-id id :address at :type-policy :accepted :asserted-type type
               :type-override-fn-id contract :policy-row row}
        analysis {:scopes {[] {:fn-id owner :configured-contract {:fields [port]} :metadata-proofs {id proof}}}}
        domain #(type-expression/optional-read-type % {at {:op :supplied}} {} at type)]
    (is (nil? (domain analysis)))
    (is (type-expression/nullable-type-expression?
          type (domain (assoc-in analysis [:scopes [] :configured-contract :fields 0 :required] false))))
    (is (nil? (domain (assoc-in analysis [:scopes [] :metadata-proofs id :type-policy] :rejected))))))


(deftest nested-omission-stays-under-the-declared-callback
  (let [[owner parent edge child field other] (repeatedly 6 random-uuid)
        path [parent edge child]
        id (migration/derived-id :omitted-callback-input owner path [field])
        marker {:id id :fn-id owner :scope-path path :target-path [field]
                :required false :terminal true :value-present false}
        check (fn [root actual patch]
                (#'captures/omitted-capture?
                 {:bindings {edge {:fn-id owner :scope-path [parent]} id marker}}
                 {:scopes {actual {:configured-contract {:fields [(merge {:id field :required false :terminal true} patch)]}}}}
                 {:to [owner [other parent edge]] :binding-id edge}
                 {:target [[root actual] [field]] :value-path [:request]}))
        via [other parent edge child]]
    (is (check owner via {}))
    (is (not (check other via {})))
    (is (not (check owner [other parent edge other] {})))
    (is (not (check owner [other parent other child] {})))
    (is (not (check owner via {:required true})))
    (is (not (check owner via {:default nil})))))


(deftest detached-dictionary-keys-are-lazy-and-stable-within-one-call
  (let [root [:root []]
        handler [:root [:handler]]
        unused [:root [:handler :other]]
        scopes {handler {:argument-paths {}} unused {:argument-paths {}}}
        plan {:root-scope root :expressions {} :scopes scopes
              ::raw-ring/dictionary-carriers #{[handler [:arg]]}
              :frame-layouts {handler {:scopes [handler unused] :presence-program [] :parameters #{}}}}
        keys-for (:input-keys (#'frame/instantiate-frame plan {} handler {} {} nil nil {}))]
    (is (fn? keys-for))
    (is (= {} (keys-for handler)))
    (is (identical? (keys-for handler) (keys-for handler)))))


(deftest explicit-producers-override-defaults-through-plain-projections
  (let [[owner binding field other] (repeatedly 4 random-uuid)
        source [[owner []] [field]]
        intermediate [[owner [binding]] [other]]
        project (fn [address] {:reference {:mode :projection :source address}})
        entry (project intermediate)
        model {:scopes {[binding] {:bindings {intermediate (project source)}}}}
        check (fn [writer] (#'ir/bound-value? (assoc-in model [:scopes [] :bindings source] writer) entry))]
    (is (check {:reference {:mode :literal} :expression {:kind :value :value nil}}))
    (is (check {:reference {:mode :value}}))
    (is (not (#'ir/bound-value? model entry)))
    (is (not (check (project intermediate))))
    (is (not (check (project source))))
    (doseq [flag [:presence-source :nil-when-absent? :sibling-default]]
      (is (not (#'ir/bound-value? (assoc-in model [:scopes [] :bindings source :reference :mode] :value)
                                  (assoc-in entry [:reference flag] true)))))))


(deftest a-dynamic-projection-validates-the-receiving-record
  (let [[owner edge field port] (repeatedly 4 random-uuid)
        root [owner []]
        source [root [field]]
        address [[owner [edge]] [port]]
        expected [:union :null {:count :int}]
        binding {:expected-type expected
                 :expression {:kind :projection :scope root :path [field]}
                 :reference {:mode :projection :source source :actual-type :any}}
        expressions {source {:op :read :type :any}
                     address {:op :read :type expected :source source}}
        check (fn [entry cells]
                (#'ir/projected-checked-read-type {:scopes {[edge] {:bindings {address entry}}}}
                                                  cells {} address expected))
        domain (check binding expressions)]
    (is (= expected domain))
    (is (= {:count 2} (validator/validate! domain {:count 2})))
    (is (nil? (validator/validate! domain nil)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! domain {:count "2"})))
    (is (nil? (check (assoc-in binding [:reference :source] address) expressions)))
    (is (nil? (check binding (assoc-in expressions [source :type] :text))))))


(deftest callback-cells-allocate-only-on-first-read-and-preserve-lexical-identity
  (let [created (atom [])
        fresh (fn [address expression check] (swap! created conj [address expression check]) (input/value-cell nil))
        parent (#'frame/callback-cells {:outer [1 :a] :unused [2 :c]} {} fresh)
        local (#'frame/callback-cells {:inner [3 :b] :unused [4 :d]} parent fresh)]
    (is (= :missing (get local :unknown :missing)))
    (is (empty? @created))
    (is (identical? (get local :outer) (parent :outer)))
    (is (identical? (local :inner) (get local :inner)))
    (is (nil? @(local :inner)))
    (is (= [[:outer 1 :a] [:inner 3 :b]] @created))
    (is (not (identical? (local :inner) ((#'frame/callback-cells {:inner [3 :b]} parent fresh) :inner))))))


(deftest narrower-producer-rows-retain-the-consumers-lazy-element-check
  (let [[owner edge target field] (repeatedly 4 random-uuid)
        row [:map :keyword :any]
        expected [:union :null [:list [:union :null row]]]
        address [[owner []] [field]]
        cell {:op :invoke :scope [owner [edge]] :binding-id edge :target-id target :type expected}
        proof (fn [actual]
                (let [binding {:binding-id edge :expression {:kind :ref :fn-id target}
                               :expected-type expected :reference {:mode :value :actual-type actual}}
                      model {:scopes {[] {:bindings {address binding}}
                                      [edge] {:fn-id target :signature {:return actual}}}}]
                  (#'ir/shallow-invocation-read model {address cell} {} address expected)))
        check (mapped/build-check (proof [:list row]))
        rows (check (lazy-seq (list {:id 1} {"id" 2})))]
    (is (= {:id 1} (first rows)))
    (is (thrown? clojure.lang.ExceptionInfo (second rows)))
    (is (thrown? clojure.lang.ExceptionInfo (check nil)))
    (is (nil? (proof [:list [:map :text :any]])))
    (is (nil? (proof [:list :any])))))


(deftest invocation-record-checks-do-not-traverse-collection-payloads
  (let [root (random-uuid)
        edge (random-uuid)
        target (random-uuid)
        address [[root []] [(random-uuid)]]
        proof (fn [type expression-id]
                (#'ir/shallow-invocation-record?
                 {:scopes {[] {:bindings {address {:binding-id edge :expected-type type
                                                   :reference {:mode :value}
                                                   :expression {:kind :ref :fn-id target}}}}
                           [edge] {:fn-id target}}}
                 {address {:op :invoke :type type :binding-id expression-id :scope [root [edge]] :target-id target}}
                 {:address address :trigger :container-materialization :expected-type type}))
        shape {:code [:refine :int [:> 0]] :metadata [:union :null [:map :any :any]] :payload :any}]
    (is (proof shape edge))
    (is (not (proof shape (random-uuid))))
    (is (not (proof (assoc shape :metadata [:map :any :int]) edge)))
    (is (not (proof (assoc shape :payload [:list :text]) edge)))))


(deftest forwarded-request-keeps-the-physical-field-of-its-producer
  (let [field (random-uuid)
        request {:id field :name :request :type ring/request-type}
        node {:declaration-order [(random-uuid)] :configured-contract {:fields [request]}}
        matches? (fn [n p] (#'raw-ring/request-field? n p))]
    (is (matches? node [field]))
    (is (not (matches? node [(random-uuid)])))
    (is (not (matches? node [field field])))
    (is (not (matches? (assoc-in node [:configured-contract :fields 0 :name] :other) [field])))
    (is (not (matches? (assoc-in node [:configured-contract :fields 0 :type :uri] :any) [field])))))


(deftest callback-local-memo-requires-a-pure-frame
  (let [id (random-uuid)
        scope [id []]
        address [scope [(random-uuid)]]
        entry {:fn-id id :effects #{} :args {:value :text}}
        layout {:scopes [scope] :presence-program [{:address address}]}
        local? (fn [native expression]
                 (#'ir/pure-frame? {scope {:base-fn-id id :root-entry native :effects #{:db}}}
                                   {address expression} layout))
        projection {:op :read :source [[(random-uuid) []] [(random-uuid)]]}]
    (is (local? entry projection))
    (is (local? entry {:op :invoke :scope scope}))
    (doseq [unsafe [(assoc entry :effects #{:db})
                    (assoc entry :fn-id (random-uuid))
                    (assoc entry :arg-effects {:value #{:db}})
                    (assoc entry :args {:f [:fn {} :text #{:db}]})
                    (dissoc entry :effects)]]
      (is (not (local? unsafe projection))))
    (doseq [expression [{:op :invoke :scope scope :resolver-call? true}
                        {:op :invoke :scope [(random-uuid) []]}
                        {:op :closure}
                        {:op :unknown}]]
      (is (not (local? entry expression))))))
