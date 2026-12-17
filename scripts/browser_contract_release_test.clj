(ns browser-contract-release-test
  (:require
    [browser-contract-release :as release]
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-contracts :as contracts]))


(deftest shipped-browser-abi-preserves-the-complete-declarations
  (let [{:keys [operations types] :as extracted} (release/extract)]
    (is (= extracted (edn/read-string (slurp (io/resource "graphden/browser-contracts.edn")))))
    (is (= operations (contracts/operation-contracts)))
    (is (= types (into {} (map (fn [id] [id (contracts/contract id)])) (keys types))))))
