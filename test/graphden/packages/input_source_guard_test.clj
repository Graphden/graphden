(ns ^:ci/all-core-source-consumer ^:ci/package-impl-consumer graphden.packages.input-source-guard-test
  "Keep the outstanding v1 source inventory from growing during conversion.
   Removing a converted module also requires deleting its ledger entry."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.set :as set]
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [graphden.packages.records.ids :as ids])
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


(defn- legacy-entry
  "Track declaration identities and argument keys. Documentation, literals
   and source ordering can change without rewriting the ledger."
  [{:keys [fns] ns-path :namespace :as module}]
  (case (get module :input-format 1)
    1 (let [shapes (mapv (fn [d] [(:name d) (when (contains? d :args) (sort (keys (:args d))))]) fns)]
        (binding [*print-length* nil *print-level* nil *print-meta* false *print-namespace-maps* false]
          [(count fns) (ids/digest-hex "SHA-256" (pr-str [ns-path (sort-by pr-str shapes)]))]))
    2 (when (some #(contains? % :args) fns)
        (throw (ex-info "Legacy declaration in a structured module" {:namespace ns-path})))
    (throw (ex-info "Unsupported package input format" {:namespace ns-path}))))


(defn- inventory
  []
  (into (sorted-map)
        (for [root ["resources/packages" "external-packages/examples/resources/packages"]
              ^File file (file-seq (io/file root))
              :when (= "fns.edn" (File/.getName file))
              :let [entry (legacy-entry (read-one file))]
              :when entry]
          [(str/replace (File/.getPath file) File/separator "/") entry])))


(deftest legacy-inventory-cannot-grow-or-retain-converted-modules
  (let [expected (read-one "tools/legacy-input-modules.edn")
        actual (inventory)]
    (is (map? expected))
    (doseq [path (sort (set/union (set (keys expected)) (set (keys actual))))]
      (is (= (get expected path) (get actual path)) path))))


(deftest guard-distinguishes-inputs-from-literal-data
  (let [module {:namespace "test" :fns [{:name :hello :args {:name {:value "Ada"}}}]}
        entry (legacy-entry module)]
    (is (= entry (legacy-entry (assoc-in module [:fns 0 :args :name :value] "Bea"))))
    (is (not= entry (legacy-entry (assoc-in module [:fns 0 :name] :other))))
    (is (not= entry (legacy-entry (assoc-in module [:fns 0 :args :new] :int))))
    (is (thrown? clojure.lang.ExceptionInfo (legacy-entry (assoc module :input-format 2))))
    (is (nil? (legacy-entry {:input-format 2 :fns [{:name :hello :bind {:x [:value {:args {}}]}}]})))))
