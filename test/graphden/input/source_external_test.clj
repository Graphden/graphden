(ns graphden.input.source-external-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-external :as external]
    [graphden.packages.records.ids :as ids]))


(deftest ignored-handler-argument-keeps-the-complete-independent-input-surface
  (let [target (random-uuid)
        owner (random-uuid)
        ref (random-uuid)
        edge (random-uuid)
        id (random-uuid)
        public-path [:route :handler]
        path [:body :tail]
        source-address [[target [edge]] [id]]
        destination [[owner [ref edge]] [id]]
        route {:name :tail :kind :input-field :origin-field-id id :whole-bindable? true
               :required true :required-now? true :type 'a :completion-type 'a :address source-address}
        nested (assoc route :type 'b :completion-type 'b :address destination)
        original {:fn-id target :public-input {:routes {path route}}}
        installed-path (into public-path path)
        after {:public-input {:routes {installed-path nested}}}
        capture {:target destination :value-path [:tail]}
        prove (fn [source installed captures]
                (external/same-inputs? source installed [owner [ref]] public-path captures {'a 'b}))]
    (is (prove original after [capture]))
    (doseq [changed [(assoc nested :required-now? false)
                     (assoc nested :whole-bindable? false)
                     (assoc nested :origin-field-id (random-uuid))
                     (assoc nested :type 'a)
                     (assoc nested :completion-type 'a)
                     (assoc nested :address [[owner [edge]] [id]])]]
      (is (not (prove original (assoc-in after [:public-input :routes installed-path] changed) [capture]))))
    (is (not (prove original (assoc-in after [:public-input :routes (conj public-path :other)] nested) [capture])))
    (is (not (prove original after [capture capture])))
    (is (not (prove original after [(assoc capture :value-path [])])))
    (is (not (prove (assoc original :fn-id (random-uuid)) after [capture])))))


(deftest positional-record-readers-keep-independent-captures
  (let [[owner target ref slot producer record-id leaf-id capture-id] (repeatedly 8 random-uuid)
        callback-scope [owner [ref]]
        address [[owner []] [slot]]
        row {:id ref :ref-fn-id target}
        public-path [:handler]
        record-type {:query :text}
        route (fn [name field-id type scope fields]
                {:name name :origin-field-id field-id :type type :completion-type type
                 :kind :input-field :whole-bindable? true :address [scope fields]})
        original {:fn-id target
                  :public-input {:routes {[:body :request] (route :request record-id record-type [target [producer]] [record-id])
                                          [:body :request :query] (route :query leaf-id :text [target [producer]] [record-id leaf-id])
                                          [:body :context] (route :context capture-id :jsonb [target []] [capture-id])}}}
        leaf [[owner [ref producer]] [record-id leaf-id]]
        capture [callback-scope [capture-id]]
        after {:public-input {:routes {[:handler :body :context] (route :context capture-id :jsonb callback-scope [capture-id])}}
               :closures {address {:parameters [:request] :call-sites [{:parameter :request :target leaf :value-path [:query]}]
                                   :external-captures [{:target capture :value-path [:context]}]}}}
        witness {:parameters [:request] :positional {record-id :request} :captured {}}
        prove (fn [checked facts]
                (external/record-parameter-with-captures
                  {:source-callback-readers (fn [& args] (when (= [slot target ref :environment] (vec args)) facts))}
                  original checked callback-scope public-path address row identity))]
    (is (= {:request record-type} (prove after witness)))
    (is (nil? (prove after (assoc witness :positional {(random-uuid) :request}))))
    (is (nil? (prove after (assoc witness :captured {capture-id :context}))))
    (is (nil? (prove (update-in after [:closures address :call-sites] into (get-in after [:closures address :call-sites])) witness)))
    (is (nil? (prove (assoc-in after [:public-input :routes [:handler :body :context] :type] :any) witness)))))


(deftest a-scoped-binding-may-consume-only-its-own-external-capture
  (let [[owner edge-id field target parameter capture sibling] (repeatedly 7 random-uuid)
        from [[owner []] [field]]
        to [owner [edge-id]]
        supplied [to [capture]]
        other [to [sibling]]
        positional [to [parameter]]
        contract [:fn {:item :any} :bool #{} :unknown]
        edge {:from from :to to :target-fn-id target :binding-id edge-id :mode :graph-callable}
        closure {:parameters [:item] :call-sites [{:target positional :parameter :item :value-path []}] :captures []
                 :external-captures [{:target supplied :value-path [:constraint]} {:target other :value-path [:tail]}]
                 :callable-type contract}
        snapshot {:fns {target {:lambda-params ["item"]}}}
        bound {:expected-type contract :reference {:mode :graph-callable :callable-type contract :capture-resolved? true}}
        before {:scopes {(second to) {:fn-id target}} :closures {from closure} :public-input {:bindings {from bound}}}
        after (update-in before [:closures from :external-captures] subvec 1)
        certs [{:address supplied :row {:expression-kind "value"} :edges [(assoc edge :captured-input supplied)]}]]
    (is (external/captured-input? before snapshot edge supplied))
    (is (not (external/captured-input? before snapshot edge positional)))
    (is (not (external/captured-input? before {} edge supplied)))
    (let [with-callable (fn [type]
                          (-> before
                              (assoc-in [:closures from :callable-type] type)
                              (assoc-in [:public-input :bindings from :reference :callable-type] type)))
          checked (assoc contract 4 #{:jvm-server})]
      (is (external/captured-input? (with-callable checked) snapshot edge supplied))
      (doseq [changed [(assoc checked 1 {:item :text}) (assoc checked 2 :int)
                       (assoc checked 3 #{:db}) (assoc checked 4 #{:browser-main})]]
        (is (not (external/captured-input? (with-callable changed) snapshot edge supplied))))
      (is (not (external/captured-input?
                 (assoc-in (with-callable checked) [:public-input :bindings from :expected-type 4] #{:browser-main})
                 snapshot edge supplied))))
    (is (external/preserves-capture-inputs? before after certs (constantly false)))
    (is (not (external/preserves-capture-inputs? before after [(assoc (first certs) :address positional)] (constantly true))))
    (let [reference (assoc-in (first certs) [:row :ref-fn-id] (random-uuid))
          additional {:target [to [(random-uuid)]] :value-path [:constraint :spec]}
          installed (update-in after [:closures from :external-captures] conj additional)
          verified (fn [c path captures] (= [reference [:constraint] [additional]] [c path (vec captures)]))]
      (is (external/preserves-capture-inputs? before installed [reference] verified))
      (is (not (external/preserves-capture-inputs? before installed [reference] (constantly false)))))
    (doseq [changed [(assoc-in after [:closures from :call-sites] [])
                     (assoc-in after [:closures from :external-captures] [])
                     (assoc-in after [:closures from :captures] [{:from supplied :source other}])
                     (assoc-in after [:public-input :bindings from :reference :capture-resolved?] false)]]
      (is (not (external/preserves-capture-inputs? before changed certs (constantly false)))))))


(deftest explicit-nullary-handler-keeps-the-same-open-argument-and-result
  (let [[owner id field capture target] (repeatedly 5 random-uuid)
        from [[owner []] [field]]
        to [owner [id]]
        address [to [capture]]
        edge {:from from :to to :mode :graph-callable :target-fn-id target}
        actual [:fn {:arg 'b} :text #{} #{:jvm-server}]
        expected [:fn {:arg 'b} :text :any :unknown]
        bound {:expected-type expected :reference {:mode :graph-callable :callable-type actual :capture-resolved? true}}
        reader {:target address :value-path [:fragment]}
        closure {:parameters [] :captures [] :call-sites [] :external-captures [reader] :callable-type actual}
        graph {:scopes {(second to) {:fn-id target}} :closures {from closure} :public-input {:bindings {from bound}}}
        prove (fn [g params] (external/captured-input? g {:fns {target {:lambda-params params}}} edge address))]
    (is (prove graph []))
    (is (not (prove graph ["arg"])))
    (doseq [drift [(assoc-in graph [:public-input :bindings from :expected-type 1 :arg] 'other)
                   (assoc-in graph [:public-input :bindings from :expected-type 2] :keyword)
                   (assoc-in graph [:public-input :bindings from :expected-type 4] #{:browser-main})
                   (assoc-in graph [:closures from :external-captures] [reader reader])]]
      (is (not (prove drift []))))))


(deftest repeated-callback-readers-keep-the-original-positional-and-captured-slots
  (let [[owner ref field callback parameter captured unrelated first-use second-use] (repeatedly 9 random-uuid)
        from [[owner []] [field]]
        to [owner [ref]]
        reader-scopes [[ref first-use] [ref second-use]]
        positional (mapv #(hash-map :target [[owner %] [parameter]] :parameter :item :value-path []) reader-scopes)
        captures (mapv #(hash-map :target [[owner %] [captured]] :value-path [:nested :index]) reader-scopes)
        target (:target (first captures))
        contract [:fn {:item 'a} :bool #{} :unknown]
        closure {:parameters [:item] :call-sites positional :captures [] :external-captures captures :callable-type contract}
        reader {:configured-contract {:fields [{:id captured :name :index} {:id unrelated :name :index}]}}
        graph {:closures {from closure}
               :scopes (assoc (zipmap reader-scopes (repeat reader)) (second to) {:fn-id callback})
               :public-input {:bindings {from {:expected-type (assoc contract 3 :any)
                                               :reference {:mode :graph-callable :capture-resolved? true :callable-type contract}}}}}
        edge {:from from :to to :mode :graph-callable :target-fn-id callback :binding-id ref}
        witness (fn [& args]
                  (when (= [field callback ref] (vec args))
                    {:parameters [:item] :positional {parameter :item} :captured {captured :index}}))
        prove (fn [graph] (external/captured-input? graph {:source-callback-readers witness} edge target))]
    (is (prove graph))
    (is (not (prove (assoc-in graph [:closures from :call-sites 0 :parameter] :other))))
    (is (not (prove (assoc-in graph [:closures from :external-captures 1 :target 1] [unrelated]))))
    (is (not (prove (assoc-in graph [:closures from :external-captures 1] (first captures)))))))


(deftest map-capture-accepts-a-renamed-positional-parameter-with-an-original-reader
  (let [[owner use-id target parameter captured] (repeatedly 5 random-uuid)
        mapper (ids/fn-id "core.hof" :map)
        func (ids/slot-id mapper :func)
        from [[owner []] [func]]
        to [owner [use-id]]
        address [to [captured]]
        callable [:fn {:candidate [:union :jsonb :uuid]} :jsonb #{} :unknown]
        expected [:fn {:item :jsonb} :jsonb :any :unknown]
        edge {:from from :to to :mode :graph-callable :target-fn-id target :binding-id use-id}
        closure {:parameters [:candidate] :captures [] :callable-type callable
                 :call-sites [{:target [to [parameter]] :parameter :candidate :value-path []}]
                 :external-captures [{:target address :value-path [:axis]}]}
        bound {:expected-type expected :reference {:mode :graph-callable :capture-resolved? true :callable-type callable}}
        abi {:base-fn-id mapper :argument-paths {:func [func] :coll [(ids/slot-id mapper :coll)]}
             :root-entry {:fn-id mapper :args '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} :return '[:list b]}}
        graph {:scopes {[] {:signature-source abi}
                        [use-id] {:fn-id target :configured-contract {:fields [{:id captured :name :axis}]}}}
               :closures {from closure} :public-input {:bindings {from bound}}}
        original (fn [& args]
                   (when (= [func target use-id] (vec args))
                     {:parameters [:candidate] :positional {parameter :candidate} :captured {captured :axis}}))
        snapshot {:fns {target {:lambda-params ["candidate"]}} :source-callback-readers original}
        verify #(external/captured-input? %1 %2 edge address)]
    (is (verify graph snapshot))
    (is (not (verify graph (dissoc snapshot :source-callback-readers))))
    (is (not (verify (assoc-in graph [:scopes [] :signature-source :base-fn-id] (random-uuid)) snapshot)))
    (is (not (verify (assoc-in graph [:public-input :bindings from :expected-type 2] :bool) snapshot)))))


(deftest nullary-record-forwarding-consumes-every-physical-field-at-its-original-name
  (let [[owner use-id callback slot physical left right] (repeatedly 7 random-uuid)
        scope [owner [use-id]]
        from [[owner []] [slot]]
        address [scope [physical]]
        edge {:from from :to scope :mode :graph-callable :binding-id use-id :target-fn-id callback}
        fields [{:id left :name :left} {:id right :name :right}]
        cells (mapv (fn [{:keys [id name]}] {:target [scope [physical id]] :value-path [name]}) fields)
        contract [:fn {} :keyword #{:db} #{:jvm-server}]
        graph {:public-input {:bindings {from {:expected-type contract :reference {:mode :graph-callable
                                                                                   :capture-resolved? true :callable-type contract}}}}
               :closures {from {:parameters [] :call-sites [] :captures [] :external-captures cells :callable-type contract}}
               :scopes {(second scope) {:fn-id callback :configured-contract {:fields [{:id physical :name :request :fields fields}]}}}}
        original (fn [field]
                   (fn [arg target id]
                     (when (= [slot callback use-id] [arg target id])
                       {:parameters [] :positional {} :captured {field :request}})))
        prove #(external/direct-record-captures %1 {:source-callback-readers (original %2)} edge address)]
    (is (= (mapv :target cells) (prove graph physical)))
    (is (nil? (prove graph (random-uuid))))
    (doseq [changed [[(first cells)] [(first cells) (first cells)]
                     (assoc-in cells [0 :target 1 1] (random-uuid))
                     (assoc-in cells [0 :value-path] [:right])]]
      (is (nil? (prove (assoc-in graph [:closures from :external-captures] changed) physical))))))


(deftest native-map-record-readers-retain-every-field-at-its-position
  (let [owner (random-uuid) callback (random-uuid) use-id (random-uuid) scope [owner []] child [owner [use-id]]
        native (ids/fn-id "core.hof" :map)
        args (into {} (map (fn [name] [name [(ids/slot-id native name)]])) [:func :coll])
        from [scope (:func args)] id (random-uuid) label (random-uuid) external (random-uuid)
        row {:id id :name :row :type {:label :text} :fields [{:id label :name :label :type :text}]}
        site {:target [child [id label]] :value-path [:label] :parameter :row}
        capture [child [external]] target-type [:fn {:row {:label :text}} :text #{} :unknown]
        edge {:from from :to child :binding-id use-id :target-fn-id callback :mode :graph-callable}
        snapshot {:source-callback-readers (fn [slot target binding]
                                             (when (= [(first (:func args)) callback use-id] [slot target binding])
                                               {:parameters [:row] :positional {id :row} :captured {external :paths}}))}
        graph {:fn-id owner
               :scopes {[] {:fn-id owner
                            :signature-source {:base-fn-id native :root-entry {:fn-id native :name :map :namespace "core.hof"
                                                                               :args '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]}
                                                                               :return '[:list b] :effects #{}}
                                               :argument-paths args}}
                        [use-id] {:fn-id callback :configured-contract {:fields [row {:id external :name :paths :type :text}]}}}
               :public-input {:bindings {from {:origin-fn-id owner :expected-type [:fn {:item {:label :text}} :text :any :unknown]
                                               :reference {:mode :graph-callable :capture-resolved? true :callable-type target-type}}}}
               :closures {from {:parameters [:row] :call-sites [site] :captures [] :callable-type target-type
                                :external-captures [{:target capture :value-path [:paths]}]}}}
        prove #(external/captured-input? % snapshot edge capture)]
    (is (prove graph))
    (doseq [changed [(assoc-in graph [:closures from :call-sites] [site site])
                     (assoc-in graph [:closures from :call-sites 0 :value-path] [:other])
                     (assoc-in graph [:scopes [use-id] :configured-contract :fields 0 :type] {:label :text :missing :bool})
                     (assoc-in graph [:scopes [use-id] :configured-contract :fields 0 :fields 0 :id] (random-uuid))]]
      (is (not (prove changed))))))


(deftest original-captured-reader-groups-must-be-complete
  (let [[owner target use-id slot parameter left right alias-slot] (repeatedly 8 random-uuid)
        from [[owner []] [slot]] to [owner [use-id]]
        captured [to [left]] other [to [right]] aliased [to [alias-slot]]
        callable [:fn {:item :text} :text #{} :unknown]
        closure {:parameters [:item] :captures [] :callable-type callable
                 :call-sites [{:target [to [parameter]] :parameter :item :value-path []}]
                 :external-captures [{:target captured :value-path [:group :shared]}
                                     {:target other :value-path [:deep :shared]}]}
        bound {:expected-type (assoc callable 3 :any)
               :reference {:mode :graph-callable :capture-resolved? true :callable-type callable}}
        graph {:scopes {(second to) {:fn-id target :configured-contract
                                     {:fields [{:id left :name :shared} {:id right :name :shared} {:id alias-slot :name :shared}]}}}
               :public-input {:bindings {from bound}} :closures {from closure}}
        witness {:parameters [:item] :positional {parameter :item} :captured {left :shared right :shared}}
        edge {:from from :to to :mode :graph-callable :binding-id use-id :target-fn-id target}
        prove (fn [g w address]
                (external/captured-input? g {:source-callback-readers (constantly w)} edge address))]
    (let [snapshot {:fns {target {:lambda-params ["item"]}} :source-callback-readers (constantly witness)}
          checked #(external/captured-input? % snapshot edge captured)]
      (is (checked graph))
      (let [impure (assoc callable 3 #{:db})]
        (is (not (checked (-> graph
                              (assoc-in [:public-input :bindings from :expected-type 3] #{})
                              (assoc-in [:public-input :bindings from :reference :callable-type] impure)
                              (assoc-in [:closures from :callable-type] impure))))))
      (is (not (checked (assoc-in graph [:public-input :bindings from :expected-type 4] #{:browser-main}))))
      (is (not (checked (assoc-in graph [:public-input :bindings from :expected-type 2] :bool)))))
    (is (prove graph witness captured))
    (is (prove graph witness other))
    (is (not (prove (update-in graph [:closures from :external-captures] subvec 0 1) witness captured)))
    (is (not (prove graph (assoc witness :captured {left :shared}) captured)))
    (is (not (prove graph (assoc witness :positional {(random-uuid) :item}) captured)))
    (let [changed (assoc-in graph [:closures from :external-captures 0 :target] aliased)]
      (is (not (prove changed witness aliased)))
      (is (prove changed (assoc witness :captured-aliases {alias-slot left}) aliased))
      (is (not (prove changed (assoc witness :captured-aliases {alias-slot right}) aliased))))))


(deftest filter-label-alignment-requires-the-complete-original-call-site
  (let [[owner target use-id parameter ambient] (repeatedly 5 random-uuid)
        native (ids/fn-id "core.hof" :filter)
        fields (into {} (for [name [:pred :coll]] [name [(ids/slot-id native name)]]))
        from [[owner []] (:pred fields)] to [owner [use-id]] capture [to [ambient]]
        actual [:fn {:choice :int} :bool #{} :unknown]
        expected [:fn {:item :int} :bool #{} :unknown]
        closure {:parameters [:choice] :captures [] :callable-type actual
                 :call-sites [{:target [to [parameter]] :parameter :choice :value-path []}]
                 :external-captures [{:target capture :value-path [:ambient]}]}
        source {:base-fn-id native :argument-paths fields
                :root-entry {:fn-id native :namespace "core.hof" :name :filter :effects #{}
                             :args '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]} :return '[:list a]}}
        graph {:scopes {[] {:signature-source source}
                        [use-id] {:fn-id target :configured-contract {:fields [{:id ambient :name :ambient}]}}}
               :public-input {:bindings {from {:expected-type expected
                                               :reference {:mode :graph-callable :capture-resolved? true :callable-type actual}}}}
               :closures {from closure}}
        witness {:parameters [:choice] :positional {parameter :choice} :captured {ambient :ambient}}
        edge {:from from :to to :mode :graph-callable :binding-id use-id :target-fn-id target}
        prove (fn [g w]
                (external/captured-input? g {:fns {target {:lambda-params ["choice"]}}
                                             :source-callback-readers (constantly w)} edge capture))]
    (is (prove graph witness))
    (doseq [changed [(assoc witness :positional {}) (assoc witness :positional {(random-uuid) :choice})
                     (dissoc witness :captured)]]
      (is (not (prove graph changed))))
    (doseq [changed [(assoc-in graph [:scopes [] :signature-source :argument-paths :pred] [(random-uuid)])
                     (assoc-in graph [:public-input :bindings from :expected-type 2] :int)
                     (assoc-in graph [:public-input :bindings from :expected-type 4] #{:browser-main})
                     (assoc-in graph [:public-input :bindings from :expected-type 1 :other] :int)
                     (-> graph (assoc-in [:closures from :callable-type 3] #{:db})
                         (assoc-in [:public-input :bindings from :reference :callable-type 3] #{:db}))]]
      (is (not (prove changed witness))))))


(deftest scalar-capture-witnesses-agree-on-aliases-and-the-installed-writer
  (let [[owner target use-id slot parameter supplied reader alias-id projection writer] (repeatedly 10 random-uuid)
        call [[owner []] [slot]]
        row {:id use-id :ref-fn-id target}
        local [target []]
        nested [owner [use-id]]
        at (fn [scope field] [scope [field]])
        route (fn [scope id name type]
                {:address (at scope id) :origin-field-id id :name name :type type :completion-type type
                 :kind :input-field :whole-bindable? true :required false})
        witness {:parameters [:request] :positional {parameter :request}
                 :captured {reader :header-name} :captured-aliases {alias-id reader}}
        stored {projection {:id projection :fn-id target :expression-kind "projection"
                            :scope-path [] :target-path [reader] :projection-path [alias-id] :projection-scope-path []}
                writer {:id writer :fn-id target :expression-kind "value" :value "host" :value-present true
                        :scope-path [] :target-path [alias-id]}}
        bindings (fn [scope]
                   {(at scope reader) {:binding-id projection :origin-fn-id target
                                       :expression {:kind :projection :scope scope :path [alias-id]}
                                       :reference {:mode :projection :source (at scope alias-id)}}
                    (at scope alias-id) {:binding-id writer :origin-fn-id target
                                         :expression {:kind :value :value "host"} :reference {:mode :literal}}})
        public [:handler]
        original {:fn-id target :scopes {[] {:bindings (bindings local) :declaration-order [target]}}
                  :public-input {:routes {[:request] (route local parameter :request :any)
                                          [:suffix] (route local supplied :suffix :text)}}}
        after {:fn-id owner :scopes {[use-id] {:bindings (bindings nested)}}
               :closures {call {:parameters [:request] :callable-type [:fn {:request :any} :bool #{} :unknown]
                                :call-sites [{:parameter :request :target (at nested parameter) :value-path []}]
                                :external-captures [{:target (at nested supplied) :value-path []}]}}
               :public-input {:routes {(conj public :suffix) (route nested supplied :suffix :text)}
                              :scope-contracts {nested {:fields [{:id reader :name :header-name}]}}}}
        prove (fn [w graph]
                (external/scalar-parameter-with-captures
                  {:bindings stored :source-callback-readers (constantly witness)
                   :source-env-callback-readers (constantly (assoc w :writes-captured-slot? (constantly false)))}
                  original graph nested public call row identity))]
    (is (= {:request :any} (prove witness after)))
    (is (nil? (prove (dissoc witness :captured-aliases) after)))
    (is (nil? (prove (assoc-in witness [:captured-aliases alias-id] supplied) after)))
    (is (nil? (prove witness (assoc-in after [:scopes [use-id] :bindings (at nested alias-id) :expression :value] "other"))))
    (is (nil? (prove witness (assoc-in after [:closures call :external-captures] []))))))
