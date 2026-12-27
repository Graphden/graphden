(ns structured-input-contracts
  "Generate the public API review snapshot from a verified V2 release."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-layout :as layout])
  (:import
    (java.nio.charset
      StandardCharsets)))


(defn public-inputs
  "Pin the actual own slots of public compositions. The visible input
   also includes inherited fields and may hide a configured alias."
  [{:keys [fns fields members]} {ns-name :namespace definitions :fns}]
  (into (sorted-map)
        (for [{:keys [name parent parents]} definitions
              :when (and (or parent (seq parents)) (not (str/starts-with? (clojure.core/name name) "_")))
              :let [id (ids/fn-id ns-name name)
                    row (fns id)]]
          (do
            (when-not (and (= id (:id row)) (seq (:parent-ids row)))
              (throw (ex-info "Missing public composition" {:fn-id id})))
            [name {:fn-id id :lambda-params (:lambda-params row) :return-type-fn-id (:return-type-fn-id row)
                   :slots (into (sorted-map)
                                (for [{:keys [slot-id]} (members id)
                                      :let [field (fields slot-id)]]
                                  (do
                                    (when-not (= slot-id (:id field))
                                      (throw (ex-info "Missing public field" {:fn-id id :slot-id slot-id})))
                                    [slot-id (select-keys field [:name :type-fn-id :required :source-slot-id])])))}]))))


(defn write-contracts!
  [{:keys [graph modules]} files out]
  (let [pins (into (sorted-map)
                   (for [[file content] files
                         :let [[_ path] (re-matches #"resources/(packages/.+/fns\.edn)" file)]
                         :when path]
                     [path {:sha256 (ids/digest-hex "SHA-256" (String. ^bytes content StandardCharsets/UTF_8))
                            :public-inputs (public-inputs graph (modules file))}]))]
    (when (empty? pins) (throw (ex-info "No stock declarations" {})))
    (with-open [writer (io/writer out :encoding "UTF-8")]
      (binding [*out* writer *print-length* nil *print-level* nil *print-namespace-maps* false]
        (println "{")
        (doseq [[path pin] pins] (prn path pin))
        (println "}")))
    {:exit-code 0 :modules (count pins)}))


(defn stage!
  [[directory sha256 out]]
  (let [{:keys [payload files]} (layout/read-directory directory)
        linked (layout/load-sources payload sha256 files)]
    (loader/verify-linked-declarations! linked)
    (write-contracts! linked files out)))
