(ns graphden.test-infra.lesson-pins
  "Use the same approved lesson modules as the optional server config."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]))


(defn admission
  [id]
  (let [config (edn/read-string (slurp (io/resource "system-structured-lessons.edn")))
        [pin & extra] (filter #(= id (:fn-id %)) (get-in config [:app/packages :primitive-inputs]))]
    (when (or (nil? pin) (seq extra))
      (throw (ex-info "Expected exactly one lesson module" {:fn-id id})))
    pin))
