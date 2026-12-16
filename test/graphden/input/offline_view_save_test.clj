(ns graphden.input.offline-view-save-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-view-save :as save]
    [graphden.packages.records.ids :as ids]))


(deftest only-replace-the-generated-parser-membership-with-its-matching-version
  (let [handler (ids/fn-id "app.views" :api-view-save-handler)
        parser (ids/fn-id "app.views" :_view-save-command)
        owner (ids/fn-id "app.views" :save-explorer-view)
        input (random-uuid)
        raw (random-uuid)
        request (random-uuid)
        port {:id (random-uuid) :fn-id input :slot-id raw :position 3}
        version (assoc port :id (random-uuid) :fn-slot-id (:id port))
        idx {:fns {handler {:input-type-fn-id input} parser {:input-type-fn-id parser} owner {:input-type-fn-id owner}}
             :members {input [port] parser [{:slot-id raw}] owner [{:slot-id request}]}
             :fields {raw {:name "request"} request {:name "request"}}}
        plan {:additions {:fn-slot [port] :fn-slot-version [version]}}]
    (is (= {:fn-slot [] :fn-slot-version []} (:additions (#'save/typed-handler plan idx))))
    (doseq [[k v] [[:fn-id (random-uuid)] [:deleted-at (java.util.Date.)] [:slot-id request] [:position 1] [:input-default {:value nil}]]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (#'save/typed-handler (assoc-in plan [:additions :fn-slot-version 0 k] v) idx))))))
