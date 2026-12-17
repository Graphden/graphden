(ns graphden.input.staged-module
  "Read exact, checksum-pinned bytes emitted by the offline staging command."
  (:require
    [clojure.edn :as edn]
    [graphden.packages.records.wire :as wire]
    [graphden.util.hex :as hex])
  (:import
    (java.io
      PushbackReader
      StringReader)
    (java.nio
      ByteBuffer)
    (java.nio.charset
      Charset
      CharsetDecoder
      StandardCharsets)
    (java.security
      MessageDigest)))


(defn- reject!
  [code]
  (throw (ex-info "Cannot read staged input module"
                  {:type :input/staged-module :code code})))


(defn- read-checked
  [payload expected-sha256 readers]
  (when-not (bytes? payload)
    (reject! :staged-module-bytes-required))
  (let [snapshot (aclone ^bytes payload)
        checksum (hex/encode (MessageDigest/.digest (MessageDigest/getInstance "SHA-256") snapshot))]
    (when-not (= checksum expected-sha256)
      (reject! :staged-module-checksum-mismatch))
    (try
      (let [decoder (Charset/.newDecoder StandardCharsets/UTF_8)
            text (str (CharsetDecoder/.decode decoder (ByteBuffer/wrap snapshot)))]
        (with-open [reader (PushbackReader. (StringReader. text))]
          (let [eof (Object.)
                options {:readers readers :eof eof}
                form (edn/read options reader)]
            (when (or (identical? eof form) (not (identical? eof (edn/read options reader))))
              (reject! :invalid-staged-module-edn))
            form)))
      (catch Exception _
        (reject! :invalid-staged-module-edn)))))


(defn read-pinned
  "Verify an externally supplied SHA-256 before reading exactly one UTF-8
   EDN form. Never retain bytes or reader exceptions in diagnostics."
  [payload expected-sha256]
  (read-checked payload expected-sha256 {}))


(defn read-pinned-package
  "Like read-pinned with the package reference tag for versioned namespaces."
  [payload expected-sha256]
  (read-checked payload expected-sha256 wire/wire-readers))
