(ns ^:ci/all-core-source-consumer ^:ci/package-impl-consumer graphden.packages.input-source-guard-test
  "Every package uses structured declarations, including examples and external packages."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is]])
  (:import
    (java.io
      File
      PushbackReader)))


(defn- read-one
  [file]
  (with-open [r (PushbackReader. (io/reader file :encoding "UTF-8"))]
    (let [value (edn/read r)
          end (Object.)]
      (when-not (identical? end (edn/read {:eof end} r))
        (throw (ex-info "Unexpected trailing EDN" {:file (str file)})))
      value)))


(defn- structured?
  [module]
  (and (= 2 (:input-format module)) (not-any? #(contains? % :args) (:fns module))))


(deftest every-module-is-structured
  (doseq [root ["resources/packages" "external-packages/examples/resources/packages"
                "external-packages/mathx/resources/packages"]
          :let [files (filter #(= "fns.edn" (File/.getName ^File %)) (file-seq (io/file root)))]]
    (is (seq files) root)
    (doseq [file files]
      (is (structured? (read-one file)) (str file)))))


(deftest guard-distinguishes-inputs-from-literal-data
  (is (not (structured? {:fns [{:name :hello}]})))
  (is (not (structured? {:input-format 2 :fns [{:name :hello :args {}}]})))
  (is (structured? {:input-format 2 :fns [{:name :hello :bind {:x [:value {:args {}}]}}]})))
