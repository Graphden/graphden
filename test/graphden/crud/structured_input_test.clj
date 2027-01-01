(ns ^:serial graphden.crud.structured-input-test
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is testing]]
    [graphden.crud.entities.list :as entities]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-input-change :as change]
    [graphden.crud.structured-input-metadata :as metadata]
    [graphden.crud.structured-run :as run]
    [graphden.crud.types-api :as types-api]
    [graphden.executor.browser-source :as source]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.read-view :as read-view]
    [graphden.input.storage :as inputs]
    [graphden.packages.records.ids :as ids]))


(deftest occupied-projection-concealment-test
  (let [root (random-uuid) record-id (random-uuid) leaf-id (random-uuid) binding-id (random-uuid)
        target [record-id leaf-id]
        address [[root []] target]
        leaf {:id leaf-id :name :name :type :text}
        record {:id record-id :name :profile :type {:name :text} :fields [leaf]}
        contract {:type {:profile {:name :text}} :fields [record]}
        scope {:configured-contract contract :declared-contract contract
               :bindings {address {:origin-fn-id root :binding-id binding-id :expected-type :text}}
               :proofs {address {:status :checked}}}
        graph {:fn-id root :scopes {[] scope} :hidden-input-addresses #{}}
        row {:id binding-id :fn-id root :target-path target :scope-path []
             :expression-kind "value" :value-present true :value "opaque literal"}
        ctx (-> (context/build-context {:bindings {binding-id row}})
                (assoc-in [:markers :hidden-fixture] {:hide-result? true}))
        project (fn [candidate view]
                  (context/call-with-types candidate #(#'structured/visible-occupied-fields candidate view)))]
    (is (= [{:path [:profile :name] :type :text :binding-id binding-id}] (project ctx graph)))
    (testing "secret leaf and ancestor markers, including refined and declared containers"
      (is (empty? (project ctx (-> graph
                                   (assoc-in [:scopes [] :configured-contract :fields 0 :fields 0 :type] [:secret :text])
                                   (assoc-in [:scopes [] :bindings address :expected-type] [:secret :text])))))
      (doseq [[path type] [[[:configured-contract :fields 0 :type] [:secret {:name :text}]]
                           [[:declared-contract :fields 0 :type] [:hidden-fixture {:name :text}]]
                           [[:configured-contract :type] [:refine [:hidden-fixture {:profile {:name :text}}] [:eq nil]]]
                           [[:declared-contract :fields 0 :fields 0 :type] [:hidden-fixture :text]]]]
        (is (empty? (project ctx (assoc-in graph (into [:scopes []] path) type))))))
    (testing "hidden root, ancestor and leaf addresses"
      (doseq [path [[] [record-id] target]]
        (is (empty? (project ctx (assoc graph :hidden-input-addresses #{[[root []] path]}))))))
    (testing "only a checked literal owned by the selected function is projected"
      (is (empty? (project ctx (assoc-in graph [:scopes [] :proofs address :status] :deferred))))
      (is (empty? (project ctx (assoc-in graph [:scopes [] :bindings address :origin-fn-id] (random-uuid)))))
      (is (empty? (project (assoc-in ctx [:bindings binding-id :resolver-fn-id] (random-uuid)) graph))))))


(deftest deferred-nullable-binding-visibility
  (let [owner (random-uuid) slot (random-uuid) id (random-uuid)
        address [[owner []] [slot]]
        domain [:union :null 'a]
        contract {:type {:item domain} :fields [{:id slot :name :item :type domain}]}
        scope {:configured-contract contract :declared-contract contract
               :bindings {address {:origin-fn-id owner :binding-id id :expected-type domain}}
               :proofs {address {:status :deferred :reason :runtime-type-obligation}}}
        project (fn [value extra]
                  (let [row {:id id :fn-id owner :target-path [slot] :scope-path []
                             :expression-kind "value" :value-present true :value value}
                        ctx (context/build-context {:bindings {id row}})
                        obligation {:id [address :value-type :field-read] :expected-type domain
                                    :additional-types extra}
                        graph {:fn-id owner :compiled-input? true
                               :scopes {[] (assoc scope :obligations [obligation])}}]
                    (context/call-with-types ctx #(structured/visible-occupied-fields ctx graph))))]
    (is (= [{:path [:item] :type domain :binding-id id}] (project nil [])))
    (is (empty? (project nil [:text])))
    (is (empty? (project "unknown" [])))))


(deftest named-bind-cannot-author-a-field-default
  (let [target {:fn-id (random-uuid) :path ["profile" "label"]}]
    (doseq [proposal [(assoc target :default "Ada") (assoc target :value nil :default "Ada")]]
      (is (= :input/invalid-command
             (try (bind/preview {} proposal) nil
                  (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))))


(deftest occupied-record-editor-draft-preserves-presence
  (let [record {:fields [{:name :profile :public-name "person"
                          :fields [{:name :name :public-name "label"}
                                   {:name :nickname :public-name "alias"}]}]}
        project #(#'structured/public-record-literal record %)]
    (is (= {:value {:person {:label "Ada" :extra nil}}}
           (project {:profile {:name "Ada" :extra nil}})))
    (is (= {:value {:person {:alias nil}}} (project {:profile {:nickname nil}})))
    (is (= {:value {:person nil}} (project {:profile nil})))
    (is (nil? (project {:profile {:nickname "configured" :alias "extra"}})))))


(deftest stored-mixed-literal-remains-editable-after-runtime-validated-binding
  (let [[root usage field-id binding-id] (repeatedly 4 random-uuid)
        target [field-id]
        scope-path [usage]
        address [[root scope-path] target]
        type [:list :any]
        field {:id field-id :name :fragment :type type}
        row {:id binding-id :fn-id root :scope-path scope-path :target-path target
             :expression-kind "value" :value-present true :value [:p "hello"]}
        ctx (context/build-context {:bindings {binding-id row}})
        scope {:bindings {address {:origin-fn-id root :binding-id binding-id :expected-type type}}
               :proofs {address {:status :deferred :reason :runtime-type-obligation}}
               :obligations [{:id [address :value-type :field-read] :expected-type type}]}
        graph {:fn-id root :compiled-input? true}
        project #(#'structured/occupied-field %1 %2 %3 address [:body :fragment] field field)]
    (is (= {:path [:body :fragment] :type type :binding-id binding-id} (project ctx graph scope)))
    (is (nil? (project ctx (dissoc graph :compiled-input?) scope)))
    (is (nil? (project ctx graph (update-in scope [:obligations 0] assoc :additional-types [[:list :text]]))))
    (is (nil? (project ctx graph (assoc scope :obligations []))))
    (is (nil? (project (assoc-in ctx [:bindings binding-id :value] "not a list") graph scope)))))


(deftest deferred-reference-needs-the-compiled-child-at-this-address
  (let [[root target id slot] (repeatedly 4 random-uuid)
        address [[root []] [slot]]
        field {:id slot :type :any :name :content}
        row {:id id :fn-id root :scope-path [] :target-path [slot]
             :expression-kind "ref" :value-present false :ref-fn-id target}
        ctx (context/build-context {:bindings {id row}})
        binding {:address address :origin-fn-id root :binding-id id :expected-type :any
                 :expression {:kind :ref :fn-id target} :reference {:mode :value :actual-type [:list :text]}}
        scope {:status :checked :bindings {address binding}
               :proofs {address {:status :deferred :reason :runtime-type-obligation}}
               :obligations [{:id [address :value-type :field-read] :expected-type :any}]}
        child {:status :checked :fn-id target :signature {:return [:list :text]}}
        graph {:fn-id root :compiled-input? true :scopes {[] scope [id] child}}
        project #(#'structured/occupied-field ctx % (get-in % [:scopes []]) address [:content] field field)]
    (is (= {:path [:content] :type :any :binding-id id} (project graph)))
    (doseq [candidate [(dissoc graph :compiled-input?)
                       (update graph :scopes dissoc [id])
                       (assoc-in graph [:scopes [id] :fn-id] (random-uuid))
                       (assoc-in graph [:scopes [id] :signature :return] :text)
                       (assoc-in graph [:scopes [] :bindings address :reference :mode] :graph-callable)
                       (assoc-in graph [:scopes [] :obligations] [])
                       (assoc-in graph [:scopes [] :obligations 0 :additional-types] [[:secret :text]])
                       (-> graph
                           (assoc-in [:scopes [id] :signature :return] [:secret :text])
                           (assoc-in [:scopes [] :bindings address :reference :actual-type] [:secret :text]))]]
      (is (nil? (project candidate))))))


(deftest deferred-callback-requires-a-resolved-closure-for-this-binding
  (let [[root target id slot] (repeatedly 4 random-uuid)
        address [[root []] [slot]]
        expected [:fn {:event :text} :any :any :unknown]
        callable [:fn {:event :text} :jsonb #{} #{:jvm-server}]
        field {:id slot :type expected :name :callback}
        row {:id id :fn-id root :scope-path [] :target-path [slot]
             :expression-kind "ref" :value-present false :ref-fn-id target}
        ctx (context/build-context {:bindings {id row}})
        binding {:address address :origin-fn-id root :binding-id id :expected-type expected
                 :expression {:kind :ref :fn-id target}
                 :reference {:mode :graph-callable :actual-type [:fn {} :jsonb #{} #{:jvm-server}]
                             :capture-resolved? true :callable-type callable}}
        scope {:status :checked :bindings {address binding}
               :proofs {address {:status :deferred :reason :runtime-type-obligation}}
               :obligations [{:id [address :value-type :field-read] :expected-type expected}]}
        graph {:fn-id root :compiled-input? true :closures {address {:callable-type callable}}
               :scopes {[] scope [id] {:status :checked :fn-id target :signature {:return :jsonb}}}}
        project #(#'structured/occupied-field ctx % (get-in % [:scopes []]) address [:callback] field field)
        reference [:scopes [] :bindings address :reference]
        hidden (assoc callable 2 [:secret :text])]
    (is (= {:path [:callback] :type expected :binding-id id} (project graph)))
    (doseq [candidate [(dissoc graph :closures)
                       (assoc-in graph [:scopes [id] :fn-id] (random-uuid))
                       (assoc-in graph (conj reference :capture-resolved?) false)
                       (assoc-in graph (conj reference :callable-type) expected)
                       (assoc-in graph [:scopes [id] :signature :return] :text)
                       (-> graph
                           (assoc-in (conj reference :callable-type) hidden)
                           (assoc-in [:closures address :callable-type] hidden))]]
      (is (nil? (project candidate))))))


(deftest compiled-runtime-checks-support-editor-inputs
  (let [field {:kind :input-field :name :request :type :any :whole-bindable? true}
        graph {:status :checked :coverage {:recursive-availability true}
               :obligations [{:kind :value-type :trigger :field-read}]
               :public-input {:root {:kind :input-record :type {:request :any} :fields [field]}
                              :routes {[:request] field}}}
        compiled (assoc graph :compiled-input? true)]
    (is (= :unavailable (:status (structured/project-analysis graph true))))
    (let [view (structured/project-analysis compiled true)]
      (is (= :available (:status view)))
      (is (= [:request] (get-in view [:fields 0 :bind-path]))))
    (is (= :unavailable (:status (structured/project-analysis (assoc compiled :status :rejected) true))))))


(deftest direct-input-view-test
  (let [[root target hidden slot secret port] (repeatedly 6 random-uuid)
        field (fn [id label type] {:id id :name label :type type})
        contract {:type {:handler :any :secret [:secret :text] :port :integer}
                  :fields [(field slot :handler :any) (field secret :secret [:secret :text]) (field port :port :integer)]}
        wire (fn [path id]
               {:id (random-uuid) :fn-id root :scope-path [] :target-path path
                :expression-kind "ref" :ref-fn-id id})
        bindings [(wire [slot] target) (wire [secret] hidden) (wire [port (random-uuid)] hidden)
                  (assoc (wire [slot] hidden) :scope-path [(random-uuid)])]
        project (fn [rows]
                  (let [ctx (context/build-context {:bindings (into {} (map (juxt :id identity)) rows)})]
                    (with-redefs [descriptor/resolve-contract (constantly contract)]
                      (context/call-with-types ctx #(#'structured/direct-fields ctx root)))))
        fields (project (conj (subvec bindings 0 2)
                              {:id (random-uuid) :fn-id root :scope-path [] :target-path [port]
                               :expression-kind "value" :value-present true :value 8080}))
        graph {:fns [{:id root :input-type-fn-id (random-uuid)} {:id target}] :bindings []}
        view #(entities/root-input-view {:storage :fixture} % root)]
    (is (= [{:label "handler" :target-path [slot] :kind "ref" :ref-fn-id target}] (project bindings)))
    (is (= {:label "port" :target-path [port] :kind "value"} (second fields)))
    (with-redefs [structured/direct-inputs (constantly fields)]
      (is (= [{:label "handler" :kind "ref"} {:label "port" :kind "value"}] (:labels (view graph))))
      (is (= [target] (mapv :ref-fn-id (:input-bindings (:graph (view graph))))))
      (is (= [{:label "port" :kind "value"}] (:labels (view (update graph :fns pop)))))
      (is (empty? (:bindings graph))))
    (with-redefs [entities/impl-visible? (constantly false)
                  structured/direct-inputs (fn [& _] (throw (AssertionError. "concealed source read")))]
      (is (= {:graph graph} (view graph))))))


(deftest shared-leaf-identity-keeps-each-visible-parent-path
  (let [[root leaf left right secret] (repeatedly 5 random-uuid)
        field (fn [id label type]
                {:id id :name label :type type :fields [{:id leaf :name :name :type :text}]})
        contract {:type {:sender {:name :text} :recipient {:name :text} :internal [:secret {:name :text}]}
                  :fields [(field left :sender {:name :text}) (field right :recipient {:name :text})
                           (field secret :internal [:secret {:name :text}])]}
        bindings (for [parent [left right secret]]
                   {:id (random-uuid) :fn-id root :scope-path [] :target-path [parent leaf]
                    :expression-kind "ref" :ref-fn-id (random-uuid)})
        ctx (context/build-context {:bindings (into {} (map (juxt :id identity)) bindings)})]
    (with-redefs [descriptor/resolve-contract (constantly contract)]
      (let [visible (context/call-with-types ctx #(#'structured/direct-fields ctx root))]
        (is (= [:text :text] (mapv :field-type visible)))
        (is (= ["sender.name" "recipient.name"] (mapv :label visible)))
        (let [rename (fn [ctx path label]
                       (let [id (random-uuid)]
                         (assoc-in ctx [:bindings id] {:id id :fn-id root :scope-path [] :target-path path
                                                       :public-name label :value-present false})))
              renamed (-> ctx (rename [left] "from") (rename [left leaf] "title"))]
          (is (= ["from.title" "recipient.name"]
                 (mapv :label (context/call-with-types renamed #(#'structured/direct-fields renamed root))))))
        (is (= [[left leaf] [right leaf]] (mapv :target-path visible)))
        (is (= (mapv :ref-fn-id (take 2 bindings)) (mapv :ref-fn-id visible)))))))


(deftest subtree-wires-share-the-checked-view
  (let [[root target id slot] (repeatedly 4 random-uuid)
        row {:id id :fn-id root :target-path [slot] :scope-path [] :expression-kind "ref" :ref-fn-id target}
        address [[root []] [slot]]
        contract {:type {:name :text} :fields [{:id slot :name :name :public-name "alias" :type :text}]}
        graph {:fn-id root :status :checked :coverage {:recursive-availability true}
               :public-input {:root {:type {} :fields []}}
               :scopes {[] {:declared-contract contract :configured-contract contract
                            :bindings {address {:origin-fn-id root :binding-id id :expected-type :text}}
                            :proofs {address {:status :checked}}}}}
        ctx (context/build-context {:bindings {id row}})
        snapshots (atom 0)
        read! #(structured/read-subtree-input :fixture root nil %)]
    (with-redefs [source/with-snapshot (fn [_ f] (swap! snapshots inc) (f :fixture identity))
                  read-view/collect (constantly ctx)
                  structured/editing-authorized? (constantly false)
                  structured/analyze (constantly graph)
                  structured/direct-inputs (fn [& _] (throw (AssertionError. "second declaration read")))]
      (let [{:keys [input links]} (read! true)]
        (is (= 1 @snapshots))
        (is (= [{:path [:alias] :type :text}] (:bound-fields input)))
        (is (= [{:target-path [slot] :label "alias" :field-type :text :kind "ref" :ref-fn-id target}] links))
        (is (not (contains? input :links))))
      (is (empty? (:links (read! false))))
      (with-redefs [structured/analyze (constantly (assoc graph :hidden-input-addresses #{address}))]
        (is (empty? (:links (read! true)))))
      (with-redefs [read-view/collect (fn [& _] (throw (ex-info "denied" {:type :authz/forbidden})))]
        (is (= {:input nil :links nil} (read! true)))))))


(deftest deferred-public-fields-are-display-only
  (let [field {:name :value :kind :input-field :type '[:fn {:arg b} c] :whole-bindable? true}
        graph {:status :checked :coverage {:recursive-availability true}
               :obligations [{:kind :value-type :trigger :field-read}]
               :public-input {:root {:kind :input-record :fields [field (assoc field :name :hidden :type [:secret :text])]}
                              :routes {[:value] field}}}
        view (structured/project-analysis graph true)]
    (is (= #{:status :declared-fields} (set (keys view))))
    (is (= :unavailable (:status view)))
    (is (= [:value] (mapv :name (:declared-fields view))))
    (is (= '[T0 T1] (let [[_ {:keys [arg]} result] (get-in view [:declared-fields 0 :type])] [arg result])))
    (is (not-any? (first (:declared-fields view)) [:bind-path :rename-path]))
    (doseq [unsafe [(assoc graph :status :incomplete)
                    (assoc graph :coverage {})
                    (assoc graph :dependencies [{:mode :graph-callable}])
                    (assoc-in graph [:obligations 0 :kind] :unsupported)]]
      (is (= {:status :unavailable} (structured/project-analysis unsafe true))))))


(deftest checked-return-rule-only-exposes-types
  (let [[base child] (repeatedly 2 random-uuid)
        ctx (context/build-context {:fns {base {:id base :name "make-record"}}})
        scope {:signature-source {:return-rule? true :base-fn-id base
                                  :root-entry {:fn-id base :name :make-record}}
               :signature {:return {:age :int}
                           :resolved-bindings {:age {:type :int :value 41 :address :private}}}}
        graph {:fn-id child :compiled-input? true :status :checked :coverage {:recursive-availability true}
               :scopes {[] scope}}
        read-rule #(context/call-with-types ctx (fn [] (#'structured/return-rule ctx %)))]
    (is (= {:owner "make-record" :result {:age :int} :inputs [{:name :age :type :int}]} (read-rule graph)))
    (doseq [unsafe [(assoc graph :compiled-input? false)
                    (assoc graph :hidden-input-addresses #{[[child []] []]})
                    (assoc-in graph [:scopes [] :signature :return] [:secret :int])
                    (assoc-in graph [:scopes [] :signature :resolved-bindings :age :type] [:secret :int])
                    (assoc-in graph [:scopes [] :signature-source :return-rule?] false)
                    (assoc-in graph [:scopes [] :signature-source :root-entry :fn-id] child)]]
      (is (nil? (read-rule unsafe))))))


(deftest type-origin-requires-one-authorized-declaration
  (let [[base owner field pin] (repeatedly 4 random-uuid)
        address [[owner []] [field]]
        ctx (context/build-context {:fns {owner {:id owner :parent-ids [base]} base {:id base}
                                          pin {:id pin :name "chosen-type"}}})
        parent {:fields [{:id field :type :any}]}
        proof {:address address :type-policy :accepted :policy-row {:origin-fn-id owner} :asserted-type :text}
        graph {:fn-id owner :public-input {:root {:fields [{:name :text :address address :type :text}]}}
               :scopes {[] {:declaration-order [base owner] :metadata-proofs {:one proof}}}}
        view {:status :available :fields [{:name :text :type :text}]}
        project #(context/call-with-types ctx (fn [] (#'structured/with-type-origins ctx % view)))]
    (with-redefs [descriptor/resolve-contract (constantly parent)]
      (is (= {:type :any :parent-id base} (get-in (project graph) [:fields 0 :type-origin])))
      (let [named (assoc-in graph [:scopes [] :metadata-proofs :one :type-override-fn-id] pin)
            checked (assoc-in named [:scopes [] :metadata-proofs :one :policy-row :type-override-fn-id] pin)]
        (is (nil? (get-in (project named) [:fields 0 :type-origin :override-name])))
        (is (= "chosen-type" (get-in (project checked) [:fields 0 :type-origin :override-name]))))
      (is (= view (project (assoc-in graph [:scopes [] :metadata-proofs :two] proof))))
      (is (= view (project (assoc-in graph [:scopes [] :declaration-order] [base (random-uuid) owner])))))
    (with-redefs [descriptor/resolve-contract (constantly (assoc-in parent [:fields 0 :type] [:secret :any]))]
      (is (= view (project graph))))))


(deftest compiled-callable-producer-exposes-only-the-checked-occurrence
  (let [[owner target edge slot] (repeatedly 4 random-uuid)
        from [[owner []] [slot]]
        domain [:fn {:arg :any} :any :any :unknown]
        reference {:mode :callable-producer :actual-type domain :callable-type domain}
        dependency {:from from :to [owner [edge]] :target-fn-id target :binding-id edge :mode :callable-producer}
        field {:kind :input-field :name :input :type :text :whole-bindable? true}
        caller {:status :checked :bindings {from {:address from :binding-id edge :expected-type domain
                                                  :expression {:kind :ref :fn-id target} :reference reference}}
                :proofs {from {:status :deferred :reason :runtime-type-obligation}}
                :obligations [{:id [from :value-type :field-read] :address from :kind :value-type
                               :trigger :field-read :expected-type domain}]}
        graph {:fn-id owner :compiled-input? true :status :checked :coverage {:recursive-availability true}
               :scopes {[] caller [edge] {:status :checked :fn-id target :signature {:return domain}}}
               :dependencies [dependency]
               :public-input {:root {:kind :input-record :fields [field]} :routes {[:input] field}}}
        project #(structured/project-analysis % true)
        result (project graph)]
    (is (= :available (:status result)))
    (is (= [[:input] [:input]] (mapv (first (:fields result)) [:bind-path :rename-path])))
    (is (= result (project (assoc-in graph [:scopes [] :proofs from] {:status :checked}))))
    (doseq [unsafe [(dissoc graph :compiled-input?)
                    (assoc-in graph [:dependencies 0 :to] [owner []])
                    (assoc-in graph [:dependencies 0 :target-fn-id] (random-uuid))
                    (assoc-in graph [:scopes [edge] :signature :return] :any)
                    (assoc-in graph [:scopes [edge] :status] :unresolved)
                    (assoc-in graph [:scopes [] :bindings from :reference :actual-type] :any)
                    (assoc-in graph [:scopes [] :bindings from :expected-type] :any)
                    (assoc-in graph [:scopes [] :bindings from :binding-id] (random-uuid))
                    (assoc-in graph [:scopes [] :obligations] [])
                    (assoc-in graph [:scopes [] :obligations 0 :trigger] :call)
                    (assoc-in graph [:scopes [] :obligations 0 :expected-type] :any)]]
      (is (= {:status :unavailable} (project unsafe))))))


(deftest native-edits-use-the-inspector-signature-without-any-reference-rows
  (let [[owner input slot id] (repeatedly 4 random-uuid)
        ctx (context/build-context
              {:fns {owner {:id owner :input-type-fn-id input}}
               :members {input [{:slot-id slot :position 0}]}
               :fields {slot {:id slot :name "url" :required true :type-fn-id (ids/primitive-fn-id :text)}}
               :bindings {}})
        command {:fn-id owner :path [:url] :value "first" :binding-id id}
        inspect structured/analyze
        analyze (fn [_ snapshot root]
                  (is (= owner root))
                  (assoc (inspect snapshot root) :compiled-input? true))]
    (with-redefs [run/editor-analysis analyze
                  run/checked-analysis analyze
                  structured/analyze (fn [& _] (throw (AssertionError. "Lost the native signature")))]
      (let [row (bind/checked-row {} ctx (dissoc command :binding-id) id)
            post (assoc-in ctx [:bindings id] row)
            path (#'change/open-path {} ctx owner row)
            edit (#'change/replacement {} post row (assoc command :value "second"))
            renamed (#'metadata/proposal {} ctx (assoc command :new-name "endpoint"))
            marker (:row renamed)
            named (assoc-in ctx [:bindings (:id marker)] marker)
            reset (#'metadata/proposal {} named (assoc command :path [:endpoint] :new-name "url"))]
        (is (= [slot] (:target-path row) (:target-path marker)))
        (is (= [:url] path))
        (is (= "second" (:value edit)))
        (is (= [:create :remove] (mapv :operation [renamed reset])))
        (is (= marker (:row reset))))
      (with-redefs [run/checked-analysis (fn [exec snapshot root]
                                           (when (empty? (:bindings snapshot)) (analyze exec snapshot root)))]
        (is (thrown? clojure.lang.ExceptionInfo (bind/checked-row {} ctx (dissoc command :binding-id) id)))
        (is (thrown? clojure.lang.ExceptionInfo (#'metadata/proposal {} ctx (assoc command :new-name "endpoint"))))))))


(deftest configure-validates-the-proposed-field-and-keeps-the-expression
  (let [[owner input slot id] (repeatedly 4 random-uuid)
        ctx (context/build-context
              {:fns {owner {:id owner :input-type-fn-id input}}
               :members {input [{:slot-id slot :position 0}]}
               :fields {slot {:id slot :name "label" :required false :type-fn-id (ids/primitive-fn-id :text)}}
               :bindings {}})
        command {:fn-id owner :path [:label] :previous {} :policy {:terminal true :required true}}
        configure (fn [snapshot cmd] (#'metadata/configure {} snapshot cmd))
        expression (bind/checked-row {} ctx {:fn-id owner :path [:label] :value "hello"} id)]
    (doseq [snapshot [ctx (assoc-in ctx [:bindings id] expression)]]
      (let [{:keys [row operation]} (configure snapshot command)
            updated (assoc-in snapshot [:bindings (:id row)] row)
            reset (configure updated (assoc command :previous (:policy command) :policy {}))]
        (is (= :create operation))
        (is (not= id (:id row)))
        (is (= (:policy command) (structured/field-policy row)))
        (is (= :remove (:operation reset)))
        (is (= (:id row) (get-in reset [:row :id])))
        (is (thrown? clojure.lang.ExceptionInfo (configure updated command)))))
    (is (thrown? clojure.lang.ExceptionInfo
          (configure ctx (assoc command :policy {:type-override-fn-id (ids/primitive-fn-id :int)}))))
    (doseq [invalid [{:required false} {:terminal "true"} {:resolver-fn-id id} {:type-override-fn-id "wrong"}]]
      (is (thrown? clojure.lang.ExceptionInfo (#'metadata/normalize-policy invalid))))))


(deftest inherited-wires-require-authorized-targets-without-granting-edit-access
  (let [[owner parent field target id] (repeatedly 5 random-uuid)
        row {:id id :fn-id parent :scope-path [] :target-path [field]
             :expression-kind "ref" :ref-fn-id target}
        graph (context/build-context {:fns {owner {:id owner :parent-ids [parent]}}
                                      :bindings {id row}})
        declaration {:contract {:type {:x :text} :fields [{:id field :name :x :type :text}]}
                     :bindings [(assoc row :fn-id owner :origin-fn-id parent)]}
        seen (atom nil)]
    (with-redefs [source/with-snapshot (fn [_ f] (f :snapshot identity))
                  read-view/collect-declaration (constantly graph)
                  inheritance/declared-view (constantly declaration)
                  read-view/authorized-functions (fn [storage targets _]
                                                   (reset! seen [storage targets])
                                                   (throw (ex-info "Hidden" {:type :authz/forbidden})))]
      (is (empty? (structured/direct-inputs :storage owner)))
      (is (= [:snapshot #{target}] @seen))
      (is (nil? (structured/own-command-row owner row)))
      (with-redefs [read-view/authorized-functions (constantly {target {:id target}})]
        (is (= [{:label "x" :target-path [field] :kind "ref" :ref-fn-id target}]
               (structured/direct-inputs :storage owner)))))))


(deftest only-an-exact-checked-binding-can-supply-an-identity
  (let [[owner target field id] (repeatedly 4 random-uuid)
        address [[owner []] [field]]
        binding {:address address :binding-id id :dispatch-type :fn-ref :expected-type :fn-ref
                 :expression {:kind :ref :fn-id target} :reference {:mode :identity :actual-type :fn-ref}}
        scope {:bindings {address binding} :proofs {address {:status :checked}}}
        graph {:fn-id owner :compiled-input? true :status :checked :scopes {[] scope}}
        check #(run/verified-identity-target % address id)]
    (is (= target (check graph)))
    (is (nil? (run/verified-identity-target graph address (random-uuid))))
    (is (nil? (run/verified-identity-target graph [[owner []] [(random-uuid)]] id)))
    (doseq [[path value] [[[:compiled-input?] false] [[:fn-id] (random-uuid)] [[:status] :rejected]
                          [[:scopes [] :proofs address :status] :deferred]
                          [[:scopes [] :bindings address :reference :mode] :value]
                          [[:scopes [] :bindings address :dispatch-type] :any]
                          [[:scopes [] :bindings address :expression] {:kind :value :value target}]]]
      (is (nil? (check (assoc-in graph path value)))))
    (is (thrown? clojure.lang.ExceptionInfo (#'run/check-input-contract! :fn-ref)))))


(deftest extending-a-declaration-does-not-open-the-run-transport
  (let [check (fn [type result]
                (#'run/check-template! {:execution #{:jvm-server} :effects #{:db} :return result :args {:item type}}
                                       {:type {:item type} :fields [{:id (random-uuid) :type type :name :item}]}))]
    (is (check :fn-ref :text))
    (is (check :text :jsonb))
    (is (thrown? clojure.lang.ExceptionInfo (check :any :text)))
    (is (thrown? clojure.lang.ExceptionInfo (check :fn-ref :any)))
    (is (thrown? clojure.lang.ExceptionInfo (#'run/check-input-contract! {:item :fn-ref})))))


(deftest variable-labels-share-scope-without-changing-picker-identities
  (let [callable '[:fn {:item source} result :any :unknown]
        view {:fields [{:type callable :candidate-type [:original]}
                       {:fields [{:type '[:list source]} {:type :source}]}]
              :occupied [{:type 'result}]}
        displayed (#'structured/label-variables view)]
    (is (= '[:fn {:item a} b :any :unknown] (get-in displayed [:fields 0 :display-type])))
    (is (= callable (get-in displayed [:fields 0 :type])))
    (is (= [:original] (get-in displayed [:fields 0 :candidate-type])))
    (is (= '[:list a] (get-in displayed [:fields 1 :fields 0 :display-type])))
    (is (nil? (get-in displayed [:fields 1 :fields 1 :display-type])))
    (is (= 'b (get-in displayed [:occupied 0 :display-type])))))


(deftest picker-distinguishes-type-variables-from-literal-type-names
  (let [field {:name :item :kind :input-field :whole-bindable? true}
        project (fn [t] (#'structured/wire-node {[:item] field} [:item] (assoc field :type t)))]
    (doseq [t ['element '[:list element] '[:fn {:item element} result]]]
      (is (= t (-> (project t) :candidate-type json/generate-string (json/parse-string true) types-api/json->type))))
    (is (nil? (:candidate-type (project :element))))
    (is (thrown? clojure.lang.ExceptionInfo (types-api/json->type ["graphden.input/value-variable" ""])))))


(deftest configure-compatible-refinement-on-a-bound-literal
  (let [[owner input slot id refinement] (repeatedly 5 random-uuid)
        text (ids/primitive-fn-id :text)
        ctx (context/build-context
              {:fns {owner {:id owner :input-type-fn-id input}
                     refinement {:id refinement :base-fn-id text :constraint [:matches "^#[a-f0-9]{4}$"]}}
               :members {input [{:slot-id slot :position 0}]}
               :fields {slot {:id slot :name "label" :required false :type-fn-id text}}
               :bindings {}})
        command {:fn-id owner :path [:label] :previous {} :policy {:type-override-fn-id refinement}}
        bind-value (fn [value]
                     (assoc-in ctx [:bindings id]
                               (bind/checked-row {} ctx {:fn-id owner :path [:label] :value value} id)))
        snapshot (bind-value "#1234")
        {:keys [row operation]} (#'metadata/configure {} snapshot command)
        updated (assoc-in snapshot [:bindings (:id row)] row)
        reset (#'metadata/configure {} updated (assoc command :previous (:policy command) :policy {}))]
    (is (= :create operation))
    (is (not= id (:id row)))
    (let [graph (structured/edit-analysis {} updated owner)
          field (first (structured/visible-occupied-fields updated graph))]
      (is (= :text (:declared-type field)))
      (is (= [:refine :text [:matches "^#[a-f0-9]{4}$"]] (:type field))))
    (is (= (:policy command) (structured/field-policy row)))
    (is (= :remove (:operation reset)))
    (is (= (:id row) (get-in reset [:row :id])))
    (is (thrown? clojure.lang.ExceptionInfo (#'metadata/configure {} (bind-value "invalid") command)))))


(deftest vault-actions-do-not-expose-the-resolver-or-its-argument
  (let [[owner slot id version resolver] (repeatedly 5 random-uuid)
        field {:id slot :name :credential :type [:secret :text]}
        address [[owner []] [slot]]
        row {:id id :fn-id owner :target-path [slot] :scope-path [] :expression-kind "value"
             :value "private/db" :value-present true :resolver-fn-id resolver}
        graph {:scopes {[] {:configured-contract {:fields [field]}}}
               :public-input {:routes {[:credential] {:address address :type [:secret :text]
                                                      :kind :input-field :whole-bindable? true}}}}
        resolved (-> graph
                     (assoc :dependencies [{:mode :resolved-value :binding-id id :from address}])
                     (dissoc :public-input))
        actions (fn [g r] (#'structured/vault-controls nil {} {:bindings {id r}} g owner))]
    (with-redefs [authoring/vault-resolver (constantly resolver)
                  inputs/binding-versions (fn [_ bindings] (is (= {id owner} bindings)) {id version})]
      (is (= [{:path [:credential] :slot-id slot}] (actions graph nil)))
      (is (= [{:path [:credential] :binding-id id :version-id version}] (actions resolved row)))
      (is (empty? (actions (assoc resolved :hidden-input-addresses #{address}) row)))
      (doseq [patch [{:fn-id (random-uuid)} {:resolver-fn-id (random-uuid)}
                     {:scope-path [(random-uuid)]} {:required true} {:value-present false}]]
        (is (empty? (actions resolved (merge row patch))))))))


(deftest absent-subtree-never-reads-all-usage-edges
  (let [env {:base {:fns [{:id (random-uuid)}]}
             :usage (delay (throw (ex-info "Unexpected full usage read" {})))
             :rev-index (delay (throw (ex-info "Unexpected reverse index" {})))
             :namespaces (delay (throw (ex-info "Unexpected namespace lookup" {})))}]
    (with-redefs-fn {#'entities/env (constantly env)}
      (fn []
        (doseq [id [nil (random-uuid)]]
          (is (= {:fns [] :slots [] :fn-slots [] :namespaces []}
                 (entities/graph-subtree {} id))))))))


(deftest inline-callable-policy-validates-before-staging
  (let [current [:map :keyword [:fn {:item :text} :int #{} [:execution-var 'E]]]
        wire ["map" "keyword" ["fn" {:item "text"} "int" [] ["browser-main"]]]
        [target rows] (#'metadata/callable-rows current wire)]
    (is (uuid? target))
    (is (= (assoc-in current [2 4] #{:browser-main})
           (:constraint (some #(when (= target (:id %)) %) rows))))
    (doseq [invalid [(assoc-in wire [2 2] "text")
                     (assoc-in wire [2 4] ["invalid-profile"])
                     (assoc-in wire [2 3] ["env"])]]
      (is (thrown? clojure.lang.ExceptionInfo (#'metadata/callable-rows current invalid))))
    (is (thrown? clojure.lang.ExceptionInfo (#'metadata/callable-rows [:set :int] ["set" "int"])))))
