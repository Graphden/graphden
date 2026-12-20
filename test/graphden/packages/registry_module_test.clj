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
