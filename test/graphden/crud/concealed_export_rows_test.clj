(ns ^:serial graphden.crud.concealed-export-rows-test
  "`crud.entities/concealed-export-rows` — the raw rows a BYO executor
   loads, as the viewer may see them (docs/SECURITY_MODEL.md layer 9).

   `^:serial` — the view-impl seam is a process-global atom."
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.crud.entities :as entities]))


(defn- uid
  [n]
  (java.util.UUID/fromString (format "00000000-0000-0000-0000-%012d" n)))


(def ^:private base (uid 1))
(def ^:private helper (uid 2))
(def ^:private shared (uid 3))
(def ^:private mine (uid 4))
(def ^:private src-slot (uid 20))


(def ^:private rows
  {:fns [{:id base :name "echo" :parent-ids [] :return-type-fn-id base}
         ;; an anonymous helper only the shared fn is built from
         {:id helper :name nil :parent-ids [base]}
         {:id shared :name "shared" :parent-ids [base]}
         {:id mine :name "mine" :parent-ids [shared]}]
   :slots [{:id src-slot :name "v" :type-fn-id base}]
   :fn-slots [{:fn-id base :slot-id src-slot :position 0}]
   :input-bindings [{:id (uid 30) :fn-id shared :scope-path [] :target-path [src-slot]
                     :expression-kind "ref" :ref-fn-id helper}
                    {:id (uid 31) :fn-id mine :scope-path [] :target-path [src-slot]
                     :expression-kind "value" :value [1] :value-present true}
                    {:id (uid 40) :fn-id shared :scope-path [] :target-path [src-slot]
                     :public-name "w"}]})


(deftest nothing-hidden-ships-the-rows-as-they-are
  (is (identical? rows (entities/concealed-export-rows rows)) "no filter installed"))


(deftest a-hidden-fn-ships-as-its-signature
  (reset! entities/view-impl-filter
          (fn [g]
            (entities/strip-impl-of g (into #{} (comp (filter (comp #{"shared"} :name)) (map :id))
                                            (:fns g)))))
  (try
    (let [out (entities/concealed-export-rows rows)
          by-id (into {} (map (juxt :id identity)) (:fns out))]
      (testing "the hidden fn: no parents, marked concealed"
        (is (= {:id shared :name "shared" :parent-ids [] :concealed? true} (get by-id shared))))
      (testing "none of its input references or internal renames"
        (is (= [[(uid 31) [1]]] (mapv (juxt :id :value) (:input-bindings out))))
        (is (not-any? #(= shared (:fn-id %)) (:fn-slots out))))
      (testing "the anonymous helper only it was built from is left out"
        (is (not (contains? by-id helper))))
      (testing "the viewer's own fn built on it ships whole"
        (is (= [shared] (:parent-ids (get by-id mine))))
        (is (nil? (:concealed? (get by-id mine))))))
    (finally (reset! entities/view-impl-filter nil))))
