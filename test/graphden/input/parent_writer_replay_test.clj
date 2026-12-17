(ns ^:serial graphden.input.parent-writer-replay-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.interface :as interface]
    [graphden.executor.native-callback-maps :as callbacks]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as certification]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.implementation :as implementation]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- load-callback-host
  []
  (implementation/evaluate
    (str/join (map pr-str
                   '[(ns graphden.test.fixed-map-host (:require [graphden.executor.defbase :refer [defbase]]))
                     (defbase pair [left right demand func] (if demand [left right (func {:x nil :y false})] []))
                     (def impls {:both pair})]))
    false))


(defn- check-child-writers
  [single? callback?]
  (binding [callbacks/*implementation-calls* (java.util.IdentityHashMap.)
            registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [n "test.parent.replay"
          id #(ids/fn-id n %)
          calls (atom 0)
          callback-type [:fn {:x :any :y :any} :any]
          forms (mapv #(assoc % :namespace n)
                      (cond-> [{:name :read :args {:a {:type :any :required false} :b {:type :any :required false}} :return-type :any}
                               {:name :produce :args {} :return-type :any :effects #{:time}}
                               {:name :both :args (cond-> {:left :any :right :any :demand {:type :any :required false}} callback? (assoc :func callback-type)) :return-type [:list :any]}
                               {:name :with-extra :parent :both :args {:extra {:type :any :required false}}}
                               {:name :base :parent :with-extra :args (cond-> {:left :read :right :read :extra {:value [nil false]}
                                                                               :a {:type :any :required false} :b {:type :any :required false}} callback? (assoc :func :cb))}
                               {:name :child :parent :base :args (cond-> {:b :produce} (not single?) (assoc :a {:value false}))}]
                        callback? (into [{:name :observe :args {:x :any :y :any} :return-type :any}
                                         {:name :cb :parent :observe :lambda-params [:x :y]}])))
          functions (cond-> {:read (fn [args _] (mapv #(runtime/resolve-arg args %) [:a :b]))
                             :produce (fn [_ _] (swap! calls inc) "computed")
                             :both (fn [args _] (if (runtime/resolve-arg args :demand) (mapv #(runtime/resolve-arg args %) [:left :right]) []))}
                      callback? (merge (load-callback-host) {:observe (fn [args _] (mapv #(runtime/resolve-arg args %) [:x :y]))}))
          natives (into {} (map (fn [d] [(:name d) (assoc d :impl (functions (:name d)))])) (filter #(functions (:name %)) forms))
          _ (doseq [d (vals natives)] (registry/record-rich-types! (id (:name d)) (:name d) d))
          prepared (parse/prepare-module forms {} {})
          rows (parse/parse-prepared-module prepared)
          g (group-by :kind rows)
          raw {:fns (:fn g) :slots (:slot g) :fn-slots (:fn-slot g) :bindings (:binding g) :list-items (:binding-list-item g)}
          graph (lookups/build-lookups raw)
          control (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          signatures (reduce-kv (fn [roots name base] (update roots (id name) callbacks/annotate-signature base)) control natives)
          impls (into {} (map (fn [[name impl]] [(id name) impl])) functions)
          old (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
          result (certification/verify-plan prepared forms {:legacy-graph graph} signatures)
          package (:package result)
          root (id :child)
          entry (get-in package [:closure-baselines root])
          proof (get-in package [:prepared ::source-context/transparent-forwarding (id :base)])
          original (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
          verify (writers/parent-replay-verifier original signatures)
          child-rows (parse/parse-prepared-module (assoc prepared :fn-defs (filterv #(= root (:fn-id %)) (:fn-defs prepared))))]
      (when callback?
        (let [host (id :both)
              field (ids/slot-id host :func)
              type-id (get-in graph [:slot-map field :type-fn-id])
              namespace-id (random-uuid)
              stored (-> graph
                         (assoc-in [:fn-map host :namespace-id] namespace-id)
                         (assoc :namespace-paths {namespace-id n}))
              check (fn [g edge] (#'routes/native-complete-map? g root edge [:x :y]))
              edge {:base-name :func :slot-id field}]
          (binding [registry/*rich-types-override* (atom {:by-id signatures :by-name {}})]
            (is (check graph edge))
            (is (check stored edge))
            (is (not (check (assoc-in stored [:namespace-paths namespace-id] "foreign") edge)))
            (is (not (check graph (assoc edge :env-name :func))))
            (is (not (check (assoc-in graph [:fn-map host :namespace-id] "foreign") edge)))
            (is (not (check (assoc-in graph [:slot-map field :type-fn-id] (ids/primitive-fn-id :any)) edge)))
            (is (not (check (assoc-in graph [:fn-map type-id :constraint] [:fn {:x :any} :any]) edge)))
            (is (not (check (update-in graph [:fn-slots-by-fn host] #(remove (fn [m] (= field (:slot-id m))) %)) edge)))))
        (is (= :unproved-inherited-projection
               (get-in (certification/verify-plan prepared forms {:legacy-graph graph} control) [:blocked root :code]))))
      (is (empty? (:blocked result)) (:blocked result))
      (is (= (cond-> {:b [:ref :test.parent.replay/produce]} (not single?) (assoc :a [:value false])) (get-in entry [:proposed :bind])))
      (is (= (cond-> #{:demand} single? (conj :a)) (:accepted (surface/surface-names root graph))))
      (when single?
        (is (not (writers/closed-parent-writer? original signatures (id :base) root :b (:links proof)
                                                (get-in proof [:readers (ids/slot-id (id :base) :b)]) child-rows))))
      (is (verify (id :base) root proof child-rows))
      (let [slot (ids/slot-id (id :base) :b)
            reads (get-in proof [:occurrences slot])]
        (is (= (set (for [port [:left :right]]
                      [[(ids/binding-id (id :base) (ids/slot-id (id :both) port))]
                       [(ids/slot-id (id :read) :b)]])) reads))
        (is (not (verify (id :base) root (update-in proof [:occurrences slot] disj (first reads)) child-rows)))
        (is (not (verify (id :base) root (assoc-in proof [:links slot] (ids/slot-id (id :read) :a)) child-rows)))
        (is (not (verify (id :base) root proof (mapv #(if (:ref-fn-id %) (assoc % :ref-fn-id (id :read)) %) child-rows)))))
      (testing "A descendant writing the same port invalidates the incoming-frame proof"
        (let [shadow (parse/prepare-module (conj forms {:namespace n :name :shadow :parent :child :args {:b {:value "shadow"}}}) {} {})
              grouped (group-by :kind (parse/parse-prepared-module shadow))
              shadowed (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped) :bindings (:binding grouped)})
              check (writers/parent-replay-verifier (assoc shadowed ::writers/incoming (delay (writers/incoming-uses shadowed))) signatures)]
          (is (not (check (id :base) root proof child-rows)))))
      (let [frozen (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
            trusted (into {} (map (fn [[uuid impl]] [uuid {:signature (get control uuid) :impl impl}])) impls)
            legacy {:namespace n :fns [(dissoc (:source entry) :namespace :source-file)]}
            stage (fn [proposed]
                    (let [text (pr-str (assoc legacy :input-format 2 :fns [(dissoc proposed :namespace :source-file)]))]
                      (execution/compile-staged-module package root signatures impls
                                                       {:legacy-module legacy :bytes (String/.getBytes ^String text "UTF-8") :sha256 (ids/digest-hex "SHA-256" text)
                                                        :visible-fn-ids (set (keys (:declarations package)))})))
            programs [(execution/compile-package package root signatures impls)
                      (stage (:proposed entry))
                      (compiled/compile-stored (context/build-context frozen) root trusted)]
            original-call #(interface/execute-with-named-args {:compiled-registry (atom old) :graph-cache (atom raw)} root %)]
        (doseq [[field value ref] (cond-> [[:b nil (id :produce)]] (not single?) (conj [:a false nil]))
                :let [slot (ids/slot-id (id :base) field)
                      uuid (ids/binding-id root slot)
                      writer (get-in frozen [:bindings uuid])]]
          (is (= [(id :base)] (get-in frozen [:fns root :parent-ids])))
          (is (= [(ids/slot-id (id :read) field) slot]
                 [(get-in graph [:slot-map slot :source-slot-id]) (get-in frozen [:fields slot :id])]))
          (is (= [uuid root [] [slot] (nil? ref) value ref]
                 ((juxt :id :fn-id :scope-path :target-path :value-present :value :ref-fn-id) writer))))
        (let [projections (filter #(and (= (id :base) (:fn-id %)) (= "projection" (:expression-kind %))) (vals (:bindings frozen)))]
          (is (= (set (for [port [:left :right] field [:a :b]]
                        [[(ids/binding-id (id :base) (ids/slot-id (id :both) port))]
                         [(ids/slot-id (id :read) field)] [] [(ids/slot-id (id :base) field)]]))
                 (set (map (juxt :scope-path :target-path :projection-scope-path :projection-path) projections)))))
        (is (= :unverified-staged-declaration
               (try (stage (update (:proposed entry) :bind dissoc :b)) nil
                    (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
        (doseq [args (cond-> [{:b false}] (not single?) (conj {:a nil}))]
          (is (= :execution-error/unknown-arg-name
                 (try (original-call args) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          (doseq [program programs]
            (is (= :unknown-input-field
                   (try ((:invoke program) args {}) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))
        (doseq [args (cond-> [{} {:demand nil} {:demand false} {:demand true}] single? (conj {:demand true :a [nil false]}))
                invoke (into [original-call] (map (fn [{:keys [invoke]}] #(invoke % {}))) programs)]
          (reset! calls 0)
          (is (= (if (:demand args) (cond-> (vec (repeat 2 [(if single? (:a args) false) "computed"])) callback? (conj [nil false])) [])
                 (executor/with-fresh-call-cache #(invoke args))))
          (is (= (if (:demand args) 1 0) @calls)))))))


(deftest multiple-child-writers-retain-all-parent-reader-occurrences
  (check-child-writers false false))


(deftest one-child-writer-coexists-with-an-independent-inherited-writer
  (check-child-writers true false))


(deftest native-literal-callback-map-completes-the-child-source-proof
  (check-child-writers false true))
