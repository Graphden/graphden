(ns graphden.input.offline-http-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-http-inputs :as http]
    [graphden.packages.records.ids :as ids]))


(deftest middleware-may-not-leak-a-second-handler-or-a-required-default
  (let [owner (ids/fn-id "web.ring-adapter" :router-ring-response)
        [record handler request] (repeatedly 3 random-uuid)
        index {:fns {owner {:input-type-fn-id record}}
               :members {record [{:slot-id handler} {:slot-id request}]}
               :fields {handler {:name "func"} request {:name "request"}}}
        port (fn [id type] {:kind :input-field :address [[owner []] [id]] :whole-bindable? true :type type})
        routes {[:func] (port handler [:fn {:arg :any} :any #{} :unknown])
                [:request] (port request :any)
                [:m :default] {:kind :input-field :required false}}
        check #(#'http/verify-segment index nil nil nil owner {:public-input {:routes %}})]
    (is (nil? (check routes)))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in routes [[:m :default] :required] true))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc routes [:m :func] (routes [:func])))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in routes [[:request] :address] [[owner []] [handler]]))))))
