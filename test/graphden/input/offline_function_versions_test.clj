(ns graphden.input.offline-function-versions-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-function-versions :as versions]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.packages.records.ids :as ids]))


(deftest editor-request-retains-explicit-nil
  (let [[edge read-edge field] (repeatedly 3 random-uuid)
        panel (ids/fn-id "app.editor" :_partial-fn-versions-data)
        handler (ids/fn-id "app.editor" :_partial-fn-versions-handler)
        port (paths/project panel field [[read-edge] [field]])
        row {:id (random-uuid) :fn-id handler :expression-kind "value" :value nil :value-present true
             :scope-path [edge read-edge] :target-path [field]}
        edit #(#'versions/edit {} {[[read-edge] [field]] port} nil panel [edge] %)]
    (is (= [:move {:move [row (assoc row :scope-path [edge])]}] (edit row)))
    (is (nil? (edit (assoc row :target-path [(random-uuid)]))))
    (doseq [patch [{:value-present false} {:value {}} {:fn-id panel} {:expression-kind "ref"}]]
      (is (thrown? clojure.lang.ExceptionInfo (edit (merge row patch)))))))


(deftest mounted-version-list-uses-the-enclosing-computed-id
  (let [[handler envelope call holder input source target] (repeatedly 7 random-uuid)
        index {:by-id {envelope {:ref-fn-id holder}}
               :fns {holder {:input-type-fn-id input}}
               :members {input [{:slot-id source}]}
               :fields {source {:name "fn-id"}}
               :bindings {holder [{:scope-path [] :target-path [source] :expression-kind "ref"}]}}
        argument #(#'versions/version-argument % handler [envelope call] target)]
    (is (= (assoc (paths/project handler source [[envelope call] [target]])
                  :projection-scope-path [envelope])
           (argument index)))
    (is (thrown? clojure.lang.ExceptionInfo
          (argument (assoc-in index [:bindings holder 0 :expression-kind] "value"))))
    (is (thrown? clojure.lang.ExceptionInfo
          (#'versions/version-argument index handler [envelope] target)))))
