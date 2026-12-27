(ns graphden.input.variables-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.variables :as variables]
    [graphden.types.core :as types]))


(deftest independent-uses-do-not-share-polymorphic-solutions-test
  (let [[owner a b] (repeatedly 3 random-uuid)
        left (variables/type-in-scope [owner [a]] 'a)
        right (variables/type-in-scope [owner [b]] 'a)
        solution (types/unify right :text (types/unify left :int {}))]
    (is (not= left right))
    (is (= :int (types/resolve solution left)))
    (is (= :text (types/resolve solution right)))))


(deftest a-single-positional-value-can-feed-independently-instantiated-readers
  (let [left '[:union :null [:list :any] [:map a :any]]
        right '[:union :null [:list :any] [:map local :any]]]
    (is (= left (variables/shared-value-domain [:any left right])))
    (is (nil? (variables/shared-value-domain [left '[:union :null [:map local :any]]])))
    (is (nil? (variables/shared-value-domain ['[:tuple a a] '[:tuple b c]])))
    (is (nil? (variables/shared-value-domain [[:map :keyword :any] [:map :text :any]])))))


(deftest generic-positional-readers-share-the-concrete-scalar-domain
  (let [domain [:union :keyword :text]]
    (is (= domain (variables/shared-value-domain ['a :any domain 'local])))
    (is (nil? (variables/shared-value-domain ['a domain :uuid])))
    (is (nil? (variables/shared-value-domain ['a :fn])))
    (is (nil? (variables/shared-value-domain ['a [:map :keyword :any]])))))


(deftest nullable-and-required-list-readers-share-the-existing-required-domain
  (let [required '[:list b]
        nullable '[:union :null [:list a]]
        repeated '[:union :null [:list c]]]
    (doseq [readers [[nullable required repeated] [required nullable :any]]]
      (is (= required (variables/shared-value-domain readers))))
    (doseq [readers [[[:list :text] [:union :null [:list :int]]]
                     [required :null] [nil required] [required [:union :null [:list :any] :text]]
                     ['[:list [:tuple a a]] '[:union :null [:list [:tuple x y]]]]
                     ['[:list [:fn {} :bool #{} [:execution-var x]]]
                      '[:union :null [:list [:fn {} :bool #{} [:execution-var y]]]]]]]
      (is (nil? (variables/shared-value-domain readers))))))


(deftest witnessed-nullable-lookup-domains-retain-the-narrow-reader
  (let [wide '[:union :null [:list :any] [:map k :any]]
        narrow '[:union :null [:map named :any]]]
    (doseq [types [[wide narrow wide] [narrow wide]]]
      (is (= narrow (variables/nullable-lookup-domain types))))
    (doseq [types [[narrow] [wide] [narrow '[:union :null :bool [:map k :any]]]
                   [narrow '[:union :null [:list :any] [:map k :text]]]
                   [[:union :null [:map :text :any]] [:union :null [:list :any] [:map :keyword :any]]]
                   [narrow {:id :uuid}] [nil narrow]]]
      (is (nil? (variables/nullable-lookup-domain types))))))


(deftest positional-record-domain-also-feeds-compatible-dictionary-readers
  (let [record-type {:uri :text :headers [:map :text :text]}
        nullable [:union :null record-type]
        dictionary '[:union :null [:map key :any]]]
    (doseq [readers [[nullable :any dictionary]
                     [dictionary '[:union :null [:map other :any]] nullable]]]
      (is (= nullable (variables/shared-value-domain readers))))
    (doseq [reader [[:map :keyword :any]
                    [:union :null [:map :text :any]]
                    [:union :null [:map :keyword :int]]
                    '[:union :null [:map key key]]
                    [:union :null {:uri :text}]]]
      (is (nil? (variables/shared-value-domain [nullable reader]))))))


(deftest constructor-input-and-return-use-the-same-derived-variable-test
  (let [scope [(random-uuid) [(random-uuid)]]
        descriptor {:type {:configuration 'a}
                    :fields [{:id (random-uuid) :name :configuration :type 'a :required true}]}
        declared (variables/descriptor-in-scope scope descriptor)
        signature (variables/signature-in-scope scope {:args {:configuration 'a} :return 'a})]
    (is (= (:return signature) (get-in signature [:args :configuration])
           (get-in declared [:fields 0 :type]) (get-in declared [:type :configuration])))))


(deftest variable-instantiation-preserves-literal-constraints-and-execution-sort-test
  (let [scope [(random-uuid) []]
        rich [:refine [:fn {:value 'a} 'a #{} [:execution-var 'a]] [:= 'a]]
        result (variables/type-in-scope scope rich)
        callable (types/refine-base result)]
    (is (= [:= 'a] (types/refine-constraint result)))
    (is (not= (types/fn-ret callable) (second (types/fn-execution callable))))
    (is (= result (binding [*print-length* 1 *print-level* 1]
                    (variables/type-in-scope scope rich))))))


(deftest proved-value-renaming-preserves-variable-sort-and-literal-payloads
  (let [left [(random-uuid) []]
        right [(random-uuid) []]
        rich '[:refine [:fn {:value a} a #{} [:execution-var a]] [:= literal-symbol]]
        renaming (variables/value-renaming left right rich)
        a (variables/type-in-scope left 'a)
        before (variables/type-in-scope left rich)
        after (types/resolve renaming before)]
    (is (= (types/fn-execution (types/refine-base before))
           (types/fn-execution (types/refine-base after))))
    (is (= {a (variables/type-in-scope right 'a)} renaming))
    (is (= [:= 'literal-symbol]
           (types/refine-constraint after)))))


(deftest positional-record-must-satisfy-the-strict-reader
  (let [record {:id :uuid :payload :any}
        nullable [:union :null record]]
    (is (= record (variables/shared-value-domain [record nullable])))
    (is (= record (variables/shared-value-domain [nullable record :any])))
    (is (nil? (variables/shared-whole-record [record [:union :null {:id :uuid}]])))
    (is (nil? (variables/shared-whole-record [record [:union :null :text record]])))
    (is (nil? (variables/shared-whole-record [{:id 'a} [:union :null {:id 'a}]])))))


(deftest typed-lists-determine-the-shared-domain-of-sequence-readers
  (doseq [items ['[:list a] [:list :int]]]
    (is (= items (variables/shared-value-domain [:sequence items :sequence])))
    (is (= items (variables/shared-value-domain [items :sequence])))
    (is (nil? (variables/shared-value-domain [items :sequence [:list :text]])))))
