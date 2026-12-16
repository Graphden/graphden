(ns graphden.input.offline-retry-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.ir :as ir]
    [graphden.input.migration :as migration]
    [graphden.input.offline-retry :as retry]
    [graphden.packages.records.ids :as ids]))


(deftest step-parameters-require-both-the-original-function-and-its-event
  (let [id (ids/fn-id "core.concurrency" :_retry-step)
        event (random-uuid)
        source {:fn [{:id id}] :fn-version [{:id event :fn-id id}]}
        change #(assoc % :input-type-fn-id (migration/derived-id :input-type id) :lambda-params ["input" "self"])
        plan {:mapping {:retry-step event} :changes (update-vals source #(mapv change %))}]
    (is (= id (retry/verified-step source plan)))
    (is (nil? (retry/verified-step source (dissoc plan :mapping))))
    (doseq [path [[:mapping :retry-step] [:changes :fn 0 :lambda-params] [:changes :fn-version 0 :input-type-fn-id]]]
      (is (thrown? clojure.lang.ExceptionInfo (retry/verified-step source (assoc-in plan path (random-uuid))))))))


(deftest projected-nullary-requires-the-actual-checked-result-and-effects
  (let [id (random-uuid)
        address [[id [(random-uuid)]] [(random-uuid)]]
        source [[id []] [(random-uuid)]]
        expressions {address {:op :read :source source} source {:op :closure}}
        closures {source {:parameters []}}
        actual [:fn {} :text #{:db} #{:jvm-server}]
        reference {:mode :graph-callable :actual-type actual :callable-type actual :capture-resolved? true}
        valid? (fn [ref expected]
                 (#'ir/projected-nullary? {:scopes {[] {:bindings {source {:reference ref}}}}}
                                          expressions closures address expected))]
    (is (valid? reference [:fn {} :text :any :unknown]))
    (is (not (valid? reference [:fn {} :int :any :unknown])))
    (is (not (valid? reference [:fn {} :text #{} :unknown])))
    (is (not (valid? (dissoc reference :capture-resolved?) actual)))
    (is (not (valid? (assoc reference :mode :value) actual)))))
