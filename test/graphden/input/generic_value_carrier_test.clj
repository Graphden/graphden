(ns ^:serial graphden.input.generic-value-carrier-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.bindings :as b]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.interface :as interface]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as rt]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.input.source-snapshot :as snap]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def ^:private n "test.value.generic-owner")
(def ^:private id (partial ids/fn-id n))


(def ^:private forms
  (mapv #(assoc % :namespace n)
        [{:name :produce :args {:seed 'a} :return-type 'a}
         {:name :seed-value :args {} :return-type :any :effects #{:time}}
         {:name :text-read :args {:value :text} :return-type :text}
         {:name :raw-read :args {:value :any} :return-type :any}
         {:name :choose :args {:left :any :right :any :mode :keyword} :return-type :any}
         {:name :text-side :parent :text-read :args {:value {:as :item :type :text}}}
         {:name :raw-side :parent :raw-read :args {:value {:as :item :type :any}}}
         {:name :root :parent :choose :args {:item :produce :left :raw-side :right :text-side :seed :seed-value}}]))


(deftest original-any-value-holds-a-generic-result-until-its-typed-reader
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [events (atom []) value (atom nil) check-text (validator/build :text)
          funcs {:produce (fn [a _] (rt/resolve-arg a :seed)) :seed-value (fn [_ _] (swap! events conj :produce) @value)
                 :text-read (fn [a _] (let [v (check-text (rt/resolve-arg a :value))] (swap! events conj :text-read) v))
                 :raw-read (fn [a _] (let [v (rt/resolve-arg a :value)] (swap! events conj :raw-read) v))
                 :choose (fn [a _]
                           (case (rt/resolve-arg a :mode)
                             :skip :skipped :one (rt/resolve-arg a :left) :typed (rt/resolve-arg a :right)
                             :both [(rt/resolve-arg a :left) (rt/resolve-arg a :right)]))}
          natives (into {} (keep (fn [{:keys [name] :as f}] (when-let [impl (funcs name)] [name (assoc f :impl impl)]))) forms)
          _ (doseq [[name f] natives] (registry/record-rich-types! (id name) name f))
          prepared (parse/prepare-module forms {} {})
          rows (parse/parse-prepared-module prepared) g (group-by :kind rows)
          raw {:fns (:fn g) :slots (:slot g) :fn-slots (:fn-slot g) :bindings (:binding g) :list-items (:binding-list-item g)}
          graph (lookups/build-lookups raw)
          roots (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          impls (into {} (map (fn [[name body]] [(id name) body])) funcs)
          old (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
          root (id :root)
          public-v1 #(interface/execute-with-named-args {:compiled-registry (atom old) :graph-cache (atom raw)} root %)
          result (cert/verify-plan prepared forms {:legacy-graph graph} roots)
          pkg (:package result)
          entry (get-in pkg [:closure-baselines root])
          outcome (fn [invoke mode raw-value]
                    (reset! events []) (reset! value raw-value)
                    [(try [:value (executor/with-fresh-call-cache #(invoke {:mode mode}))]
                          (catch clojure.lang.ExceptionInfo e [:error (:type (ex-data e))]))
                     @events])
          original (first (filter #(= (id :produce) (:ref-id %)) (b/collect-env-bindings root graph)))
          physical (get-in graph [:slot-map (:slot-id original)])
          row (get-in graph [:binding-by-fn-slot [root (:slot-id original)]])
          receipt (some #(when (= (:id row) (get-in % [:row :id])) (:value-carrier %)) (get-in entry [:captured-inputs :initializers]))]
      (is (empty? (:blocked result)) (:blocked result))
      (is (= :authored-source-equivalent (:verification entry)))
      (is (= [false false] ((juxt :is-fn :produces-callable?) original)))
      (is (= (ids/primitive-fn-id :any) (:type-fn-id physical) (:type-id receipt)))
      (is (= [(:id row) (id :produce) (:slot-id row) :any]
             ((juxt :binding-id :ref-fn-id :slot-id :type) receipt)))
      (when entry
        (let [tables (select-keys (:context (snap/freeze-invocation pkg root roots)) [:fns :fields :members :bindings])
              writer (get-in tables [:bindings (:id row)])
              source (:proposed entry)
              trusted (into {} (map (fn [[uuid impl]] [uuid {:signature (get roots uuid) :impl impl}])) impls)
              legacy {:namespace n :fns [(dissoc (:source entry) :namespace :source-file)]}
              text (pr-str (assoc legacy :input-format 2 :fns [(dissoc source :namespace :source-file)]))
              programs [(execution/compile-package pkg root roots impls)
                        (execution/compile-staged-module pkg root roots impls
                                                         {:legacy-module legacy :bytes (String/.getBytes ^String text "UTF-8") :sha256 (ids/digest-hex "SHA-256" text)
                                                          :visible-fn-ids (set (keys (:declarations pkg)))})
                        (compiled/compile-stored (context/build-context tables) root trusted)]
              right-id (ids/binding-id root (ids/slot-id (id :choose) :right))
              typed-scope [root [right-id]]
              fields #{[typed-scope [(ids/slot-id (id :text-side) :item)]]
                       [typed-scope [(ids/slot-id (id :text-read) :value)]]}
              calls (into [public-v1] (map (fn [program] #((:invoke program) % {}))) programs)
              witness (:source-any-value-carrier (readers/owner-witnesses prepared root roots graph))
              erased [:union :text :int]
              constrained (parse/prepare-module
                            (mapv (fn [f] (if (= :raw-side (:name f)) (assoc-in f [:args :value :type] erased) f)) forms) {} {})
              altered (:source-any-value-carrier (readers/owner-witnesses constrained root roots graph))]
          (is (= [] (:scope-path writer)))
          (is (= [(id :produce) (:id row)] ((juxt :ref-fn-id :id) writer)))
          (is (= (ids/primitive-fn-id :any) (get-in tables [:fields (first (:target-path writer)) :type-fn-id])))
          (is (types/type-var? (get-in (execution/compile-package pkg (id :produce) roots impls) [:analysis :scopes [] :signature :return])))
          (is (some? (witness row (:readers receipt))))
          (is (nil? (witness (assoc row :type-override-fn-id (ids/primitive-fn-id :any)) (:readers receipt))))
          (is (nil? (altered row (:readers receipt))))
          (doseq [program programs]
            (let [g (:analysis program) anchor [[root []] (:target-path writer)]
                  lowered (get-in g [:scopes [] :bindings anchor])]
              (is (= [:value :any :any] [(get-in lowered [:reference :mode]) (:expected-type lowered) (get-in lowered [:reference :actual-type])]))
              (is (= fields (into #{} (comp (filter #(and (= :field-read (:trigger %)) (= :text (:expected-type %)))) (map :address)) (:obligations g))))))
          (doseq [raw-value [nil false 42 "valid"] mode [:skip :one :typed :both] call calls]
            (let [valid? (string? raw-value)
                  result (cond (= :skip mode) [:value :skipped]
                               (= :one mode) [:value raw-value]
                               (not valid?) [:error :execution-error/type-mismatch]
                               (= :typed mode) [:value raw-value]
                               :else [:value [raw-value raw-value]])
                  effects (case mode
                            :skip []
                            :one [:produce :raw-read]
                            :typed (cond-> [:produce] valid? (conj :text-read))
                            :both (cond-> [:produce :raw-read] valid? (conj :text-read)))]
              (is (= [result effects] (outcome call mode raw-value))))))))))
