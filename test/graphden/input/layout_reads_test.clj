(ns graphden.input.layout-reads-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.layout-reads :as layout]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(deftest only-the-checked-layout-stage-can-read-the-parse-result
  (let [owner (ids/fn-id "app.layout" :_compute-layout)
        stage (ids/fn-id "app.layout" :_layout-build-elements)
        scope [owner [(random-uuid)]]
        address [scope [(random-uuid)]]
        analysis {:fn-id owner :scopes {(second scope) {:fn-id stage}}}
        scopes {scope {:target-id stage}}
        expression {:op :read :type layout/parsed}
        read-type #(layout/read-type %1 {address %2} scopes address layout/parsed)
        check (validator/build (read-type analysis expression))]
    (doseq [v [{:root-id (random-uuid) :expansions {}} {:ok false :error "empty"}]]
      (is (= v (check v))))
    (doseq [v [{:ok false} {:root-id "bad" :expansions {}} nil]]
      (is (thrown? clojure.lang.ExceptionInfo (check v))))
    (is (nil? (read-type (assoc analysis :fn-id stage) expression)))
    (is (nil? (read-type (assoc-in analysis [:scopes (second scope) :fn-id] owner) expression)))
    (is (nil? (read-type analysis (assoc expression :type :any))))
    (is (nil? (read-type analysis (assoc expression :op :literal))))))


(deftest original-layout-stage-checks-the-complete-result-on-read
  (let [owner (ids/fn-id "app.layout" :_compute-layout)
        scope [owner []]
        address [scope [(random-uuid)]]
        analysis {:fn-id owner :scopes {[] {:fn-id owner}}}
        domain [:union {:nodes [:list :jsonb] :edges [:list :jsonb]} (second layout/parsed) (last layout/parsed)]
        read-type #(layout/read-type analysis {address {:op %1 :type domain}} {scope {:target-id owner}} address %2)]
    (doseq [op [:invoke :read]]
      (let [check (validator/build (read-type op domain))]
        (is (= {:nodes [] :edges []} (check {:nodes [] :edges []})))
        (is (thrown? clojure.lang.ExceptionInfo (check {:nodes []})))
        (is (nil? (read-type op :any)))))
    (is (nil? (read-type :literal domain)))))
