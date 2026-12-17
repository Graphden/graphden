(ns graphden.input.source-lexical-rename-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.source :as source]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- shipped
  [module names]
  (let [{module-ns :namespace :keys [fns]} (migration-fixture/original-module (str "packages/" module "/fns.edn"))]
    (for [definition fns :when (names (:name definition))]
      (assoc definition :namespace module-ns))))


(deftest inherited-value-use-preserves-the-physical-rename-and-omitted-input
  (let [[owner parent] (sort-by :name (shipped "registry/registry" #{:_remote-base :_hub-base}))
        forms (concat (shipped "core/refinements" #{:nullable-text}) (shipped "core/logic" #{:coalesce})
                      (shipped "core/strings" #{:re-replace}))
        plan (fn [p]
               (let [ctx (parse/prepare-module (vec (concat forms [owner p])) {} {})]
                 [(source/plan-module [owner] ctx) ctx]))
        [baseline ctx] (plan parent)
        checked (fn [p] (first (:definitions (source/verify-module p ctx))))
        {:keys [proposed verification v2]} (checked baseline)
        input (ids/slot-id (:fn-id v2) :hub-url)
        path [:value :source]
        row (get-in v2 [:scoped-inputs path :row])
        [[_ use-path] [target]] (get-in v2 [:scoped-inputs path :address])]
    (is (= :authored-source-equivalent verification))
    (is (= {:type :nullable-text :required false :default nil} (get-in proposed [:input :hub-url])))
    (is (= [:project [:hub-url]] (get-in proposed [:bind path])))
    (is (= {:type :nullable-text} (get-in proposed [:configure path])))
    (is (= [(ids/binding-id (:fn-id v2) target) use-path [target] [input]]
           ((juxt :id :scope-path :target-path :projection-path) row)))
    (is (= (ids/fn-id "core.refinements" :nullable-text) (:type-override-fn-id row)))
    (is (some #(and (= :fn-slot (:kind %)) (= input (:slot-id %))
                    (= {:value nil} (:input-default %))) (:declaration-records v2)))
    (testing "The inherited use-path, type pin and missing input are authenticated during source replay"
      (doseq [change [(fn [d] (update-in d [:input :hub-url] dissoc :default))
                      (fn [d] (assoc-in d [:configure path :type] :text))
                      (fn [d] (assoc d :bind {[:default :source] [:project [:hub-url]]}))]]
        (is (= :blocked (:status (checked (update-in baseline [:definitions 0 :proposed] change)))))))
    (testing "The nullable type still denotes the domain that accepts an explicit nil default"
      (let [altered (mapv #(if (= :nullable-text (:name %)) (assoc % :union [:text :int]) %) forms)
            ctx (parse/prepare-module (into altered [owner parent]) {} {})
            result (first (:definitions (source/plan-module [owner] ctx)))]
        (is (= :blocked (:status result)))))
    (testing "An independent reader of the same name leaves the alias unresolved"
      (let [changed (assoc-in parent [:args :default] (get-in parent [:args :value]))
            [candidate _] (plan changed)]
        (is (= :blocked (get-in candidate [:definitions 0 :status])))))
    (testing "A different outer native effect contract cannot authorize the rename"
      (let [altered (mapv #(if (= :coalesce (:name %)) (assoc % :effects #{:network}) %) forms)
            ctx (parse/prepare-module (into altered [owner parent]) {} {})]
        (is (= :blocked (get-in (source/plan-module [owner] ctx) [:definitions 0 :status])))))))
