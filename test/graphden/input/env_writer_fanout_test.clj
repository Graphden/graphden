(ns ^:serial graphden.input.env-writer-fanout-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.bindings :as old-bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.joint-writer-cells-test :as joint]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-legacy-readers :as legacy-readers]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.input-rows :as stored-rows]))


(defn fixture
  ([] (fixture false))
  ([shadow?]
   (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
     (let [module (if shadow? "writer-fanout-shadow" "writer-fanout")
           uuid (partial ids/fn-id module)
           calls (atom 0)
           value (atom "computed")
           items (atom ["x" "y"])
           declarations (vec (concat (fixtures/declarations "packages/core/hof/fns.edn" #{:map})
                                     (map #(assoc % :namespace module)
                                          (concat
                                            [{:name :produce :args {} :return-type :any}
                                             {:name :items :args {} :return-type [:list :text]}
                                             {:name :read :args {:value :any} :return-type :any}
                                             {:name :pair :args {:item :text :left :any :right :any :extra :any} :return-type :any}]
                                            (when shadow? [{:name :pass :args {:value :any} :return-type :any}
                                                           {:name :consumer :parent :read :args {:value {:as :state}}}])
                                            (for [name [:left :right :extra]]
                                              (if shadow?
                                                {:name name :parent :pass
                                                 :args (cond-> {:value :consumer} (= name :right) (assoc :state {:value "local"}))}
                                                {:name name :parent :read :args {:value {:as :state}}}))
                                            [{:name :callback :parent :pair :args {:left :left :right :right :extra :extra} :lambda-params [:item]}
                                             {:name :root :parent :map :args {:func :callback :coll :items :state :produce}}]))))
           custom {:items (fn [_ _] @items)
                   :produce (fn [_ _] (swap! calls inc) @value)
                   :read (fn [args _] (runtime/resolve-arg args :value))
                   :pass (fn [args _] (runtime/resolve-arg args :value))
                   :pair (fn [args _] [(runtime/resolve-arg args :left) (runtime/resolve-arg args :right) (runtime/resolve-arg args :extra)])}
           natives (into {:map (:map @fixtures/web-base-definitions)}
                         (for [{:keys [name] :as form} declarations :when (custom name)] [name (assoc form :impl (custom name))]))
           _ (doseq [[name {module-ns :namespace :as form}] natives]
               (registry/record-rich-types! (ids/fn-id module-ns name) name form))
           prepared (parse/prepare-module declarations {} {})
           rows (parse/parse-prepared-module prepared)
           by-kind (group-by :kind rows)
           source {:fns (:fn by-kind) :slots (:slot by-kind) :fn-slots (:fn-slot by-kind)
                   :bindings (:binding by-kind) :list-items (:binding-list-item by-kind)}
           raw (lookups/build-lookups source)
           raw (assoc raw ::writers/incoming (delay (writers/incoming-uses raw)))
           signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
           impls (into {} (map (fn [[name {module-ns :namespace :keys [impl]}]] [(ids/fn-id module-ns name) impl])) natives)
           root (uuid :root)
           _ (eager/reset-compile-all-cache!)
           legacy (eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map natives)))
           result (cert/verify-plan prepared declarations {:definitions [] :legacy-graph raw} signatures)
           entry (first (filter #(= root (:identity %)) (get-in result [:plan :definitions])))]
       {:root root :calls calls :value value :items items :entry entry :result result :prepared prepared :raw raw :signatures signatures :impls impls
        :legacy (fn [args] (vec (executor/execute {:compiled-registry (atom legacy) :graph-cache (atom source)} root args)))}))))


(deftest a-captured-writer-distinguishes-its-readers-from-caller-overrides
  (let [{:keys [root entry result signatures impls calls value items legacy raw]} (fixture)]
    (is (= :authored-source-equivalent (:verification entry)) (pr-str (:blocked result)))
    (doseq [raw [nil false "computed"] supplied [::absent nil false "override"]]
      (reset! value raw)
      (reset! calls 0)
      (is (= [[raw raw raw] [raw raw raw]]
             (legacy (if (= ::absent supplied) {} {:state supplied}))))
      (is (= 1 @calls)))
    (let [program (execution/compile-package (:package result) root signatures impls)
          frozen (:context (snapshot/freeze-invocation (:package result) root signatures))
          records (concat (map #(assoc % :kind :fn) (vals (:fns frozen)))
                          (map #(assoc % :kind :slot) (vals (:fields frozen)))
                          (map #(assoc % :kind :fn-slot) (mapcat val (:members frozen)))
                          (map #(assoc % :kind :input-binding) (vals (:bindings frozen))))
          ctx (stored-rows/collect records root (constantly nil))
          _ (doseq [[id original] (:slot-map raw)]
              (is (= original (get-in frozen [:fields id]))))
          _ (is (= (get-in raw [:fn-map root :hash]) (get-in frozen [:fns root :hash])))
          trusted (update-vals signatures (fn [signature] {:signature signature :impl (get impls (:fn-id signature))}))
          cold (input/compile-stored ctx root trusted)]
      (doseq [api [program cold]
              raw [nil false "computed"]]
        (reset! value raw)
        (reset! calls 0)
        (is (= [[raw raw raw] [raw raw raw]] (vec ((:invoke api) {} {}))))
        (is (= 1 @calls)))
      (reset! items [])
      (doseq [api [program cold]]
        (reset! calls 0)
        (is (= [] (vec ((:invoke api) {} {}))))
        (is (zero? @calls))))))


(deftest original-reader-routing-does-not-merge-sibling-names
  (let [{:keys [root raw signatures prepared]} (fixture)]
    (binding [registry/*rich-types-override* (atom {:by-id signatures :by-name {}})]
      (let [writer (first (old-bindings/collect-env-bindings root raw))
            row (get-in raw [:binding-by-fn-slot [root (:slot-id writer)]])
            witness (legacy-readers/routed-value-reader-witness prepared root signatures raw)
            receipt (witness :state row)
            expected (set (map #(ids/slot-id (ids/fn-id "writer-fanout" %) :state) [:left :right :extra]))
            right (ids/fn-id "writer-fanout" :right)
            field (ids/slot-id (ids/fn-id "writer-fanout" :read) :value)
            original (get-in raw [:binding-by-fn-slot [right field]])
            replacement (assoc original :value-present true :value "local")
            changed (lookups/build-lookups
                      {:fns (vals (:fn-map raw)) :slots (vals (:slot-map raw))
                       :fn-slots (mapcat val (:fn-slots-by-fn raw))
                       :bindings (map #(if (= (:id original) (:id %)) replacement %)
                                      (vals (:binding-by-fn-slot raw)))
                       :list-items (mapcat val (:items-by-binding raw))})
            observed (routes/reader-ownership changed root writer)]
        (is (= expected (:readers receipt)))
        (is (seq (:callback-readers receipt)))
        (is (nil? (witness :state (assoc row :id (random-uuid)))))
        (is (nil? (witness :state (assoc row :ref-fn-id (random-uuid)))))
        (is (not (contains? (set (map :slot-id (:readers observed))) (ids/slot-id right :state))))
        (is (= 2 (count (:readers observed))))))))


(deftest the-same-physical-reader-is-not-merged-across-a-local-shadow
  (let [{:keys [root raw signatures entry result legacy calls] :as data} (fixture true)
        consumer (ids/fn-id "writer-fanout-shadow" :consumer)
        slot (ids/slot-id consumer :state)
        writer (binding [registry/*rich-types-override* (atom {:by-id signatures :by-name {}})]
                 (first (old-bindings/collect-env-bindings root raw)))
        receipt (binding [registry/*rich-types-override* (atom {:by-id signatures :by-name {}})]
                  (routes/reader-ownership raw root writer))]
    (is (= 3 (count (filter #(= consumer (:ref-fn-id %)) (vals (:binding-by-fn-slot raw))))))
    (is (= #{slot} (set (map :slot-id (:readers receipt)))))
    (is (= #{consumer} (set (map :fn-id (:readers receipt)))))
    (reset! calls 0)
    (is (= [["computed" "local" "computed"] ["computed" "local" "computed"]] (legacy {})))
    (is (= 1 @calls))
    ;; The joint packet retains the independently bound local occurrence and
    ;; projects only the two exact original shared-writer occurrences.
    (is (= :authored-source-equivalent (:verification entry)) (pr-str (:blocked result)))
    (is (seq (get-in entry [:captured-inputs :joint-writers])))
    (doseq [program (:all (joint/programs data))]
      (reset! calls 0)
      (is (= [["computed" "local" "computed"] ["computed" "local" "computed"]]
             (vec ((:invoke program) {} {}))))
      (is (= 1 @calls)))))
