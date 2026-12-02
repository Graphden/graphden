(ns ^:serial graphden.input.scoped-writer-memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(deftest two-reads-of-one-original-writer-share-a-memo-key
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [ns-id "single-fire"
          uuid (partial ids/fn-id ns-id)
          calls (atom [])
          natives {:produce (fn [_ _] (swap! calls conj :produce) "same")
                   :count-read (fn [args _] (let [v (runtime/resolve-arg args :value)] (swap! calls conj [:read v]) v))
                   :pair (fn [args _] (str (runtime/resolve-arg args :left) (runtime/resolve-arg args :right)))}
          forms (mapv #(assoc % :namespace ns-id)
                      [{:name :produce :args {} :return-type :text}
                       {:name :count-read :args {:value :text} :return-type :text}
                       {:name :pair :args {:left :text :right :text} :return-type :text}
                       {:name :consume :parent :count-read :args {:value {:as :item :type :text}}}
                       {:name :root :parent :pair :args {:item :produce :left :consume :right :consume}}])
          prepared (parse/prepare-module forms {} {})
          rows (group-by :kind (parse/parse-prepared-module prepared))
          graph {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows) :bindings (:binding rows)
                 :list-items (:binding-list-item rows)}
          raw (lookups/build-lookups graph)
          raw (assoc raw ::writers/incoming (delay (writers/incoming-uses raw)))
          base (into {} (keep (fn [{:keys [name] :as f}] (when-let [impl (get natives name)] [name (assoc f :impl impl)]))) forms)
          _ (doseq [[name f] base] (registry/record-rich-types! (uuid name) name f))
          signatures (:by-id @registry/*rich-types-override*)
          implementations (into {} (map (fn [[name body]] [(uuid name) body])) natives)
          result (cert/verify-plan prepared forms {:definitions [] :legacy-graph raw} signatures)
          root (uuid :root)
          entry (first (filter #(= root (:identity %)) (get-in result [:plan :definitions])))
          api (execution/compile-package (:package result) root signatures implementations)
          frozen (:context (snapshot/freeze-invocation (:package result) root signatures))
          cold (context/build-context
                 (update (select-keys frozen [:fns :fields :members :bindings])
                         :bindings update-vals
                         #(-> % (dissoc :kind)
                              (update :target-path (partial mapv str))
                              (update :scope-path (partial mapv str)))))
          trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) implementations)
          writer (some #(when (= (uuid :produce) (:ref-fn-id %)) %) (vals (:bindings cold)))
          new-id (random-uuid)
          authored (update cold :bindings #(-> % (dissoc (:id writer)) (assoc new-id (assoc writer :id new-id))))
          changed (input/compile-stored (assoc authored :snapshot-id (random-uuid)) root trusted)
          stored (input/compile-stored cold root trusted)
          legacy (eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map base)))]
      (is (= :authored-source-equivalent (:verification entry)))
      (is (nil? (:source-scoped-references cold)))
      (is (not= (:snapshot-id frozen) (:snapshot-id cold)))
      (is (= [new-id] (mapv :binding-id (filter #(= (uuid :produce) (:target-fn-id %)) (get-in changed [:analysis :dependencies])))))
      (doseq [compiled [legacy {root (:invoke api)} {root (:invoke stored)} {root (:invoke changed)}]]
        (reset! calls [])
        (is (= "samesame" (executor/execute {:compiled-registry (atom compiled) :graph-cache (atom graph)} root {})))
        (is (= [:produce [:read "same"]] @calls))))))
