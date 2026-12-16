(ns graphden.input.projected-checks-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.ir :as ir]
    [graphden.input.obligations :as obligations]
    [graphden.packages.records.ids :as ids]))


(deftest named-map-call-retains-the-pinned-contract
  (let [id (ids/fn-id "core.system" :call-with)
        scope [(random-uuid) []]
        paths (into {} (map #(vector % [(ids/slot-id id %)])) [:func :args])
        address [scope (:func paths)]
        source [scope [(random-uuid)]]
        narrow [:fn {:id :uuid :error [:union :null :text]} :any :any :unknown]
        actual (assoc narrow 2 :keyword 3 #{:db} 4 #{:jvm-server})
        scheme '[:fn {} a :any :unknown]
        signature {:base-fn-id id :argument-paths paths
                   :root-entry {:fn-id id :namespace "core.system" :name :call-with :effects #{}
                                :args {:func scheme :args [:map :keyword :any]} :return 'a}}
        projection {:expected-type narrow
                    :reference {:mode :projection :source source :actual-type narrow}
                    :expression {:kind :projection :scope scope :path (second source)}}
        origin {:reference {:mode :graph-callable :capture-resolved? true :callable-type actual}}
        graph {:scopes {[] {:signature-source signature :bindings {address projection source origin}}}
               :closures {source {:parameters [:id :error] :callable-type actual}}}
        check #(#'obligations/named-call-check? % address narrow scheme)]
    (is (= narrow (check graph)))
    (is (not (check (assoc-in graph [:scopes [] :signature-source :root-entry :name] :call-noargs))))
    (is (not (check (assoc-in graph [:closures source :parameters] [:error :id]))))
    (is (not (check (assoc-in graph [:scopes [] :bindings source :reference :capture-resolved?] false))))
    (is (not (check (assoc-in graph [:scopes [] :bindings address :expression :path] [(random-uuid)]))))
    (is (not (#'obligations/named-call-check? graph address narrow (assoc scheme 2 :int))))))


(deftest record-projection-validates-the-whole-value-only-at-the-consumer
  (let [scope [(random-uuid) []]
        [input via dest] (repeatedly 3 #(vector scope [(random-uuid)]))
        expected {:id :uuid :payload :jsonb}
        projection (fn [address]
                     {:expression {:kind :projection :scope scope :path (second address)}
                      :reference {:mode :projection :source address}})
        analysis {:scopes {[] {:bindings {via (projection input) dest (projection via)}}}}
        expressions {dest {:op :read :source via :type expected}
                     via {:op :read :source input :type :any} input {:op :supplied :type :any}}
        check #(#'ir/projected-record-read analysis % dest expected)]
    (is (= expected (check expressions)))
    (is (not (check (assoc-in expressions [via :nil-when-absent?] true))))
    (is (not (check (assoc-in expressions [via :source] dest))))
    (is (not (check (assoc-in expressions [dest :type] :any))))
    (is (not (check (assoc-in expressions [input :op] :invoke))))))
