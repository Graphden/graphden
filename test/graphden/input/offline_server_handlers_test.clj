(ns graphden.input.offline-server-handlers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-server-handlers :as server]))


(deftest detached-handler-must-address-the-original-ring-input
  (let [[owner slot request-id] (repeatedly 3 random-uuid)
        request {:request-method :keyword :uri :text :query-string :any :headers :any :body :any :async-channel :any}
        response {:status :int :headers :any :body :any}
        handler {:address [[owner []] [slot]] :kind :input-field :whole-bindable? true
                 :name :handler :type [:fn {:request request} response]}
        input {:address [[owner []] [request-id]] :kind :input-field :whole-bindable? true
               :name :request :type request}
        routes {[:handler] handler [:request] input}
        valid? (fn [fields ports]
                 (#'server/handler-input? {:status :checked :public-input {:root {:fields fields} :routes ports}}
                                          owner slot))]
    (is (valid? [handler] {[:handler] handler}))
    (is (valid? [handler input] routes))
    (is (valid? [handler input {:name :default :required-now? false}] routes))
    (is (not (valid? [handler input {:name :default :required-now? true}] routes)))
    (is (not (valid? [handler input] (assoc routes [:other] handler))))
    (is (not (valid? [handler input] (assoc-in routes [[:request] :type] :any))))
    (is (not (valid? [handler input] (assoc-in routes [[:handler] :address] [[owner [(random-uuid)]] [slot]]))))
    (is (not (valid? [handler input] (assoc-in routes [[:handler] :whole-bindable?] false))))
    (is (not (valid? [handler input] (assoc-in routes [[:handler] :type 2] :text))))))
