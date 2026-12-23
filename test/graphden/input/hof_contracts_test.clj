(ns ^:serial graphden.input.hof-contracts-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.input.callback-input :as callback]
    [graphden.input.compile :as stored]
    [graphden.input.context :as context]
    [graphden.input.hof-contracts :as hof]
    [graphden.input.ir :as ir]
    [graphden.input.obligations :as obligations]
    [graphden.input.package-execution :as execution]
    [graphden.input.runtime :as input]
    [graphden.input.source-package-fixtures :as fx]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]))


(deftest a-dynamic-filter-checks-the-declared-argument-at-each-invocation
  (let [module "checked-filter"
        calls (atom 0)
        accepted {:namespace module :name :accept :args {:pair {:type :pair-input}}
                  :return-type :bool :impl (fn [_ _] (swap! calls inc) true)}
        native {:accept accepted :filter (:filter @fx/web-base-definitions)}
        declarations (into (vec (fx/declarations "packages/core/hof/fns.edn" #{:filter}))
                           [(dissoc accepted :impl)
                            {:namespace module :name :pair-input :list :any}
                            {:namespace module :name :predicate :parent :accept :lambda-params [:pair]}
                            {:namespace module :name :example :parent :filter
                             :args {:coll {:as :items :type [:list :any]} :pred :predicate}}])]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! declarations)
      (doseq [[name base] native]
        (registry/record-rich-types! (ids/fn-id (:namespace base) name) name base))
      (let [signatures (:by-id @registry/*rich-types-override*)
            impls (into {} (map (fn [[n b]] [(ids/fn-id (:namespace b) n) (:impl b)])) native)
            trusted (into {} (map (fn [[id f]] [id {:signature (signatures id) :impl f}])) impls)
            pkg (snapshot/package-index (parse/prepare-module declarations {} {}) declarations)
            id (ids/fn-id module :example)
            rows (select-keys (:context (snapshot/freeze-invocation pkg id signatures)) [:fns :fields :bindings :members])]
        (doseq [compile-program [#(execution/compile-package pkg id signatures impls)
                                 #(stored/compile-stored (context/build-context rows) id trusted)]]
          (let [{:keys [analysis invoke]} (compile-program)
                obligation (first (filter #(seq (:additional-types %)) (:obligations analysis)))
                {:keys [address expected-type additional-types]} obligation
                node-path [:scopes (second (first address))]
                proof #(hof/specialization % address expected-type (first additional-types))
                site (first (get-in analysis [:closures address :call-sites]))
                [target field] (:target site)
                target-path [:scopes (second target)]
                value [:good]
                tail (atom 0)
                bad (lazy-seq (cons value (lazy-seq (cons false (lazy-seq (swap! tail inc) nil)))))
                run #(executor/with-fresh-call-cache (fn [] (vec (invoke (input/record-view {:items (input/value-cell %)}) {}))))]
            (is (= [:list :any] (:guard (proof analysis))))
            (is (nil? (proof (assoc-in analysis (into node-path [:signature-source :root-entry :effects]) #{:db}))))
            (is (nil? (proof (assoc-in analysis (into node-path [:bindings address :reference :mode]) :projection))))
            (is (nil? (proof (-> analysis
                                 (update-in (conj target-path :declared-contract :fields)
                                            (fn [fields] (mapv #(cond-> % (= (:id %) (first field)) (assoc :type :any)) fields)))
                                 (update-in target-path dissoc :metadata-proofs)))))
            (is (nil? (proof (assoc-in analysis [:closures address :call-sites 0 :value-path] [:item]))))
            (reset! calls 0)
            (is (= [] (run [])))
            (doseq [bad-container [nil false]]
              (is (= :execution-error/type-mismatch
                     (try (run bad-container) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
            (is (zero? @calls))
            (is (identical? value (first (run [value]))))
            (reset! calls 0)
            (is (= :execution-error/type-mismatch
                   (try (run bad) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
            (is (= 1 @calls))
            (is (zero? @tail))))))))


(deftest uuid-entry-uses-a-typed-reader-even-when-the-opaque-reader-comes-first
  (let [[opaque typed address collection] (repeatedly 4 random-uuid)
        sites [{:address opaque :name :item} {:address typed :name :item}]
        cells {typed {:op :supplied :type :uuid} opaque {:op :supplied :type :any}}
        entry (fn [expressions]
                (callback/list-parameter-entry expressions {} {address {:parameters [:item] :call-sites sites}}
                                               address collection :uuid))]
    (is (= typed (entry cells)))
    (is (nil? (entry (assoc-in cells [typed :type] :any))))
    (is (nil? (entry (assoc-in cells [opaque :type] :text))))
    (is (nil? (entry (assoc-in cells [typed :optional-native-read?] true))))
    (is (nil? (entry (assoc cells :alias {:op :read :source collection}))))))


(deftest boolean-zipmap-column-needs-an-exact-unique-key-and-producer
  (let [[owner writer item builder target] (repeatedly 5 random-uuid)
        zip (ids/fn-id "core.collections" :zipmap)
        root [owner []]
        list-scope [owner [writer]]
        keys-path [(ids/slot-id zip :keys)]
        vals-path [(ids/slot-id zip :vals)]
        key [root keys-path]
        vals-address [root vals-path]
        operand [list-scope [:item-0]]
        reference (fn [id fn-id type]
                    {:binding-id id :expression {:kind :ref :fn-id fn-id}
                     :reference {:mode :value :actual-type type}})
        native {:base-fn-id zip :argument-paths {:keys keys-path :vals vals-path}
                :root-entry {:fn-id zip :namespace "core.collections" :name :zipmap
                             :args '{:keys [:list k] :vals [:list v]} :return '[:map k v] :effects #{}}}
        scopes {root native list-scope {:argument-paths {:item-0 [:item-0]}
                                        :generated-list {:operands [:item-0] :append-only? true :infer-return? true}}}
        graph {:scopes {[] {:signature-source native :bindings {vals-address (reference writer builder [:list :bool])}}
                        [writer] {:fn-id builder :bindings {operand (reference item target :bool)}}
                        [writer item] {:fn-id target :signature {:return :bool}}}}
        expressions {key {:op :literal :value [:flag]}
                     vals-address {:op :invoke :binding-id writer :target-id builder :scope list-scope}
                     operand {:op :invoke :binding-id item :target-id target :scope [owner [writer item]] :type :bool}}
        proof #(#'hof/boolean-field? %1 %2 scopes root :flag)]
    (is (proof graph expressions))
    (is (not (proof graph (assoc-in expressions [key :value] [:other]))))
    (is (not (proof graph (assoc-in expressions [key :value] [:flag :flag]))))
    (is (not (proof graph (assoc-in expressions [operand :type] :any))))
    (is (not (proof (assoc-in graph [:scopes [writer item] :signature :return] :any) expressions)))))


(deftest projected-unary-call-needs-one-closure-satisfying-both-contracts
  (let [id (ids/fn-id "core.system" :call)
        paths (into {} (map #(vector % [(ids/slot-id id %)])) [:func :arg])
        owner (random-uuid)
        scope [owner []]
        address [scope (:func paths)]
        field [(random-uuid)]
        source [scope field]
        declared [:fn {:request :text} :any :any :unknown]
        inferred [:fn {:arg :any} :int :any :unknown]
        actual [:fn {:request :any} :int #{} :unknown]
        signature {:base-fn-id id :argument-paths paths
                   :root-entry {:fn-id id :namespace "core.system" :name :call :effects #{}
                                :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b}}
        projection {:expected-type declared :expression {:kind :projection :scope scope :path field}
                    :reference {:mode :projection :source source :actual-type declared}}
        closure {:expected-type declared :expression {:kind :ref :fn-id (random-uuid)}
                 :reference {:mode :graph-callable :capture-resolved? true :callable-type actual}}
        graph {:scopes {[] {:signature-source signature :bindings {address projection source closure}}}
               :closures {source {:callable-type actual}}}
        resolve-call #(hof/projected-call % address declared inferred)
        ref-path [:scopes [] :bindings address :reference]]
    (is (= source (resolve-call graph)))
    (is (= source (hof/projected-call graph address inferred declared)))
    (is (nil? (hof/projected-call graph address declared (assoc inferred 2 :text))))
    (is (nil? (hof/projected-call graph address declared (assoc inferred 1 {:a :text :b :text}))))
    (is (nil? (resolve-call (assoc-in graph (conj ref-path :presence-source) source))))
    (is (nil? (resolve-call (assoc-in graph (conj ref-path :source) address))))
    (is (nil? (resolve-call (assoc-in graph [:scopes [] :bindings source :reference :capture-resolved?] false))))
    (is (nil? (resolve-call (assoc-in graph [:closures source :callable-type] declared))))
    (is (nil? (resolve-call (assoc-in graph [:scopes [] :signature-source :root-entry :effects] #{:io}))))))


(deftest direct-unary-call-keeps-the-checked-argument
  (let [id (ids/fn-id "core.system" :call)
        paths (into {} (map #(vector % [(ids/slot-id id %)])) [:func :arg])
        scope [(random-uuid) []]
        address [scope (:func paths)]
        argument [scope (:arg paths)]
        signature {:base-fn-id id :argument-paths paths
                   :root-entry {:fn-id id :namespace "core.system" :name :call :effects #{}
                                :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b}}
        actual [:fn {:item :any} :numeric #{} :unknown]
        narrow [:fn {:arg :int} :numeric :any :unknown]
        broad (assoc-in narrow [1 :arg] :any)
        bound {:expected-type narrow :expression {:kind :ref}
               :reference {:mode :graph-callable :callable-type actual :capture-resolved? true}}
        graph {:closures {address {:callable-type actual}}
               :scopes {[] {:signature-source signature
                            :bindings {address bound argument {:expected-type :int :reference {:actual-type :int}}}}}}
        accepts? #(@#'obligations/direct-call-check? % address narrow broad)]
    (is (accepts? graph))
    (is (not (accepts? (assoc-in graph [:scopes [] :bindings argument :reference :actual-type] :text))))
    (is (not (accepts? (assoc-in graph [:scopes [] :bindings address :reference :capture-resolved?] false))))
    (is (not (accepts? (assoc-in graph [:closures address :callable-type] narrow))))
    (is (not (accepts? (assoc-in graph [:scopes [] :signature-source :root-entry :effects] #{:io}))))))


(deftest host-invoke-checks-the-complete-literal-record
  (let [id (ids/fn-id "core.system" :invoke)
        paths (into {} (map #(vector % [(ids/slot-id id %)])) [:func :arg])
        scope [(random-uuid) []]
        address [scope (:func paths)]
        argument [scope (:arg paths)]
        signature {:base-fn-id id :argument-paths paths
                   :root-entry {:fn-id id :namespace "core.system" :name :invoke :effects #{}
                                :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b}}
        request {:uri :text :body :text}
        narrow [:fn {:arg request} :int :any :unknown]
        broad (assoc-in narrow [1 :arg :body] :any)
        bound {:expected-type narrow :reference {:mode :callable-producer :actual-type broad}}
        bindings {address bound argument {:expected-type request :reference {:mode :literal :actual-type request}}}
        graph {:scopes {[] {:signature-source signature :bindings bindings}}}
        accepts? #(@#'obligations/literal-invocation? % address narrow broad)
        change #(assoc-in graph [:scopes [] :bindings %1 :reference %2] %3)]
    (is (accepts? graph))
    (is (not (accepts? (change argument :actual-type {:uri :text}))))
    (is (not (accepts? (change argument :mode :projection))))
    (is (not (accepts? (change address :actual-type (assoc broad 2 :text)))))
    (is (not (accepts? (change address :mode :graph-callable))))
    (is (not (accepts? (assoc-in graph [:scopes [] :signature-source :root-entry :effects] #{:io}))))))


(deftest projected-readers-require-their-native-contract-and-a-checked-item-source
  (let [id (ids/fn-id "core.hof" :map)
        paths (into {} (map #(vector % [(ids/slot-id id %)])) [:func :coll])
        scope [(random-uuid) []]
        address [scope (:func paths)]
        coll [scope (:coll paths)]
        field [(random-uuid)]
        source [scope field]
        native {:base-fn-id id :argument-paths paths
                :root-entry {:fn-id id :namespace "core.hof" :name :map :effects #{}
                             :args '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]}
                             :return '[:list b]}}
        node {:signature-source native
              :bindings {coll {:reference {:mode :projection :source source}
                               :expression {:kind :projection :scope scope :path field}}}}
        expressions {coll {:op :read :source source :type '[:union :null [:list item]]}
                     source {:op :supplied :type [:list :text]}}
        expected '[:fn {:item item} :any :any :unknown]
        domain #(@#'ir/projected-host-domain {:scopes {[] %1}} %2 {source [:list :text]} address %3)]
    (is (= [:fn {:item :text} :any :any :unknown] (domain node expressions expected)))
    (let [items '[:union :null [:list item]]
          model {:fn-id (first scope) :substitution {}
                 :scopes {[] (assoc node :signature {:return '[:list result]})}}
          plan (assoc-in expressions [source :type] items)
          contract (assoc expected 2 'result)
          check #(@#'ir/projected-host-domain %1 %2 {source items} address %3)]
      (is (= [:fn {:item :any} :any :any :unknown] (check model plan contract)))
      (is (nil? (check (assoc model :fn-id (random-uuid)) plan contract)))
      (is (nil? (check (assoc model :substitution {'result :int}) plan contract)))
      (is (nil? (check (assoc-in model [:scopes [] :signature :return] [:list :int]) plan contract)))
      (is (nil? (check (assoc-in model [:scopes [] :signature :return] '[:list item]) plan (assoc contract 2 'item))))
      (is (nil? (check model (assoc-in plan [source :type] [:list :int]) contract))))
    (is (nil? (domain node (assoc-in expressions [source :type] [:list :int]) expected)))
    (is (nil? (domain node (assoc-in expressions [source :op] :invoke) expected)))
    (is (nil? (domain node expressions (assoc expected 2 'item))))
    (is (nil? (domain node expressions (assoc expected 3 #{}))))
    (is (nil? (domain (assoc-in node [:signature-source :root-entry :effects] #{:io}) expressions expected)))))


(deftest projected-nullary-calls-require-their-own-host-abi
  (doseq [[operation effects] [[:call-noargs-traced #{:db}] [:call-noargs #{}]]
          :let [id (ids/fn-id "core.system" operation)
                path [(ids/slot-id id :func)]
                native {:base-fn-id id :argument-paths {:func path}
                        :root-entry {:fn-id id :namespace "core.system" :name operation :effects effects
                                     :args '{:func [:fn {} a :any :unknown]} :return 'a}}
                address [[(random-uuid) []] path]
                domain #(@#'ir/projected-host-domain {:scopes {[] {:signature-source %1}}} {} {} address %2)
                expected '[:fn {} a :any :unknown]]]
    (is (= [:fn {} :any :any :unknown] (domain native expected)))
    (is (nil? (domain (assoc-in native [:root-entry :effects] (if (seq effects) #{} #{:db})) expected)))
    (is (nil? (domain native (assoc expected 1 {:request :text}))))
    (is (nil? (domain native (assoc expected 3 #{}))))
    (is (nil? (domain (assoc-in native [:root-entry :return] :any) expected)))))
