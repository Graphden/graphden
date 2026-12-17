(ns ^:serial graphden.input.every-boundary-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.callback-input :as callbacks]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.runtime :as cells]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(defn- fixture
  ([] (fixture false))
  ([captured?]
   (let [every (:every? @fixtures/web-base-definitions)
         capture-type (if (= :record captured?) {:stop :keyword :spare :text} :keyword)
         forms (vec (concat (fixtures/declarations "packages/core/hof/fns.edn" #{:every?})
                            (map #(assoc % :namespace "every-boundary")
                                 [{:name :producer :args {} :return-type [:list :keyword]}
                                  {:name :predicate
                                   :args (cond-> {:item {:type :keyword}} captured? (assoc :mark {:type capture-type}))
                                   :return-type :any}
                                  {:name :callback :parent :predicate :lambda-params [:item]}
                                  {:name :closed :parent :every? :args {:pred :callback :coll :producer}}
                                  {:name :open :parent :every? :args {:pred :callback}}])))
         data (atom [])
         visited (atom [])
         custom {:producer (fn [_ _] @data)
                 :predicate (fn [args _]
                              (let [item (runtime/resolve-arg args :item)]
                                (swap! visited conj item)
                                (not= (if captured?
                                        (let [mark (runtime/resolve-arg args :mark)]
                                          (if (= :record captured?) (:stop mark) mark))
                                        :stop) item)))}
         native-definitions (into {:every? every}
                                  (for [{:keys [name] :as fd} forms :when (custom name)] [name (assoc fd :impl (custom name))]))
         _ (doseq [[name {module :namespace :as fd}] native-definitions]
             (registry/record-rich-types! (ids/fn-id module name) name fd))
         prepared (parse/prepare-module forms {} {})
         signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) (parse/parse-prepared-module prepared))
         impls (into {} (map (fn [[name {module :namespace :keys [impl]}]] [(ids/fn-id module name) impl])) native-definitions)
         trusted (update-vals signatures (fn [s] {:signature s :impl (get impls (:fn-id s))}))
         package (snapshot/package-index prepared forms)]
     {:data data :visited visited
      :programs (fn [name]
                  (let [owner (ids/fn-id "every-boundary" name)
                        rows (select-keys (:context (snapshot/freeze-invocation package owner signatures)) [:fns :fields :members :bindings])]
                    [(execution/compile-package package owner signatures impls)
                     (input/compile-stored (context/build-context rows) owner trusted)]))})))


(defn- error-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest every-boundaries-keep-short-circuiting-and-typed-visited-elements
  (let [{:keys [data visited programs]} (fixture)]
    (doseq [kind [:closed :open]
            program (programs kind)]
      (let [forces (atom 0)
            tail (fn [] (lazy-seq (swap! forces inc) (throw (ex-info "Unvisited tail" {}))))
            invoke (fn [value]
                     (reset! visited []) (reset! data value)
                     ((:invoke program) (if (= kind :open)
                                          (cells/record-view {:coll (cells/value-cell value)}) {}) {}))]
        (is (false? (invoke (lazy-seq (cons :stop (tail))))))
        (is (= [:stop] @visited))
        (is (zero? @forces))
        (is (= {:type :execution-error/type-mismatch :errors [{:path [] :code :type-mismatch}]}
               (error-data #(invoke (lazy-seq (cons "bad-keyword" (tail)))))))
        (is (zero? @forces))
        (is (true? (invoke [:one :two])))
        (is (true? (invoke #{:one :two})))
        (is (false? (invoke #{:stop})))
        (is (true? (invoke [])))
        (is (= :execution-error/type-mismatch (:type (error-data #(invoke 42)))))))))


(deftest every-boundaries-require-the-exact-native-and-callback-contract
  (let [stock callbacks/with-every-boundaries
        captured (atom nil)]
    (with-redefs [callbacks/with-every-boundaries
                  (fn [& args] (reset! captured (vec args)) (apply stock args))]
      ((:programs (fixture)) :closed))
    (let [[analysis expressions scopes closures] @captured
          [scope native] (first (filter #(= :every? (get-in % [1 :root-entry :name])) scopes))
          address [scope (get-in native [:argument-paths :coll])]
          expected (get-in expressions [address :type])
          callback [scope (get-in native [:argument-paths :pred])]
          leaf (get-in closures [callback :call-sites 0 :address])
          guarded (fn [a e s c]
                    (callbacks/every-read-type (stock a e s c) address expected))]
      (is (= [:union :null [:list :any] [:set :any]] (guarded analysis expressions scopes closures)))
      (is (nil? (guarded (assoc-in analysis [:scopes (second scope) :signature-source :root-entry :effects] #{:db})
                         expressions (assoc-in scopes [scope :root-entry :effects] #{:db}) closures)))
      (is (nil? (guarded analysis (assoc-in expressions [leaf :type] :any) scopes closures)))
      (is (nil? (guarded analysis (assoc-in expressions [callback :op] :supplied) scopes closures)))
      (is (nil? (guarded analysis expressions
                         (assoc-in scopes [scope :argument-paths :coll] [(random-uuid)]) closures)))
      (is (nil? (callbacks/every-read-type (stock analysis expressions scopes closures) address nil))))))


(deftest every-boundaries-keep-all-checked-readers-of-a-record-parameter
  (let [[owner binding target pred first-port second-port field] (repeatedly 7 random-uuid)
        scope [owner [binding]]
        callback [[owner []] [pred]]
        element {:name :text}
        addresses (mapv #(vector scope [%]) [first-port second-port])
        leaves (mapv #(vector scope [(first (second %)) field]) addresses)
        nodes (mapv (fn [address leaf]
                      {:name :item :type element :address address
                       :fields [{:name :name :type :text :address leaf}]})
                    addresses leaves)
        record-cells (into {} (map (fn [address leaf]
                                     [address {:op :record :type element
                                               :fields [[:name leaf]] :required-fields #{leaf}}])
                                   addresses leaves))
        expressions (into (assoc record-cells callback {:op :closure :scope scope :target-id target})
                          (map #(vector % {:op :supplied :type :text})) leaves)
        closure {:parameters [:item] :scope scope :type [:fn {:item element} :bool #{} :unknown]
                 :call-sites (mapv #(hash-map :address %) leaves)
                 :parameter-surface {:root {:fields nodes}}}
        analysis {:scopes {[binding] {:fn-id target}}}
        checked? (fn [expr closure]
                   (#'callbacks/guarded-callback? analysis expr {callback closure} callback element true))]
    (is (checked? expressions closure))
    (is (not (checked? (assoc-in expressions [(second leaves) :type] :any) closure)))
    (is (not (checked? expressions (update closure :call-sites pop))))))


(deftest every-boundaries-allow-checked-ordinary-captured-inputs
  (let [{:keys [data visited programs]} (fixture true)]
    (doseq [kind [:closed :open]
            program (programs kind)]
      (let [forces (atom 0)
            tail (fn [] (lazy-seq (swap! forces inc) (throw (ex-info "Unvisited captured tail" {}))))
            invoke (fn [value mark]
                     (reset! visited []) (reset! data value)
                     ((:invoke program)
                      (cells/record-view
                        (cond-> {:pred (cells/value-cell {:mark mark})}
                          (= kind :open) (assoc :coll (cells/value-cell value)))) {}))]
        (is (false? (invoke (lazy-seq (cons :stop (tail))) :stop)))
        (is (= [:stop] @visited))
        (is (zero? @forces))
        (is (= :execution-error/type-mismatch
               (:type (error-data #(invoke (lazy-seq (cons "bad-keyword" (tail))) :stop)))))
        (is (zero? @forces))
        (is (true? (invoke [:one :two] :stop)))
        (is (false? (invoke [:one :two] :two)))
        (is (= :execution-error/type-mismatch (:type (error-data #(invoke [:one] "bad-mark")))))
        (is (true? (invoke [] :stop)))))))


(deftest every-captured-input-boundaries-reject-unproved-cells
  (let [stock callbacks/with-every-boundaries
        captured (atom nil)]
    (with-redefs [callbacks/with-every-boundaries
                  (fn [& args] (reset! captured (vec args)) (apply stock args))]
      ((:programs (fixture true)) :closed))
    (let [[analysis expressions scopes closures] @captured
          [scope native] (first (filter #(= :every? (get-in % [1 :root-entry :name])) scopes))
          address [scope (get-in native [:argument-paths :coll])]
          expected (get-in expressions [address :type])
          callback [scope (get-in native [:argument-paths :pred])]
          external (first (get-in closures [callback :external-addresses]))
          parameter (get-in closures [callback :call-sites 0 :address])
          guarded (fn [e c] (callbacks/every-read-type (stock analysis e scopes c) address expected))]
      (is (seq (get-in closures [callback :external-addresses])))
      (is (empty? (get-in closures [callback :capture-sources])))
      (is (some? (guarded expressions closures)))
      (is (nil? (guarded (assoc-in expressions [external :op] :read) closures)))
      (is (nil? (guarded (assoc-in expressions [external :optional-native-read?] true) closures)))
      (is (nil? (guarded (dissoc expressions external) closures)))
      (is (nil? (guarded (assoc-in expressions [external :type] :any) closures)))
      (is (nil? (guarded expressions (assoc-in closures [callback :external-addresses] #{parameter}))))
      (is (nil? (guarded expressions (assoc-in closures [callback :external-addresses]
                                               #{[(first external) [(random-uuid)]]}))))
      (is (nil? (guarded expressions (assoc-in closures [callback :capture-sources] {parameter external}))))
      (is (nil? (guarded (assoc-in expressions [parameter :type] :any) closures)))
      (is (nil? (guarded expressions (assoc-in closures [callback :type] [:fn {:item :keyword} :any #{:db} :unknown]))))
      (is (nil? (guarded (assoc-in expressions [callback :target-id] (random-uuid)) closures))))))


(deftest every-boundaries-retain-lazy-captured-record-fields
  (let [{:keys [data programs]} (fixture :record)]
    (doseq [program (programs :closed)]
      (let [forces (atom 0)
            spare (cells/field-cell #(do (swap! forces inc) (throw (ex-info "Unused captured field" {}))))
            mark (cells/record-view {:stop (cells/value-cell :stop) :spare spare})
            invoke (fn [value]
                     (reset! data value)
                     ((:invoke program) (cells/record-view {:pred (cells/value-cell {:mark mark})}) {}))]
        (is (false? (invoke [:stop])))
        (is (true? (invoke [:one :two])))
        (is (= :execution-error/type-mismatch (:type (error-data #(invoke ["bad-keyword"])))))
        (is (zero? @forces))))))
