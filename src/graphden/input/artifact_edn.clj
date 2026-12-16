(ns graphden.input.artifact-edn
  "Single-document EDN reader shared by the installer and server startup."
  (:require
    [clojure.edn :as edn])
  (:import
    (java.io
      PushbackReader
      Reader)
    (java.sql
      Timestamp)
    (java.time
      Instant)))


(defn read-one
  [^Reader source]
  (with-open [reader (PushbackReader. source)]
    (let [eof (Object.)
          opts {:eof eof :readers {'graphden/instant #(Instant/parse %)
                                   'graphden/timestamp #(Timestamp/from (Instant/parse %))}}
          decoded (edn/read opts reader)]
      (when (or (identical? eof decoded) (not (identical? eof (edn/read opts reader))))
        (throw (ex-info "Expected exactly one migration artifact" {:type :input/invalid-artifact})))
      decoded)))
