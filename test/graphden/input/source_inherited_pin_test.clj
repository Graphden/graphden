(ns ^:serial graphden.input.source-inherited-pin-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source :as source]
    [graphden.input.source-annotations :as annotations]
    [graphden.input.source-rename :as rename]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- fixture
  [parent-type child-type]
  (let [definitions (mapv #(assoc % :namespace "pin-lineage")
                          [{:name :wide :type {:label :any}}
                           {:name :text-only :type {:label :text}}
                           {:name :base :args {:value {:type :any}} :return-type :any}
                           {:name :parent :parent :base :args {:value {:as :value :type parent-type}}}
                           {:name :child :parent :parent :args {:value {:as :value :type child-type}}}])
        context (rename/prepare-context (parse/prepare-module definitions {} {}))
        child (get-in context [:defs-by-name :child])
        rows (parse/parse-prepared-module (assoc context :fn-defs [child]))
        verified (source/verify-module (source/plan-module definitions context) context)
        entry (last (:definitions verified))]
    {:context context :child child :rows rows :entry entry
     :parent (ids/fn-id "pin-lineage" :parent)
     :slot (ids/slot-id (ids/fn-id "pin-lineage" :base) :value)}))


(deftest a-data-pin-respects-every-intermediate-physical-type-policy
  (doseq [[parent child] [[:wide :wide] [:wide :text-only]]]
    (let [{:keys [entry slot]} (fixture parent child)
          row (first (get-in entry [:v2 :bindings]))]
      (is (= :authored-source-equivalent (:verification entry)))
      (is (= (ids/binding-id (:identity entry) slot) (:id row)))
      (is (= [slot] (:target-path row)))
      (is (= (ids/fn-id "pin-lineage" child) (:type-override-fn-id row)))
      (is (empty? (get-in entry [:v2 :binding-state])))))
  (doseq [[parent child] [[:text-only :wide] ['[:fn {:item a} b] :wide]
                          ['[:fn {:item a} b] [:list :any]]]]
    (let [{:keys [entry]} (fixture parent child)]
      (is (not= :authored-source-equivalent (:verification entry)))
      (is (seq (:blockers entry))))))


(deftest an-inherited-policy-needs-its-exact-source-binding-and-type-fk
  (let [{:keys [context child rows parent slot]} (fixture :wide :text-only)
        original parse/parse-prepared-module
        parent-binding (ids/binding-id parent slot)
        resolve-pin #(annotations/annotation context child rows :value)]
    (is (some? (resolve-pin)))
    (doseq [tamper [#(assoc % :id (random-uuid))
                    #(assoc % :slot-id (random-uuid))
                    #(assoc % :type-override-fn-id (ids/primitive-fn-id :text))
                    #(dissoc % :type-override-fn-id)]]
      (with-redefs [parse/parse-prepared-module
                    (fn [ctx]
                      (mapv #(if (= parent-binding (:id %)) (tamper %) %) (original ctx)))]
        (is (nil? (resolve-pin)))))))
