(ns ^:serial graphden.input.separate-writer-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.env-writer-open-test :as fixture]
    [graphden.input.legacy-use :as use]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-package-fixtures :as packages]
    [graphden.input.source-reader-writers :as writers]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- sample
  []
  (let [n "separate-writer"
        id (partial ids/fn-id n)
        calls (atom [])
        defs (into (vec (packages/declarations "packages/core/hof/fns.edn" #{:map}))
                   (map #(assoc % :namespace n))
                   [{:name :observe :args {:coll {:type [:list :text]}} :return-type [:list :text]}
                    {:name :echo :args {:item :text} :return-type :text}
                    {:name :producer :parent :observe :args {:coll {:value ["a" "b"]}}}
                    {:name :callback :parent :echo :lambda-params [:item]}
                    {:name :owner :parent :map :args {:coll :producer :func :callback}}
                    {:name :choose :args {:used :any :ignored :any} :return-type :any}
                    {:name :pair :args {:left :any :right :any} :return-type :any}
                    {:name :read-list :args {:coll {:type [:list :text]}} :return-type [:list :text]}
                    {:name :left :parent :read-list}
                    {:name :right :parent :read-list}
                    {:name :nested :parent :pair :args {:coll :producer :left :left :right :right}}
                    {:name :skip :parent :choose :args {:used {:value "skip"} :ignored :owner}}])
        impl {:observe (fn [a _] (swap! calls conj :producer) (runtime/resolve-arg a :coll))
              :echo (fn [a _] (swap! calls conj :callback) (runtime/resolve-arg a :item))
              :pair (fn [a _] [(runtime/resolve-arg a :left) (runtime/resolve-arg a :right)])
              :read-list (fn [a _] (runtime/resolve-arg a :coll))
              :choose (fn [a _] (runtime/resolve-arg a :used))}
        natives (into (select-keys @packages/web-base-definitions [:map])
                      (for [{:keys [name] :as d} defs :when (impl name)] [name (assoc d :impl (impl name))]))
        _ (doseq [[name {module-ns :namespace :as b}] natives]
            (registry/record-rich-types! (ids/fn-id module-ns name) name b))
        prepared (parse/prepare-module defs {} {})
        rows (parse/parse-prepared-module prepared)
        by (group-by :kind rows)
        raw (lookups/build-lookups {:fns (:fn by) :slots (:slot by) :fn-slots (:fn-slot by) :bindings (:binding by)})
        raw (assoc raw ::writers/incoming (delay (writers/incoming-uses raw)))
        sigs (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
        result (cert/verify-plan prepared defs {:definitions [] :legacy-graph raw} sigs)
        _ (eager/reset-compile-all-cache!)
        legacy (eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map natives)))]
    {:result result :root (id :owner) :skip (id :skip) :nested (id :nested) :raw raw :calls calls :signatures sigs
     :legacy (fn [owner] (executor/execute {:compiled-registry (atom legacy) :graph-cache (atom {})} owner {}))
     :impls (into {} (map (fn [[name {module-ns :namespace :keys [impl]}]] [(ids/fn-id module-ns name) impl])) natives)}))


(deftest a-separate-writer-keeps-its-one-local-reader-in-the-presence-of-a-callback
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [{:keys [root skip raw legacy result calls] :as s} (sample)
          [writer] (bindings/collect-env-bindings root raw)
          selected (use/select-binding raw root)
          slot (ids/slot-id (ids/fn-id "core.hof" :map) :coll)
          {:keys [normal cold]} (fixture/runtimes s)]
      (is (= :authored-source-equivalent (:verification (first (filter #(= root (:identity %)) (get-in result [:plan :definitions]))))))
      (is (= (ids/binding-id root (:slot-id writer)) (get-in selected [:binding :id])))
      (is (= [slot] (get-in selected [:binding :target-path])))
      (is (not= slot (:slot-id writer)))
      (doseq [invoke [#(legacy root) #(normal {} {}) #(cold {} {})]]
        (reset! calls [])
        (is (= ["a" "b"] (vec (invoke))))
        (is (= {:callback 2 :producer 1} (frequencies @calls))))
      (let [{:keys [normal cold]} (fixture/runtimes (assoc s :root skip))]
        (doseq [invoke [#(legacy skip) #(normal {} {}) #(cold {} {})]]
          (reset! calls [])
          (is (= "skip" (invoke)))
          (is (empty? @calls))))
      (doseq [bad [(assoc-in raw [:binding-by-fn-slot [root (:slot-id writer)] :id] (random-uuid))
                   (assoc-in raw [:binding-by-fn-slot [root (:slot-id writer)] :ref-fn-id] (random-uuid))
                   (dissoc raw ::writers/incoming)]]
        (is (nil? (use/select-binding bad root))))
      (is (nil? (writers/separate-writer-occurrences raw (random-uuid) writer))))))


(deftest each-reference-use-of-a-separate-writer-keeps-its-physical-reader
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [{:keys [raw nested calls legacy result] :as s} (sample)
          [writer] (bindings/collect-env-bindings nested raw)
          receipt (writers/separate-writer-occurrences raw nested writer)
          entry (first (filter #(= nested (:identity %)) (get-in result [:plan :definitions])))
          paths (set (map :uses receipt))]
      (is (= 2 (count paths)))
      (is (= 1 (count (set (map :slot-id receipt)))))
      (is (not (contains? (set (map :slot-id receipt)) (:slot-id writer))))
      (is (= :authored-source-equivalent (:verification entry)) (pr-str (get-in result [:blocked nested])))
      (let [{:keys [normal cold]} (fixture/runtimes (assoc s :root nested))]
        (doseq [invoke [#(legacy nested) #(normal {} {}) #(cold {} {})]]
          (reset! calls [])
          (is (= [["a" "b"] ["a" "b"]] (invoke)))
          (is (= [:producer] @calls)))))))
