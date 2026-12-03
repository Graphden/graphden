(ns ^:serial graphden.input.reader-cell-integration-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-certification :as certification]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.input-rows :as stored]))


(deftest original-reader-cells-survive-existing-public-alias-projections
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [n "test.reader.cells"
          id #(ids/fn-id n %)
          declarations (mapv #(assoc % :namespace n)
                             [{:name :read :args {:value :any} :return-type :any}
                              {:name :pass :args {:value :any} :return-type :any}
                              {:name :pair :args {:left :any :right :any :y {:type :any :required false}} :return-type [:list :any]}
                              {:name :consumer :parent :read :args {:value {:as :state}}}
                              {:name :relay :parent :pass :args {:value :consumer :state {:as :x}}}
                              {:name :other :parent :read :args {:value {:as :state}}}
                              {:name :owner :parent :pair :args {:left :relay :right :other :state {:value "local"}}}])
          functions {:read (fn [args _] (runtime/resolve-arg args :value))
                     :pass (fn [args _] (runtime/resolve-arg args :value))
                     :pair (fn [args _] (mapv #(runtime/resolve-arg args %) [:left :right :y]))}
          _ (doseq [d (take 3 declarations)] (registry/record-rich-types! (id (:name d)) (:name d) d))
          prepared (parse/prepare-module declarations {} {})
          rows (parse/parse-prepared-module prepared)
          grouped (group-by :kind rows)
          graph (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
                                        :bindings (:binding grouped) :list-items (:binding-list-item grouped)})
          native-defs (into {} (map #(vector (:name %) (assoc % :impl (functions (:name %))))) (take 3 declarations))
          old (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map native-defs)))
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          impls (into {} (map (fn [[name impl]] [(id name) impl])) functions)
          result (certification/verify-plan prepared declarations {:definitions [] :legacy-graph graph} signatures)
          package (:package result)
          owner (id :owner)
          entry (first (filter #(= owner (:identity %)) (get-in result [:plan :definitions])))
          frozen (:context (snapshot/freeze-invocation package owner signatures))
          records (concat (map #(assoc % :kind :fn) (vals (:fns frozen)))
                          (map #(assoc % :kind :slot) (vals (:fields frozen)))
                          (map #(assoc % :kind :fn-slot) (mapcat val (:members frozen)))
                          (map #(assoc % :kind :input-binding) (vals (:bindings frozen))))
          trusted (into {} (map (fn [[uuid impl]] [uuid {:signature (get signatures uuid) :impl impl}])) impls)
          legacy {:namespace n :fns [(dissoc (:source entry) :namespace :source-file)]}
          staged-text (pr-str (assoc legacy :input-format 2 :fns [(dissoc (:proposed entry) :namespace :source-file)]))
          programs [(execution/compile-package package owner signatures impls)
                    (execution/compile-staged-module package owner signatures impls
                                                     {:legacy-module legacy :bytes (.getBytes staged-text "UTF-8")
                                                      :sha256 (ids/digest-hex "SHA-256" staged-text)
                                                      :visible-fn-ids (set (keys (:declarations package)))})
                    (compiled/compile-stored (stored/collect records owner (constantly nil)) owner trusted)]]
      (let [complete (:context (snapshot/freeze-source-analysis package (mapv :fn-id (:fn-defs prepared)) signatures))]
        (doseq [[uuid row] (:slot-map graph)] (is (= row (get-in complete [:fields uuid])))))
      (is (= :authored-source-equivalent (:verification entry)))
      (is (seq (get-in entry [:captured-inputs :joint-writers])))
      (let [changed (update-in entry [:captured-inputs :joint-writers] dissoc :callable-entries)
            checked (first (:definitions (source/verify-module {:definitions [changed]} (:prepared package))))]
        (is (not= :authored-source-equivalent (:verification checked)))
        (is (= :captured-input-source-mismatch (get-in checked [:blockers 0 :code]))))
      (is (some (comp seq :retained-projection-chain) (get-in entry [:captured-inputs :readers])))
      (doseq [args [{} {:x nil} {:x false} {:x "ignored"} {:y false} {:x false :y "supplied"}]
              program programs]
        (is (= (executor/execute {:compiled-registry (atom old) :graph-cache (atom graph)} owner args)
               ((:invoke program) args {})))))))
