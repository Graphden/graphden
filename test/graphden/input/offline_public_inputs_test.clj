(ns graphden.input.offline-public-inputs-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-public-inputs :as inputs]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as env]
    [graphden.packages.records.ids :as ids]))


(deftest recovered-labels-preserve-physical-identities
  (let [[owner outer inner status body] (repeatedly 5 random-uuid)
        ports {status :status body :body}
        route {:kind :input-field :address [[owner [outer inner]] [status]] :whole-bindable? true}
        local {:kind :input-field :address [[owner []] [body]] :whole-bindable? true}
        path [:map :map :code]
        analysis {:status :checked :public-input {:routes {path route [:body] local}}}
        labels (inputs/labels owner ports analysis)]
    (is (= 1 (count labels)))
    (is (= {:fn-id owner :scope-path [outer inner] :target-path [status]
            :public-root true :public-name "status" :value-present false}
           (dissoc (first labels) :id)))
    (is (uuid? (:id (first labels))))
    (is (= labels (inputs/labels owner ports analysis)))
    (testing "never relabel a subset, a foreign scope, or a duplicate use"
      (doseq [changed [(assoc analysis :status :invalid)
                       (assoc-in analysis [:public-input :routes path :whole-bindable?] false)
                       (assoc-in analysis [:public-input :routes path :address] [[inner [outer inner]] [status]])
                       (assoc-in analysis [:public-input :routes [:other :code]]
                                 (assoc route :address [[owner [outer]] [status]]))
                       (update-in analysis [:public-input :routes] dissoc [:body])]]
        (is (nil? (inputs/labels owner ports changed))))
      (is (nil? (inputs/labels owner (assoc ports body :different) analysis)))
      (is (nil? (inputs/labels owner (assoc ports status :body) analysis)))
      (is (nil? (inputs/labels owner (assoc ports status :bad/name) analysis))))))


(deftest shared-name-needs-archived-evidence-for-every-physical-reader
  (let [[owner list-id left right a b] (repeatedly 6 random-uuid)
        field (fn [item slot type]
                {:kind :input-field :address [[owner [list-id item]] [slot]]
                 :type type :whole-bindable? true :required false})
        original [{:uses [left] :slot-id a} {:uses [right] :slot-id b}]
        routes {[:items :item-0 :n] (field left a :any)
                [:items :item-1 :n] (field right b :int)}
        recover (fn [entries sites & enclosing]
                  (with-redefs [env/supplied-reader-ownership (fn [_ id label]
                                                                (when (= [owner :n] [id label]) {:readers sites}))]
                    (#'inputs/named-readers owner {a :n} {:status :checked :public-input {:routes entries}}
                                            {:original {} :writers (#'inputs/enclosing-writers enclosing)
                                             :uses {left {:path [list-id left]}
                                                    right {:path [list-id right]}}})))
        {:keys [ports readers]} (recover routes original)]
    (is (= {b :n} ports))
    (is (= 1 (count readers)))
    (is (= {:scope-path [list-id left] :target-path [a]
            :projection-scope-path [list-id right] :projection-path [b]}
           (select-keys (first readers) [:scope-path :target-path :projection-scope-path :projection-path])))
    (testing "an outer writer reaching the same list operand already occupies the field"
      (let [row {:scope-path [(random-uuid) (random-uuid) list-id left] :target-path [a]}]
        (is (thrown? clojure.lang.ExceptionInfo (recover routes original row)))
        (is (= readers (:readers (recover routes original (assoc row :target-path [b])))))
        (is (= readers (:readers (recover routes original (assoc-in row [:scope-path 2] (random-uuid))))))))
    (testing "a matching leaf label cannot join readers in separate frames"
      (let [path [[:items :item-0 :n] :address 0 1]]
        (is (nil? (recover (assoc-in routes path [(random-uuid) left]) original)))
        (is (nil? (recover (update-in routes path conj (random-uuid)) original)))
        (is (nil? (recover (assoc-in routes path [list-id (random-uuid)]) original)))))
    (is (thrown? clojure.lang.ExceptionInfo (recover routes (rest original))))
    (is (thrown? clojure.lang.ExceptionInfo (recover (assoc-in routes [[:items :item-0 :n] :type] :text) original)))
    (let [local (random-uuid)
          direct {:kind :input-field :address [[owner []] [local]] :type :any :whole-bindable? true}
          shared (recover (-> routes (assoc [:n] direct) (assoc-in [[:items :item-1 :n] :type] 'v))
                          (conj original {:uses [] :slot-id local}))]
      (is (= {local :n} (:ports shared)))
      (is (= 2 (count (:readers shared))))
      (is (every? #(= [[] [local]] ((juxt :projection-scope-path :projection-path) %)) (:readers shared))))))


(deftest standalone-parameter-can-feed-a-second-untyped-field
  (let [[owner primary secondary left right other] (repeatedly 6 random-uuid)
        field (fn [edge slot type required]
                {:kind :input-field :address [[owner [edge]] [slot]] :type type
                 :required required :whole-bindable? true})
        routes {[:a :arg] (field left primary :text true)
                [:b :arg] (field right primary :text true)
                [:c :arg] (field other secondary :any false)}
        sites (mapv (fn [{[[_ via] [slot]] :address}] {:uses via :slot-id slot :callbacks []}) (vals routes))
        recover (fn [routes sites called]
                  (with-redefs [env/supplied-reader-ownership (fn [_ _ _] {:readers sites})]
                    (#'inputs/standalone-readers owner {primary :arg}
                                                 {:status :checked :public-input {:routes routes}}
                                                 {:called called :original {:fn-map {owner {:lambda-params ["arg"]}}}})))
        {:keys [readers ports]} (recover routes sites #{})]
    (is (= {primary :arg} ports))
    (is (= [[right] [other]] (mapv :scope-path readers)))
    (is (every? #(= [[left] [primary]] ((juxt :projection-scope-path :projection-path) %)) readers))
    (is (nil? (recover routes sites #{owner})))
    (is (thrown? clojure.lang.ExceptionInfo (recover routes (rest sites) #{})))
    (is (thrown? clojure.lang.ExceptionInfo (recover routes (assoc-in sites [0 :callbacks] [left]) #{})))
    (is (thrown? clojure.lang.ExceptionInfo (recover (assoc-in routes [[:c :arg] :type] :int) sites #{})))
    (is (thrown? clojure.lang.ExceptionInfo (recover (assoc-in routes [[:c :arg] :required] true) sites #{})))))


(deftest recovered-request-needs-exact-coverage-of-the-original-reads
  (let [[owner a b child field] (repeatedly 5 random-uuid)
        shape {:request-method :keyword :uri :text :query-string [:union :null :text]
               :headers [:map :text :text] :body [:union :input-stream :jsonb] :async-channel :any}
        route (fn [via name]
                {:address [[owner via] [field]] :path [name :request] :required false
                 :type [:union :null shape] :whole-bindable? true})
        inputs [(route [a] :body) (route [b] :status)]
        reads [{:name :request :uses [a child]} {:name :request :uses [b child]}]
        match (partial #'inputs/request-scopes owner)]
    (is (= inputs (match (reverse inputs) reads)))
    (is (nil? (match inputs (rest reads))))
    (is (nil? (match inputs (conj reads {:name :request :uses [child]}))))
    (is (nil? (match (conj inputs (route [a child] :nested)) reads)))
    (is (nil? (match (assoc-in inputs [0 :required] true) reads)))
    (is (nil? (match (assoc-in inputs [0 :whole-bindable?] false) reads)))
    (is (nil? (match (assoc-in inputs [1 :type] [:union :null {:uri :text}]) reads)))
    (is (nil? (match inputs (assoc-in reads [0 :name] :other))))))


(deftest scoped-bindings-can-leave-an-inherited-sibling-public
  (let [[parent child input writer status headers edge] (repeatedly 7 random-uuid)
        event {:fn-id child :change-revision 5}
        definition {:id child :namespace-id (random-uuid) :name "success" :parent-ids [parent] :input-type-fn-id input}
        literal {:id writer :fn-id child :scope-path [edge] :target-path [status] :expression-kind "value"
                 :value-present true :value 200}
        target {:fns {child definition} :members {input [{:slot-id status}]}
                :bindings {parent [{:id edge :ref-fn-id (random-uuid)}] child [literal]}}
        propose #(:ports (#'inputs/candidate % {} 5 event))]
    (with-redefs [surface/public-free-entries (fn [_ _] [{:slot-id headers :ext-name :headers}])
                  surface/surface-names (fn [_ _] {:accepted #{:headers}})]
      (is (= {headers :headers} (propose target)))
      (is (= {headers :headers} (propose (assoc-in target [:bindings child 0 :expression-kind] "projection"))))
      (doseq [changed [(assoc-in target [:bindings child 0 :scope-path] [])
                       (assoc-in target [:bindings child 0 :public-name] "existing")
                       (assoc-in target [:bindings parent] [])
                       (assoc-in target [:fns child :lambda-params] ["headers"])
                       (assoc-in target [:members input] [{:slot-id headers}])]]
        (is (nil? (propose changed)))))))


(deftest optional-callback-read-requires-one-resolved-scope
  (let [[owner callback edge field left right] (repeatedly 6 random-uuid)
        capture {:via callback :slot-id field :ext-name :default :captured? true :optional? true}
        address [[owner [edge left]] [field]]
        forwarded [[owner [edge right]] [field]]
        binding {:binding-id edge :address [[owner []] [field]] :expression {:kind :ref :fn-id callback}
                 :reference {:mode :graph-callable :capture-resolved? true}}
        analysis {:scopes {[] {:fn-id owner :bindings {:step binding}} [edge] {:fn-id callback}}
                  :input-routes [{:from forwarded :source address :role :dependency-input :required? false}]}
        route {:address address :type :any :required false :required-now? false}
        sites (mapv (fn [id] {:uses [edge id] :slot-id field :callbacks [[owner field callback edge]]}) [left right])
        recover (fn [a r readers]
                  (#'inputs/captured-targets owner a {} {} (assoc capture :sites readers) [r]))]
    (is (= #{address} (recover analysis route sites)))
    (doseq [changed [(assoc-in analysis [:scopes [left]] {:fn-id callback})
                     (assoc-in analysis [:scopes [] :bindings :step :reference :capture-resolved?] false)
                     (assoc-in analysis [:input-routes 0 :source] [[owner [left]] [field]])
                     (assoc-in analysis [:input-routes 0 :source] forwarded)]]
      (is (thrown? clojure.lang.ExceptionInfo (recover changed route sites))))
    (is (thrown? clojure.lang.ExceptionInfo (recover analysis (assoc route :required true) sites)))
    (is (thrown? clojure.lang.ExceptionInfo (recover analysis route (assoc-in sites [0 :callbacks] [edge]))))))


(deftest public-capture-and-required-argument-must-have-distinct-readers
  (let [[owner callback edge field primary] (repeatedly 5 random-uuid)
        capture {:via callback :slot-id field :ext-name :default :captured? true :optional? true}
        ambient {:slot-id field :callbacks [[owner field callback edge]] :uses [edge]}
        direct {:slot-id primary :callbacks [] :uses [(random-uuid)]}
        verify (fn [a b]
                 (with-redefs [env/captured-readers (fn [_ id label] (when (= [owner :default] [id label]) a))
                               env/supplied-reader-ownership (fn [_ id label]
                                                               (when (= [owner :input] [id label]) {:readers b}))]
                   (#'inputs/capture-evidence owner {field :default primary :input} {:capture capture :original {}})))]
    (is (= [ambient] (get-in (verify [ambient] [direct]) [:capture :sites])))
    (doseq [[a b] [[[] [direct]] [[ambient] []] [[ambient] [ambient]]
                   [[(assoc ambient :callbacks [])] [direct]]
                   [[ambient] [(assoc direct :item-id edge)]]]]
      (is (thrown? clojure.lang.ExceptionInfo (verify a b))))))


(deftest projected-labels-require-the-original-identity-behind-each-reader
  (let [[owner edge nested field shared source separate] (repeatedly 7 random-uuid)
        route [[owner [edge]] [shared]]
        via [[owner [edge nested]] [field]]
        reader [[owner [edge nested]] [source]]
        entries [{:slot-id source :ext-name :request}]
        analysis {:status :checked
                  :public-input {:routes {[:body :request] {:kind :input-field :address route :whole-bindable? true}}}
                  :projections [{:source route :from via} {:source via :from reader}]}
        recover #(inputs/projected-labels owner entries %)
        [label & more] (recover analysis)]
    (is (empty? more))
    (is (= ["request" true [edge] [shared]]
           (mapv label [:public-name :public-root :scope-path :target-path])))
    (doseq [changed [(assoc analysis :projections [])
                     (assoc-in analysis [:projections 1 :from] route)
                     (assoc-in analysis [:projections 1 :from] [[edge [nested]] [source]])
                     (assoc-in analysis [:projections 1 :from] [[owner [edge]] [source field]])
                     (assoc-in analysis [:projections 1 :from] [[owner [edge]] [separate]])
                     (assoc-in analysis [:public-input :routes [:body :request] :whole-bindable?] false)
                     (update-in analysis [:public-input :routes] #(assoc {} [:body :other] (first (vals %))))]]
      (is (nil? (recover changed))))
    (is (nil? (inputs/projected-labels owner (assoc-in entries [0 :captured?] true) analysis)))
    (is (nil? (inputs/projected-labels owner (conj entries {:slot-id field :ext-name :other}) analysis)))))


(deftest shared-public-argument-needs-every-nested-reader
  (let [[owner left right a b] (repeatedly 5 random-uuid)
        field (fn [edge slot type required]
                {:kind :input-field :address [[owner [edge]] [slot]] :type type
                 :whole-bindable? true :required required :required-now? required})
        sites [{:uses [left] :slot-id a} {:uses [right] :slot-id b}]
        routes {[:left :key] (field left a :any false)
                [:right :key] (field right b :text true)}
        recover (fn [rs readers]
                  (with-redefs [env/supplied-reader-ownership (fn [_ id label]
                                                                (when (= [owner :key] [id label]) {:readers readers}))]
                    (inputs/supplied-labels owner [{:slot-id a :ext-name :key}]
                                            {:status :checked :public-input {:routes rs}} {} {})))
        [marker reader] (recover routes sites)]
    (is (= ["key" [right] [b]] (mapv marker [:public-name :scope-path :target-path])))
    (is (= [true "projection" [left] [a] [right] [b]]
           (mapv reader [:public-root :expression-kind :scope-path :target-path :projection-scope-path :projection-path])))
    (is (= [marker reader] (recover routes (reverse sites))))
    (let [domain [:map :keyword :any]
          typed (-> routes
                    (assoc-in [[:left :key] :type] [:union :null domain])
                    (assoc-in [[:right :key] :type] domain))]
      (is (= [marker reader] (recover typed sites)))
      (let [records (assoc typed [:right :key] (field right b {:uri :text} false))]
        (is (= [marker reader] (recover records sites)))
        (is (nil? (recover (assoc-in records [[:left :key] :type] [:map :keyword :int]) sites))))
      (is (nil? (recover (assoc-in typed [[:right :key] :type] :any) sites)))
      (is (nil? (recover (assoc-in typed [[:right :key] :type] [:map :text :int]) sites)))
      (is (nil? (recover (assoc-in typed [[:left :key] :required-now?] true) sites))))
    (doseq [changed [(pop sites) (assoc-in sites [0 :callbacks] [[left]])
                     (assoc-in sites [0 :slot-id] b) (assoc-in sites [1 :uses] [left])]]
      (is (nil? (recover routes changed))))
    (doseq [changed [(assoc-in routes [[:left :key] :type] :int)
                     (assoc-in routes [[:left :key] :required] true)
                     (assoc-in routes [[:right :key] :whole-bindable?] false)]]
      (is (nil? (recover changed sites))))))


(deftest shared-argument-traces-hidden-optional-reads-to-an-ancestor
  (let [[owner left right middle child slot] (repeatedly 6 random-uuid)
        route (fn [edge]
                {:kind :input-field :address [[owner [edge]] [slot]] :type :any
                 :whole-bindable? true :required false :required-now? false})
        path [left middle child]
        from [[owner path] [slot]]
        source (:address (route left))
        link {:role :dependency-input :required? false :from from :source source :via child}
        analysis {:status :checked :hidden-input-addresses #{from} :input-routes [link]
                  :public-input {:routes {[:left :key] (route left) [:right :key] (route right)}}}
        recover (fn [a]
                  (with-redefs [env/supplied-reader-ownership
                                (constantly {:readers [{:uses path :slot-id slot} {:uses [right] :slot-id slot}]})]
                    (inputs/supplied-labels owner [{:slot-id slot :ext-name :key}] a {} {})))]
    (is (= [[left] [right]] (mapv :scope-path (recover analysis))))
    (let [required (-> analysis
                       (assoc :input-routes [(assoc link :required? true :actual-type :text)])
                       (update-in [:public-input :routes [:left :key]] assoc :type :text :required true :required-now? true))]
      (is (= [[left] [right]] (mapv :scope-path (recover required))))
      (is (nil? (recover (assoc-in required [:input-routes 0 :actual-type] :int))))
      (is (nil? (recover (assoc-in required [:public-input :routes [:left :key] :required] false)))))
    (doseq [changed [(dissoc analysis :hidden-input-addresses)
                     (assoc analysis :input-routes [link link])
                     (assoc analysis :projections [{:from from :source source}])
                     (assoc-in analysis [:input-routes 0 :role] :callback)
                     (assoc-in analysis [:input-routes 0 :required?] true)
                     (assoc-in analysis [:input-routes 0 :via] middle)
                     (assoc-in analysis [:input-routes 0 :source] [[owner [middle]] [slot]])
                     (assoc-in analysis [:input-routes 0 :source] [[owner [left]] [middle]])
                     (assoc-in analysis [:input-routes 0 :source] [[right [left]] [slot]])]]
      (is (nil? (recover changed))))))


(deftest shared-optional-capture-follows-all-operand-addresses
  (let [[owner callback port edge operand list-id foreign] (repeatedly 7 random-uuid)
        entry {:ext-name :fallback :slot-id port :via callback :captured? true :optional? true}
        source [[owner [edge]] [port]]
        from [[owner [edge list-id operand]] [port]]
        field {:kind :input-field :address source :name :fallback :origin-field-id port
               :whole-bindable? true :required false :required-now? false}
        reader {:uses [edge] :slot-id port :name :fallback :callbacks [[owner port callback edge]]}
        sites [reader (update reader :uses conj operand)]
        paths {operand {:path [list-id operand]}}
        links [{:from from :source source}]
        check (fn [sites paths links field]
                (with-redefs [env/captured-readers (fn [& _] sites)]
                  (inputs/shared-optional-capture? owner {} paths {:status :checked :projections links} entry field)))]
    (is (check sites paths links field))
    (is (not (check sites {} links field)))
    (is (not (check (conj sites reader) paths links field)))
    (is (not (check (assoc-in sites [1 :callbacks 0 2] foreign) paths links field)))
    (is (not (check sites paths (conj links {:from [[owner [foreign]] [port]] :source source}) field)))
    (is (not (check sites paths (conj links {:from source :source from}) field)))
    (is (not (check sites paths [] field)))
    (is (not (check sites paths links (assoc field :required true))))))


(deftest optional-reader-can-bypass-a-shadowing-nil-only-at-its-proven-address
  (let [[owner first-edge parent child slot] (repeatedly 5 random-uuid)
        path [parent child]
        from [[owner path] [slot]]
        source [[owner [parent]] [slot]]
        field {:kind :input-field :address [[owner [first-edge]] [slot]] :type :any
               :whole-bindable? true :required false :required-now? false}
        link {:role :dependency-input :required? false :from from :source source :via child :actual-type :null}
        analysis {:status :checked :hidden-input-addresses #{from} :input-routes [link]
                  :scopes {[parent] {:bindings {source {:expression {:kind :value :value nil}}}}}
                  :public-input {:routes {[:left :key] field}}}
        entry {:slot-id slot :ext-name :key :optional? true}
        sites [{:uses [first-edge] :slot-id slot} {:uses path :slot-id slot}]
        recover (fn [model entry readers]
                  (with-redefs [env/supplied-reader-ownership (constantly {:readers readers})]
                    (inputs/optional-input-readers owner [entry] model {} {})))]
    (is (= [{:scope-path path :target-path [slot] :projection-scope-path [first-edge] :projection-path [slot]}]
           (mapv #(select-keys % [:scope-path :target-path :projection-scope-path :projection-path])
                 (recover analysis entry sites))))
    (let [other (random-uuid)
          extra (assoc field :address [[owner [other]] [slot]])
          multiple (assoc-in analysis [:public-input :routes [:right :key]] extra)
          readers (conj sites {:uses [other] :slot-id slot})]
      (is (= (recover analysis entry sites) (recover multiple entry (reverse readers))))
      (is (empty? (recover multiple entry sites)))
      (is (empty? (recover (assoc-in multiple [:public-input :routes [:right :key] :required] true) entry readers)))
      (is (empty? (recover (assoc-in multiple [:public-input :routes [:right :key]] field) entry readers))))
    (doseq [changed [(dissoc analysis :hidden-input-addresses)
                     (assoc-in analysis [:input-routes 0 :required?] true)
                     (assoc-in analysis [:input-routes 0 :source] from)
                     (assoc-in analysis [:public-input :routes [:left :key] :required] true)
                     (assoc-in analysis [:scopes [parent] :bindings source :expression :value] false)
                     (assoc-in analysis [:public-input :routes [:left :key] :type] :text)]]
      (is (empty? (recover changed entry sites))))
    (is (empty? (recover analysis (assoc entry :optional? false) sites)))
    (is (empty? (recover analysis entry (rest sites))))
    (is (empty? (recover analysis entry (assoc-in sites [1 :callbacks] [[owner slot parent child]]))))))


(deftest supplied-reader-aliases-keep-the-original-domain
  (let [[slot reader type-id] (repeatedly 3 random-uuid)
        field {:name "request" :type-fn-id type-id :required false}
        entry {:ext-name :request :slot-id slot}
        check (fn [e other]
                (#'inputs/same-supplied-field? {:slot-map {slot field reader other}} e reader))]
    (is (check entry field))
    (is (not (check (assoc entry :captured? true) field)))
    (is (not (check entry (assoc field :type-fn-id (random-uuid)))))
    (is (not (check entry (assoc field :required true))))
    (is (not (check entry (assoc field :name "body"))))))


(deftest nested-callback-checks-every-reader-and-reference
  (let [[owner target edge port x y] (repeatedly 6 random-uuid)
        call [[owner []] [port]]
        binding {:binding-id edge :expression {:kind :ref :fn-id target}
                 :reference {:mode :graph-callable :capture-resolved? true}}
        field (fn [scope slot] {:kind :input-field :address [[owner scope] [slot]] :whole-bindable? true})
        analysis {:status :checked :scopes {[] {:fn-id owner :bindings {call binding}} [edge] {:fn-id target}}
                  :public-input {:routes {[:x] (field [] x) [:y] (field [edge] y)}}}
        entries [{:ext-name :x :slot-id x} {:ext-name :y :slot-id y :via target :captured? true}]
        site {:fn-id target :uses [edge] :slot-id y :callbacks [[owner port target edge]]}
        check (fn [a sites]
                (with-redefs [surface/surface-names (constantly {:names [:x]})
                              env/captured-readers (constantly sites)
                              env/supplied-reader-ownership (constantly {:readers [{:fn-id owner :uses [] :slot-id x}]})]
                  (inputs/nested-callback-labels owner entries a {} {})))]
    (is (= [] (check analysis [site])))
    (let [slot (ids/slot-id (ids/fn-id "core.collections" :get) :coll)
          graph {:slot-map {y {:source-slot-id slot :required false}}}
          only (assoc-in analysis [:public-input :routes]
                         {[:func :y] (assoc (field [edge] y) :type :any :required false :required-now? false)})
          recover (fn [g a]
                    (with-redefs [surface/surface-names (constantly {:names []})
                                  env/captured-readers (constantly [site])]
                      (inputs/nested-callback-labels owner (rest entries) a g {})))]
      (is (= ["y"] (mapv :public-name (recover graph only))))
      (is (nil? (recover (assoc-in graph [:slot-map y :source-slot-id] x) only)))
      (is (nil? (recover graph (assoc-in only [:public-input :routes [:func :y] :required] true))))
      (is (nil? (recover graph (assoc-in only [:scopes [] :bindings call :reference :capture-resolved?] false)))))
    (doseq [sites [[] [site (assoc site :slot-id x)] [(assoc site :callbacks [])]
                   [(assoc site :uses [])] [(assoc site :fn-id owner)]]]
      (is (nil? (check analysis sites))))
    (doseq [invalid [(assoc-in analysis [:scopes [] :bindings call :reference :capture-resolved?] false)
                     (assoc-in analysis [:scopes [] :bindings call :binding-id] port)
                     (assoc-in analysis [:public-input :routes [:z :y]] (field [] y))
                     (assoc-in analysis [:public-input :routes [:y]] (field [] y))]]
      (is (nil? (check invalid [site]))))))


(deftest nullable-input-may-also-feed-its-polymorphic-presence-test
  (let [[owner check assertion a b] (repeatedly 5 random-uuid)
        signature (fn [op arg result]
                    (let [id (ids/fn-id "core.logic" op)]
                      {:base-fn-id id :argument-paths {:value [(ids/slot-id id :value)]}
                       :root-entry {:fn-id id :name op :namespace "core.logic" :args {:value arg}
                                    :return result :effects #{}}}))
        test-abi (signature :some? 'a :bool)
        value-abi (signature :assert-some '[:union :null a] 'a)
        analysis {:scopes {[check] {:signature-source test-abi} [assertion] {:signature-source value-abi}}}
        field (fn [edge slot type]
                {:address [[owner [edge]] [slot]] :type type :required true :required-now? true})
        leader (field assertion a [:union :null :uuid])
        reader (field check b 'a)
        links {[[owner [check]] (get-in test-abi [:argument-paths :value])] (:address reader)
               [[owner [assertion]] (get-in value-abi [:argument-paths :value])] (:address leader)}
        plan [analysis links leader reader]
        accepts? #(apply #'inputs/presence-test? %)]
    (is (accepts? plan))
    (let [other (random-uuid)
          route #(assoc %1 :path [%2 :key] :whole-bindable? true)
          routes [(route (field other a [:union :null :uuid]) :a) (route reader :test) (route leader :z)]
          sites (mapv (fn [{[[_ via] [slot]] :address}] {:uses via :slot-id slot}) routes)]
      (with-redefs [env/supplied-reader-ownership (constantly {:readers sites})]
        (let [group (#'inputs/supplied-group owner {} {} links analysis routes {:ext-name :key :slot-id a})]
          (is (= (:address leader) (:address (:leader group))))
          (is (= [[assertion] [assertion]] (mapv :projection-scope-path (:readers group)))))))
    (let [nil-test (signature :nil? 'a :bool)
          alternate (assoc-in plan [0 :scopes [check] :signature-source] nil-test)]
      (is (not (accepts? alternate)))
      (is (accepts? (assoc-in alternate [1 [[owner [check]] (get-in nil-test [:argument-paths :value])]]
                              (:address reader)))))
    (doseq [changed [(assoc-in plan [0 :scopes [check] :signature-source :root-entry :effects] #{:db})
                     (assoc-in plan [0 :scopes [assertion] :signature-source :root-entry :return] :any)
                     (assoc plan 1 {})
                     (assoc-in plan [2 :type] :uuid)
                     (assoc-in plan [3 :required] false)
                     (assoc-in plan [3 :type] :text)]]
      (is (not (accepts? changed))))))


(deftest relayed-captures-check-list-identity-and-the-entire-callback-chain
  (let [[owner parent port slot edge step builder item leaf] (repeatedly 9 random-uuid)
        path [edge builder item]
        call [[owner []] [port]]
        source [[owner []] [slot]]
        address [[owner path] [slot]]
        site {:fn-id leaf :slot-id slot :uses [edge item] :callbacks [[parent port step edge]]}
        entry {:ext-name :handler :slot-id slot :via step :optional? false :captured? true}
        field {:kind :input-field :address source :name :handler :required true :origin-field-id slot :whole-bindable? true}
        graph {:items-by-binding {builder [{:id item :binding-id builder :ref-fn-id leaf}]}}
        binding {:origin-fn-id parent :binding-id edge :expression {:kind :ref :fn-id step}
                 :reference {:mode :graph-callable :capture-resolved? true}}
        analysis {:status :checked :fn-id owner :public-input {:routes {[:handler] field}}
                  :scopes {[] {:fn-id owner :bindings {call binding}} [edge] {:fn-id step} path {:fn-id leaf}}
                  :projections [{:from address :source source}]}
        leaves [{:scope-path path :target-path [slot]}]
        check #(inputs/relayed-capture? owner %1 %2 entry field)]
    (with-redefs [env/captured-readers (constantly [site])
                  surface/public-free-entries (constantly [entry])]
      (is (check graph analysis))
      (is (inputs/inherited-callable? graph analysis parent slot leaves))
      (is (not (inputs/inherited-callable? graph analysis parent slot (into leaves leaves))))
      (is (not (check (assoc-in graph [:items-by-binding builder 0 :id] (random-uuid)) analysis)))
      (is (not (check graph (assoc-in analysis [:scopes [] :bindings call :reference :capture-resolved?] false))))
      (is (not (check graph (assoc-in analysis [:projections 0 :source] address))))
      (is (not (check graph (assoc-in analysis [:scopes [edge] :fn-id] (random-uuid))))))))


(deftest shared-public-input-requires-a-resolved-callback-capture
  (let [[owner target edge port field direct nested] (repeatedly 7 random-uuid)
        call [[owner []] [port]]
        binding {:binding-id edge :expression {:kind :ref :fn-id target}
                 :reference {:mode :graph-callable :capture-resolved? true}}
        route (fn [id slot]
                {:kind :input-field :address [[owner [id]] [slot]]
                 :type :text :required true :required-now? true :whole-bindable? true})
        analysis {:status :checked :scopes {[] {:fn-id owner :bindings {call binding}} [edge] {:fn-id target}}
                  :public-input {:routes {[:direct :key] (route direct field)
                                          [:callback :key] (route edge nested)}}}
        reader {:uses [edge] :slot-id nested :callbacks [[owner port target edge]]}
        sites [{:uses [direct] :slot-id field} reader]
        recover (fn [a readers]
                  (with-redefs [env/supplied-reader-ownership (fn [& _] {:readers readers})]
                    (inputs/supplied-labels owner [{:slot-id field :ext-name :key}] a {} {})))]
    (is (= 2 (count (recover analysis sites))))
    (let [[builder item caller] (repeatedly 3 random-uuid)
          prefix [builder item]
          nested-call [[owner prefix] [port]]
          inner (assoc reader :uses [item edge] :callbacks [[caller port target edge]])
          expanded (-> analysis
                       (assoc :scopes {prefix {:fn-id caller :bindings {nested-call binding}}
                                       [builder item edge] {:fn-id target}})
                       (update-in [:public-input :routes] dissoc [:callback :key])
                       (assoc-in [:public-input :routes [:list :item :callback :key]]
                                 (assoc (route edge nested) :address [[owner [builder item edge]] [nested]])))
          expand (fn [paths]
                   (with-redefs [env/supplied-reader-ownership (fn [& _] {:readers [(first sites) inner]})]
                     (inputs/supplied-labels owner [{:slot-id field :ext-name :key}] expanded {} paths)))]
      (is (= 2 (count (expand {item {:path prefix}}))))
      (is (nil? (expand {})))
      (is (nil? (expand {item {:path [(random-uuid) item]}}))))
    (is (nil? (recover (assoc-in analysis [:scopes [] :bindings call :reference :capture-resolved?] false) sites)))
    (is (nil? (recover (assoc-in analysis [:scopes [edge] :fn-id] (random-uuid)) sites)))
    (is (nil? (recover analysis (assoc-in sites [1 :callbacks 0 1] (random-uuid)))))
    (is (nil? (recover analysis (assoc-in sites [0 :callbacks] (:callbacks reader)))))))


(deftest empty-html-children-and-hidden-attributes-need-absence-at-the-exact-native-reader
  (let [[owner outer inner child] (repeatedly 4 random-uuid)
        via [outer inner]
        hiccup (ids/fn-id "web.html" :hiccup)
        element [:union :bool :float :hiccup-raw-string :int :null :text [:list :any]]
        args {:tag :text :attrs [:union :null [:map [:union :keyword :text] :any]] :children [:list element]}
        signature {:base-fn-id hiccup
                   :argument-paths (into {} (map #(vector % [(ids/slot-id hiccup %)])) (keys args))
                   :root-entry {:fn-id hiccup :name :hiccup :namespace "web.html" :args args :return element :effects #{}}}
        attrs (ids/slot-id hiccup :attrs)
        children (ids/slot-id hiccup :children)
        hidden [[owner via] [attrs]]
        route {:kind :input-field :address [[owner via] [children]] :required false :required-now? false :whole-bindable? true}
        model {:status :checked :scopes {via {:fn-id child :signature-source signature}}
               :public-input {:routes {[:parent :child :children] route}}
               :hidden-input-addresses #{hidden}
               :input-routes [{:role :dependency-input :from hidden :via inner :source [[owner [outer]] [attrs]]}]}
        trace {:complete? true :reads (mapv (fn [id]
                                              {:origin {:kind :absent}
                                               :reader {:fn-id child :slot-id id :uses via}}) [children attrs])}
        proposals (fn [a reads]
                    (with-redefs [surface/surface-names (constantly {:names [:item]})
                                  surface/surface-entries (constantly [])
                                  surface/translate-arguments (fn [_ values] values)
                                  env/forwarding-origin-index (constantly reads)
                                  env/native-reader-slots (fn [_ reader] #{(:slot-id reader)})]
                      (inputs/omitted-html-inputs {} owner a {})))
        rows (proposals model trace)]
    (is (= {[children] [] [attrs] nil} (into {} (map (juxt :target-path :value)) rows)))
    (is (every? #(and (:value-present %) (= via (:scope-path %))) rows))
    (is (nil? (proposals (assoc-in model [:scopes via :signature-source :root-entry :effects] #{:db}) trace)))
    (doseq [changed [(assoc trace :complete? false)
                     (assoc-in trace [:reads 1 :origin :kind] :supplied)
                     (assoc-in trace [:reads 0 :reader :uses] [inner])
                     (update trace :reads pop)
                     (update trace :reads conj (first (:reads trace)))]]
      (is (nil? (proposals model changed))))))


(deftest inherited-alias-needs-the-same-direct-reader
  (let [[owner parent field port edge writer leaf slot] (repeatedly 8 random-uuid)
        site {:uses [edge] :fn-id leaf :slot-id slot :callbacks []}
        peer (assoc site :uses [writer])
        scope [owner []]
        via [scope [field]]
        local [scope [port]]
        graph {:slot-map {port {:source-slot-id field}}
               :binding-by-fn-slot {[parent field] {:id edge}
                                    [owner port] {:id writer :ref-fn-id leaf}}}
        analysis {:scopes {[] {:bindings {via {:binding-id edge :origin-fn-id parent
                                               :expression {:kind :projection :scope scope :path [port]}}
                                          local {:binding-id writer :origin-fn-id owner
                                                 :expression {:kind :ref} :reference {:mode :value}}}}
                           [writer] {:fn-id leaf}}}
        check #(#'inputs/alias-peer owner %1 {} %2 %3 site)]
    (is (= peer (check graph analysis #{site peer})))
    (is (nil? (check graph analysis #{site})))
    (is (nil? (check (assoc-in graph [:slot-map port :source-slot-id] slot) analysis #{site peer})))
    (doseq [changed [(assoc-in analysis [:scopes [writer] :fn-id] parent)
                     (assoc-in analysis [:scopes [] :bindings local :reference :mode] :callable)
                     (assoc-in analysis [:scopes [] :bindings via :expression :scope] [owner [writer]])]]
      (is (nil? (check graph changed #{site peer}))))))


(deftest forwarded-get-default-requires-the-actual-outer-nil
  (let [[owner edge leaf] (repeatedly 3 random-uuid)
        base (ids/fn-id "core.collections" :get)
        slot (ids/slot-id base :default)
        addr [[owner [edge]] [slot]]
        source [[owner []] [slot]]
        site {:uses [edge] :slot-id slot :name :default :fn-id leaf}
        route {:role :dependency-input :from addr :source source :via edge :actual-type :null :required? false}
        analysis {:input-routes [route] :hidden-input-addresses #{addr}
                  :scopes {[] {:signature-source {:base-fn-id base}
                               :bindings {source {:expression {:kind :value :value nil}}}}
                           [edge] {:fn-id leaf :signature-source {:base-fn-id base}}}}
        check #(#'inputs/inherited-default owner {} % site)]
    (is (= {:address addr} (check analysis)))
    (doseq [changed [(assoc analysis :hidden-input-addresses #{})
                     (update analysis :input-routes conj route)
                     (assoc-in analysis [:input-routes 0 :required?] true)
                     (assoc-in analysis [:scopes [] :bindings source :expression :value] false)
                     (assoc-in analysis [:scopes [edge] :signature-source :base-fn-id] owner)]]
      (is (thrown? clojure.lang.ExceptionInfo (check changed))))))


(deftest sibling-list-reads-share-the-captured-name-only-at-the-public-root
  (let [[owner port edge callback list-edge left right a b x y] (repeatedly 11 random-uuid)
        call [[owner []] [port]]
        binding {:binding-id edge :expression {:kind :ref :fn-id callback}
                 :reference {:mode :graph-callable :capture-resolved? true}}
        paths {left {:path [list-edge left]} right {:path [list-edge right]}}
        prefix [edge list-edge left]
        sibling [edge list-edge right]
        source [[owner prefix] [a]]
        target [[owner sibling] [b]]
        field {:kind :input-field :whole-bindable? true :required false :required-now? false :type :any}
        analysis {:status :checked :scopes {[] {:fn-id owner :bindings {call binding}}
                                            [edge] {:fn-id callback} prefix {:fn-id x} sibling {:fn-id y}}
                  :public-input {:routes {[:f :items :left :root] (assoc field :address source)
                                          [:f :items :right :root] (assoc field :address target)}}}
        slot {:name "root" :required false :type-fn-id (ids/primitive-fn-id :any)}
        graph {:slot-map {a slot b slot}}
        sites (mapv (fn [item id reader]
                      {:name :root :uses [edge item] :slot-id id :fn-id reader :callbacks [[owner port callback edge]]})
                    [left right] [a b] [x y])
        after (assoc analysis :public-input {:routes {[:root] (assoc field :address source)}}
                     :projections [{:from target :source source :actual-type :any :required? false}])
        recover #(inputs/captured-list-labels owner graph paths %)]
    (with-redefs [surface/public-free-entries (constantly [{:via callback :slot-id a :captured? true :ext-name :root}])
                  surface/surface-names (constantly {:names [] :accepted #{}})
                  env/captured-readers (constantly sites)]
      (let [[label projection] (recover analysis)]
        (is (= "root" (:public-name label)))
        (is (= [sibling [b] prefix [a] true]
               (mapv projection [:scope-path :target-path :projection-scope-path :projection-path :public-root]))))
      (is (= [] (recover after)))
      (doseq [changed [(assoc-in analysis [:scopes sibling :fn-id] x)
                       (assoc-in analysis [:scopes [] :bindings call :reference :capture-resolved?] false)
                       (assoc-in after [:projections 0 :source] target)
                       (assoc-in after [:projections 0 :required?] true)
                       (assoc-in after [:public-input :routes [:root] :type] :text)]]
        (is (nil? (recover changed)))))))


(deftest shared-writer-needs-every-callback-and-terminal
  (let [[owner caller port target edge slot shared direct] (repeatedly 8 random-uuid)
        call [[owner []] [port]]
        binding {:origin-fn-id caller :binding-id edge :expression {:kind :ref :fn-id target}
                 :reference {:mode :graph-callable :capture-resolved? true}}
        sites [{:uses [direct] :slot-id slot}
               {:uses [edge] :slot-id slot :callbacks [[caller port target edge]]}]
        projection {:from [[owner [edge]] [slot]] :source [[owner [edge]] [shared]]}
        analysis {:status :checked :scopes {[] {:bindings {call binding}} [edge] {:fn-id target}}
                  :projections [projection]}
        expected #{[[direct] [slot]] [[edge] [shared]]}
        check #(inputs/captured-writer? %1 owner %2 {} %3)]
    (is (check analysis sites expected))
    (is (not (check analysis (rest sites) expected)))
    (is (not (check analysis sites (disj expected [[direct] [slot]]))))
    (doseq [changed [(assoc-in analysis [:scopes [] :bindings call :reference :capture-resolved?] false)
                     (assoc-in analysis [:scopes [edge] :fn-id] (random-uuid))
                     (assoc-in analysis [:projections 0 :source] (:from projection))
                     (update analysis :projections conj projection)
                     (assoc analysis :projections [])]]
      (is (not (check changed sites expected))))))


(deftest unary-request-preserves-an-optional-argument-across-nested-required-fields
  (let [[owner input a b left right source nullable] (repeatedly 8 random-uuid)
        ring (ids/fn-id "web.ring-adapter" :ring-request-shape)
        field {:name "request" :required false :type-fn-id ring}
        original {:slot-map {source field}}
        target {:fns {owner {:input-type-fn-id input :lambda-params ["request"]}
                      nullable {:constraint [:union :null [:graphden.input/nominal (str ring)]]}}
                :fields {left (assoc field :required true) right (assoc field :type-fn-id nullable)}}
        route (fn [edge slot required]
                {:kind :input-field :address [[owner [edge]] [slot]] :type [:union :null {:uri :text}]
                 :whole-bindable? true :required required})
        analysis {:status :checked :public-input {:routes {[:a :request] (route a left false)
                                                           [:b :request] (route b right true)}}}
        readers [{:uses [a] :slot-id left} {:uses [b] :slot-id right}]
        slot (ids/slot-id owner :request)
        check (fn [model sites]
                (with-redefs [surface/public-free-entries (constantly [{:ext-name :request :slot-id source}])
                              env/supplied-reader-ownership (constantly {:readers sites})]
                  (inputs/unary-request model original {} owner analysis)))]
    (let [frame (check target readers)]
      (is (= [[slot] [slot]] (mapv :projection-path (:routes frame))))
      (is (= {:value nil} (get-in frame [:members 0 :input-default])))
      (is (= nullable (get-in frame [:slots slot :type-fn-id]))))
    (is (nil? (check target (rest readers))))
    (is (nil? (check target (assoc-in readers [0 :callbacks] [[owner left input a]]))))
    (is (nil? (check (assoc-in target [:fields slot] field) readers)))
    (is (nil? (check (assoc-in target [:fns nullable :constraint] :any) readers)))
    (is (nil? (check (assoc-in target [:fns owner :lambda-params] ["request" "default"]) readers)))))


(deftest supplied-lookup-default-stops-before-the-surrounding-literal
  (let [[owner outer inner visible] (repeatedly 4 random-uuid)
        base (ids/fn-id "core.collections" :get)
        slot (ids/slot-id base :default)
        addr [[owner [outer inner]] [slot]]
        source [[owner []] [slot]]
        leader [[owner [visible]] [slot]]
        sites [{:uses [outer inner] :slot-id slot :name :default}
               {:uses [visible] :slot-id slot :name :default}]
        route {:role :dependency-input :from addr :source source :via inner :actual-type [:list :never] :required? false}
        model {:input-routes [route] :hidden-input-addresses #{addr}
               :scopes {[] {:signature-source {:base-fn-id base}
                            :bindings {source {:expression {:kind :value :value []}}}}
                        [outer inner] {:signature-source {:base-fn-id base}}}}
        check #(#'inputs/nested-get-defaults owner {} {addr source} %1 %2 #{leader})]
    (is (= [#{leader} [{:address addr}]] (check model sites)))
    (doseq [changed [(assoc model :hidden-input-addresses #{})
                     (assoc-in model [:input-routes 0 :required?] true)
                     (assoc-in model [:scopes [] :bindings source :expression :value] [1])
                     (assoc-in model [:scopes [outer inner] :signature-source :base-fn-id] owner)]]
      (is (thrown? clojure.lang.ExceptionInfo (check changed sites))))
    (is (thrown? clojure.lang.ExceptionInfo (check model (pop sites))))
    (is (thrown? clojure.lang.ExceptionInfo (check model (assoc-in sites [0 :callbacks] [inner]))))))


(deftest rebuilt-record-must-consume-every-forwarded-read
  (let [[owner outer inner slot producer] (repeatedly 5 random-uuid)
        direct {:uses [outer] :slot-id slot}
        nested {:uses [outer inner] :slot-id slot}
        root [[owner [outer]] [slot]]
        address [[owner [outer inner]] [slot]]
        producer-address [[owner [inner]] [slot]]
        analysis {:scopes {[inner] {:bindings {producer-address {:expression {:kind :ref :fn-id producer}}}}}}
        proof {:via [inner] :fn-id producer :sites #{nested}}
        check (fn [links forwarded]
                (#'inputs/rebuilt-readers owner {} links analysis [direct nested] #{root} forwarded))]
    (is (= [#{root} nil] (check {address producer-address} proof)))
    (is (thrown? clojure.lang.ExceptionInfo (check {} proof)))
    (is (thrown? clojure.lang.ExceptionInfo (check {address root} proof)))
    (is (thrown? clojure.lang.ExceptionInfo
          (check {address producer-address} (assoc proof :fn-id (random-uuid)))))))


(deftest parsed-record-routes-require-agreement-with-inherited-reads
  (let [[owner slot edge field] (repeatedly 4 random-uuid)
        direct {:slot-id slot :name :parsed :uses []}
        nested {:slot-id field :name :parsed :uses [edge]}
        route {:kind :input-field :address [[owner [edge]] [field]]
               :whole-bindable? true :type :any :required false}
        project (fn [leaf sites]
                  (inputs/record-projections {:public-input {:routes {[:call :parsed] leaf}}}
                                             {} owner slot :parsed sites))
        [row & more] (project route [direct nested])]
    (is (empty? more))
    (is (= [[edge] [field] [] [slot]]
           (mapv row [:scope-path :target-path :projection-scope-path :projection-path])))
    (is (nil? (project route [nested])))
    (is (nil? (project route [direct])))
    (is (nil? (project route [direct nested (assoc nested :slot-id (random-uuid))])))
    (is (nil? (project (assoc route :required true) [direct nested])))
    (is (nil? (project route [direct (assoc nested :callbacks [[:unknown]])])))))


(deftest captured-record-must-reach-the-whole-typed-field
  (let [[owner caller port target edge slot field] (repeatedly 7 random-uuid)
        call [[owner []] [port]]
        binding {:origin-fn-id caller :binding-id edge :expression {:kind :ref :fn-id target}
                 :reference {:mode :graph-callable :capture-resolved? true}}
        sites [{:uses [] :slot-id slot :name :parsed}
               {:uses [edge] :slot-id field :name :parsed :callbacks [[caller port target edge]]}]
        path [:call :parsed]
        route {:kind :input-field :address [[owner [edge]] [field]]
               :whole-bindable? true :type {:args :jsonb} :required true}
        analysis {:status :checked :scopes {[] {:bindings {call binding}} [edge] {:fn-id target}}
                  :public-input {:routes {path route}}}
        check #(inputs/captured-record-projections %1 {} owner slot :parsed %2)]
    (is (= [[edge] [field] [] [slot]]
           (mapv (first (check analysis sites)) [:scope-path :target-path :projection-scope-path :projection-path])))
    (is (nil? (check analysis (rest sites))))
    (is (nil? (check analysis (assoc-in sites [1 :slot-id] (random-uuid)))))
    (doseq [changed [(assoc-in analysis [:scopes [] :bindings call :reference :capture-resolved?] false)
                     (assoc-in analysis [:public-input :routes path :type] :text)
                     (assoc-in analysis [:public-input :routes path :whole-bindable?] false)]]
      (is (nil? (check changed sites))))))


(deftest shared-required-argument-can-also-have-optional-readers
  (let [required {:type :keyword :required true :required-now? true :whole-bindable? true}
        optional (assoc required :required false :required-now? false)
        same? #'inputs/same-public-domain?]
    (is (same? [required optional] true))
    (is (same? [optional required] true))
    (is (same? [optional optional] false))
    (is (not (same? [required optional] false)))
    (doseq [patch [{:required-now? true} {:type :text} {:whole-bindable? false}]]
      (is (not (same? [required (merge optional patch)] true))))))


(deftest wrapper-labels-require-unanimous-physical-reads
  (let [[owner edge old-field new-field left right] (repeatedly 6 random-uuid)
        at [[owner [edge]] [new-field]]
        readers (mapv #(hash-map :slot-id old-field :uses [edge %]) [left right])
        projections (mapv #(hash-map :from [[owner [edge %]] [old-field]] :source at) [left right])
        route {:kind :input-field :address at :whole-bindable? true}
        analysis {:status :checked :projections projections :public-input {:routes {[:result :request] route}}}
        labels (fn [xs a] (#'inputs/wrapper-ports owner edge {:request xs} a {}))
        [label] (labels readers analysis)]
    (is (= [[edge] [new-field] "request"] ((juxt :scope-path :target-path :public-name) label)))
    (is (nil? (labels [] analysis)))
    (is (nil? (labels readers (update analysis :projections pop))))
    (is (nil? (labels (assoc-in readers [0 :callbacks] [[:nested]]) analysis)))
    (is (nil? (labels readers (assoc-in analysis [:public-input :routes [:result :request] :whole-bindable?] false))))))


(deftest filter-request-starts-at-the-first-stable-public-revision
  (let [[owner predicate slot] (repeatedly 3 random-uuid)
        events (mapv #(hash-map :created-at % :id (random-uuid) :change-id (random-uuid)) [1 2 3])
        reader {:fn-id predicate :slot-id slot}
        recover (fn [names sites history]
                  (with-redefs [revisions/closure-events (constantly history)
                                surface/surface-names (fn [_ cut] {:accepted (names cut)})
                                surface/public-free-entries (fn [_ _] [{:slot-id slot :ext-name :q}])
                                env/filter-readers (fn [cut _ _] (sites cut))]
                    (#'inputs/filter-activation {:timeline (delay {:graph identity})} #{owner} owner 1 reader 12)))
        accepted {1 #{:value} 2 #{:request} 3 #{:request}}
        reads {2 #{reader} 3 #{reader}}]
    (is (= [(second events) #{reader}] (recover accepted reads events)))
    (is (nil? (recover (assoc accepted 3 #{}) reads events)))
    (is (nil? (recover accepted (assoc reads 3 #{(assoc reader :slot-id (random-uuid))}) events)))
    (is (nil? (recover accepted reads (conj events (assoc (second events) :change-id (random-uuid))))))
    (is (nil? (recover accepted {} events)))
    (is (nil? (env/filter-readers {} owner 16385)))))


(deftest a-local-source-lasts-only-until-inheritance
  (let [[owner parent input inherited slot member writer root] (repeatedly 8 random-uuid)
        birth {:id (random-uuid) :branch-id root :created-at (java.util.Date. 1)}
        stamp (assoc birth :id (random-uuid) :created-at (java.util.Date. 2))
        ctx {:root root :projected {writer [birth]} :member-events {member [stamp]}
             :target {:fields {slot {:name "source" :required false}}
                      :fns {owner {:input-type-fn-id input} parent {:input-type-fn-id inherited}}
                      :members {input [{:slot-id (random-uuid) :position 2}]
                                inherited [{:id member :slot-id slot}]}}}
        recover (fn [c] (#'inputs/local-source c parent {:fn-id owner :target-path [slot] :id writer}))]
    (is (= {:member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position 3}
            :birth birth :stamp stamp} (recover ctx)))
    (is (nil? (recover (assoc-in ctx [:member-events member] [birth]))))
    (is (nil? (recover (assoc-in ctx [:target :fields slot :required] true))))
    (is (nil? (recover (assoc-in ctx [:target :members input 0 :slot-id] slot))))
    (is (nil? (recover (assoc-in ctx [:member-events (ids/fn-slot-id input slot)] [birth]))))))
