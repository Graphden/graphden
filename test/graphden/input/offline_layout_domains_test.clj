(ns graphden.input.offline-layout-domains-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-layout :as layout]
    [graphden.input.offline-layout-domains :as domains]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]))


(defn- snapshot
  [rows]
  (let [stamp {:branch-id (random-uuid) :change-id (random-uuid) :change-revision 1 :created-at (java.util.Date. 1)}
        records (update-vals (group-by :kind rows) #(mapv (fn [r] (dissoc r :kind)) %))
        primitives (map (fn [k] {:id (ids/primitive-fn-id k) :name (name k) :parent-ids []}) [:sequence :text :any])]
    (reduce (fn [source kind]
              (let [fk (keyword (str (name kind) "-id"))
                    version (keyword (str (name kind) "-version"))]
                (assoc source version (mapv #(assoc (merge % stamp) fk (:id %) :id (random-uuid)) (source kind)))))
            (assoc (update records :fn into primitives) :branch [{:id (:branch-id stamp)}]) [:fn :fn-slot :binding])))


(deftest preserve-archived-hiccup-children-through-the-stored-compiler
  (doseq [[component prefix] [[:plain-div [:div {}]] [:paragraph [:p]] [:table-cell [:td]] [:field-label [:label]]]]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})
              shapes/*marker-registry-override* (atom (shapes/markers-snapshot))]
      (let [defs (vec (concat (fixtures/declarations "packages/core/refinements/fns.edn" #{:keyword-or-text})
                              (fixtures/declarations "packages/web/html/fns.edn" #{:hiccup-node :hiccup})
                              (fixtures/declarations "packages/web/components/fns.edn" #{component})))
            base (:hiccup @fixtures/web-base-definitions)
            parent (ids/fn-id "web.html" :hiccup)
            owner (ids/fn-id "web.components" component)
            field (ids/slot-id parent :children)
            id (ids/binding-id owner field)
            _ (sync/register-type-aliases! defs)
            _ (registry/record-rich-types! parent :hiccup base)
            prepared (parse/prepare-module defs {} {})
            rows (parse/parse-prepared-module prepared)
            signature (get (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows) parent)
            trusted {parent {:signature signature :impl (:impl base)}}
            source (snapshot rows)
            plan (migration/plan source)
            replay (fn [s p declarations]
                     (let [target (migration/target-snapshot s p)]
                       (domains/replay s p target (ordinary/index-target s p) trusted declarations #'layout/all-targets?)))
            result (replay source plan prepared)
            compile-plan #(compile/compile-stored (view/collect-frozen owner (ordinary/index-target source %)) owner trusted)
            invoke (:invoke (compile-plan result))
            version (first (filter #(= id (:binding-id %)) (:binding-version source)))]
        (is (= :type-widening (try (compile-plan plan) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
        (is (= (dissoc (:additions plan) :fn :fn-version) (dissoc (:additions result) :fn :fn-version)))
        (is (= prefix (invoke {} {}) (invoke {:children []} {})))
        (is (= (conj prefix "hi" [:strong "there"]) (invoke {:children ["hi" [:strong "there"]]} {})))
        (is (thrown? clojure.lang.ExceptionInfo (invoke {:children [{:x 1}]} {})))
        (is (nil? (replay source result prepared)))
        (is (nil? (replay source plan (assoc-in prepared [:defs-by-name component :args :children :type] [:list :text]))))
        (is (nil? (replay (update source :binding-version conj (assoc version :change-revision 2 :id (random-uuid)))
                          plan prepared)))))))
