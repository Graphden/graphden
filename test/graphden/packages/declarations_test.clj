(ns graphden.packages.declarations-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.packages.loader :as loader]))


(defn- inspect-module
  [source]
  (with-redefs [loader/load-package-meta (constantly {:name "sample" :modules ["logic"]})
                loader/read-resource-edn-with-meta (constantly source)
                loader/process-module (fn [& _] (throw (AssertionError. "Unexpected evaluation")))]
    (loader/read-declarations ["sample"])))


(deftest data-only-module-test
  (let [source {:input-format 2 :namespace "sample.logic"
                :fns [{:name :base :input {}}
                      {:name :entry :parent :base :bind {:x [:ref :_anon-1]}}]
                :private-fns [{:name :_anon-1 :parent :base}]}
        {:keys [fn-defs base-fn-defs]} (inspect-module source)]
    (is (= [:base] (keys base-fn-defs)))
    (is (= [:entry :_anon-1] (mapv :name fn-defs)))
    (is (= #{"sample.logic"} (set (map :namespace fn-defs))))
    (is (thrown? clojure.lang.ExceptionInfo (inspect-module (assoc-in source [:private-fns 0 :args] {}))))
    (is (thrown? clojure.lang.ExceptionInfo (inspect-module (assoc source :input-format 3))))))
