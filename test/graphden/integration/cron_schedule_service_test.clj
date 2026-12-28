(ns ^:integration graphden.integration.cron-schedule-service-test
  (:require
    [clojure.test :refer [deftest use-fixtures]]
    [graphden.test-infra.golden-app :as golden]
    [graphden.test-infra.service :as service]))


(use-fixtures :once (golden/fixture (ns-name *ns*) ["core" "web"]))


(deftest ^:slow cron-service-lifecycle-through-reconciler-test
  (service/exercise-triggers! service/cron :cron-trigger [:cron-tick]))
