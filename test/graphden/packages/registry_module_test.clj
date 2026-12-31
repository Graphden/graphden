(ns graphden.packages.registry-module-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.packages.registry-module :as registry]))


(def ^:private entry
  {:name :caller :namespace "demo" :parent :core.logic/if :input-format 2
   :input {} :bind [[:then [:ref :demo/callee]] [:else [:value :demo/callee]]]})


(def ^:private callee
  (assoc entry :name :callee :bind []))


(defn- relocate
  [entries]
  (registry/registry-source entries (constantly "demo@1-0-0")))


(deftest only-local-references-are-relocated
  (let [qualified (keyword "demo@1-0-0" "callee")
        items [[:ref :demo/callee] [:value [:ref :demo/callee]]]
        owner (update entry :bind conj [[:test :items] [:list-builder {:tail :append-only :items items}]])
        result (first (:entries (relocate [owner callee])))]
    (is (= :core.logic/if (:parent result)))
    (is (= [:ref qualified] (get-in result [:bind :then])))
    (is (= [:value :demo/callee] (get-in result [:bind :else])))
    (is (= [[:ref qualified] [:value [:ref :demo/callee]]]
           (get-in result [:bind [:test :items] 1 :items])))))


(deftest registry-rejects-ambiguous-or-untrusted-input
  (doseq [changed [(assoc entry :args {})
                   (assoc entry :namespace "other")
                   (assoc entry :input-format 1)
                   (assoc entry :input-type-fn-id (random-uuid))
                   (assoc entry :parent :unqualified)
                   (assoc entry :name :callee)
                   (assoc entry :bind [[:test [:ref :other/callee]]])
                   (assoc entry :bind [[:test [:ref :demo/missing]]])
                   (assoc entry :bind [[:test [:ref :callee]]])
                   (assoc entry :bind [[:then [:value 1]] [:then [:value 2]]])
                   (assoc entry :bind [[:test [:ref :demo/callee :extra]]])
                   (assoc entry :bind [[:test [:value 1] :extra]])]]
    (is (thrown? clojure.lang.ExceptionInfo (relocate [changed callee])))))


(deftest relocate-qualified-sibling-references-and-retain-path-policies
  (let [owner (assoc entry :return-type :text :configure [[[:choice :title] {:type :text}]]
                     :bind [[:then [:ref :demo.child/callee]] [:else [:value :demo.child/callee]]])
        child (assoc callee :namespace "demo.child")
        paths {"demo" "demo@1" "demo.child" "demo@1.child"}
        [caller target] (:entries (registry/registry-source [owner child] paths))]
    (is (= "demo@1.child" (:namespace target)))
    (is (= [:ref (keyword "demo@1.child" "callee")] (get-in caller [:bind :then])))
    (is (= [:value :demo.child/callee] (get-in caller [:bind :else])))
    (is (= :text (:return-type caller)))
    (is (= {[:choice :title] {:type :text}} (:configure caller)))
    (is (thrown? clojure.lang.ExceptionInfo
          (registry/registry-source [(update owner :configure into (:configure owner)) child] paths)))))


(deftest relocate-declaration-references-without-changing-data
  (let [record {:namespace "demo.types" :name :item :type {:title :text}}
        records {:namespace "demo.types" :name :items :list :demo.types/item}
        caller (assoc entry :return-type :demo.types/items
                      :configure [[[:then] {:type :demo.types/item :default :demo.types/item}]])
        paths {"demo" "demo@1" "demo.types" "demo@1.types"}
        [body _ _ items] (:entries (registry/registry-source [caller callee record records] paths))]
    (is (= (keyword "demo@1.types" "items") (:return-type body)))
    (is (= (keyword "demo@1.types" "item") (:list items) (get-in body [:configure [:then] :type])))
    (is (= :demo.types/item (get-in body [:configure [:then] :default])))
    (is (thrown? clojure.lang.ExceptionInfo
          (registry/registry-source [caller callee (assoc record :parent :demo/callee)] paths)))))


(deftest type-variable-markers-are-interpreted-only-in-type-positions
  (let [marker [:graphden.input/value-variable "item"]
        owner (assoc entry :input {:xs {:type [:list marker] :default marker}})
        parsed (first (:entries (relocate [owner callee])))]
    (is (= '[:list item] (get-in parsed [:input :xs :type])))
    (is (= marker (get-in parsed [:input :xs :default])))))


(deftest copied-module-preserves-literals-and-rebases-local-references
  (let [copy #(-> % (dissoc :input-format)
                  (assoc :source-namespace "demo" :namespace "copy")
                  (update :bind (partial into {})))
        caller (copy entry)
        target (copy callee)
        [result] (:entries (registry/relocate-declarations [caller target]))]
    (is (= :core.logic/if (:parent result)))
    (is (= [:ref :copy/callee] (get-in result [:bind :then])))
    (is (= [:value :demo/callee] (get-in result [:bind :else])))
    (doseq [changed [(dissoc caller :source-namespace)
                     (assoc caller :namespace "other")
                     (assoc caller :bind [])
                     (assoc-in caller [:bind :then] [:ref :demo/missing])]]
      (is (thrown? clojure.lang.ExceptionInfo (registry/relocate-declarations [changed target]))))))


(deftest relocate-a-local-parent-without-rewriting-input-names
  (let [owner (assoc entry :parent :demo/callee :public-names {[:a :b] :result})
        copy (first (:entries (relocate [owner callee])))]
    (is (= (keyword "demo@1-0-0" "callee") (:parent copy)))
    (is (= (:public-names owner) (:public-names copy)))))


(deftest installed-dependencies-include-nested-types-only-in-type-positions
  (let [definition {:input {:field {:type [:list {:nested :lib/item}] :default :data/example}}
                    :return-type [:fn {:arg :lib/arg} [:refine :text [:not= :data/literal]]]
                    :configure {[:field] {:description "test"}}
                    :bind {:field [:value :data/only]}}]
    (is (= #{:lib/item :lib/arg :text} (#'registry/type-dependencies [definition])))))
