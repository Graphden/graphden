(ns graphden.input.mcp-request-memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.mcp-request-memo :as memo]
    [graphden.input.package-identity :as package]))


(deftest direct-query-needs-the-same-typed-storage-cell
  (let [[owner first-edge second-edge port] (repeatedly 4 random-uuid)
        anchor [[owner []] [port]]
        mid [[owner [first-edge]] [port]]
        call [[owner [first-edge second-edge]] [port]]
        domain [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]
        read-cell (fn [from] {:op :read :type domain :source from})
        binding (fn [source]
                  {:reference {:mode :projection :source source}
                   :expression {:kind :projection :scope (first source) :path (second source)}})
        analysis {:scopes {[first-edge] {:bindings {mid (binding anchor)}}
                           [first-edge second-edge] {:bindings {call (binding mid)}}}}
        plan {:expressions {anchor {:op :supplied :type domain} mid (read-cell anchor) call (read-cell mid)}
              :value-obligations {mid [domain]} :container-obligations {}}
        check #(domain/direct-query? %1 %2 anchor call)]
    (is (check analysis plan))
    (is (not (check (assoc-in analysis [:scopes [first-edge] :bindings mid :reference :source] call) plan)))
    (doseq [changed [(assoc-in plan [:expressions anchor :op] :literal)
                     (assoc-in plan [:expressions mid :source] call)
                     (assoc-in plan [:expressions mid :presence-source] anchor)
                     (assoc-in plan [:expressions call :type] :any)
                     (assoc-in plan [:value-obligations mid] [:text])
                     (assoc-in plan [:container-obligations call] [:jsonb])]]
      (is (not (check analysis changed))))))


(deftest standalone-execute-cannot-fall-back-to-repeated-writes
  (let [tool @#'memo/execute-tool
        operation @#'memo/execute-run
        analysis {:fn-id tool}
        call {:op :invoke :target-id operation}
        once {:expressions {:a call}}
        twice {:expressions {:a call :b call}}]
    (with-redefs [package/known? (constantly true)]
      (is (nil? (memo/operations-for-request once analysis)))
      (is (= :trace-execution-sharing-required
             (try (memo/operations-for-request twice analysis)
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest dispatch-cannot-execute-three-trace-arms-without-a-shared-request
  (let [owner @#'memo/dispatch
        via [(random-uuid)]
        query [[owner []] [(random-uuid)]]
        request [[owner []] [(random-uuid)]]
        local [[owner via] [@#'memo/request]]
        scopes {via {:fn-id @#'memo/execute-tool}}
        calls (into {} (for [n (range 3)]
                         [[[owner via] [n]] {:op :invoke :target-id @#'memo/execute-run
                                             :scope [owner (conj via n)]}]))
        analysis {:fn-id owner :scopes scopes
                  :public-input {:routes {[:storage-query] {:address query} [:request] {:address request}}}}
        expressions (assoc calls query {:op :supplied :type [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]}
                           local {:op :read :source request :type :any :nil-when-absent? true})]
    (with-redefs [package/known? (constantly true)]
      (is (= :trace-execution-sharing-required
             (try (memo/operations-for-request {:expressions expressions :container-obligations {} :value-obligations {}} analysis)
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))
