(ns ^:integration graphden.integration.start-all-service-test
  (:require
    [clojure.test :refer [deftest use-fixtures]]
    [graphden.test-infra.golden-app :as golden]
    [graphden.test-infra.service :as service]))


(use-fixtures :once (golden/fixture (ns-name *ns*) ["core" "web"]))


(deftest ^:slow start-all-service-lifecycle-through-reconciler-test
  (service/exercise-triggers!
    (into service/cron
          [{:name :interval-tick :parent :current-time-ms}
           {:name :trace-interval :parent :traced-call :bind {:fn [:ref :interval-tick]}}
           {:name :interval-trigger :parent :interval
            :bind {[:body :body :steps :item-0 :every-ms] [:value 200]
                   [:body :body :steps :item-1 :fn] [:ref :trace-interval]}}
           {:name :jobs :parent :start-all
            :bind {:triggers [:list-builder {:tail :append-only
                                             :items [[:ref :cron-trigger] [:ref :interval-trigger]]}]}}])
    :jobs [:cron-tick :interval-tick]))
