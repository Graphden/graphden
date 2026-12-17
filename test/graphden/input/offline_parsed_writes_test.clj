(ns graphden.input.offline-parsed-writes-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback]
    [graphden.input.migration :as migration]
    [graphden.input.offline-parsed-writes :as writes]))


(deftest parsed-writes-preserve-each-uuid-and-the-parser-fallback
  (let [[handler parent parser slot via port] (repeatedly 6 random-uuid)
        prefix [(random-uuid) (random-uuid) (random-uuid)]
        scope (conj prefix via)
        id (migration/derived-id :callback-envelope-lookup handler scope [slot])
        selection {:fn-id handler :id id :ref-fn-id callback/selector-id :scope-path scope :target-path [slot]}
        decl {:id handler :constraint (callback/declaration (random-uuid) parent (random-uuid) #{id} {})}
        check (fn [key depth field]
                (let [choice [(str id) ["uuid" (str key)] nil [depth (str field)]]
                      index {:by-id {id selection} :fns {handler (callback/pack decl [choice])}}]
                  (#'writes/selector index handler prefix parser {:via [via] :slot slot} {:id port})))]
    (is (= [id port] (check slot 1 parser)))
    (is (thrown? clojure.lang.ExceptionInfo (check parser 1 parser)))
    (is (thrown? clojure.lang.ExceptionInfo (check slot 2 parser)))
    (is (thrown? clojure.lang.ExceptionInfo (check slot 1 slot)))))
