(ns ^:serial graphden.input.nested-record-parameter-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.interface :as interface]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.runtime :as input]
    [graphden.input.source-certification :as certification]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- check-record-callback
  [declared?]
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [module "test.nested-record"
          id (partial ids/fn-id module)
          calls (atom 0)
          item (atom nil)
          forms (mapv #(assoc % :namespace module)
                      [{:name :observe :args {:item {:type {:x :int :y :text}} :marker :text} :return-type :any}
                       {:name :mark :args {} :return-type :text :effects #{:time}}
                       {:name :pair :args {:left :any :right :any} :return-type [:list :any]}
                       {:name :host :args {:demand {:type :any :required false} :func {:type '[:fn {:item a} :any]}} :return-type :any}
                       (cond-> {:name :callback :parent :pair :args {:left :observe :right :observe}}
                         declared? (assoc :lambda-params [:item]))
                       {:name :root :parent :host :args {:func :callback :marker :mark}}])
          functions {:host (fn [args _] (when (runtime/resolve-arg args :demand) ((runtime/resolve-arg args :func) @item)))
                     :mark (fn [_ _] (swap! calls inc) "used")
                     :pair (fn [args _] (mapv #(runtime/resolve-arg args %) [:left :right]))
                     :observe (fn [args _]
                                (let [m (runtime/resolve-arg args :item)]
                                  [(:x m) (:y m) (get m "extra") (runtime/resolve-arg args :marker)]))}
          natives (into {} (for [{:keys [name] :as form} forms :when (functions name)] [name (assoc form :impl (functions name))]))
          _ (doseq [[name base] natives] (registry/record-rich-types! (id name) name base))
          prepared (parse/prepare-module forms {} {})
          records (parse/parse-prepared-module prepared)
          rows (group-by :kind records)
          raw {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows) :bindings (:binding rows)}
          graph (lookups/build-lookups raw)
          roots (native/with-physical-abis (:by-id @registry/*rich-types-override*) records)
          functions-by-id (into {} (map (fn [[k f]] [(id k) f])) functions)
          trusted (update-vals roots (fn [s] {:signature s :impl (functions-by-id (:fn-id s))}))
          result (certification/verify-plan prepared forms {:legacy-graph graph} roots)
          package (:package result)
          owner (id :root)
          entry (get-in package [:closure-baselines owner])
          field (ids/slot-id (id :host) :func)
          reader (ids/slot-id (id :observe) :item)
          edge (some #(when (= field (:slot-id %)) %) (bindings/collect-bindings owner graph))
          old-params (renames/hof-lambda-params (id :callback) field edge owner graph)
          original (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
          text (pr-str {:namespace module :input-format 2 :fns [(dissoc (:proposed entry) :namespace :source-file)]})
          frozen (:context (snapshot/freeze-invocation package owner roots))
          programs [(execution/compile-package package owner roots functions-by-id)
                    (execution/compile-staged-module package owner roots functions-by-id
                                                     {:legacy-module {:namespace module :fns [(dissoc (:source entry) :namespace :source-file)]}
                                                      :bytes (String/.getBytes ^String text "UTF-8") :sha256 (ids/digest-hex "SHA-256" text)
                                                      :visible-fn-ids (set (keys (:declarations package)))})
                    (compiled/compile-stored (context/build-context (select-keys frozen [:fns :fields :members :bindings])) owner trusted)]
          public #(interface/execute-with-named-args {:compiled-registry (atom original) :graph-cache (atom raw)} owner %)]
      (is (empty? (:blocked result)))
      (is (= :authored-source-equivalent (:verification entry)))
      (is (= [:item] old-params))
      (is (= {reader :item} (renames/hof-lambda-slot-routes (id :callback) old-params graph)))
      (doseq [program programs]
        (let [sites (get-in program [:analysis :closures [[owner []] [field]] :call-sites])]
          (is (= #{:item} (set (map :parameter sites))))
          (is (= 2 (count (set (map (comp first :target) sites)))))
          (is (= {[:x] 2 [:y] 2} (frequencies (map :value-path sites))))
          (is (= #{reader} (set (map (comp first second :target) sites))))))
      (doseq [invoke (into [public] (map (fn [p] #((:invoke p) % {}))) programs)
              demand [false true]]
        (reset! calls 0)
        (reset! item {:x 3 :y "v" "extra" false})
        (is (= (when demand (repeat 2 [3 "v" false "used"]))
               (executor/with-fresh-call-cache #(invoke {:demand demand}))))
        (is (= (if demand 1 0) @calls)))
      (doseq [{:keys [invoke]} programs]
        (let [reads (atom 0)]
          (reset! item (input/dictionary-view {:x (input/value-cell 3) :y (input/value-cell "v")
                                               "extra" (input/field-cell #(do (swap! reads inc) false))
                                               :unused (input/field-cell #(throw (ex-info "Unexpected read" {})))}))
          (is (= (repeat 2 [3 "v" false "used"]) (invoke {:demand true} {})))
          (is (= 1 @reads))))
      (doseq [{:keys [invoke]} programs]
        (reset! calls 0)
        (reset! item {:x false :y "v"})
        (is (nil? (invoke {} {})))
        (is (= :execution-error/type-mismatch
               (try (invoke {:demand true} {}) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
        (is (zero? @calls))))))


(deftest inferred-record-argument-reaches-both-reader-occurrences
  (check-record-callback false))


(deftest declared-record-argument-keeps-the-same-native-value
  (check-record-callback true))
