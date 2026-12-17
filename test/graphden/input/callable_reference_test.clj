(ns ^:serial graphden.input.callable-reference-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})] (run))))


(defn- fixture
  []
  (let [contract [:fn {:arg :int} :text]
        forms (mapv #(assoc % :namespace "callable-pin")
                    [{:name :apply :args {:func {:type contract} :arg :int} :return-type :text}
                     {:name :producer :args {} :return-type contract}
                     {:name :host :parent :apply :args {:func {:ref :producer :type contract} :arg {:value 7}}}])
        impls-by-name {:apply (fn [args _] ((runtime/resolve-arg args :func) (runtime/resolve-arg args :arg)))
                       :producer (fn [_ _] str)}
        _ (doseq [base (take 2 forms)]
            (registry/record-rich-types! (ids/fn-id "callable-pin" (:name base)) (:name base) base))
        signatures (:by-id @registry/*rich-types-override*)
        impls (into {} (map (fn [[name impl]] [(ids/fn-id "callable-pin" name) impl])) impls-by-name)
        trusted (into {} (map (fn [[id impl]] [id {:signature (get signatures id) :impl impl}])) impls)
        prepared (parse/prepare-module forms {} {})
        package (snapshot/package-index prepared forms)
        owner (ids/fn-id "callable-pin" :host)
        frozen (snapshot/freeze-invocation package owner signatures)
        rows (select-keys (:context frozen) [:fns :fields :members :bindings])
        host (last forms)
        proposed (:proposed (some #(when (= owner (:identity %)) %)
                                  (:definitions (source/verify-module (source/plan-module forms prepared) prepared))))]
    {:owner owner :rows rows :prepared prepared :original host
     :source #(execution/compile-package package owner signatures impls)
     :stored #(input/compile-stored (context/build-context rows) owner trusted)
     :staged (fn []
               (let [body (migration/stable-edn {:input-format 2 :namespace "callable-pin"
                                                 :fns [(dissoc proposed :namespace)]})]
                 (execution/compile-staged-module
                   package owner signatures impls
                   {:bytes (String/.getBytes body java.nio.charset.StandardCharsets/UTF_8)
                    :sha256 (ids/digest-hex "SHA-256" body)
                    :legacy-module {:namespace "callable-pin" :fns [(dissoc host :namespace)]}
                    :visible-fn-ids (set (map #(ids/fn-id "callable-pin" (:name %)) forms))})))}))


(defn- error-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest original-callable-reference-survives-source-staged-and-cold-data
  (let [{:keys [source stored staged]} (fixture)]
    (doseq [build [source staged stored]]
      (let [compiled (build)
            invoke (fn [args] (executor/with-fresh-call-cache (fn [] ((:invoke compiled) args {}))))]
        (is (= "7" (invoke {})))
        (is (= :input/compile-rejected
               (:type (error-data #(invoke {:arg false})))))))))


(deftest conflicting-callable-row-is-rejected-before-canonical-ordering
  (let [{:keys [prepared original]} (fixture)
        declaration (last (:fn-defs prepared))
        records (parse/parse-prepared-module (assoc prepared :fn-defs [declaration]))
        bindings (filterv #(= :binding (:kind %)) records)
        altered (mapv #(if (:constraint %) (assoc % :constraint [:fn {:arg :int} :bool]) %) records)]
    (is (= :conflicting-callable-reference-type
           (:code (error-data #(source-context/declaration-context
                                 (source-context/environment prepared) original altered bindings)))))))
