(ns graphden.input.offline-server-handlers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-server-handlers :as server]
    [graphden.packages.records.ids :as ids]))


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


(deftest middleware-request-moves-only-through-the-matching-parent-projection
  (let [[root owner edge field dest source relay shared] (repeatedly 8 random-uuid)
        parent (ids/fn-id "web.ring-adapter" :secure-headers-wrap)
        fixture (ids/fn-id "web.tests" :_wt-ring-request)
        lexical [(migration/derived-id :lexical-field source)]
        event (fn [id ms] [{:id id :branch-id root :created-at (java.util.Date. (long ms))}])
        projection {:scope-path [edge] :target-path [field] :expression-kind "projection" :projection-scope-path []}
        ctx {:root root :origins {[[owner [edge]] [field]] relay}
             :projected {edge (event edge 1000) shared (event shared 1000) source (event source 2000) relay (event relay 2000)}
             :stock {:by-id {source {:target-path [dest]}}}
             :graph {:binding-by-fn-slot {[owner field] {:id source :ref-fn-id fixture}}}
             :target {:fns {owner {:parent-ids [parent]}}
                      :fields {dest {:name "request" :type-fn-id (ids/fn-id "web.ring-adapter" :ring-request-shape)}}
                      :by-id {edge {:id edge :fn-id parent :ref-fn-id (ids/fn-id "web.ring-adapter" :_secure-headers-handler-result)}}
                      :bindings {owner [{:id source :target-path lexical :scope-path [] :ref-fn-id fixture}
                                        (assoc projection :id relay :projection-path lexical)]
                                 parent [(assoc projection :id shared :projection-path [dest])]}}}
        proposal #(#'server/inherited-request % owner)]
    (let [row (assoc projection :id relay :fn-id owner :projection-path lexical)
          plan (scoped/defer-readers {:additions {:input-binding [row]} :mapping {:binding-origins {}}} [row])
          deferred #(#'server/wrapper-context (assoc ctx :origins {}) %)]
      (is (= (proposal ctx) (proposal (deferred plan))))
      (is (thrown? clojure.lang.ExceptionInfo
            (proposal (deferred (assoc-in plan [:mapping :binding-origins [[owner [edge]] [field]]] source)))))
      (is (thrown? clojure.lang.ExceptionInfo (proposal (deferred (dissoc plan ::scoped/reader-ids))))))
    (is (= {relay {:scope-path [] :target-path [dest]}} (:edits (proposal ctx))))
    (is (thrown? clojure.lang.ExceptionInfo (proposal (assoc-in ctx [:origins [[owner []] [dest]]] source))))
    (is (thrown? clojure.lang.ExceptionInfo (proposal (assoc-in ctx [:projected shared] (event shared 3000)))))
    (is (thrown? clojure.lang.ExceptionInfo (proposal (assoc-in ctx [:target :by-id edge :ref-fn-id] fixture))))
    (is (thrown? clojure.lang.ExceptionInfo (proposal (assoc-in ctx [:stock :by-id source :target-path] [field]))))))
