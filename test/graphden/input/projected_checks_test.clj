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
                   :root-entry {:fn-id id :namespace "core.system" :name :call-with :control-op :apply-named :effects #{}
                                :args {:func scheme :args [:map :keyword :any]} :return 'a}}
        projection {:expected-type narrow
                    :reference {:mode :projection :source source :actual-type narrow}
                    :expression {:kind :projection :scope scope :path (second source)}}
        origin {:reference {:mode :graph-callable :capture-resolved? true :callable-type actual}}
        graph {:scopes {[] {:signature-source signature :bindings {address projection source origin}}}
               :closures {source {:parameters [:id :error] :callable-type actual}}}
        check #(#'obligations/named-call-check? % address narrow scheme)]
    (is (= narrow (check graph)))
    (let [field {:id (first (second source)) :type narrow}
          supplied (-> graph
                       (update-in [:scopes [] :bindings] dissoc source)
                       (assoc-in [:scopes [] :configured-contract :fields] [field]))]
      (is (= narrow (check supplied)))
      (is (not (check (assoc-in supplied [:scopes [] :configured-contract :fields 0 :type] :any)))))
    (is (not (check (assoc-in graph [:scopes [] :signature-source :root-entry :name] :call-noargs))))
    (let [reordered (assoc narrow 1 (array-map :error [:union :null :text] :id :uuid))]
      (is (= reordered (#'obligations/named-call-check? graph address reordered scheme))))
    (is (not (check (update-in graph [:scopes [] :signature-source :root-entry] dissoc :control-op))))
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


(deftest worker-boundary-requires-the-actual-native-and-replayable-inputs
  (let [id (ids/fn-id "example.tasks" :run-task)
        owner (random-uuid)
        root [owner []]
        scope [owner [(random-uuid)]]
        path [(ids/slot-id id :body)]
        signature {:base-fn-id id :argument-paths {:body path}
                   :root-entry {:fn-id id :name :run-task :namespace "example.tasks" :control-op :spawn-worker
                                :args {:body [:fn {} :any :any :unknown]}
                                :return [:fn {} :null :any :unknown] :effects #{:process}}}
        source [root [(random-uuid)]]
        read-at [scope [(random-uuid)]]
        supplied {read-at {:op :read :source source} source {:op :supplied}}
        check (fn [native expressions]
                (#'ir/worker-inputs {:root-scope root :scopes {[] {:signature-source native}}}
                                    expressions {root signature} [root path] scope))]
    (is (= #{} (check signature supplied)))
    (let [unmarked (update signature :root-entry dissoc :control-op)]
      (is (nil? (#'ir/worker-inputs {:root-scope root :scopes {[] {:signature-source unmarked}}}
                                    supplied {root unmarked} [root path] scope))))
    (is (nil? (check (assoc-in signature [:root-entry :effects] #{}) supplied)))
    (is (nil? (check (assoc signature :base-fn-id (random-uuid)) supplied)))
    (is (nil? (check signature (assoc-in supplied [source :op] :invoke))))
    (is (nil? (check signature (assoc-in supplied [source :default-source] read-at))))))


(deftest named-map-forwarding-checks-the-root-contract
  (let [owner (random-uuid)
        slot (random-uuid)
        root [[owner []] [slot]]
        field [[owner [(random-uuid)]] [(random-uuid)]]
        t [:fn {:id :uuid :value :text} :any :any :unknown]
        graph {:scopes {[] {:configured-contract {:fields [{:id slot :type t}]}}
                        (second (first field))
                        {:bindings {field {:reference {:mode :projection :source root :actual-type t}
                                           :expected-type t
                                           :expression {:kind :projection :scope (first root) :path [slot]}}}}}}
        check #(#'obligations/named-argument-source? % field t)]
    (is (check graph))
    (let [path (second (first field))
          entry {:id (first (second field)) :type t}
          nested (-> graph (assoc :root-scope [owner []])
                     (assoc-in [:scopes path] {:configured-contract {:fields [entry]}
                                               :remaining-contract {:fields [entry]}}))]
      (is (check nested))
      (is (not (check (assoc nested :hidden-input-addresses #{field}))))
      (is (not (check (update-in nested [:scopes path] dissoc :remaining-contract))))
      (is (not (check (assoc nested :root-scope [(random-uuid) []])))))
    (is (not (check (assoc-in graph [:scopes [] :configured-contract :fields 0 :type] :any))))
    (is (not (check (assoc-in graph [:scopes [] :bindings root] {:reference {:mode :value}}))))))
