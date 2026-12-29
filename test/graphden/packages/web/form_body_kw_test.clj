(ns ^:integration graphden.packages.web.form-body-kw-test
  "Regression test for `:parse-form-body-kw` — the KEYWORD-keyed form-body
   parser every form-POST handler that reads fields with keyword keys
   (`:get {:key {:value :field}}`) depends on.

   Why this exists: the raw `:parse-form-body` yields STRING keys. A handler
   reading `:subject` (keyword) against a string-keyed body silently falls to
   the default and EVERY field collapses to \"\" — the bug that made the whole
   tenancy control plane's form routes non-functional. Handler-impl unit tests
   (which pass keyword-keyed Clojure maps directly) never exercise this seam;
   this test does."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.storage.protocol.postgres-test-helpers :as pth]
    [graphden.test-infra.graph-harness :as gh]
    [graphden.test-infra.installed-stock :as installed]))


(def ^:dynamic *container* nil)


(use-fixtures :once
  (pth/create-container-fixture #'*container*)
  (gh/graph-fixture (str (ns-name *ns*))))


(defn- parse
  [label {:keys [request]}]
  (let [{:keys [ctx all-name->id]} gh/*graph*]
    (installed/execute-repeated ctx (all-name->id label) {:request 3}
                                {:request (installed/ring-request (merge {:uri "/" :request-method :post} request))})))


(defn- form-req
  [body]
  {:body body
   :headers {"content-type" "application/x-www-form-urlencoded"}})


(deftest parse-form-body-kw-produces-keyword-keys-test
  (testing "urlencoded body → KEYWORD-keyed map (so `:get {:key {:value :field}}` reads it)"
    (is (= {:subject "alice" :capability "read"}
           (parse :parse-form-body-kw
                  {:request (form-req "subject=alice&capability=read")}))))
  (testing "the raw string variant yields STRING keys — the contrast that motivates -kw"
    (is (= {"subject" "alice" "capability" "read"}
           (parse :parse-form-body
                  {:request (form-req "subject=alice&capability=read")}))))
  (testing "wrong content-type → {} (guard #2), regardless of body"
    (is (= {}
           (parse :parse-form-body-kw
                  {:request {:body "subject=alice"
                             :headers {"content-type" "text/plain"}}}))))
  (testing "missing body → {}"
    (is (= {}
           (parse :parse-form-body-kw {:request {:headers {}}})))))


(deftest repeated-key-collapses-to-last-test
  ;; ring's form-decode returns a VECTOR for a repeated key; `:form-decode`
  ;; collapses to the LAST occurrence, matching `:parse-query-string`'s
  ;; prior contract and keeping every string-typed field a string (a
  ;; vector into a `:text` column would corrupt / throw). A crafted body
  ;; must not smuggle a vector past the parser.
  (testing "raw form-decode collapses a repeated key to its last value"
    (is (= {"content" "b"}
           (gh/exec-name :form-decode {:string "content=a&content=b"}))))
  (testing "and through the keyword parser too"
    (is (= {:path "x" :content "b"}
           (parse :parse-form-body-kw
                  {:request (form-req "path=x&content=a&content=b")}))))
  (testing "a body without any `=` decodes to {} (bare-string guard)"
    (is (= {} (gh/exec-name :form-decode {:string "justtext"}))))
  (testing "percent encoding, blank values and string keys survive graph normalization"
    (is (= {"name" "my fn" "description" ""}
           (gh/exec-name :form-decode
                         {:string "name=my%20fn&description="}))))
  (testing "nil body is an empty map"
    (is (= {} (gh/exec-name :form-decode {:string nil})))))
