(ns graphden.types.callback-contract-test
  "Check shipped callback contracts without a full golden type sweep.
   Runtime form parsing and marketplace aggregation keep their PG tests."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.fn-execution.persist :as persist]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.linked-contract :as linked]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.test-infra.public-inputs :as public]
    [graphden.types.check :as check]
    [graphden.types.core :as types]))


(def ^:private loaded (native-packages/authored-packages ["core" "web" "registry"]))


(use-fixtures :once
  (fn [t]
    (binding [types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! (:fn-defs loaded))
      (exec/with-isolated-rich-types
        (fn []
          (doseq [[fn-name fn-def] (:base-fn-defs loaded)]
            (registry/record-rich-types! fn-name fn-def))
          (t))))))


(deftest callbacks-preserve-their-required-input-and-computed-return-test
  (doseq [[n inputs result] public/callbacks]
    (testing (str n " is checked from its shipped definition")
      (let [{:keys [input-types return]} (linked/signature n)]
        (is (= inputs input-types))
        (is (= result return))))))


(deftest dependency-metadata-projections-preserve-secret-markers-and-redact-rows
  (let [by-name (into {} (map (juxt :name identity)) (:fn-defs loaded))]
    ;; Check the complete shipped closure without swallowing checker failures.
    ;; This also guards the ordinary, unmarked publish consumer contract.
    (doseq [fn-name [:_dep-row-name-value :_dep-row-version-value
                     :_dep-name :_dep-version :_dep-old-map :_dep-new-map
                     :_dep-old-names :_dep-old-versions :_dep-new-names :_dep-new-versions
                     :_dep-old-index :_dep-new-index
                     :_dep-old-version :_dep-new-version :_dep-incompatible?
                     :_dep-change-row :_dep-old-index-keys :_dep-old-names-sorted :_dep-incompatible-names
                     :_dep-change-rows :incompatible-dependency-bumps]]
      (linked/register! fn-name))
    (let [contract (registry/rich-type-of :incompatible-dependency-bumps)]
      (is (= #{:old-deps :new-deps} (set (keys (:args contract)))))
      (is (false? (types/contains-hide-result-marker? (:return contract)))))
    (doseq [[reader projection field row-position]
            [[:_dep-row-name-value :_dep-name :name 1]
             [:_dep-row-version-value :_dep-version :version 2]]]
      ;; The public dependency schema is unmarked. Specialize the shipped
      ;; projection's generic get boundary with marked metadata to verify its
      ;; actual get -> str -> zipmap flow, without weakening that schema.
      (let [reader-name (keyword (str "secret-dependency-reader-" (name field)))
            projected-name (keyword (str "secret-dependency-" (name field)))
            row-name (keyword (str "secret-dependency-row-" (name field)))
            row-id (random-uuid)
            marked-row-type (assoc {:name :text :version :text} field [:secret :text])
            reader-def {:name reader-name :parent (:parent (by-name reader))
                        :args {:coll {:type marked-row-type}
                               :key {:value (second (get-in by-name [reader :bind :key]))}
                               :default {:value nil}}}
            projected {:name projected-name :parent (:parent (by-name projection))
                       :args {:parts [reader-name]}}
            row (by-name :_dep-change-row)
            response {:name row-name :parent (:parent row)
                      :args {:keys (mapv (fn [[_ k]] {:value k}) (get-in row [:bind :keys 1 :items]))
                             :vals (assoc [{:value :dependency-incompatible}
                                           {:value "private-package"}
                                           {:value "1.0.0"} {:value "2.0.0"}]
                                          row-position projected-name)}}]
        (is (= [[:ref (keyword "app.registry" (name reader))]]
               (get-in by-name [projection :bind :parts 1 :items])))
        (testing (str "secret dependency " field " reaches the result sink")
          (check/check-fn-def! reader-def)
          (check/check-fn-def! projected)
          (is (= [:secret :text] (:return (registry/rich-type-of projected-name))))
          (check/check-fn-def! response)
          (is (types/contains-hide-result-marker? (:return (registry/rich-type-of row-name))))
          (registry/record-rich-types-raw! row-id row-name (registry/rich-type-of row-name))
          (is (= {:status :succeeded :result nil :tainted? true}
                 (persist/redact-outcome row-id
                                         {:status :succeeded
                                          :result {:kind :dependency-incompatible
                                                   :name "private-package"
                                                   :old "1.0.0" :new "2.0.0"}}))))))))
