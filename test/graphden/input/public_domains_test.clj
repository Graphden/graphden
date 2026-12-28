(ns ^:serial graphden.input.public-domains-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.generic-runtime :as generic]))


(deftest shared-and-repeated-binders-have-no-independent-public-domain
  (doseq [signature '[{:args {:x [:map a a]} :return :any}
                      {:args {:x [:map a :any] :y a} :return :any}
                      {:args {:x [:map a :any]} :return [:list a]}]]
    (is (nil? (generic/independent-argument-domain signature :x)))))
