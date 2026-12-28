(ns ^:serial graphden.input.mapped-sequence-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.mapped-sequence :as mapped]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (run))))


(deftest transformed-checks-do-not-admit-arbitrary-sequential-value-classes
  (let [check (mapped/build-check (mapped/->ElementCheck {:id :uuid}))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match the required type" (check [{:id (random-uuid)}])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match the required type" (check (list {:id (random-uuid)}))))))


(deftest dictionary-elements-use-the-same-transforming-check
  (let [good {:payload false}
        check (mapped/build-check (mapped/->ElementCheck [:map :keyword :any]))
        rows (check (lazy-seq (cons good (lazy-seq (list {0 :bad-key})))))]
    (is (= good (first rows)))
    (is (= [{:path [1 0 :key] :code :type-mismatch}]
           (try (second rows)
                (catch clojure.lang.ExceptionInfo e (:errors (ex-data e))))))))


(deftest checked-computed-list-preserves-indexed-values-and-lazy-element-demand
  (let [required (mapped/->ComputedElements [:map :keyword :any])
        optional (assoc required :nullable? true)]
    (doseq [receipt [required optional]]
      (let [guard (mapped/build-check receipt)
            value [{:id 1}]
            result (guard value)
            events (atom [])
            tail (lazy-seq (swap! events conj :tail) (list {"extra" 3}))
            streamed (guard (cons {:id 2} tail))]
        (is (identical? value result))
        (is (= {:id 1} (get result 0)))
        (is (= [{:id 1} {:id 2}] (conj result {:id 2})))
        (is (= {:id 2} (first streamed) (first streamed)))
        (is (empty? @events))
        (is (= [{:path [1 0 :key] :code :type-mismatch}]
               (try (dorun (take 2 streamed)) nil (catch clojure.lang.ExceptionInfo e (:errors (ex-data e))))))
        (is (= [:tail] @events))))
    (is (thrown? clojure.lang.ExceptionInfo ((mapped/build-check required) nil)))
    (is (nil? ((mapped/build-check optional) nil)))))


(deftest nested-equality-checks-leave-unread-tails-alone
  (let [guard (mapped/build-check (assoc (mapped/->ComputedElements [:list [:map :keyword :any]]) :comparison? true))
        events (atom [])
        inside (cons {:id 1} (lazy-seq (swap! events conj :inner) (list {"bad" 0})))
        outside (cons inside (lazy-seq (swap! events conj :outer) (list [])))
        checked (guard outside)]
    (is (not= [[{:id 2}]] checked))
    (is (empty? @events))
    (is (= [{:path [0 1 0 :key] :code :type-mismatch}]
           (try (second (first checked)) (catch clojure.lang.ExceptionInfo e (:errors (ex-data e))))))
    (is (= [:inner] @events))
    (is (= {:id 3} (get-in (guard [[{:id 3}]]) [0 0])))))
