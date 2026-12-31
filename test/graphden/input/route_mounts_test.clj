(ns ^:serial graphden.input.route-mounts-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.method-defaults :as defaults]
    [graphden.input.read-view :as view]
    [graphden.input.route-mounts :as mounts]
    [graphden.input.stock-source :as stock]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(deftest stock-transport-retains-the-request-execution-policy
  (let [target (random-uuid)
        checked (atom [])
        deny! (fn [_ id]
                (swap! checked conj id)
                (throw (ex-info "Denied user execution" {:type :authz/forbidden})))
        context {:execute-guard deny! :allowed-effects #{:db :raw-sql}}
        inputs {:request :value}]
    (binding [runtime/*allowed-effects* #{:db :network}]
      (is (= [inputs #{:db}]
             (#'mounts/invoke-server-transport context
                                               (fn [value _] [value runtime/*allowed-effects*])
                                               inputs)))
      (is (empty? @checked))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Denied user execution"
            (#'mounts/invoke-server-transport context
                                              (fn [value ctx] (runtime/execute ctx target value))
                                              inputs)))
      (is (= [target] @checked)))))


(deftest stored-transport-isolates-command-results-across-requests
  (let [writes (atom 0)
        operation {:target-id (random-uuid) :effects #{:db} :input-key :same-command}
        ctx (runtime/defer-handler-call-cache {})
        run (fn [_ context]
              (let [execute #(eager/invoke-compiled operation (fn [_] (swap! writes inc))
                                                    (eager/invocation-context context))]
                [(execute) (execute)]))]
    (is (= [1 1] (#'mounts/invoke-server-transport ctx run {})))
    (is (= [2 2] (#'mounts/invoke-server-transport ctx run {})))))


(defn- checked-handler
  [owner target parameters]
  (let [scope [(random-uuid)]
        port (random-uuid)
        native (ids/fn-id "example" :write-entry)
        args '{:map [:union :null [:map a :any]] :key :any :value :any}
        paths (into {} (map #(vector % [(ids/slot-id native %)])) (keys args))
        source {:base-fn-id native :argument-paths paths
                :root-entry {:fn-id native :namespace "example" :name :write-entry :map-key-arg :key
                             :args args :return :any :effects #{}}}
        address [[owner scope] [port]]]
    {:fn-id owner
     :closures {address {:raw-envelope-parameters parameters}}
     :scopes {scope {:signature-source source
                     :bindings {[[owner scope] (:key paths)] {:expression {:kind :value :value "handler"}}
                                [[owner scope] (:value paths)] {:reference {:mode :projection :source address}}
                                address {:reference {:mode :graph-callable}
                                         :expression {:fn-id target}}}}}}))


(deftest mounted-handler-uses-the-checked-envelope-and-the-branch-backend
  (doseq [parameters [[:storage-query :request] [:storage-query :fn-id :request] [:default :request]]]
    (let [owner (random-uuid)
          target (random-uuid)
          analysis (checked-handler owner target parameters)
          handler (with-meta identity #:graphden.executor{:fn-id target :lambda-params parameters})
          backend (constantly :branch)
          middleware (Object.)
          application-request {:request-method :post :uri "/run" :body "original"}
          method-request (assoc application-request :body "changed" :storage-query :untrusted
                                :fn-id (random-uuid) :default :untrusted)
          original ["/run" {"POST" {"handler" handler} "middleware" middleware}]]
      (with-redefs [owned/owned-fn-id? #{owner target}]
        (let [abis (#'mounts/method-handler-abis analysis)
              [path method-entries] (#'mounts/attach-method-envelope owner abis backend original)
              mounted (get-in method-entries ["POST" "handler"])]
          (is (= [[target parameters]] abis))
          (is (= "/run" path))
          (is (identical? middleware (get method-entries "middleware")))
          (is (= (meta handler) (meta mounted)))
          (is (thrown? clojure.lang.ExceptionInfo (mounted method-request)))
          (with-bindings {#'mounts/*application-request* application-request}
            (is (= (cond-> {:request application-request}
                     (some #{:storage-query} parameters) (assoc :storage-query backend))
                   (mounted method-request))))
          (is (= {:request :direct} (handler {:request :direct}))))))))


(deftest only-an-authenticated-method-handler-can-consume-the-branch-envelope
  (let [owner (random-uuid)
        target (random-uuid)
        analysis (checked-handler owner target [:storage-query :request])
        request-handler (with-meta identity #:graphden.executor{:fn-id target :lambda-params [:request]})
        map-handler (with-meta identity #:graphden.executor{:fn-id target :lambda-params [:storage-query :request]})]
    (with-redefs [owned/owned-fn-id? #{owner}]
      (is (nil? (#'mounts/method-handler-abis analysis))))
    (with-redefs [owned/owned-fn-id? #{target}]
      (is (nil? (#'mounts/method-handler-abis analysis))))
    (with-redefs [owned/owned-fn-id? #{owner target}]
      (let [abis (#'mounts/method-handler-abis analysis)]
        (is (nil? (#'mounts/method-handler-abis (assoc analysis :closures {}))))
        (is (thrown? clojure.lang.ExceptionInfo
              (#'mounts/attach-method-envelope owner abis identity ["/run" {:post {:handler request-handler}}])))
        (is (thrown? clojure.lang.ExceptionInfo
              (#'mounts/attach-method-envelope owner abis identity
                                               ["/run" {:post {:handler map-handler} :get {:handler map-handler}}])))))))


(deftest handler-specific-parameters-are-never-populated-from-the-method-request
  (doseq [parameters [[:branch-row :request :default] [:request :default :target-fn-id]
                      [:custom-filter :request :optional-field :default]]]
    (let [owner (random-uuid)
          target (random-uuid)
          request {:uri "/items/42"}
          handler (with-meta identity #:graphden.executor{:fn-id target :lambda-params parameters})]
      (with-redefs [owned/owned-fn-id? #{owner target}]
        (let [abis (#'mounts/method-handler-abis (checked-handler owner target parameters))
              [_ mounted-methods] (#'mounts/attach-method-envelope owner abis nil ["/:id" {"delete" {"handler" handler}}])
              run (get-in mounted-methods ["delete" "handler"])]
          (is (= [[target parameters]] abis))
          (is (thrown? clojure.lang.ExceptionInfo (run {})))
          (with-bindings {#'mounts/*application-request* request}
            (is (= {:request request} (run (zipmap parameters (repeat :untrusted)))))))))))


(deftest method-envelope-requires-a-distinct-request-parameter
  (let [owner (random-uuid)
        target (random-uuid)]
    (with-redefs [owned/owned-fn-id? #{owner target}]
      (doseq [parameters [[:request] [:request :request] [:storage-query :default] [:request "other"]]]
        (is (nil? (#'mounts/method-handler-abis (checked-handler owner target parameters))))))))


(deftest each-authenticated-handler-in-a-merged-route-receives-its-own-envelope
  (let [[owner bound-update delete] (repeatedly 3 random-uuid)
        put-parameters [:request :default]
        delete-parameters [:storage-query :request]
        analysis (assoc (merge-with merge
                                    (dissoc (checked-handler owner bound-update put-parameters) :fn-id)
                                    (dissoc (checked-handler owner delete delete-parameters) :fn-id))
                        :fn-id owner)
        put-handler (with-meta identity #:graphden.executor{:fn-id bound-update :lambda-params put-parameters})
        delete-handler (with-meta identity #:graphden.executor{:fn-id delete :lambda-params delete-parameters})
        route ["/:type/:id" {:get {:handler identity} :put {:handler put-handler} :delete {"handler" delete-handler}}]
        request {:uri "/ns/42"}
        backend (constantly :branch)]
    (with-redefs [owned/owned-fn-id? #{owner bound-update delete}]
      (let [abis (#'mounts/method-handler-abis analysis)
            [_ method-entries] (#'mounts/attach-method-envelope owner abis backend route)]
        (is (= #{[bound-update put-parameters] [delete delete-parameters]} (set abis)))
        (is (identical? identity (get-in method-entries [:get :handler])))
        (with-bindings {#'mounts/*application-request* request}
          (is (= {:request request} ((get-in method-entries [:put :handler]) {})))
          (is (= {:request request :storage-query backend} ((get-in method-entries [:delete "handler"]) {}))))
        (is (thrown? clojure.lang.ExceptionInfo
              (#'mounts/attach-method-envelope owner abis backend (update route 1 dissoc :put))))))))


(deftest stock-factories-share-only-authorized-code
  (let [target (random-uuid)
        cache (atom {})
        base {:native identity}
        frozen (atom {:fns {target {:id target}} :bindings {:literal {:value [1]}}
                      :members {target [{:id (random-uuid) :position 1} {:id (random-uuid) :position 0}]}})
        collected (atom [])
        compiled-count (atom 0)
        policy (with-meta (fn [storage]
                            (swap! collected conj storage)
                            (when (= :denied storage)
                              (throw (ex-info "Denied" {}))))
                 {::stock/factories cache})
        mount (fn [branch occurrence native authorize!]
                (#'mounts/prepare-factory {:base-fns native :storage branch} branch authorize!
                                          {:target target :number occurrence}
                                          (fn [occ input] [(:number occ) input]) nil true))]
    (with-redefs [view/collect (fn [storage _ authorize!]
                                 (authorize! storage)
                                 (assoc @frozen :snapshot-id (random-uuid)))
                  compiled/compile-boot-stored (fn [_ _ _]
                                                 {:analysis {:fn-id target :public-input (swap! compiled-count inc)}
                                                  :invoke identity})
                  runtime/defer-handler-call-cache identity
                  runtime/execute (fn [ctx _ input] [(:storage ctx) input])]
      (is (= [:main [1 1]] ((mount :main 1 base policy))))
      (swap! frozen update-in [:members target] (comp vec reverse))
      (is (= [:child [2 1]] ((mount :child 2 base policy))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Denied" (mount :denied 3 base policy)))
      (is (= [:main :child :denied] @collected))
      (is (= 1 @compiled-count))
      (swap! frozen assoc-in [:bindings :literal :value] '(1))
      (is (= [:child [4 2]] ((mount :child 4 base policy))))
      (swap! frozen assoc :markers {:private {}})
      (is (= [:child [5 3]] ((mount :child 5 base policy))))
      (is (= [:child [6 4]] ((mount :child 6 (with-meta base {:change true}) policy))))
      (is (= [:child [7 5]] ((mount :child 7 base (with-meta policy {})))))
      (is (= [:child [8 6]] ((mount :child 8 base (with-meta policy {})))))
      (is (= [:child [9 7]] ((mount :child 9 base policy))))
      (swap! frozen update-in [:members target] (fn [[a b]] [(assoc a :position 1) (assoc b :position 0)]))
      (is (= [:child [10 8]] ((mount :child 10 base policy)))))))


(deftest method-defaults-require-the-original-native-switch-and-selector
  (let [owner (random-uuid)
        root (ids/fn-id "test.codec" :decode)
        slot (ids/slot-id root :flag)
        selector-id (ids/fn-id "example" :select)
        args {:envelope :any :preferred :any :secondary :any :fallback :any}
        carrier [[owner []] [(random-uuid)]]
        closure {:raw-envelope-parameters [:request :flag] :call-sites [{:target carrier}]}
        edge (random-uuid)
        address [[owner []] [slot]]
        field (fn [key] [[owner [edge]] [(ids/slot-id selector-id key)]])
        scopes {[] {:signature-source {:base-fn-id root :argument-paths {:flag [slot]}}
                    :bindings {address {:host-selector? true :expected-type :bool :binding-id edge
                                        :expression {:kind :ref :fn-id selector-id}}}}
                [edge] {:signature-source {:base-fn-id selector-id
                                           :argument-paths (update-vals (zipmap (keys args) (keys args)) #(vector (ids/slot-id selector-id %)))
                                           :root-entry {:fn-id selector-id :namespace "example" :name :select
                                                        :collection-op :select-envelope :args args :return :any :effects #{}}}
                        :bindings {(field :envelope) {:expression {:kind :projection :scope (first carrier) :path (second carrier)}}
                                   (field :preferred) {:expression {:kind :value :value :flag}}
                                   (field :secondary) {:expression {:kind :value :value slot}}
                                   (field :fallback) {:expression {:kind :value :value nil}}}}}
        options (fn [value]
                  (defaults/switches {:decode {:namespace "test.codec"
                                               :args {:flag {:required false :type :bool :value value}}}}))
        check #(defaults/envelope (options true) % closure)]
    (is (= {:flag true} (check scopes)))
    (is (nil? (check (update-in scopes [[edge] :signature-source :root-entry] dissoc :collection-op))))
    (is (= {:flag false} (defaults/envelope (options false) scopes closure)))
    (is (nil? (defaults/envelope {} scopes closure)))
    (is (nil? (check (assoc-in scopes [[] :signature-source :base-fn-id] (random-uuid)))))
    (is (nil? (check (assoc-in scopes [[] :bindings address :host-selector?] false))))
    (is (nil? (check (assoc-in scopes [[edge] :bindings (field :fallback) :expression :value] false))))
    (is (nil? (check (assoc-in scopes [[edge] :bindings (field :secondary) :expression :value] (random-uuid)))))
    (is (nil? (check (assoc-in scopes [[edge] :bindings (field :envelope) :expression :path] [(random-uuid)]))))))


(deftest a-mounted-request-is-a-whole-public-input-of-the-handler
  (let [handler (random-uuid)
        field (random-uuid)
        row {:kind :input-field :whole-bindable? true :origin-field-id field :address [[handler []] [field]]}
        read-path #(#'mounts/application-request-path {:public-input {:routes {[:request] %}}} handler)]
    (is (= [:request] (read-path row)))
    (doseq [bad [(assoc row :whole-bindable? false) (assoc-in row [:address 0 0] (random-uuid))
                 (assoc-in row [:address 1] [(random-uuid)]) (assoc-in row [:address 0 1] [(random-uuid)])]]
      (is (thrown? clojure.lang.ExceptionInfo (read-path bad))))))


(deftest only-registered-list-constructors-can-assemble-mounts
  (let [id (random-uuid)
        signature {:fn-id id :collection-op :build-list :constructor-kind :lists :forwards-arg :items}
        constructors #(#'mounts/list-constructors (with-meta {} {::owned/native-signatures {id %}}))]
    (is (= {id :items} (constructors signature)))
    (let [join {:fn-id id :collection-op :join-lists :args {:colls [:list [:list :any]]}}]
      (is (= {id :colls} (constructors join)))
      (is (empty? (constructors (dissoc join :args))))
      (is (empty? (constructors (assoc join :fn-id (random-uuid))))))
    (doseq [bad [(assoc signature :fn-id (random-uuid)) (dissoc signature :collection-op)
                 (assoc signature :forwards-arg :other) (dissoc signature :constructor-kind)]]
      (is (empty? (constructors bad))))))


(deftest extending-the-registry-preserves-only-authorized-unchanged-factories
  (let [id (random-uuid)
        source {:fns {id {:name "operation"}}}
        signature {:fn-id id :effects #{}}
        switches (Object.)
        entry {:trusted {id {:impl identity :signature signature}} :switches switches}
        base (with-meta {:operation identity :other inc}
               {::owned/native-signatures {id signature} ::defaults/switches switches})
        valid? (fn [runtime] (#'mounts/same-runtime? runtime source entry))]
    (with-redefs [owned/owned-impl? (constantly true)]
      (is (valid? base))
      (is (valid? (assoc base :another dec)))
      (is (not (valid? (assoc base :operation inc))))
      (is (not (valid? (vary-meta base assoc ::defaults/switches (Object.)))))
      (is (not (valid? (vary-meta base assoc ::owned/native-signatures {id (into {} signature)}))))
      (is (not (valid? (vary-meta base dissoc ::owned/native-signatures)))))
    (with-redefs [owned/owned-impl? (constantly false)]
      (is (not (valid? base))))))


(deftest ring-mounts-follow-checked-ports-on-arbitrary-owners
  (let [[handler router backend root] (repeatedly 4 random-uuid)
        [router-field routes-field storage-field other] (repeatedly 4 random-uuid)
        labels {router-field {:name "func"} routes-field {:name "routes"}
                storage-field {:name "storage-query"} other {:name "func"}}
        wire (fn [id port target]
               {:id (ids/binding-id id port) :fn-id id :target-path [port] :scope-path []
                :expression-kind "ref" :ref-fn-id target})
        mount (wire router routes-field root)
        route (wire handler router-field router)
        query (wire handler storage-field backend)
        options (fn [edges]
                  (with-redefs [view/authorized-fields (fn [_ _ _] labels)
                                view/owner-bindings (fn [_ owner _] (get {handler edges router [mount]} owner))]
                    (#'mounts/application-options nil nil handler)))]
    (is (= {:router router :router-port router-field :storage-port storage-field :backend backend :mount-root root :mount-binding (:id mount)}
           (options [route query])))
    (is (nil? (:backend (options [route]))))
    (is (nil? (options [query])))
    (is (nil? (options [(assoc route :expression-kind "project" :ref-fn-id nil)])))
    (doseq [edges [[route route] [route (wire handler other router)] [(assoc route :fn-id root)] [(assoc query :id (random-uuid)) route]
                   [(assoc route :resolver-fn-id (random-uuid))]]]
      (is (thrown? clojure.lang.ExceptionInfo (options edges))))))


(deftest route-lists-follow-parent-chains-without-treating-method-maps-as-groups
  (let [[leaf wrapper method loop-id] (repeatedly 4 random-uuid)
        list-id (random-uuid)
        rows {leaf {:parent-ids [wrapper]} wrapper {:parent-ids [list-id]} list-id {}
              method {:parent-ids []} loop-id {:parent-ids [loop-id]}}]
    (with-redefs [view/authorized-functions (fn [_ ids _] (select-keys rows ids))]
      (is (= #{leaf} (#'mounts/list-descendants nil nil #{leaf method loop-id} #{list-id}))))))


(deftest joined-mounts-splice-groups-without-flattening-route-vectors
  (let [first-route ["/a" {:get :a}]
        second-route ["/b" {:get :b}]
        tree {:join? true :children [{:group :first :children [{:target first-route}]}
                                     {:group :empty :children []}
                                     {:group :second :children [{:target second-route}]}]}]
    (is (= [first-route second-route] (mounts/route-values tree :target)))))


(deftest factory-compilation-uses-the-authorized-snapshot-after-release
  (let [events (atom [])
        target (random-uuid)
        source {:fns {target {:id target}}}]
    (with-redefs [view/collect (fn [_ id authorize!]
                                 (authorize! id)
                                 source)
                  compiled/compile-boot-stored (fn [_ frozen id]
                                                 (is (= source frozen))
                                                 (swap! events conj [:compile id])
                                                 {:analysis {:public-input {}} :invoke identity})
                  runtime/defer-handler-call-cache identity
                  runtime/execute (fn [_ id _] (swap! events conj [:execute id]))]
      (let [build (#'mounts/collect-factory {} :snapshot #(swap! events conj [:read %])
                                            {:target target} (constantly {}) nil true)]
        (is (= [[:read target]] @events))
        (swap! events conj :release)
        (let [factory (build)]
          (is (= [[:read target] :release [:compile target]] @events))
          (is (= [[:read target] :release [:compile target] [:execute target]] (factory))))))))


(deftest branch-router-groups-reads-inside-its-own-snapshot
  (let [store (Object.)
        policy (constantly nil)
        handler (random-uuid)
        events (atom [])]
    (with-redefs [stock/with-snapshot (fn [_ f] (f store policy))
                  view/with-application-reads (fn [storage authorize! f]
                                                (swap! events conj [:start storage authorize!])
                                                (let [build (f storage authorize!)]
                                                  (swap! events conj :end)
                                                  build))
                  mounts/prepare-application-in-snapshot (fn [_ storage authorize! root _]
                                                           (swap! events conj [:prepare storage authorize! root])
                                                           #(swap! events conj :build))]
      (is (= [[:start store policy] [:prepare store policy handler] :end :build]
             (mounts/prepare-stock-application {} handler))))))
