(ns ^:serial graphden.input.allocated-callback-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.interface :as interface]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as rt]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-allocated-callbacks :as allocated]
    [graphden.input.source-callable-entries :as entries]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-public-routes :as public-routes]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snap]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]))


(defn- compile-source
  [root forms funcs]
  (let [natives (into {} (keep (fn [{:keys [name] :as f}]
                                 (when-let [impl (funcs name)]
                                   [name (merge f (if (map? impl) impl {:impl impl}))]))) forms)
        _ (doseq [[name f] natives] (registry/record-rich-types! (ids/fn-id (:namespace f) name) name f))
        prepared (parse/prepare-module forms {} {})
        rows (parse/parse-prepared-module prepared)
        g (group-by :kind rows)
        raw {:fns (:fn g) :slots (:slot g) :fn-slots (:fn-slot g) :bindings (:binding g) :list-items (:binding-list-item g)}
        graph (lookups/build-lookups raw)
        roots (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
        impls (into {} (map (fn [[name f]] [(ids/fn-id (:namespace f) name) (:impl f)])) natives)
        old (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
        legacy-call #(interface/execute-with-named-args {:compiled-registry (atom old) :graph-cache (atom raw)} root %)
        result (cert/verify-plan prepared forms {:legacy-graph graph} roots)
        pkg (:package result)]
    {:impls impls :graph graph :roots roots :old old :raw raw :prepared prepared
     :legacy-call legacy-call :result result :pkg pkg :root root}))


(defn- compile-staged
  [n pkg root roots impls entry proposal]
  (let [legacy {:namespace n :fns [(dissoc (:source entry) :namespace :source-file)]}
        text (pr-str (assoc legacy :input-format 2 :fns [(dissoc proposal :namespace :source-file)]))]
    (execution/compile-staged-module pkg root roots impls
                                     {:legacy-module legacy :bytes (String/.getBytes ^String text "UTF-8")
                                      :sha256 (ids/digest-hex "SHA-256" text)
                                      :visible-fn-ids (set (keys (:declarations pkg)))})))


(defn- check-allocation
  [variant]
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [n "test.callable.owner"
          id (partial ids/fn-id n)
          generic? (contains? #{:generic :linked :incompatible} variant)
          ft (case variant :generic [:fn {:arg 'b} 'c] (:linked :incompatible) [:fn {:arg 'b} 'b] [:fn {:arg :text} :text])
          input (if generic? :handler :function)
          reader (fn [value] (cond-> {:x {:value value}} (not generic?) (assoc :function {:as :handler :type ft})))
          public {:type :any :required false}
          optional {:type :bool :required false}
          observed (atom [])
          seen (atom [])
          forms (mapv #(assoc % :namespace n)
                      (cond-> [{:name :observe :args {:x public :arg :text} :return-type (if (= variant :incompatible) :int :text) :effects #{:time}}
                               {:name :call :args {input ft :x :text} :return-type :text}
                               {:name :pair :args {:left :text :right :text :x public :demand optional} :return-type [:list :text]}
                               (cond-> {:name :cb :parent :observe :lambda-params [:arg]}
                                 (= :sibling variant) (assoc :args {:x {:as :ticket}}))
                               {:name :read :parent :call :args (reader "inner")}
                               {:name :other :parent :call :args (reader "second")}
                               {:name :root :parent :pair :args (cond-> {:handler :cb :left :read
                                                                         :right (case variant :one {:value "right"} :distinct :other :read)}
                                                                  (= :sibling variant) (assoc :ticket :produce))}]
                        (= :sibling variant)
                        (conj {:name :produce :args {} :return-type :text :effects #{:time}})
                        (#{:incoming :conflict} variant)
                        (into [{:name :pass :args (cond-> {:body :any :x public :demand optional}
                                                    (= :conflict variant) (assoc :extra {:type :any :required false})) :return-type :any}
                               {:name :caller :parent :pass :args (cond-> {:body :root}
                                                                    (= :conflict variant)
                                                                    (assoc :extra :foreign-read :foreign-x {:value "physical"}))}
                               {:name :grandparent :parent :pass :args {:body :caller}}])
                        (= :conflict variant)
                        (conj {:name :foreign-read :parent :observe :args {:x {:as :foreign-x} :arg {:value "unused"}}})))
          funcs {:observe (fn [a _]
                            (let [x (rt/resolve-arg a :x) arg (rt/resolve-arg a :arg)]
                              (swap! observed conj [:callback x arg])
                              (if (= variant :incompatible) (count arg) (str x "/" arg))))
                 :call (fn [a _]
                         (let [func (rt/resolve-arg a input) x (rt/resolve-arg a :x)]
                           (swap! seen conj func)
                           (swap! observed conj [:reader x])
                           (func "pos")))
                 :produce (fn [_ _] (swap! observed conj :produce) "computed")
                 :pass (fn [a _] (rt/resolve-arg a :body))
                 :pair (fn [a _]
                         (if (rt/resolve-arg a :demand) (mapv #(rt/resolve-arg a %) [:left :right]) []))}
          {:keys [impls graph roots old raw prepared legacy-call result pkg root]} (compile-source (id :root) forms funcs)
          entry (get-in pkg [:closure-baselines root])
          original (first (filter #(= (id :cb) (:ref-fn-id %)) (get-in graph [:bindings-by-fn root])))
          source (:proposed entry)
          [initializer] (filter #(= [:ref :test.callable.owner/cb] (get-in source [:bind %])) (keys (:input source)))
          anchor (when initializer (ids/slot-id root initializer))]
      (cond
        (= :incompatible variant) (is (some? (get-in result [:blocked root])))
        (= :conflict variant)
        (let [args {:x "outside" :demand true}
              caller-call #(interface/execute-with-named-args {:compiled-registry (atom old) :graph-cache (atom raw)} (id :caller) args)]
          (is (= ["outside/pos" "outside/pos"] (executor/with-fresh-call-cache #(legacy-call args))))
          (is (= ["physical/pos" "physical/pos"] (executor/with-fresh-call-cache caller-call)))
          (is (some? (get-in result [:blocked root]))))
        :else (is (empty? (:blocked result)) (:blocked result)))
      (when generic?
        (let [physical (:slot-id original)
              fk (get-in graph [:slot-map physical :type-fn-id])
              writer (first (filter #(= physical (:slot-id %)) (bindings/collect-env-bindings root graph)))
              forged (assoc-in graph [:fn-map fk :constraint] [:fn {:arg 'b} :bool])]
          (is (= ft (get-in graph [:fn-map fk :constraint])))
          (is (= original (:row (routes/callable-writer graph root writer))))
          (is (nil? (routes/callable-writer forged root writer)))
          (is (nil? (routes/callable-writer (assoc-in graph [:slot-map physical :type-fn-id] (ids/primitive-fn-id :text))
                                            root writer)))))
      (when (= :incoming variant)
        (let [indexed (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
              physical (ids/slot-id (id :pass) :body)
              p1 (ids/binding-id (id :caller) physical)
              p2 (ids/binding-id (id :grandparent) physical)
              source-index (assoc prepared :graphden.input.source-legacy-readers/frozen-roots roots)
              frames (set (entries/named-value-frames source-index root indexed))
              changed (assoc-in indexed [:binding-by-fn-slot [(id :caller) physical] :ref-fn-id] (id :other))
              grandparent (id :grandparent)
              grandcall (execution/compile-package pkg grandparent roots impls)]
          (is (= #{[root []] [(id :caller) [p1]] [grandparent [p2 p1]]} frames))
          (is (nil? (entries/named-value-frames source-index root changed)))
          (is (= ["outside/pos" "outside/pos"]
                 (executor/with-fresh-call-cache
                   #(interface/execute-with-named-args {:compiled-registry (atom old) :graph-cache (atom raw)}
                                                       grandparent {:x "outside" :demand true}))))
          (is (= ["outside/pos" "outside/pos"]
                 (executor/with-fresh-call-cache #((:invoke grandcall) {:body {:body {:x "outside" :demand true}}} {}))))))
      (is (= (when-not (#{:incompatible :conflict} variant) :authored-source-equivalent) (:verification entry)))
      (is (= #{:x :demand} (:accepted (surface/surface-names root graph))))
      (when entry
        (let [tables (select-keys (:context (snap/freeze-invocation pkg root roots)) [:fns :fields :members :bindings])
              observed-row (get-in tables [:bindings (:id original)])
              frozen (context/build-context tables)
              stage #(compile-staged n pkg root roots impls entry %)
              trusted (into {} (map (fn [[uuid impl]] [uuid {:signature (get roots uuid) :impl impl}])) impls)
              ordinary (execution/compile-package pkg root roots impls)
              staged (stage source)
              cold (compiled/compile-stored frozen root trusted)
              programs [ordinary staged cold]
              ports (case variant :one [:left] [:left :right])
              writer (get-in tables [:fields anchor])]
          (is (= [(:id original) root [] [anchor] (id :cb)]
                 ((juxt :id :fn-id :scope-path :target-path :ref-fn-id) observed-row)))
          (is (= (get-in graph [:slot-map (:slot-id original) :type-fn-id]) (:type-fn-id writer)))
          (when generic?
            (is (= ft (get-in source [:input initializer :type])))
            (doseq [changed [[:fn {:arg 'b} :bool] [:fn {:arg 'b} 'c #{}] [:secret ft]]]
              (is (thrown? clojure.lang.ExceptionInfo (stage (assoc-in source [:input initializer :type] changed)))))
            (doseq [program programs]
              (let [analysis (:analysis program)
                    locations (for [[address binding] (get-in analysis [:public-input :bindings])
                                    :when (= [[root []] [anchor]] (get-in binding [:reference :source]))] address)
                    scoped (filter #(and (= [(:slot-id original)] (:path %))
                                         (= :field-read (:trigger %))) (:obligations analysis))]
                (is (= 2 (count locations)))
                (is (every? #(= :checked (get-in analysis [:proofs % :status])) locations))
                (is (= (if (= :linked variant) 0 2) (count scoped)))
                (is (every? #(= [:fn {:arg :text} :text :any :unknown] (:expected-type %)) scoped)))))
          (is (= (mapv #(vector % :handler) ports)
                 (sort (keep (fn [[key v]] (when (= [:project [initializer]] v) key)) (:bind source)))))
          (if (= :sibling variant)
            (let [[sibling] (filter #(= [:ref :test.callable.owner/produce] (get-in source [:bind %])) (keys (:input source)))]
              (is (some? sibling))
              (is (= [:project [sibling]] (get-in source [:bind [initializer :ticket]]))))
            (is (= [:project [:x]] (get-in source [:bind [initializer :x]]))))
          (is (nil? (:source-scoped-references frozen)))
          (is (= :unverified-staged-declaration
                 (try (stage (update source :bind dissoc [initializer (if (= :sibling variant) :ticket :x)])) nil
                      (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
          (doseq [args [{} {:demand false} {:demand true} {:demand true :x nil} {:demand true :x false} {:demand true :x "public"}]
                  invoke (into [legacy-call] (map (fn [program] #((:invoke program) % {}))) programs)]
            (reset! observed [])
            (reset! seen [])
            (let [x (if (= :sibling variant) "computed" (:x args))
                  result (str x "/pos")
                  demand? (:demand args)
                  expected (if demand? [result (if (= variant :one) "right" result)] [])
                  events (cond-> (if (= :sibling variant)
                                   [[:reader "inner"] :produce [:callback x "pos"]]
                                   [[:reader "inner"] [:callback x "pos"]]) (= :distinct variant) (into [[:reader "second"] [:callback x "pos"]]))]
              (is (= expected (executor/with-fresh-call-cache #(invoke args))))
              (is (= (if demand? events []) @observed))
              (when (and demand? (= :distinct variant))
                (is (= 2 (count @seen)))
                (is (identical? (first @seen) (second @seen))))))
          (is (= :execution-error/unknown-arg-name
                 (try (legacy-call {:handler identity}) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          (doseq [program programs]
            (is (= :unknown-input-field
                   (try ((:invoke program) {:handler identity} {}) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))))))


(deftest scoped-polymorphic-callback-retains-its-physical-type-and-readers
  (doseq [variant [:generic :linked :incompatible]]
    (testing (name variant) (check-allocation variant))))


(deftest original-callable-retains-one-owner-cell
  (doseq [variant [:one :same :distinct :incoming :sibling :conflict]]
    (testing (name variant) (check-allocation variant))))


(deftest native-stores-a-polymorphic-identity-with-its-scoped-argument-and-result
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [n "test.callable.stored"
          id (partial ids/fn-id n)
          ft [:fn {:arg 'b} 'c]
          forms (mapv #(assoc % :namespace n)
                      [{:name :pass :args {:body :any} :return-type :any}
                       {:name :store :args {:handler ft :tag :text} :return-type :any}
                       {:name :identity-value :args {:request 'a} :return-type 'a :effects #{:time}}
                       {:name :callback :parent :identity-value :lambda-params [:request]}
                       {:name :reader :parent :store :args {:tag {:value "stored"}}}
                       {:name :root :parent :pass :args {:body :reader :handler :callback}}])
          observed (atom [])
          values [nil false 42 "request" {:extra false}]
          funcs {:store (fn [a _] {:handler (rt/resolve-arg a :handler)})
                 :identity-value (fn [a _] (let [x (rt/resolve-arg a :request)] (swap! observed conj x) x))
                 :pass (fn [a _]
                         (let [{:keys [handler]} (rt/resolve-arg a :body)]
                           [@observed (mapv handler values)]))}
          {:keys [impls roots legacy-call result pkg root]} (compile-source (id :root) forms funcs)
          entry (get-in pkg [:closure-baselines root])]
      (is (empty? (:blocked result)) (:blocked result))
      (is (= :authored-source-equivalent (:verification entry)))
      (is (= [[] values] (executor/with-fresh-call-cache #(legacy-call {}))))
      (is (= values @observed))
      (when entry
        (let [tables (select-keys (:context (snap/freeze-invocation pkg root roots)) [:fns :fields :members :bindings])
              trusted (into {} (map (fn [[uuid impl]] [uuid {:signature (get roots uuid) :impl impl}])) impls)
              cold #(compiled/compile-stored (context/build-context %) root trusted)]
          (is (= :unproved-closure-contract
                 (try (cold (update-in tables [:fns (id :callback)] dissoc :lambda-params)) nil
                      (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
          (doseq [program [(execution/compile-package pkg root roots impls)
                           (compile-staged n pkg root roots impls entry (:proposed entry))
                           (cold tables)]]
            (let [[closure & others] (vals (get-in program [:analysis :closures]))
                  [_ {:keys [request]} result-type effects] (:callable-type closure)]
              (is (empty? others))
              (is (= [:request] (:parameters closure)))
              (is (symbol? request))
              (is (= request result-type))
              (is (= #{:time} effects)))
            (reset! observed [])
            (is (= [[] values] (executor/with-fresh-call-cache #((:invoke program) {} {}))))
            (is (= values @observed))))))))


(deftest original-route-keeps-its-writers-and-derived-reader-identities
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})
            types/*type-aliases-override* (atom {:keyword-or-text [:union :keyword :text]})]
    (let [n "app.common.tests"
          owner (ids/fn-id n :_t-get-route)
          callback (ids/fn-id n :_t-echo-handler)
          forms (into [] (mapcat (fn [[path names]] (fixtures/declarations (str "packages/" path "/fns.edn") names)))
                      [["core/refinements" #{:keyword-or-text}] ["core/collections" #{:assoc :assoc-empty :assoc-fn :list}]
                       ["core/logic" #{:const}] ["app-base/common" #{:assoc-handler :method-map :route}]
                       ["app-base/routes-method" #{:get-route}] ["app-base/tests" #{:_t-echo-handler :_t-get-route}]])
          prove allocated/retained-read?
          alias-read (atom nil)
          {:keys [impls roots legacy-call graph result pkg]}
          (with-redefs [allocated/retained-read?
                        (fn [before after certs callables prior replacement]
                          (let [accepted (prove before after certs callables prior replacement)]
                            (when (and accepted (nil? (certs (:address prior))))
                              (reset! alias-read [before after certs callables prior replacement]))
                            accepted))]
            (compile-source owner forms (select-keys @fixtures/web-base-definitions [:assoc :const :list])))
          entry (get-in pkg [:closure-baselines owner])]
      (is (= :authored-source-equivalent (:verification entry)) (:blocked result))
      (is (some? @alias-read))
      (when-let [[before after certs callables prior replacement] @alias-read]
        (let [address (:address prior)
              scope-path (second (:scope prior))
              keypath [:scopes scope-path :bindings address]
              source (get-in after (conj keypath :reference :source))
              accepted? #(boolean (prove before %1 %2 callables prior %3))]
          (is (false? (accepted? after (assoc-in certs [source ::allocated/native-slots] #{}) replacement)))
          (is (false? (accepted? (assoc-in after (conj keypath :binding-id) (random-uuid)) certs replacement)))
          (is (false? (accepted? (assoc-in after (conj keypath :reference :source) [[owner []] [(random-uuid)]]) certs replacement)))
          (is (false? (accepted? after certs (assoc replacement :additional-types [:text]))))
          (is (false? (accepted? after certs (assoc replacement :expected-type :any))))))
      (when entry
        (let [tables (select-keys (:context (snap/freeze-invocation pkg owner roots)) [:fns :fields :members :bindings])
              original (get-in graph [:bindings-by-fn owner])
              literal (some #(when (= "/t" (:value %)) %) original)
              handler (some #(when (= callback (:ref-fn-id %)) %) original)
              projection-id (migration/derived-id :forwarded-field owner [] (:slot-id literal))
              projection (get-in tables [:bindings projection-id])
              writer (get-in tables [:bindings (:id literal)])
              trusted (into {} (map (fn [[id f]] [id {:signature (get roots id) :impl f}])) impls)
              runs [(execution/compile-package pkg owner roots impls)
                    (compile-staged n pkg owner roots impls entry (:proposed entry))
                    (compiled/compile-stored (context/build-context tables) owner trusted)]]
          (is (= "/t" (:value writer)))
          (is (= callback (get-in tables [:bindings (:id handler) :ref-fn-id])))
          (is (= [:projection [] [(:slot-id literal)] (:target-path writer)]
                 [(keyword (:expression-kind projection)) (:scope-path projection) (:target-path projection) (:projection-path projection)]))
          (is (not= (:id writer) projection-id))
          (doseq [p runs] (is (= :checked (get-in p [:analysis :status]))))
          (doseq [invoke (cons #(legacy-call {}) (map (fn [p] #((:invoke p) {} {})) runs))]
            (let [[path verb-map] (invoke)
                  h (get-in verb-map ["get" "handler"])
                  requests [nil false {:unrelated false}]]
              (is (= "/t" path))
              (is (= #{"get"} (set (keys verb-map))))
              (is (= requests (mapv h requests))))))))))


(deftest allocated-list-callback-retains-its-call-site
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [n "test.callback.list"
          id (partial ids/fn-id n)
          ft [:fn {:arg :text} :text]
          forms (mapv #(assoc % :namespace n)
                      [{:name :consume :args {:xs {:type [:list :any]} :argument :text} :return-type :text}
                       {:name :mark :args {} :return-type :text :effects #{:time}}
                       {:name :holder :args {:function ft :tag :text} :return-type :any}
                       {:name :pass :args {:body :any} :return-type :any}
                       {:name :callback :parent :consume :lambda-params [:argument]
                        :args {:xs [:mark {:value "fixed"}]}}
                       {:name :append :parent :callback :args {:xs {:append [{:value "child"}]}}}
                       {:name :reader :parent :holder :args {:tag {:value "stored"} :function {:as :handler :type ft}}}
                       {:name :root :parent :pass :args {:body :reader :handler :callback}}])
          effects (atom [])
          impl {:consume (fn [args _] (str (vec (rt/resolve-arg args :xs)) (rt/resolve-arg args :argument)))
                :mark (fn [_ _] (swap! effects conj :marked) "item")
                :holder (fn [args _] {:invoke (rt/resolve-arg args :function)})
                :pass (fn [args _] (rt/resolve-arg args :body))}
          terminal (atom nil)
          prove public-routes/terminal-reader
          {:keys [pkg root result roots impls legacy-call]}
          (with-redefs [public-routes/terminal-reader
                        (fn [snapshot owner candidate index certify]
                          (let [args [snapshot owner candidate index certify]
                                r (apply prove args)]
                            (when (and r (seq (:outer-callbacks candidate))) (reset! terminal args))
                            r))]
            (compile-source (id :root) forms impl))
          entry (get-in pkg [:closure-baselines root])
          p (:proposed entry)]
      (is (= :authored-source-equivalent (:verification entry)) (:blocked result))
      (is (some? @terminal))
      (when-let [[snapshot owner candidate index certify] @terminal]
        (let [valid (prove snapshot owner candidate index certify)
              path (:public-path valid)
              builder (get-in valid [:list-terminal :builder-id])
              binding-id (get-in valid [:list-terminal :binding-id])
              field-id (get-in snapshot [:source-list-fragments builder :target-id])
              bad (assoc-in index [:graph :items-by-binding binding-id 0 :ref-fn-id] (random-uuid))]
          (is (= [:value []] (get-in p [:bind path])))
          (is (nil? (prove snapshot owner (assoc-in candidate [:outer-callbacks 0 0] (random-uuid)) index certify)))
          (is (nil? (prove snapshot owner candidate bad certify)))
          (is (nil? (prove snapshot owner candidate (assoc-in index [:graph :slot-map field-id :type-fn-id] (ids/primitive-fn-id :uuid)) certify)))
          (is (= :unverified-staged-declaration
                 (try (compile-staged n pkg root roots impls entry (assoc-in p [:bind path] [:value [false]])) nil
                      (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))
      (when entry
        (let [ordinary (execution/compile-package pkg root roots impls)
              stage (compile-staged n pkg root roots impls entry p)
              frozen (context/build-context (select-keys (:context (snap/freeze-invocation pkg root roots)) [:fns :fields :members :bindings]))
              trusted (into {} (map (fn [[k f]] [k {:signature (roots k) :impl f}])) impls)
              cold (compiled/compile-stored frozen root trusted)]
          (doseq [invoke (into [legacy-call] (map (fn [program] #((:invoke program) % {}))) [ordinary stage cold])]
            (reset! effects [])
            (executor/with-fresh-call-cache
              #(let [f (:invoke (invoke {}))]
                 (is (empty? @effects))
                 (is (= (str ["item" "fixed"] "a") (f "a")))
                 (is (= (str ["item" "fixed"] "b") (f "b")))
                 (is (= [:marked] @effects))))))))))


(deftest positional-input-belongs-to-the-original-inner-callback
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [n "test.callback.nested"
          id (partial ids/fn-id n)
          ft [:fn {:arg :text} :text]
          forms (mapv #(assoc % :namespace n)
                      [{:name :echo :args {:value :text} :return-type :text}
                       {:name :apply-inner :args {:step ft} :return-type :text}
                       {:name :holder :args {:function ft :tag :text} :return-type :any}
                       {:name :pass :args {:body :any} :return-type :any}
                       {:name :inner :parent :echo :lambda-params [:value]}
                       {:name :outer :parent :apply-inner :lambda-params [] :args {:step :inner}}
                       {:name :reader :parent :holder :args {:tag {:value "stored"} :function {:as :handler :type ft}}}
                       {:name :root :parent :pass :args {:body :reader :handler :outer}}])
          funcs {:echo (fn [a _] (rt/resolve-arg a :value))
                 :apply-inner (fn [a _] ((rt/resolve-arg a :step) "inner"))
                 :holder (fn [a _] (rt/resolve-arg a :function))
                 :pass (fn [a _] (rt/resolve-arg a :body))}
          found (atom nil)
          prove allocated/inputs
          {:keys [pkg root result roots impls legacy-call prepared graph]}
          (with-redefs [allocated/inputs (fn [& xs]
                                           (let [r (apply prove xs)]
                                             (when (seq (:nested-sites r)) (reset! found [xs (first (:nested-sites r))]))
                                             r))]
            (compile-source (id :root) forms funcs))
          entry (get-in pkg [:closure-baselines root])
          indexed (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
          public (assoc prepared :graphden.input.source-legacy-readers/frozen-roots roots)
          frames (set (entries/named-value-frames public (id :inner) indexed))
          [outer-site] (:contexts (entries/callable-entry-coverage public (id :outer) indexed))
          [inner-site] (:contexts (entries/callable-entry-coverage public (id :inner) indexed))
          stack (mapv (juxt :owner :slot-id :target-fn-id :binding-id) [outer-site inner-site])
          frame [root (mapv :binding-id [outer-site inner-site]) stack]]
      (is (contains? frames frame))
      (is (seq (routes/named-allocation-profiles graph (id :inner) [frame])))
      (is (nil? (routes/named-allocation-profiles graph (id :inner) [(update frame 2 #(vec (rseq %)))])))
      (is (= :authored-source-equivalent (:verification entry)) (:blocked result))
      (is (some? @found))
      (when-let [[xs {:keys [site binding-id]}] @found]
        (let [target (id :outer)
              [address inner] (first (filter #(= binding-id (get-in (nth xs 5) [:scopes (second (first (key %))) :bindings (key %) :binding-id]))
                                             (get (nth xs 5) :closures)))
              run #(apply prove (assoc (vec xs) 5 %))]
          (is (= :value (:parameter site)))
          (is (= target (first (first address))))
          (is (seq (:call-sites inner)))
          (is (nil? (run (assoc-in (nth xs 5) [:closures address :call-sites] []))))
          (is (nil? (run (update (nth xs 5) :dependencies
                                 #(mapv (fn [e] (if (= address (:from e)) (assoc e :binding-id (random-uuid)) e)) %)))))))
      (when entry
        (let [tables (select-keys (:context (snap/freeze-invocation pkg root roots)) [:fns :fields :members :bindings])
              trusted (into {} (map (fn [[k f]] [k {:signature (roots k) :impl f}])) impls)
              programs [(execution/compile-package pkg root roots impls)
                        (compile-staged n pkg root roots impls entry (:proposed entry))
                        (compiled/compile-stored (context/build-context tables) root trusted)]]
          (doseq [invoke (into [legacy-call] (map (fn [program] #((:invoke program) % {}))) programs)]
            (is (= "inner" ((invoke {}) "outer")))))))))


(deftest named-aliases-retain-the-public-map-order
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [n "test.callback.alias"
          id (partial ids/fn-id n)
          forms (mapv #(assoc % :namespace n)
                      [{:name :items :args {:items [:list :any]} :return-type [:list :any]}
                       {:name :anchor :parent :items :args {:items {:append [{:as :z}]}}}
                       {:name :rename :parent :anchor :args {:z {:as :a}}}
                       {:name :root :parent :rename}])
          {:keys [graph root legacy-call]} (compile-source (id :root) forms {:items (fn [args _] (vec (rt/resolve-arg args :items)))})
          slot (:slot-id (first (surface/surface-entries root graph)))
          profiles (routes/named-allocation-profiles graph root [[root []]])
          worlds (for [{:keys [supplied origins]} profiles :when (= #{:a :z} supplied)
                       [reader value] origins :when (= slot (:slot-id reader))] (:field value))]
      (is (= ["Z"] (legacy-call (array-map :a "A" :z "Z"))))
      (is (= ["A"] (legacy-call (array-map :z "Z" :a "A"))))
      (is (= #{:a :z} (set worlds))))))
