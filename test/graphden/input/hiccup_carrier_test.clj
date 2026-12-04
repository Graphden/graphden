(ns graphden.input.hiccup-carrier-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-server-values :as server]
    [graphden.input.browser :as browser]
    [graphden.input.capture :as capture]
    [graphden.input.memo :as memo]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]
    [graphden.web.hiccup-sanitize :as sanitize]
    [hiccup2.core :as html]))


(deftest raw-html-is-a-distinct-jvm-value
  (let [text "<em>sample</em>"
        raw (html/raw text)
        domain :hiccup-raw-string
        check (validator/build domain)]
    (is (identical? raw (check raw)))
    (doseq [wrong [text {:raw text} [text] (Object.)]]
      (is (thrown? clojure.lang.ExceptionInfo (check wrong))))
    (doseq [wrong [:text :jsonb]]
      (is (false? (boolean (types/subtype? domain wrong))))
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! wrong raw))))
    (is (= (ids/primitive-fn-id domain) (records/resolve-type-ref domain {})))
    (is (= {:anyOf []} (#'browser/supplied-type! domain)))
    (is (thrown? clojure.lang.ExceptionInfo (server/contract [:union :text domain])))
    (is (= "<div><em>sample</em>&lt;em&gt;sample&lt;/em&gt;</div>" (str (html/html [:div raw text]))))
    (is (= "&lt;em&gt;sample&lt;/em&gt;" (str (html/html (sanitize/sanitize-hiccup raw)))))))


(deftest memo-keys-keep-raw-identities-without-admitting-objects-to-value-capture
  (let [owner (random-uuid) field (random-uuid) scope [owner []] address [scope [field]]
        ir {:scopes {scope {:argument-paths {:node [field]}}} :expressions {address {:op :supplied :type :any}}}
        key-of (fn [value] (get (memo/scope-keys {:ir ir :supplied {address value} :present {address true}}) scope))
        raw (html/raw "sample")
        tree ["div" {:attribute false} raw]
        touched (atom [])
        tail (lazy-seq (swap! touched conj :tail) [raw])]
    (is (= (key-of tree) (key-of tree)))
    (is (identical? raw (last (last (get (key-of tree) :node)))))
    (is (false? (capture/safe-value? tree)))
    (is (thrown? clojure.lang.ExceptionInfo (key-of [raw (Object.)])))
    (is (thrown? clojure.lang.ExceptionInfo (key-of tail)))
    (is (empty? @touched))))
