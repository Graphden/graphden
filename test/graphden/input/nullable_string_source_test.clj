(ns graphden.input.nullable-string-source-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.source :as source]
    [graphden.packages.records.parse :as parse]))


(defn- shipped
  [module names]
  (let [{module-ns :namespace :keys [fns]} (migration-fixture/original-module (str "packages/" module "/fns.edn"))]
    (for [definition fns :when (names (:name definition))]
      (assoc definition :namespace module-ns))))


(deftest nullable-string-rename-stores-the-omitted-value-on-the-original-input-membership
  (let [[original] (shipped "registry/marketplace" #{:_lst-tags-split})
        prepared (parse/prepare-module (vec (concat (shipped "core/strings" #{:to-str :str-split})
                                                    (shipped "core/refinements" #{:nullable-text :nullable-int})
                                                    [original])) {} {})
        plan (source/plan-module [original] prepared)
        verify (fn [proposal] (first (:definitions (source/verify-module proposal prepared))))
        checked (verify plan)
        [child] (vals (get-in checked [:v2 :inline-definitions]))
        default-id #uuid "bc94e1bf-d124-3f9b-9ed7-1d135924dd99"
        field-id #uuid "d00de6f1-07f3-565e-88d7-f79c7bf8b5da"
        [row] (filter #(contains? % :input-default) (:declaration-records child))
        path [:definitions 0 :proposed :bind :string 1 :input :tags]]
    (is (= :authored-source-equivalent (:verification checked)))
    (is (= {:type :nullable-text :required false :default nil} (get-in plan path)))
    (is (= {:kind :fn-slot :id default-id :fn-id (:input-type-id child) :slot-id field-id :input-default {:value nil}}
           (select-keys row [:kind :id :fn-id :slot-id :input-default])))
    (doseq [[field value] [[:default "other"] [:required true] [:type :text]]]
      (is (= :blocked (:status (verify (assoc-in plan (conj path field) value))))))))


(deftest described-nullable-string-rename-keeps-its-original-annotation
  (let [[shipped-input] (shipped "registry/marketplace" #{:_lst-tags-split})
        original (assoc-in shipped-input [:args :string :args :value :description] "Submitted tags")
        prepared (parse/prepare-module (vec (concat (shipped "core/strings" #{:to-str :str-split})
                                                    (shipped "core/refinements" #{:nullable-text :nullable-int})
                                                    [original])) {} {})
        checked (first (:definitions (source/verify-module (source/plan-module [original] prepared) prepared)))
        child (get-in checked [:proposed :bind :string 1])]
    (is (= :authored-source-equivalent (:verification checked)))
    (is (= {:type :nullable-text :required false} (get-in child [:input :tags])))
    (is (= {:type :nullable-text :description "Submitted tags"} (get-in child [:configure [:value]])))))
