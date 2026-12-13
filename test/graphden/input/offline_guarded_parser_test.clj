(ns graphden.input.offline-guarded-parser-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-guarded-parser :as guarded]
    [graphden.packages.records.ids :as ids]))


(deftest error-arm-requires-a-literal-false-tag-from-the-authenticated-identity
  (let [owner (random-uuid) path [(random-uuid)]
        constant (ids/fn-id "core.logic" :const)
        field [(ids/slot-id constant :value)]
        source {:base-fn-id constant :argument-paths {:value field}
                :root-entry {:fn-id constant :namespace "core.logic" :name :const
                             :args '{:value a} :return 'a :effects #{}}}
        address [[owner path] field]
        record {:ok false :error "invalid"}
        binding {:reference {:mode :literal} :expression {:kind :literal :value record}}
        analysis {:scopes {path {:signature-source source :bindings {address binding}}}}
        valid? #(#'guarded/checked-error? % owner path)]
    (is (valid? analysis))
    (is (not (valid? (assoc-in analysis [:scopes path :bindings address :expression :value :ok] true))))
    (is (not (valid? (assoc-in analysis [:scopes path :bindings address :reference :mode] :value))))
    (is (not (valid? (assoc-in analysis [:scopes path :signature-source :base-fn-id] (random-uuid)))))))


(deftest historical-caller-overrides-cannot-change-the-condition-or-its-read
  (let [owner (random-uuid) writer {:id (random-uuid)} call (random-uuid)
        choose (random-uuid) handler (random-uuid) body (random-uuid) host (random-uuid)
        consumer [choose handler body]
        roles {:then {:uses [choose]} :native {:uses consumer :fn-id host}}
        graph-port [(ids/slot-id host :graph)]
        projection {:scope-path (into [call] consumer) :target-path graph-port :expression-kind "projection"}
        target {:input-binding [{:id call :ref-fn-id owner} projection]}
        valid? #(guarded/protected-in-callers? % owner writer roles)]
    (is (valid? target))
    (is (not (valid? (assoc target :input-binding-version [(assoc projection :target-path [(random-uuid)])]))))
    (is (not (valid? (assoc target :input-binding-version [(assoc projection :scope-path [call choose])]))))
    (is (not (valid? (assoc target :input-binding-version [(assoc projection :scope-path [call (:id writer)])]))))))
