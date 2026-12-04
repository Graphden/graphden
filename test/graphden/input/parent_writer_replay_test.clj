(ns ^:serial graphden.input.parent-writer-replay-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.interface :as interface]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as certification]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(deftest multiple-child-writers-retain-all-parent-reader-occurrences
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [n "test.parent.replay"
          id #(ids/fn-id n %)
          calls (atom 0)
          forms (mapv #(assoc % :namespace n)
                      [{:name :read :args {:a {:type :any :required false} :b {:type :any :required false}} :return-type :any}
                       {:name :produce :args {} :return-type :any :effects #{:time}}
                       {:name :both :args {:left :any :right :any :demand {:type :any :required false}} :return-type [:list :any]}
                       {:name :base :parent :both :args {:left :read :right :read
                                                         :a {:type :any :required false} :b {:type :any :required false}}}
                       {:name :child :parent :base :args {:a {:value false} :b :produce}}])
          functions {:read (fn [args _] (mapv #(runtime/resolve-arg args %) [:a :b]))
                     :produce (fn [_ _] (swap! calls inc) "computed")
                     :both (fn [args _] (if (runtime/resolve-arg args :demand) (mapv #(runtime/resolve-arg args %) [:left :right]) []))}
          natives (into {} (map (fn [d] [(:name d) (assoc d :impl (functions (:name d)))])) (take 3 forms))
          _ (doseq [d (take 3 forms)] (registry/record-rich-types! (id (:name d)) (:name d) d))
          prepared (parse/prepare-module forms {} {})
          rows (parse/parse-prepared-module prepared)
          g (group-by :kind rows)
          raw {:fns (:fn g) :slots (:slot g) :fn-slots (:fn-slot g) :bindings (:binding g) :list-items (:binding-list-item g)}
          graph (lookups/build-lookups raw)
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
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
      (is (empty? (:blocked result)) (:blocked result))
      (is (= {:a [:value false] :b [:ref :test.parent.replay/produce]} (get-in entry [:proposed :bind])))
      (is (= #{:demand} (:accepted (surface/surface-names root graph))))
      (is (verify (id :base) root proof child-rows))
      (let [slot (ids/slot-id (id :base) :b)
            reads (get-in proof [:occurrences slot])]
        (is (= (set (for [port [:left :right]]
                      [[(ids/binding-id (id :base) (ids/slot-id (id :both) port))]
                       [(ids/slot-id (id :read) :b)]])) reads))
        (is (not (verify (id :base) root (update-in proof [:occurrences slot] disj (first reads)) child-rows)))
        (is (not (verify (id :base) root (assoc-in proof [:links slot] (ids/slot-id (id :read) :a)) child-rows)))
        (is (not (verify (id :base) root proof (mapv #(if (:value-present %) (assoc % :value nil) %) child-rows)))))
      (testing "A descendant writing the same port invalidates the incoming-frame proof"
        (let [shadow (parse/prepare-module (conj forms {:namespace n :name :shadow :parent :child :args {:b {:value "shadow"}}}) {} {})
              grouped (group-by :kind (parse/parse-prepared-module shadow))
              shadowed (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped) :bindings (:binding grouped)})
              check (writers/parent-replay-verifier (assoc shadowed ::writers/incoming (delay (writers/incoming-uses shadowed))) signatures)]
          (is (not (check (id :base) root proof child-rows)))))
      (let [frozen (select-keys (:context (snapshot/freeze-invocation package root signatures)) [:fns :fields :members :bindings])
            trusted (into {} (map (fn [[uuid impl]] [uuid {:signature (get signatures uuid) :impl impl}])) impls)
            legacy {:namespace n :fns [(dissoc (:source entry) :namespace :source-file)]}
            stage (fn [proposed]
                    (let [text (pr-str (assoc legacy :input-format 2 :fns [(dissoc proposed :namespace :source-file)]))]
                      (execution/compile-staged-module package root signatures impls
                                                       {:legacy-module legacy :bytes (.getBytes ^String text "UTF-8") :sha256 (ids/digest-hex "SHA-256" text)
                                                        :visible-fn-ids (set (keys (:declarations package)))})))
            programs [(execution/compile-package package root signatures impls)
                      (stage (:proposed entry))
                      (compiled/compile-stored (context/build-context frozen) root trusted)]
            original-call #(interface/execute-with-named-args {:compiled-registry (atom old) :graph-cache (atom raw)} root %)]
        (doseq [[field value ref] [[:a false nil] [:b nil (id :produce)]]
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
        (doseq [args [{:a nil} {:b false}]]
          (is (= :execution-error/unknown-arg-name
                 (try (original-call args) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          (doseq [program programs]
            (is (= :unknown-input-field
                   (try ((:invoke program) args {}) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))
        (doseq [args [{} {:demand nil} {:demand false} {:demand true}]
                invoke (into [original-call] (map (fn [{:keys [invoke]}] #(invoke % {}))) programs)]
          (reset! calls 0)
          (is (= (if (:demand args) [[false "computed"] [false "computed"]] [])
                 (executor/with-fresh-call-cache #(invoke args))))
          (is (= (if (:demand args) 1 0) @calls)))))))
