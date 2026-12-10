(ns graphden.input.wire-values-test
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is]]
    [graphden.crud.request :as request]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.input.context :as context]
    [graphden.input.wire-values :as wire]))


(defn- keyword-field
  []
  (let [[owner descriptor field scalar] (repeatedly 4 random-uuid)
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id descriptor}}
               :members {descriptor [{:slot-id field :position 0}]}
               :fields {field {:id field :name "method" :type-fn-id scalar}}
               :type-bodies {scalar [:union :keyword :null :text]}})]
    {:owner owner :context ctx}))


(deftest closed-scalar-http-values-keep-types-in-bind-and-run
  (let [{:keys [owner context]} (keyword-field)
        graph (structured/analyze context owner)
        surface (:public-input graph)
        paths (wire/keyword-routes surface)
        binding-id (random-uuid)]
    (is (= [[:method]] paths))
    (is (= [:text :keyword :null]
           (get-in (structured/project-analysis graph true) [:fields 0 :scalar-input-modes])))
    (doseq [expected ["false" "" "null" ":delete" :delete :http/delete nil]]
      (let [literal (wire/encode-literal expected)
            send (fn [body] (request/read-json-body {:body (json/generate-string body)}))
            args (:args (send {:args {:method literal :other ["keyword" nil "ordinary"]}}))
            command (assoc (send {:value literal}) :fn-id owner :path [:method])
            saved (bind/checked-row {} context command binding-id)]
        (is (:value-present saved))
        (is (= expected (:value saved) (:method (wire/decode-arguments paths args))))
        (is (= ["keyword" nil "ordinary"] (:other (wire/decode-arguments paths args))))))
    (is (= {} (wire/decode-arguments paths {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid structured keyword"
          (wire/decode-arguments paths {:method ["keyword" nil ""]})))))


(deftest tagged-shaped-json-array-stays-data-in-a-container-union
  (let [type [:union :keyword {:label :text} [:map :keyword :any] [:list :any]]
        surface {:routes {[:argument] {:kind :input-field :type type}}}
        body (request/read-json-body {:body "{\"argument\":[\"keyword\",null,\"delete\"]}"})]
    (is (nil? (wire/scalar-modes type)))
    (is (= ["keyword" nil "delete"] (wire/decode-literal (wire/scalar-modes type) (:argument body))))
    (is (= body (wire/decode-arguments (wire/keyword-routes surface) body)))))
