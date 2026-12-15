(ns graphden.input.stored-rule-aliases-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.context :as context]
    [graphden.input.stored-rule-aliases :as rules]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(def ^:private base (ids/fn-id "test.logic" :choose))
(def ^:private positive (ids/fn-id "test.numeric" :positive-int))
(def ^:private definition {:namespace "test.numeric" :name :positive-int :refine {:base :int :constraint [:> 0]}})


(def ^:private signature
  {:namespace "test.logic" :name :choose :fn-id base
   :physical-abi {:arguments {} :return-type-id (ids/primitive-fn-id :any)}
   :return-type-rule identity :local-type-rule-evidence {:return-type-rule identity}
   :local-type-rule-aliases {:positive-int :test.numeric/positive-int}})


(defn- installed
  [entry definitions]
  (get (rules/with-catalog {base entry} definitions) base))


(defn- resolve-rules
  [ctx entry]
  (rules/with-verified-aliases ctx {base {:root-entry entry :base-fn-id base}}))


(deftest stored-rule-dependencies-do-not-need-a-visible-argument-fk
  (let [entry (installed signature [definition])
        cold (context/build-context {})
        ctx (resolve-rules cold entry)
        hostile {:positive-int :text}]
    (is (= signature entry))
    (is (empty? (:fns ctx)))
    (is (= {:positive-int positive} (:alias-ids ctx)))
    (is (= {} (:aliases cold)))
    (binding [types/*type-aliases-override* (atom hostile) types/*alias-view* hostile]
      (is (context/call-with-types ctx #(types/subtype? :positive-int :int)))
      (let [check (context/call-with-types ctx #(validator/build :positive-int))]
        (is (= 3 (check 3)))
        (is (thrown? clojure.lang.ExceptionInfo (check 0)))
        (is (thrown? clojure.lang.ExceptionInfo (check "3"))))
      (is (= :text (types/resolve-alias :positive-int))))))


(deftest only-an-unambiguous-declaration-of-the-audited-rule-contributes
  (let [ctx (context/build-context {})]
    (doseq [entry [(installed signature [])
                   (installed (installed signature [definition]) [])
                   (installed signature [definition definition])
                   (installed signature [(assoc definition :namespace "unrelated")])
                   (installed (dissoc signature :physical-abi) [definition])
                   (installed (assoc signature :return-type-rule constantly) [definition])
                   (installed (assoc signature :namespace "unrelated") [definition])]]
      (is (= ctx (resolve-rules ctx entry))))))


(defn- rejection
  [ctx entry]
  (try (resolve-rules ctx entry)
       (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(deftest conflicting-cold-evidence-cannot-be-replaced-by-the-catalog
  (let [entry (installed signature [definition])
        row {:id positive :name "positive-int" :base-fn-id (ids/primitive-fn-id :int) :constraint [:> 0]}
        ctx (context/build-context {:fns {positive row}})]
    (is (= [:refine :int [:> 0]] (get-in (resolve-rules ctx entry) [:aliases :positive-int])))
    (doseq [changed [(assoc-in ctx [:fns positive :constraint] [:>= 0])
                     (assoc-in ctx [:fns positive :org-id] (random-uuid))
                     (assoc-in ctx [:fns positive :base-fn-id] (ids/primitive-fn-id :text))
                     (assoc-in ctx [:type-bodies positive] :text)
                     (assoc-in ctx [:aliases :positive-int] :any)
                     (assoc-in ctx [:alias-ids :positive-int] (random-uuid))]]
      (is (= :rule-alias-mismatch (rejection changed entry))))
    (is (= :rule-signature-view-required (rejection ctx (assoc entry :return-type-rule constantly))))))
