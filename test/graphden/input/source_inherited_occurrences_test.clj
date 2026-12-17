(ns ^:serial graphden.input.source-inherited-occurrences-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as exec]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.interface :as interface]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as rt]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- programs
  [{:keys [package raw legacy signatures implementations]} id]
  (let [entry (get-in package [:closure-baselines id])
        module {:namespace "inherit" :fns [(dissoc (:source entry) :namespace)]}
        staged (pr-str (assoc module :input-format 2 :fns [(dissoc (:proposed entry) :namespace)]))
        stored (select-keys (:context (snapshot/freeze-invocation package id signatures)) [:fns :fields :members :bindings])
        trusted (into {} (map (fn [[key f]] [key {:signature (get signatures key) :impl f}])) implementations)]
    (into [#(interface/execute-with-named-args {:compiled-registry (atom legacy) :graph-cache (atom raw)} id %)]
          (map (fn [{:keys [invoke]}] #(invoke % {})))
          [(execution/compile-package package id signatures implementations)
           (execution/compile-staged-module package id signatures implementations
                                            {:legacy-module module :bytes (String/.getBytes ^String staged "UTF-8")
                                             :sha256 (ids/digest-hex "SHA-256" staged)
                                             :visible-fn-ids (set (keys (:declarations package)))})
           (input/compile-stored (context/build-context stored) id trusted)])))


(deftest a-child-rename-supplies-every-occurrence-of-the-parent-field
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [calls (atom 0)
          read? (atom true)
          id (partial ids/fn-id "inherit")
          forms (mapv #(assoc % :namespace "inherit")
                      [{:name :read :args {:data {:type [:union :null :bool] :required false}} :return-type [:union :null :bool]}
                       {:name :mark :args {} :return-type :bool}
                       {:name :both :args {:left :any :right :any} :return-type :any}
                       {:name :base :parent :both :args {:left :read :right :read :data {:type [:union :null :bool] :required false}}}
                       {:name :alias :parent :base :args {:data {:as :item}}}
                       {:name :fixed :parent :base :args {:data :mark}}])
          prepared (parse/prepare-module forms {} {})
          rows (parse/parse-prepared-module prepared)
          grouped (group-by :kind rows)
          raw {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
               :bindings (:binding grouped) :list-items (:binding-list-item grouped)}
          graph (lookups/build-lookups raw)
          implementations {(id :read) (fn [args _] (rt/resolve-arg args :data))
                           (id :mark) (fn [_ _] (swap! calls inc) false)
                           (id :both) (fn [args _] (when @read? [(rt/resolve-arg args :left) (rt/resolve-arg args :right)]))}
          natives (into {} (for [{:keys [name] :as f} (take 3 forms)]
                             (do (registry/record-rich-types! (id name) name f)
                                 [name (assoc f :impl (get implementations (id name)))])))
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          legacy (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
          result (cert/verify-plan prepared forms {:legacy-graph graph} signatures)
          package (:package result)
          run {:package package :legacy legacy :raw raw :signatures signatures :implementations implementations}
          slot (ids/slot-id (id :base) :data)
          reader (ids/slot-id (id :read) :data)
          occurrences (get-in package [:prepared ::source-context/transparent-forwarding (id :base) :occurrences slot])]
      (is (empty? (:blocked result)) (:blocked result))
      (is (= (set (for [name [:left :right]] [[(ids/binding-id (id :base) (ids/slot-id (id :both) name))] [reader]])) occurrences))
      (let [alias-id (ids/slot-id (id :alias) :item)
            frozen (:context (snapshot/freeze-invocation package (id :alias) signatures))
            inherited (get-in package [:closure-baselines (id :alias) :v2 :origin-ledger :mapping :memberships])]
        (doseq [[owner field] [[(id :alias) alias-id] [(id :base) slot]]]
          (is (= (select-keys (get-in graph [:slot-map field]) [:id :name :required :type-fn-id])
                 (select-keys (get-in frozen [:fields field]) [:id :name :required :type-fn-id])))
          (let [member (ids/fn-slot-id owner field)]
            (is (= {:id member :fn-id owner}
                   (get inherited (migration/derived-id :membership (id :alias) member)))))))
      (testing "The original public cell retains omitted, explicit nil and false values"
        (doseq [invoke (programs run (id :alias))
                args [{} {:item nil} {:item false} {:item true}]]
          (is (= (repeat 2 (:item args)) (exec/with-fresh-call-cache #(invoke args))))))
      (testing "The retained read rejects values outside the declared domain"
        (doseq [invoke (rest (programs run (id :alias)))]
          (is (= :execution-error/type-mismatch
                 (try (exec/with-fresh-call-cache #(invoke {:item "invalid"})) nil
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))
      (testing "The original fixed binding is lazy and shared across both calls"
        (doseq [invoke (programs run (id :fixed))
                observe? [false true]]
          (reset! calls 0)
          (reset! read? observe?)
          (is (= (when observe? [false false]) (exec/with-fresh-call-cache #(invoke {}))))
          (is (= (if observe? 1 0) @calls))))
      (testing "Dropped occurrences and conflicting inheritance cannot certify a child"
        (let [original (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
              check #(writers/inherited-alias? %1 signatures (id :base) (id :alias) :data :item reader %2
                                               (parse/parse-prepared-module (assoc prepared :fn-defs
                                                                                   (filterv (fn [d] (= :alias (:name d))) (:fn-defs prepared)))))]
          (is (check original occurrences))
          (is (not (check original (disj occurrences (first occurrences)))))
          (is (not (check (assoc-in original [:fn-map (id :alias) :parent-ids] [(id :base) (id :read)]) occurrences))))))))
