(ns graphden.input.offline-registry-remote-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-registry-remote :as remote]
    [graphden.packages.records.ids :as ids]))


(deftest every-remote-install-must-have-the-same-constraint-readers
  (let [install (ids/fn-id "app.registry" :_inst-remote-version)
        [a b spec handler] (repeatedly 4 random-uuid)
        reads (set (repeatedly 4 #(vector [(random-uuid)] [(random-uuid)])))
        calls (vec (for [edge [a b] caller [handler (ids/fn-id "app.registry" :install-package-handler)]
                         [path field] reads]
                     {:id (random-uuid) :fn-id caller :expression-kind "projection"
                      :scope-path (into [edge] path) :target-path field :value-present false
                      :projection-scope-path [edge] :projection-path [spec]}))
        copies (fn [rows]
                 (#'remote/copies {:by-id (into {a {:ref-fn-id install} b {:ref-fn-id install}}
                                                 (map (juxt :id identity)) rows)} spec reads))]
    (is (= (set calls) (set (copies calls))))
    (is (thrown? clojure.lang.ExceptionInfo (copies (pop calls))))
    (is (thrown? clojure.lang.ExceptionInfo (copies (assoc-in calls [0 :projection-scope-path] [b]))))
    (is (thrown? clojure.lang.ExceptionInfo (copies (assoc-in calls [0 :target-path] [spec]))))))
