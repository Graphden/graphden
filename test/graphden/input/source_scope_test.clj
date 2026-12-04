(ns ^:serial graphden.input.source-scope-test
  "Scope proof tests replace the shared lineage reader."
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.analysis :as analysis]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.source :as source]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-external :as external]
    [graphden.input.source-mapped-captures :as mapped-captures]
    [graphden.input.source-nullable-readers :as nullable-readers]
    [graphden.input.source-query-parameters :as query-parameters]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.source-rename :as rename]
    [graphden.input.source-scope :as scope]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.check :as check]
    [graphden.types.validator :as validator]))


(defn- demo-id
  [name]
  (ids/fn-id "demo" name))


(deftest scoped-replay-keeps-restrictions-when-universal-read-addresses-change
  (let [owner (demo-id :universal-read)
        check-at (fn [field type]
                   (let [scope [owner []] path [(ids/slot-id owner field)] address [scope path]]
                     {:id [address :value-type :field-read] :address address :scope scope :path path
                      :kind :value-type :trigger :field-read :expected-type type}))
        old (check-at :old :any) moved (check-at :new :any)
        replay (fn [prior current]
                 (#'scope/scoped-checks-match? {} (fn [& _] (throw (ex-info "Unexpected reference analysis" {})))
                                               {:obligations prior} {:obligations current} []))
        calls (atom 0)
        delayed (delay (swap! calls inc))]
    (is (replay [old] [moved]))
    (is (replay [old] []))
    (is (replay [] [moved]))
    (doseq [value [nil false {} [] (fn [] :value) delayed]]
      (is (identical? value (validator/validate! :any value))))
    (is (zero? @calls))
    (doseq [restricted [(check-at :old :text)
                        (check-at :old [:secret :any])
                        (assoc old :additional-types [:text])
                        (assoc old :constraint {:min 1})
                        (assoc old :trigger :call)
                        (assoc old :id :forged)]]
      (is (= #{restricted} (reads/constraining-checks [restricted])))
      (is (not (replay [restricted] [moved]))))
    (let [text (check-at :text :text)]
      (is (replay [old text] [moved text]))
      (is (not (replay [old text] [moved]))))))


(deftest captured-writer-replay-preserves-literal-presence-and-reference-mode
  (let [owner (demo-id :joint-owner)
        producer (demo-id :producer)
        rows (mapv (fn [field value]
                     {:id (ids/binding-id owner (ids/slot-id owner field)) :fn-id owner
                      :target-path [(ids/slot-id owner field)] :scope-path []
                      :expression-kind "value" :value-present true :value value})
                   [:empty :flag :label] [nil false "text"])
        rows (conj rows {:id (ids/binding-id owner (ids/slot-id owner :producer)) :fn-id owner
                         :target-path [(ids/slot-id owner :producer)] :scope-path []
                         :expression-kind "ref" :ref-fn-id producer})
        at (fn [row] [[owner []] (:target-path row)])
        bindings (into {} (map (fn [row]
                                 [(at row) {:binding-id (:id row) :origin-fn-id owner
                                            :expression (if (= "ref" (:expression-kind row))
                                                          {:kind :ref :fn-id (:ref-fn-id row)}
                                                          {:kind :value :value (:value row)})
                                            :reference {:mode (if (= "ref" (:expression-kind row)) :value :literal)}}])) rows)
        before {:fn-id owner :status :checked :public-input {:bindings {}}}
        after (assoc before :scopes {[] {:bindings bindings}} :public-input {:bindings bindings})
        capture {:initializer {:row (first rows)} :initializers (mapv #(hash-map :row %) rows)}
        replay (fn [graph proof] (scope/verify-captured-inputs before graph proof))
        empty-at (at (first rows))
        ref-at (at (peek rows))]
    (doseq [row rows]
      (is (nil? (replay after (assoc capture :initializer {:row row})))))
    (doseq [[graph proof] [[(assoc-in after [:public-input :bindings empty-at :expression :value] false) capture]
                           [(assoc-in after [:public-input :bindings ref-at :reference :mode] :graph-callable) capture]
                           [(update-in after [:public-input :bindings] dissoc ref-at) capture]
                           [(assoc-in after [:public-input :bindings ref-at :binding-id] (random-uuid)) capture]
                           [after (assoc-in capture [:initializers 0 :row :value-present] false)]
                           [after (assoc-in capture [:initializers 0 :row :resolver-fn-id] producer)]
                           [after (assoc-in capture [:initializers 0 :row :ref-fn-id] producer)]]]
      (let [code (try (replay graph proof)
                      (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))]
        (is (= :capture-replay-mismatch code))))))


(deftest joint-projections-preserve-an-independently-bound-same-slot-reader
  (let [owner (demo-id :joint-shadow)
        producer (demo-id :producer)
        slot (ids/slot-id producer :value)
        local (ids/slot-id owner :local)
        scopes (mapv #(vector owner [(ids/binding-id owner (ids/slot-id owner %))]) [:left :right :shadow])
        addresses (mapv #(vector % [slot]) scopes)
        shadow (peek addresses)
        local-at [(peek scopes) [local]]
        field {:id slot :name :value :type :any :required true}
        contract {:type {:value :any} :fields [field]}
        literal {:binding-id (random-uuid) :origin-fn-id owner
                 :expression {:kind :value :value "local"} :reference {:mode :literal}}
        put (fn [graph [[_ uses] _ :as at] binding]
              (-> graph (assoc-in [:scopes uses :bindings at] binding)
                  (assoc-in [:public-input :bindings at] binding)))
        before (put {:fn-id owner :status :checked
                     :scopes (into {} (map #(vector (second %) {:configured-contract contract})) scopes)
                     :public-input {:scope-contracts (zipmap scopes (repeat contract))}} shadow literal)
        writer {:id (random-uuid) :fn-id owner :target-path [(ids/slot-id owner :computed)]
                :expression-kind "ref" :ref-fn-id producer}
        from [[owner []] (:target-path writer)]
        readers (mapv (fn [[[_ uses] fields :as at]]
                        {:address at :public-path [(first uses) :value]
                         :row {:id (random-uuid) :fn-id owner :scope-path uses :target-path fields
                               :expression-kind "projection" :projection-scope-path [] :projection-path (:target-path writer)}})
                      (pop addresses))
        after (reduce (fn [graph {:keys [address row]}]
                        (put graph address {:binding-id (:id row) :origin-fn-id owner
                                            :expression {:kind :projection :scope (first from) :path (second from)}
                                            :reference {:mode :projection :source from}}))
                      (put before from {:binding-id (:id writer) :origin-fn-id owner
                                        :expression {:kind :ref :fn-id producer} :reference {:mode :value}}) readers)
        capture {:initializer {:row writer} :readers readers :joint-writers {:version 1}}
        link {:binding-id (random-uuid) :origin-fn-id owner
              :expression {:kind :projection :scope (first local-at) :path (second local-at)}
              :reference {:mode :projection :source local-at}}
        linked-before (-> before (put shadow link) (put local-at literal))
        linked-after (-> after (put shadow link) (put local-at literal))
        replay (fn [old new proof] (scope/verify-captured-inputs old new proof))]
    (is (nil? (replay before after capture)))
    (is (nil? (replay linked-before linked-after capture)))
    (doseq [[old new proof] [[before after (dissoc capture :joint-writers)]
                             [(put before shadow (dissoc literal :binding-id)) after capture]
                             [before (put after shadow (assoc-in literal [:expression :value] "different")) capture]
                             [before (assoc-in after [:scopes (second (peek scopes)) :configured-contract :fields 0 :type] :text) capture]
                             [linked-before (put linked-after local-at (assoc-in literal [:expression :value] false)) capture]
                             [(put before shadow link) (put after shadow link) capture]
                             [(-> before (put shadow link) (put local-at (assoc link :reference {:mode :projection :source shadow}
                                                                                :expression {:kind :projection :scope (first shadow) :path (second shadow)})))
                              (-> after (put shadow link) (put local-at (assoc link :reference {:mode :projection :source shadow}
                                                                               :expression {:kind :projection :scope (first shadow) :path (second shadow)}))) capture]]]
      (let [code (try (replay old new proof)
                      (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))]
        (is (= :capture-replay-mismatch code))))))


(defn- fixture
  ([remote-value duplicate?] (fixture remote-value duplicate? :text))
  ([remote-value duplicate? result]
   (let [owner (demo-id :host)
         producer (demo-id :producer)
         sources [{:name :returned :type {:deep :text}}
                  {:name :sink :args {:left result :right result} :return-type :text}
                  {:name :reader :args {:deep :text} :return-type result}
                  {:name :producer :args {} :return-type :text}
                  {:name :fixed-reader :parent :reader :args {:deep "already bound"}}
                  {:name :host :parent :sink :args (cond-> {:left :reader :deep remote-value}
                                                     duplicate? (assoc :right (if (= :occupied duplicate?) :fixed-reader :reader)))}]
         sources (mapv #(assoc % :namespace "demo") sources)
         original-context (parse/prepare-module sources {} {})
         [entry] (:definitions (source/plan-module [(peek sources)] original-context))
         baseline (update-in sources [(dec (count sources)) :args] dissoc :deep)
         prepared (parse/prepare-module baseline {} {})
         validated (source/verify-module (source/plan-module baseline prepared) prepared)
         _ (assert (= {:supported 6 :blocked 0} (:counts validated)))
         records (->> (:definitions validated) (map :v2) (mapcat #(concat (:declaration-records %) (:bindings %))) distinct)
         {fns :fn fields :slot members :fn-slot bindings :input-binding} (group-by :kind records)
         snapshot (context/build-context
                    {:fns (into {} (map (juxt :id identity)) fns)
                     :fields (into {} (map (juxt :id identity)) fields)
                     :aliases {:returned {:deep :text}} :alias-ids {:returned (demo-id :returned)}
                     :type-bodies (into {} (map (fn [{:keys [v2]}] [(:input-type-id v2) (get-in v2 [:contract :type])])) (:definitions validated))
                     :members (merge (into {} (map #(vector (get-in % [:v2 :input-type-id]) [])) (:definitions validated))
                                     (group-by :fn-id members))
                     :bindings (into {} (map (juxt :id identity)) bindings)
                     :signatures {(demo-id :reader) {:return (if (= result :returned) {:deep :text} result) :args {:deep :text} :effects #{}}
                                  (demo-id :fixed-reader) {:return :text :args {} :effects #{}}
                                  producer {:return :text :args {} :effects #{}}}})]
     {:owner owner :producer producer :entry entry :snapshot snapshot :original-context original-context
      :edge (ids/binding-id owner (ids/slot-id (demo-id :sink) :left))
      :slot (ids/slot-id (demo-id :reader) :deep)})))


(defn- analyze
  [snapshot owner]
  (analysis/analyze-effective-input snapshot owner {:check-expression check/check-input-binding}))


(defn- code
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (or (:code (ex-data e)) (:type (ex-data e))))))


(deftest source-records-survive-the-stage-four-occurrence
  (doseq [value ["yes" :producer]]
    (let [{:keys [entry owner slot edge snapshot producer]} (fixture value false)
          certificate (scope/verify-binding entry [:args :deep] snapshot analyze)
          row (:row certificate)]
      (is (= :blocked (:status entry)))
      (is (= [:left :deep] (:public-path certificate)))
      (is (= [[owner [edge]] [slot]] (:address certificate)))
      (is (= (ids/binding-id owner slot) (:id row)))
      (is (= owner (:fn-id row)))
      (is (= [edge] (:scope-path row)))
      (is (= [slot] (:target-path row)))
      (if (keyword? value)
        (is (= producer (:ref-fn-id row)))
        (is (= value (:value row))))
      (is (not (contains? (:bindings snapshot) (:id row)))))))


(deftest referenced-field-annotation-retains-its-identity-and-free-state
  (let [annotation {:as :deep :type :text :description "Reader input"}
        {:keys [entry owner slot edge snapshot original-context]} (fixture annotation false)
        certificate (scope/verify-binding entry [:args :deep] snapshot analyze)
        row (:row certificate)
        candidate (-> entry
                      (assoc :status :supported :blockers []
                             :proposed {:name :host :namespace "demo" :parent :sink
                                        :bind {:left [:ref :demo/reader]}
                                        :configure {[:left :deep] (:configuration certificate)}})
                      (update-in [:legacy :arguments]
                                 (fn [arguments]
                                   (mapv #(cond-> % (= [:args :deep] (:source-path %))
                                                  (assoc :scope-certificate certificate))
                                         arguments))))
        [verified] (:definitions (source/verify-module {:definitions [candidate]} original-context))
        duplicate (fixture annotation true)]
    (is (= {:type :text :description "Reader input"} (:configuration certificate)))
    (is (= [[owner [edge]] [slot]] (:address certificate)))
    (is (= (ids/binding-id owner slot) (:id row)))
    (is (= [edge] (:scope-path row)))
    (is (= (ids/primitive-fn-id :text) (:type-override-fn-id row)))
    (is (= [nil false "Reader input"] ((juxt :expression-kind :value-present :description) row)))
    (is (= :authored-source-equivalent (:verification verified)) (pr-str (:blockers verified)))
    (is (= row (get-in verified [:v2 :configurations [:left :deep] :row])))
    (is (= 1 (count (get-in verified [:v2 :binding-state]))))
    (is (= :nonunique-reference-input
           (code #(scope/verify-binding (:entry duplicate) [:args :deep] (:snapshot duplicate) analyze))))))


(deftest result-fields-and-constructor-inputs-keep-distinct-addresses
  (let [{:keys [entry owner snapshot edge slot]} (fixture "data" false :returned)
        graph (analyze snapshot owner)
        old (some #(when (= [:args :deep] (:source-path %)) %) (get-in entry [:legacy :arguments]))]
    (is (= [:returned :deep] ((juxt :owner :field) (:target old))))
    (is (= (ids/slot-id (demo-id :returned) :deep) (get-in old [:origin :slot-id])))
    (is (= [[owner [edge]] [slot]] (get-in graph [:public-input :routes [:left :deep] :address])))
    (is (= :missing-reference-input (code #(scope/verify-binding entry [:args :deep] snapshot analyze))))))


(deftest a-single-free-route-cannot-hide-a-second-occupied-occurrence
  (let [{:keys [entry owner snapshot]} (fixture "text" :occupied)
        graph (analyze snapshot owner)
        routes (get-in graph [:public-input :routes])]
    (is (contains? routes [:left :deep]))
    (is (not (contains? routes [:right :deep])))
    (is (= :nonunique-reference-input (code #(scope/verify-binding entry [:args :deep] snapshot analyze))))))


(deftest ambiguous-occupied-stale-and-incompatible-origins-are-refused
  (let [{:keys [entry snapshot]} (fixture "text" true)]
    (is (= :nonunique-reference-input (code #(scope/verify-binding entry [:args :deep] snapshot analyze)))))
  (let [{:keys [entry snapshot owner edge slot]} (fixture "text" false)
        verify (fn [s analyzer] (scope/verify-binding entry [:args :deep] s analyzer))
        stale (fn [s id] (assoc-in (analyze s id) [:public-input :snapshot-id] :different))
        extra-binding (fn [s id]
                        (let [graph (analyze s id)]
                          (if (= (:snapshot-id s) (:snapshot-id snapshot))
                            graph
                            (assoc-in graph [:public-input :bindings [[owner []] [slot]]]
                                      {:binding-id (random-uuid) :expression {:kind :value :value "extra"}}))))
        ignored-overlay (fn [s id] (assoc-in (analyze snapshot id) [:public-input :snapshot-id] (:snapshot-id s)))
        incomplete (fn [s id] (assoc (analyze s id) :status :incomplete))
        occupied-id (ids/binding-id (demo-id :reader) slot)
        occupied {:id occupied-id :fn-id (demo-id :reader) :scope-path [] :target-path [slot]
                  :expression-kind "value" :value-present true :value "already bound"}]
    (is (= :stale-input-surface (code #(verify snapshot stale))))
    (doseq [replay [ignored-overlay extra-binding]]
      (is (= :scope-replay-mismatch (code #(verify snapshot replay)))))
    (is (= :incomplete-reference-analysis (code #(verify snapshot incomplete))))
    (is (= :source-snapshot-mismatch
           (code #(verify (assoc-in snapshot [:bindings edge :description] "different policy") analyze))))
    (is (= :source-snapshot-mismatch (code #(verify (update snapshot :bindings dissoc edge) analyze))))
    (is (= :source-snapshot-mismatch
           (code #(verify (assoc-in snapshot [:fns owner :parent-ids] []) analyze))))
    (is (= :unavailable-reference-input
           (code #(verify (assoc-in snapshot [:bindings occupied-id] occupied) analyze)))))
  (let [{:keys [entry snapshot]} (fixture 4 false)]
    (is (= :types/check-failed (code #(scope/verify-binding entry [:args :deep] snapshot analyze))))))


(deftest binding-replay-retains-exact-field-checks-without-discharging-them
  (let [{:keys [entry owner snapshot]} (fixture "text" false)
        address [[owner []] [(ids/slot-id (demo-id :sink) :right)]]
        obligation {:id [address :value-type :field-read] :address address :scope (first address) :path (second address)
                    :kind :value-type :trigger :field-read :expected-type :text}
        with-checks (fn [s id] (assoc (analyze s id) :obligations [obligation]))
        certificate (scope/verify-binding entry [:args :deep] snapshot with-checks)]
    (is (= [obligation] (:obligations certificate)))
    (doseq [transform [empty
                       #(conj % (assoc obligation :expected-type :int))
                       #(mapv (fn [check] (assoc check :expected-type :int)) %)]]
      (let [tampered (fn [s id]
                       (cond-> (with-checks s id)
                         (not= (:snapshot-id s) (:snapshot-id snapshot)) (update :obligations transform)))]
        (is (= :scope-replay-mismatch
               (code #(scope/verify-binding entry [:args :deep] snapshot tampered))))))
    (let [container (fn [s id]
                      (assoc (analyze s id) :obligations [(assoc obligation :kind :container-type
                                                                 :trigger :container-materialization)]))]
      (is (= :incomplete-reference-analysis
             (code #(scope/verify-binding entry [:args :deep] snapshot container)))))))


(deftest scoped-binding-preserves-verified-container-materialization-checks
  (let [{:keys [entry owner snapshot]} (fixture "text" false)
        address [[owner []] []]
        expected (get-in (analyze snapshot owner) [:scopes [] :configured-contract :type])
        obligation {:id [address :container-type :container-materialization] :address address
                    :scope (first address) :path [] :expected-type expected
                    :kind :container-type :trigger :container-materialization}
        replay (fn [before after]
                 (scope/verify-binding entry [:args :deep] snapshot
                                       (fn [s id]
                                         (assoc (analyze s id) :obligations
                                                (if (= (:snapshot-id s) (:snapshot-id snapshot)) before after)))))]
    (is (= [obligation] (:obligations (replay [obligation] [obligation]))))
    (is (= :scope-replay-mismatch (code #(replay [obligation] []))))
    (is (= :scope-replay-mismatch (code #(replay [] [obligation]))))
    (doseq [bad [(assoc obligation :expected-type :text)
                 (assoc obligation :id [address :value-type :field-read])
                 (assoc obligation :scope [(random-uuid) []])]]
      (is (= :incomplete-reference-analysis (code #(replay [bad] [bad])))))))


(deftest unary-graph-callable-replay-keeps-its-exact-parameter-contract
  (let [owner (demo-id :host)
        target (demo-id :handler)
        row-id (demo-id :row)
        address [[owner []] [(demo-id :field)]]
        public-path [:outer :handler]
        original '[:fn {:arg b} c :any :unknown]
        actual '[:fn {:request a} a #{} #{:jvm-server :browser-main}]
        expected '[:fn {:arg a} a :any :unknown]
        certificate {:row {:ref-fn-id target :id row-id} :address address :public-path public-path}
        before {:public-input {:routes {public-path {:completion-type original}}}}
        after {:substitution '{b a c a}
               :dependencies [{:from address :to [owner [row-id]] :binding-id row-id :target-fn-id target :mode :graph-callable}]
               :scopes {[] {:bindings {address {:dispatch-type original :expected-type expected
                                                :reference {:mode :graph-callable :capture-resolved? true :actual-type actual :callable-type actual}}}}
                        [row-id] {:fn-id target :signature {:lambda-params ["request"] :args '{:request a}
                                                            :return 'a :effects #{} :execution #{:jvm-server :browser-main}}}}
               :closures {address {:parameters [:request] :captures [] :external-captures [] :callable-type actual}}}
        prove (fn [g] (#'scope/scoped-unary-callable (context/build-context {}) before g certificate))]
    (is (= expected (prove after)))
    (let [raw '[:fn {} a #{} #{:jvm-server :browser-main}]
          positional '[:fn {:arg a} a #{} #{:jvm-server :browser-main}]
          ignored (-> after
                      (assoc-in [:scopes [row-id] :signature :lambda-params] nil)
                      (assoc-in [:scopes [row-id] :signature :args] {})
                      (assoc-in [:closures address :parameters] [])
                      (assoc-in [:closures address :callable-type] positional)
                      (assoc-in [:scopes [] :bindings address :reference :actual-type] raw)
                      (assoc-in [:scopes [] :bindings address :reference :callable-type] positional))]
      (is (= expected (prove ignored)))
      (is (nil? (prove (assoc-in ignored [:closures address :parameters] [:request])))))
    (doseq [changed [(assoc-in after [:dependencies 0 :mode] :value)
                     (assoc-in after [:scopes [row-id] :signature :lambda-params] [])
                     (assoc-in after [:scopes [row-id] :signature :effects] #{:io})
                     (assoc-in after [:closures address :external-captures] [{:target address}])
                     (assoc-in after [:substitution 'c] :text)
                     (assoc-in after [:scopes [] :bindings address :reference :capture-resolved?] false)]]
      (is (nil? (prove changed))))))


(deftest nested-unary-parameter-requires-the-original-writer-and-every-leaf
  (let [owner (demo-id :route) target (demo-id :handler) slot (demo-id :handler-field)
        binding (demo-id :handler-binding) input (demo-id :record) field (demo-id :name)
        edge (demo-id :inner) prefix [binding] type {:name :text}
        route (fn [path name type]
                {:kind :input-field :name name :type type :completion-type type :whole-bindable? true
                 :address [[target [edge]] path] :origin-field-id (peek path)})
        routes {[:value] {:kind :reference-inputs}
                [:value :request] (route [input] :request type)
                [:value :request :name] (route [input field] :name :text)}
        sites [{:target [[owner [binding edge]] [input field]] :parameter :request :value-path [:name]}]
        witness {:parameters [:request] :positional {input :request} :captured {}}
        prove (fn [routes sites witness]
                (let [readers (fn [& args] (when (= [slot target binding :environment] args) witness))]
                  (external/nested-record-parameter {:source-callback-readers readers}
                                                    {:fn-id target :public-input {:routes routes}} [owner prefix]
                                                    {:id binding :ref-fn-id target} slot :request sites)))]
    (is (= {:request type} (prove routes sites witness)))
    (is (nil? (prove routes [] witness)))
    (is (nil? (prove routes (conj sites (first sites)) witness)))
    (is (nil? (prove routes sites (assoc witness :captured {(random-uuid) :other}))))
    (is (nil? (prove routes sites (assoc witness :positional {(random-uuid) :request}))))
    (is (nil? (prove (assoc-in routes [[:value :request] :whole-bindable?] false) sites witness)))
    (is (nil? (prove routes (assoc-in sites [0 :target 0 1] [edge binding]) witness)))))


(deftest generic-reference-field-requires-its-own-declaration-and-use-scope
  (let [{:keys [entry owner edge slot snapshot]} (fixture "text" false)
        [[arg binding]] (#'scope/legacy-omissions entry [[:args :deep]] snapshot [])
        original (analyze snapshot owner)
        address [[owner [edge]] [slot]]
        public-path [:left :deep]
        source-type '[:list a]
        arg (assoc-in arg [:target :type] source-type)
        scoped (variables/type-in-scope (first address) source-type)
        graph (-> original
                  (update-in [:scopes [edge] :declared-contract] descriptor/update-node [slot] #(assoc % :type source-type))
                  (assoc-in [:public-input :routes public-path :completion-type] scoped))
        prove (fn [g] (#'scope/public-route g snapshot arg binding address))]
    (is (= [public-path address] (take 2 (prove graph))))
    (doseq [wrong [(assoc-in graph [:public-input :routes public-path :completion-type]
                             (variables/type-in-scope [owner []] source-type))
                   (assoc-in graph [:public-input :routes public-path :completion-type] [:list :text])
                   (assoc-in graph [:scopes [edge] :declared-contract]
                             (get-in original [:scopes [edge] :declared-contract]))]]
      (is (= :unsupported-reference-use (code #(prove wrong)))))))


(deftest generic-list-reference-needs-the-same-independent-return
  (let [owner (demo-id :host)
        target (demo-id :items)
        id (demo-id :row)
        address [[owner []] [(demo-id :slot)]]
        certificate {:address address :public-path [:items] :row {:id id :ref-fn-id target}}
        snapshot {:snapshot-id (random-uuid)}
        expected [:list :any]
        before {:public-input {:routes {[:items] {:completion-type '[:list a]}}}}
        target-graph {:fn-id target :status :checked :public-input (assoc snapshot :fn-id target)
                      :coverage {:recursive-availability true :type-checker true}
                      :scopes {[] {:signature {:return expected}}}}
        after {:substitution '{a :any}
               :dependencies [{:from address :to [owner [id]] :mode :value :binding-id id :target-fn-id target}]
               :scopes {[] {:bindings {address {:expected-type expected :reference {:mode :value :actual-type expected}}}}
                        [id] {:fn-id target :signature {:return expected}}}}
        prove (fn [g result] (#'scope/scoped-value-reference snapshot (constantly result) before g certificate))]
    (is (= [:checked-list {:type expected :original '[:list a] :graph target-graph}] (prove after target-graph)))
    (let [open-before (assoc-in before [:public-input :routes [:items] :completion-type] 'a)
          open-after (-> after (assoc-in [:scopes [] :bindings address :expected-type] :any)
                         (assoc-in [:scopes [] :bindings address :reference :actual-type] :any)
                         (assoc-in [:scopes [id] :signature :return] :any))
          independent (assoc-in target-graph [:scopes [] :signature :return] :any)
          open (fn [b result] (#'scope/scoped-value-reference snapshot (constantly result) b open-after certificate))]
      (is (= [:checked-open {:type :any :original 'a :graph independent}] (open open-before independent)))
      (is (nil? (open (assoc open-before :substitution '{a :text}) independent)))
      (is (nil? (open open-before target-graph))))
    (is (nil? (prove after (assoc-in target-graph [:scopes [] :signature :return] [:list :text]))))
    (is (nil? (prove (assoc-in after [:scopes [id] :signature :return] :any) target-graph)))
    (is (nil? (prove (assoc-in after [:dependencies 0 :mode] :graph-callable) target-graph)))
    (is (nil? (prove (assoc after :substitution {}) target-graph)))
    (is (= :incomplete-reference-analysis (code #(prove after (assoc target-graph :status :incomplete)))))))


(deftest dictionary-reference-retains-the-consumer-and-producer-type-identity
  (let [[owner target slot id type-id alternate] (repeatedly 6 random-uuid)
        address [[owner []] [slot]]
        map-type [:map :keyword :any]
        snapshot {:snapshot-id (random-uuid) :fields {slot {:id slot :type-fn-id type-id}}
                  :fns {target {:id target :return-type-fn-id type-id}}
                  :type-bodies {type-id map-type alternate map-type}}
        certificate {:address address :public-path [:result] :row {:id id :ref-fn-id target}}
        before {:public-input {:routes {[:result] {:completion-type map-type}}}}
        after {:dependencies [{:from address :to [owner [id]] :mode :value :binding-id id :target-fn-id target}]
               :scopes {[] {:bindings {address {:expected-type map-type :reference {:mode :value :actual-type map-type}}}}
                        [id] {:fn-id target :signature {:return map-type}}}}
        independent {:fn-id target :status :checked :public-input {:snapshot-id (:snapshot-id snapshot) :fn-id target}
                     :coverage {:recursive-availability true :type-checker true}
                     :scopes {[] {:signature {:return map-type}}}}
        prove (fn [ctx graph] (#'scope/scoped-value-reference ctx (constantly graph) before after certificate))]
    (is (= [:checked-map {:type map-type :original map-type :graph independent}] (prove snapshot independent)))
    (doseq [changed [(assoc-in snapshot [:fns target :return-type-fn-id] alternate)
                     (assoc-in snapshot [:fields slot :id] alternate)
                     (assoc-in snapshot [:type-bodies type-id] [:map :text :any])]]
      (is (nil? (prove changed independent))))
    (is (nil? (prove snapshot (assoc-in independent [:scopes [] :signature :return] :any))))))


(deftest an-unchanged-rename-retains-its-authored-pin-and-field-origin
  (let [owner (demo-id :reader)
        alias-id (ids/slot-id owner :registry)
        field-id (ids/slot-id (demo-id :parent) :coll)
        pin (random-uuid)
        id (ids/binding-id owner field-id)
        argument {:origin {:fn-id owner :binding-id id :slot-id field-id}
                  :rename {:alias :registry :alias-id alias-id :field-id field-id :pin-id pin}
                  :policy {:type-override-fn-id pin} :expression [:project [:registry]]}
        snapshot {:fields {alias-id {:kind :slot :id alias-id :name "registry" :source-slot-id field-id :type-fn-id pin}}
                  :bindings {id {:fn-id owner :id id :target-path [field-id] :projection-path [alias-id] :scope-path []
                                 :projection-scope-path [] :expression-kind "projection" :type-override-fn-id pin}}}]
    (is (rename/preserved-pin? snapshot owner argument))
    (doseq [changed [(assoc-in snapshot [:fields alias-id :source-slot-id] (random-uuid))
                     (assoc-in snapshot [:fields alias-id :type-fn-id] (random-uuid))
                     (assoc-in snapshot [:bindings id :projection-scope-path] [(random-uuid)])
                     (assoc-in snapshot [:bindings id :type-override-fn-id] (random-uuid))]]
      (is (not (rename/preserved-pin? changed owner argument))))
    (is (not (rename/preserved-pin? snapshot owner (assoc-in argument [:policy :terminal] true))))))


(deftest a-nested-reference-keeps-its-declaring-scope-and-legacy-certificate
  (let [[root owner target outer inner field] (repeatedly 6 random-uuid)
        binding-id (ids/binding-id owner field)
        row {:id binding-id :fn-id owner :target-path [field] :scope-path [inner] :expression-kind "ref" :ref-fn-id target}
        original [[owner [inner]] [field]]
        certificate {:snapshot-id (random-uuid) :row row :address original :edges [{:binding-id inner}]}
        graph {:fn-id root :scopes {[outer] {:declaration-order [owner]}}}
        snapshot {:source-scoped-references {binding-id {:row row :address original}}}
        frozen (fn [g s r] (#'scope/source-scope-path s g [root [outer inner]] r))
        env {:inline-proofs {owner {:arguments [{:scope-certificate certificate}]}}}
        edge {:from [[root [outer inner]] [field]] :origin-fn-id owner :binding-id binding-id :target-fn-id target :source-scope-path [inner]}
        lineage (fn [environment reference]
                  (with-redefs-fn {#'source-context/certified-lineage (fn [_ id] id)}
                    #(#'source-context/scoped-origin environment [{:target-fn-id owner}] reference [:input])))]
    (is (= [inner] (frozen graph snapshot row)))
    (is (nil? (frozen (assoc-in graph [:scopes [outer] :declaration-order] [root]) snapshot row)))
    (is (nil? (frozen graph (assoc-in snapshot [:source-scoped-references binding-id :address] [[root [inner]] [field]]) row)))
    (is (nil? (frozen graph snapshot (assoc row :ref-fn-id (random-uuid)))))
    (is (= owner (lineage env edge)))
    (doseq [changed [(assoc edge :source-scope-path [outer]) (assoc edge :target-fn-id (random-uuid))
                     (assoc edge :binding-id (random-uuid))]]
      (is (= :reference-use-drift (code #(lineage env changed)))))
    (is (= :reference-use-drift (code #(lineage
                                         (update-in env [:inline-proofs owner :arguments] conj {:scope-certificate certificate})
                                         edge))))))


(deftest generated-reader-specialization-requires-the-same-declared-binder-and-reader
  (let [owner (random-uuid) builder (random-uuid) scope [owner [(random-uuid)]]
        slot (ids/slot-id builder :item-0) path [slot] address [scope path]
        declared '[:union :null [:map key :any]]
        key-var (variables/type-in-scope scope 'key)
        check {:address address :expected-type (variables/type-in-scope scope declared) :kind :value-type :trigger :field-read}
        source {:generated-list {:operands [:item-0]} :base-fn-id builder :argument-paths {:item-0 path}}
        binding {:binding-id (random-uuid) :origin-fn-id builder :expression {:kind :value :value nil}}
        fields [{:id slot :name :item-0 :type declared}]
        node {:fn-id builder :signature-source source :declared-contract {:fields fields} :bindings {address binding}}
        before {:scopes {(second scope) node}}
        after (assoc before :substitution {key-var :keyword})
        replay (fn [new c] (#'scope/specialize-generated-read before new c))]
    (is (= [:union :null [:map :keyword :any]] (:expected-type (replay after check))))
    (is (= check (replay (assoc-in after [:scopes (second scope) :bindings address :binding-id] (random-uuid)) check)))
    (is (= check (replay (assoc-in after [:scopes (second scope) :declared-contract :fields 0 :type] 'other) check)))
    (let [unrelated (assoc check :expected-type (variables/type-in-scope [owner []] declared))]
      (is (= unrelated (replay after unrelated))))
    (let [conjunction (assoc check :additional-types [:jsonb])]
      (is (= conjunction (replay after conjunction))))))


(deftest one-untyped-rename-must-cover-every-reader-with-that-name
  (let [owner (random-uuid)
        use-id (random-uuid)
        public-id (random-uuid)
        reader-id (random-uuid)
        source [[owner []] [public-id]]
        reader [[owner [use-id]] [reader-id]]
        graph {:public-input {:scope-contracts
                              {(first source) {:fields [{:id public-id :name :paths}]}
                               (first reader) {:fields [{:id reader-id :name :paths}]}}}}
        proof {:source-address source :source-path [:args :paths] :untyped-rename? true}
        verify (fn [g] (#'scope/check-forwarded-readers! {} g [proof] [{:address reader}]))]
    (is (nil? (verify graph)))
    (let [extra (assoc-in graph [:public-input :scope-contracts [owner [use-id (random-uuid)]]]
                          {:fields [{:id (random-uuid) :name :paths}]})]
      (is (= :unproved-forwarded-readers (code #(verify extra)))))))


(deftest mapped-callback-accounts-for-the-captured-readers-local-writer
  (let [root (random-uuid) target (random-uuid) prefix [(random-uuid)]
        scope [root prefix] nested [root (conj prefix (random-uuid))]
        field (random-uuid) captured (random-uuid) local (random-uuid)
        producer (random-uuid) writer-owner (random-uuid) writer-id (random-uuid)
        required [scope [field]] shadowed [nested [captured]] source [scope [local]]
        witness {:parameters [:item] :positional {field :item} :captured {captured :internal}
                 :writes-captured-slot? (fn [& row] (= [captured writer-owner local writer-id producer] row))}
        original {:fn-id target :public-input {:routes {[:item] {:kind :input-field :name :item
                                                                 :origin-field-id field :address [[target []] [field]]}}}}
        after {:public-input {:scope-contracts {nested {:fields [{:id captured :name :internal}]}}}
               :scopes {prefix {:fn-id target :bindings {source {:binding-id writer-id :origin-fn-id writer-owner
                                                                 :expression {:kind :ref :fn-id producer} :reference {:mode :value}}}}
                        (second nested) {:bindings {shadowed {:expression {:kind :projection :scope scope :path [local]}
                                                              :reference {:mode :projection :source source}}}}}}
        closure {:call-sites [{:target required :value-path [] :parameter :item}] :external-captures []}
        valid? (fn [graph evidence data] (mapped-captures/original-routes? {} original graph scope evidence data))]
    (is (valid? after witness closure))
    (is (not (valid? after (assoc witness :writes-captured-slot? (constantly false)) closure)))
    (is (not (valid? (assoc-in after [:scopes prefix :bindings source :expression :fn-id] (random-uuid))
                     witness closure)))
    (is (not (valid? after witness (assoc closure :call-sites []))))
    (let [other (random-uuid) projection (random-uuid) source-owner (random-uuid)
          path [(peek (second nested))]
          row {:id projection :fn-id source-owner :target-path [other] :projection-path [local]
               :scope-path path :projection-scope-path [] :expression-kind "projection"}
          loc [nested [other]]
          graph (-> after
                    (update-in [:public-input :scope-contracts nested :fields] conj {:id other :name :internal})
                    (assoc-in [:scopes (second nested) :bindings loc]
                              (assoc (get-in after [:scopes (second nested) :bindings shadowed])
                                     :origin-fn-id source-owner :binding-id projection)))
          snapshot {:bindings {projection row} :source-inherited-readers {projection {:row row :reader captured}}}
          evidence (assoc-in witness [:captured other] :internal)
          prove (fn [ctx data] (mapped-captures/original-routes? ctx original data scope evidence closure))]
      (is (prove snapshot graph))
      (is (not (prove (assoc-in snapshot [:source-inherited-readers projection :reader] (random-uuid)) graph)))
      (is (not (prove (assoc-in snapshot [:bindings projection :fn-id] (random-uuid)) graph)))
      (is (not (prove snapshot (assoc-in graph [:scopes (second nested) :bindings loc :origin-fn-id] (random-uuid))))))))


(deftest mapped-callback-can-replay-an-already-bound-local-reader
  (let [[root target use-id reader-use captured local producer projection-id] (repeatedly 8 random-uuid)
        scope [root [use-id]]
        writer-id (ids/binding-id target local)
        writer-row {:id writer-id :fn-id target :scope-path [] :target-path [local]
                    :expression-kind "ref" :ref-fn-id producer}
        projection-row {:id projection-id :fn-id target :scope-path [reader-use] :target-path [captured]
                        :expression-kind "projection" :projection-scope-path [] :projection-path [local]}
        snapshot {:bindings {writer-id writer-row projection-id projection-row}}
        bind-frame (fn [owner path]
                     (let [source [[owner path] [local]]
                           nested (conj path reader-use)]
                       {:scopes
                        {path {:fn-id target :declaration-order [target]
                               :bindings {source {:binding-id writer-id :origin-fn-id target
                                                  :expression {:kind :ref :fn-id producer}
                                                  :reference {:mode :value}}}}
                         nested {:bindings {[[owner nested] [captured]]
                                            {:binding-id projection-id :origin-fn-id target
                                             :expression {:kind :projection :scope (first source) :path [local]}
                                             :reference {:mode :projection :source source}}}}}
                        :public-input {:scope-contracts {[owner nested] {:fields [{:id captured :name :internal}]}}}}))
        original (assoc (bind-frame target []) :fn-id target)
        after (bind-frame root [use-id])
        witness {:captured {captured :internal}}
        verify (fn [ctx graph]
                 (mapped-captures/original-routes? ctx original graph scope witness
                                                   {:call-sites [] :external-captures []}))
        nested [use-id reader-use]
        address [[root nested] [captured]]]
    (is (verify snapshot after))
    (is (not (verify (update snapshot :bindings dissoc writer-id) after)))
    (is (not (verify (assoc-in snapshot [:bindings projection-id :scope-path] []) after)))
    (is (not (verify snapshot (assoc-in after [:scopes nested :bindings address :reference :source] [[root []] [local]]))))))


(deftest forwarded-reader-coverage-keeps-unproved-same-name-readers-blocked
  (let [[owner read-use callback-use owner-slot reader-slot private-slot] (repeatedly 6 random-uuid)
        source [[owner []] [owner-slot]]
        reader [[owner [read-use]] [reader-slot]]
        private [[owner [callback-use]] [private-slot]]
        scopes (into {} (map (fn [[at [id]]] [at {:fields [{:id id :name :string}]}])) [source reader private])
        graph {:public-input {:scope-contracts scopes}}
        proof {:source-address source :source-path [:args :string] :multiple-readers? true
               :inherited-reader-slot reader-slot}
        snapshot {:source-independent-reader? (fn [actual address] (and (= graph actual) (= private address)))}
        check (fn [ctx current expected]
                (code #(#'scope/check-forwarded-readers! ctx current [expected] [{:address reader}])))]
    (is (nil? (check snapshot graph proof)))
    (is (= :unproved-forwarded-readers (check {} graph proof)))
    (is (= :unproved-forwarded-readers (check snapshot graph (dissoc proof :inherited-reader-slot))))
    (is (= :unproved-forwarded-readers
           (check (assoc snapshot :source-independent-reader? (constantly true))
                  (update-in graph [:public-input :scope-contracts] dissoc (first reader))
                  proof)))))


(deftest a-shared-value-reader-retains-its-producers-field-check
  (let [[owner first-use second-use slot id] (repeatedly 5 random-uuid)
        source [[owner [first-use]] [slot]]
        address [[owner [second-use]] [slot]]
        type [:union :jsonb :uuid]
        check {:id [address :value-type :field-read] :address address :scope (first address) :path [slot]
               :kind :value-type :trigger :field-read :expected-type type}
        original (assoc check :id [source :value-type :field-read] :address source :scope (first source))
        graph {:scopes {[second-use] {:bindings {address {:binding-id id :reference {:mode :projection :source source}}}}}}
        rows {address {:row {:id id} :shared-source {:address source}}}
        verify #(#'scope/shared-value-read? graph rows % check)]
    (is (verify #{original}))
    (is (not (verify #{})))
    (is (not (verify #{(assoc original :expected-type :jsonb)})))))


(deftest a-shared-nullable-value-requires-both-original-physical-readers
  (let [[root predicate-use lookup-use predicate-slot lookup-slot] (repeatedly 5 random-uuid)
        predicate [root [predicate-use]]
        lookup [root [lookup-use]]
        coll-type '[:union :null [:list :any] [:map a :any]]
        node (fn [scope module base reader slot args ret]
               (let [id (ids/fn-id module base)
                     paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))]
                 {:signature-source {:base-fn-id id :root-entry {:namespace module :name base :fn-id id
                                                                 :args args :return ret :effects #{}}
                                     :argument-paths paths}
                  :bindings {[scope (get paths reader)] {:expression {:kind :projection :scope scope :path [slot]}
                                                         :reference {:mode :projection :source [scope [slot]]}}}}))
        graph {:scopes {(second predicate)
                        (node predicate "core.logic" :nil? :value predicate-slot '{:value a} :bool)
                        (second lookup)
                        (node lookup "core.collections" :get :coll lookup-slot {:coll coll-type :key :any :default :any} :any)}}
        reads [{:address [predicate [predicate-slot]] :completion-type 'a}
               {:address [lookup [lookup-slot]] :completion-type coll-type}]
        operand [lookup [(ids/slot-id (ids/fn-id "core.collections" :get) :coll)]]
        matches #(nullable-readers/shared-record-uses? %1 %2)]
    (is (matches graph reads))
    (is (not (matches graph (conj reads (first reads)))))
    (is (not (matches graph (assoc-in reads [1 :completion-type] [:map :keyword :any]))))
    (is (not (matches (assoc-in graph [:scopes (second lookup) :bindings operand :reference :source]
                                [lookup [predicate-slot]]) reads)))
    (is (not (matches (assoc-in graph [:scopes (second predicate) :signature-source :root-entry :effects]
                                #{:db}) reads)))))


(deftest a-normalized-query-keeps-only-the-proven-original-parameter-readers
  (let [[owner handler query wrapper reader-use request-type slot extra] (repeatedly 8 random-uuid)
        readers (repeatedly 3 random-uuid)
        literals (repeatedly 3 random-uuid)
        type {:uri :text}
        boundary {:address [[query [reader-use]] [slot]] :completion-type type :whole-bindable? true}
        proof {:owner-id query :request-type-id request-type
               :reads (mapv (fn [reader literal] {:request reader :param-name literal}) readers literals)}
        known (query-parameters/boundaries {query {:request-path [:value :request] :request-boundary boundary :proof proof}})
        original {:scopes {[wrapper] {:fn-id query}}
                  :public-input {:routes {[:test :value :request] {:kind :input-field :name :request :origin-field-id slot
                                                                   :address [[handler [wrapper reader-use]] [slot]] :completion-type type}}}}
        address [[owner []] [(random-uuid)]]
        after {:closures {address {:parameters [:request]}}}
        row {:id (random-uuid) :ref-fn-id handler}
        witness {:parameters [:request] :positional (zipmap readers (repeat :request))
                 :captured (assoc (zipmap literals (repeat :param-name)) extra :string)}
        snapshot {:source-query-parameters known :source-callback-readers (constantly witness)}
        context #(query-parameters/callback-context %1 %2 after [:handler] address row)
        rebased (context snapshot original)]
    (is (= {:parameters [:request] :positional {slot :request} :captured {extra :string}}
           ((:source-callback-readers rebased) (first (second address)) handler (:id row) :environment)))
    (is (nil? (context (assoc snapshot :source-callback-readers
                              (constantly (update witness :positional dissoc (first readers)))) original)))
    (is (nil? (context snapshot (assoc-in original [:scopes [wrapper] :fn-id] (random-uuid)))))
    (is (nil? (context snapshot (assoc-in original [:public-input :routes [:test :value :request] :completion-type]
                                          {:uri :uuid}))))))


(deftest repeated-text-default-keeps-the-original-literal-and-optional-reader
  (let [owner (demo-id :owner) map-use (demo-id :use) writer (demo-id :writer)
        slot (demo-id :kind) glyph (demo-id :glyph)
        source [[owner []] [slot]] target [[owner [map-use]] [glyph]]
        path [:glyph :kind]
        route {:address target :completion-type [:union :null :text] :required false :required-now? false :whole-bindable? true}
        before {:public-input {:routes {path route}}}
        after (assoc before :scopes {[] {:bindings {source {:binding-id writer :reference {:mode :literal}
                                                            :expression {:kind :value :value "added"}}}}
                                     [map-use] {:configured-contract {:fields [{:id glyph :default-source source}]}}})
        binding {:id writer :value-present true :value "added"}
        row {:projection-scope-path [] :projection-path [slot]}
        matches? (fn [graph binding row] (#'scope/verified-default? before graph binding target path row))]
    (is (true? (matches? after binding row)))
    (doseq [changed [(assoc binding :id (demo-id :other)) (assoc binding :value "modified") (assoc binding :value nil)]]
      (is (not (matches? after changed row))))
    (is (not (matches? after binding (assoc row :projection-path [glyph]))))
    (is (not (matches? (assoc-in after [:scopes [] :bindings source :reference :mode] :value) binding row)))
    (is (not (matches? (assoc-in after [:public-input :routes path :whole-bindable?] false) binding row)))))


(deftest shared-map-reads-preserve-the-entire-native-obligation
  (let [owner (random-uuid) scope [owner []] physical (random-uuid)
        base (ids/fn-id "core.hof" :map) coll (ids/slot-id base :coll)
        captured [scope [physical]] native [scope [coll]]
        obligation (fn [[sc path :as a]]
                     {:address a :scope sc :path path :id [a :value-type :field-read]
                      :kind :value-type :trigger :field-read :expected-type [:list [:map :keyword :any]]})
        b {:binding-id (random-uuid) :expression {:kind :projection :scope scope :path [physical]}}
        check (fn [old new]
                (let [before {:scopes {[] {:signature-source {:base-fn-id base}}} :public-input {:bindings {native b}}
                              :obligations [old]}
                      after (update before :obligations conj new)]
                  (#'scope/same-map-read? before after [{:address captured}])))]
    (is (check (obligation native) (obligation captured)))
    (is (not (check (assoc (obligation native) :additional-types [:keyword]) (obligation captured))))
    (is (not (check (obligation native) (assoc (obligation captured) :additional-types [:keyword]))))
    (is (not (check (assoc (obligation native) :additional-types [:keyword])
                    (assoc (obligation captured) :additional-types [:keyword]))))))
