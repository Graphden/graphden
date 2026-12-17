(ns graphden.input.artifact-edn
  "Single-document EDN codec shared by the installer and server startup."
  (:require
    [clojure.edn :as edn])
  (:import
    (java.io
      PushbackReader
      Reader
      Writer)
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


(defn write-one!
  "Stream the rows of an artifact or receipt without a second copy of the
   graph. The caller owns the writer. Scalar escaping uses the EDN printer."
  [^Writer writer value]
  (letfn [(items!
            [open close values]
            (Writer/.write writer ^String open)
            (loop [xs (seq values)]
              (when xs
                (emit! (first xs))
                (when (next xs) (Writer/.write writer " "))
                (recur (next xs))))
            (Writer/.write writer ^String close))
          (emit!
            [v]
            (cond
              (map? v) (items! "{" "}" (mapcat identity v))
              (vector? v) (items! "[" "]" v)
              (set? v) (items! "#{" "}" v)
              (sequential? v) (items! "(" ")" v)
              (instance? Timestamp v) (pr (tagged-literal 'graphden/timestamp (str (Timestamp/.toInstant v))))
              (instance? Instant v) (pr (tagged-literal 'graphden/instant (str v)))
              :else (pr v)))]
    (binding [*out* writer *print-length* nil *print-level* nil *print-meta* false
              *print-readably* true *print-dup* false *print-namespace-maps* false]
      (emit! value))))
