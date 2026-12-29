(ns ^:integration graphden.packages.web.crud-parse-flags-test
  "The two fn-row FLAG fragments of `:parse-fn-from-form` the editor's
   card strips write through — `:lambda-params` (the λ chip) and
   `:branch-local?` (the 📍 strip). Both are pure composed fn-defs over
   the parsed form-data map; this executes them through the golden
   registry so the three-state wire (`\"\"` / `\"[]\"` / CSV, and
   `\"true\"` / `\"false\"`) is pinned where a drift would otherwise
   surface as a card that cannot clear its declaration."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.installed-stock :as installed]))


(use-fixtures :once (ga/fixture (ns-name *ns*)))


(defn- parse
  "Run the named fragment over `form-data`."
  [fragment occurrences form-data]
  (installed/execute-repeated (:ctx ga/*bootstrap*) (ga/fn-id fragment)
                              {:form-data occurrences} {:form-data form-data}))


(deftest lambda-params-fragment
  (testing "absent → {} — a PUT that does not mention the field leaves it alone"
    (is (= {} (parse :_parse-fn-form-lambda-params-fragment 5 {:name "x"}))))
  (testing "blank or \"null\" → nil — back to derived"
    (is (= {:lambda-params nil} (parse :_parse-fn-form-lambda-params-fragment 5 {:lambda-params ""})))
    (is (= {:lambda-params nil} (parse :_parse-fn-form-lambda-params-fragment 5 {:lambda-params "null"}))))
  (testing "\"[]\" → [] — everything captured, no per-call input"
    (is (= {:lambda-params []} (parse :_parse-fn-form-lambda-params-fragment 5 {:lambda-params "[]"}))))
  (testing "CSV → the ordered vector, trimmed, colons stripped, stored as strings"
    (is (= {:lambda-params ["request" "limit"]}
           (parse :_parse-fn-form-lambda-params-fragment 5 {:lambda-params " :request, limit ,"})))))


(deftest branch-local-fragment
  (testing "absent → {}"
    (is (= {} (parse :_parse-fn-form-branch-local-fragment 2 {:name "x"}))))
  (testing "\"true\" → true; anything else → false"
    (is (= {:branch-local? true} (parse :_parse-fn-form-branch-local-fragment 2 {:branch-local "true"})))
    (is (= {:branch-local? false} (parse :_parse-fn-form-branch-local-fragment 2 {:branch-local "false"})))
    (is (= {:branch-local? false} (parse :_parse-fn-form-branch-local-fragment 2 {:branch-local ""})))))
