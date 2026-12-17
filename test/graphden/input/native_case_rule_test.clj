(ns ^:serial graphden.input.native-case-rule-test
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.analysis :as analysis]
    [graphden.input.context :as context]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.signatures :as signatures]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]))


(deftest native-case-keeps-its-exact-audited-rule-in-the-frozen-source-view
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})]
    (let [module (migration-fixture/original-module "packages/core/logic/fns.edn")
          declaration (assoc (first (filter #(= :case (:name %)) (:fns module))) :namespace (:namespace module))
          host {:namespace "case-rule" :name :host :parent :core.logic/case
                :args {:value {:value :hit} :clauses {:value {:hit "yes"}} :default {:value "no"}}}
          forms [declaration host]
          prepared (parse/prepare-module forms {} {})
          package (snapshot/package-index prepared forms)
          base (ids/fn-id "core.logic" :case)
          owner (ids/fn-id "case-rule" :host)
          native (get-in (loader/load-packages ["core"]) [:base-fn-defs :case])
          _ (registry/record-rich-types! base :case native)
          roots (:by-id @registry/*rich-types-override*)
          frozen (get roots base)
          callback (:return-type-rule native)
          facts [{:clauses {:type {:text :text :number :int}} :default {:type :null}}
                 {:clauses {:type [:map :keyword :text]} :default {:type :bool}}
                 {:clauses {:type :any} :default {:type :text}}]
          expected [[:union :int :null :text] [:union :bool :text] :uuid]
          empty-view (context/build-context {})
          freeze #(snapshot/freeze-closure package [owner] %)
          rejected #(try (freeze %) nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))]
      (is (signatures/local-type-rules? frozen))
      (is (identical? callback (get-in frozen [:local-type-rule-evidence :return-type-rule])))
      (is (true? (:taint-propagate? frozen)))
      (is (= expected (mapv #(callback % :uuid) facts)
             (context/call-with-types empty-view #(mapv (fn [input] ((:return-type-rule frozen) input :uuid)) facts))))
      (let [{:keys [context options]} (freeze roots)
            checked (analysis/analyze-effective-input context owner options)]
        (is (= :checked (:status checked)))
        (is (= :text (get-in checked [:scopes [] :signature :return]))))
      (is (= :rule-signature-view-required (rejected (update roots base dissoc :local-type-rule-evidence))))
      (is (= :rule-signature-view-required
             (rejected (assoc-in roots [base :return-type-rule] (fn [_ _] :any))))))))


(deftest native-view-encoding-keeps-secrecy-and-callable-contracts-in-the-frozen-view
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})
            shapes/*marker-registry-override* (atom (shapes/markers-snapshot))]
    (types/register-marker! :ui-view {:monotone? true})
    (let [module (edn/read-string (slurp (io/resource "packages/web/html/fns.edn")))
          declaration (assoc (first (filter #(= :encode-view (:name %)) (:fns module))) :namespace (:namespace module))
          forms [declaration {:namespace "encode-rule" :name :host :parent :web.html/encode-view
                              :args {:view {:value "plain"}}}]
          package (snapshot/package-index (parse/prepare-module forms {} {}) forms)
          base (ids/fn-id "web.html" :encode-view)
          owner (ids/fn-id "encode-rule" :host)
          native (get-in (loader/load-packages ["web"]) [:base-fn-defs :encode-view])
          _ (registry/record-rich-types! base :encode-view native)
          roots (:by-id @registry/*rich-types-override*)
          frozen (get roots base)
          callback (:return-type-rule native)
          callable [:fn {:input [:ui-view :text]} [:secret [:ui-view :text]] #{:db} :jvm-server]
          samples [[[:ui-view [:secret :text]] [:secret :text]]
                   [{:items [:list [:ui-view :text]]} {:items [:list :text]}]
                   [callable callable]]
          view (context/build-context {})
          rejected #(try (snapshot/freeze-closure package [owner] %)
                         nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))]
      (is (signatures/local-type-rules? frozen))
      (is (identical? callback (get-in frozen [:local-type-rule-evidence :return-type-rule])))
      (doseq [[input expected] samples]
        (is (= expected (callback {:view {:type input}} :any)
               (context/call-with-types view #((:return-type-rule frozen) {:view {:type input}} :any)))))
      (is (nil? (rejected roots)))
      (is (= :rule-signature-view-required (rejected (update roots base dissoc :local-type-rule-evidence))))
      (is (= :rule-signature-view-required
             (rejected (assoc-in roots [base :return-type-rule] (fn [_ _] :any))))))))
