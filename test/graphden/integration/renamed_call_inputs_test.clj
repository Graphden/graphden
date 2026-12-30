(ns ^:integration graphden.integration.renamed-call-inputs-test
  "POST /api/execute preserves independent calls renamed from one base slot."
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records :as records]
    [graphden.test-infra.golden-app :as ga]))


(use-fixtures :once (ga/fixture (ns-name *ns*)))


(defn- execute-json
  [fn-name args]
  (let [response (ga/post-route
                   :api-execute "/api/execute"
                   {:headers {"content-type" "application/json"}
                    :body (json/generate-string
                            {:fn-id (str (records/fn-id "test.call-inputs" fn-name))
                             :args args :timeout-ms 10000})})]
    {:status (:status response) :body (json/parse-string (:body response) true)}))


(defn- lookup-reader
  [label]
  (cond-> {:name label :parent :get :return-type :int
           :configure {[:coll] {:type :item-record}}
           :bind {:key [:value :value] :default [:value nil]}}
    (not= label :bare)
    (assoc :input {label {:type {:value :int} :description nil :required false}}
           :bind {:coll [:project [label]] :key [:value :value] :default [:value nil]})))


(defn- readers
  [label children]
  (let [labels (mapv #(if (= :bare %) :coll %) children)
        paths (mapv (fn [n field] [:items (keyword (str "item-" n)) field]) (range) labels)]
    {:name label :parent :list :return-type :results
     :input (zipmap labels (repeat {:type {:value :int} :required false :description nil}))
     :alias-sources (zipmap labels (for [path paths] {:path path :type :item-record}))
     :bind (assoc (zipmap paths (for [label labels] [:project [label]]))
                  :items [:list-builder {:tail :append-only :items (mapv #(vector :ref %) children)}])}))


(def ^:private definitions
  [{:name :item-record :type {:value :int}}
   {:name :results :list :int}
   (lookup-reader :left) (lookup-reader :right) (lookup-reader :bare)
   (readers :pair [:left :right])
   {:name :bound-left :parent :pair :bind {:left [:value {:value 3}]}}
   (readers :with-bare [:bare :left :right])])


(deftest http-execute-keeps-separate-renamed-readers-and-their-bindings
  (let [{:keys [ctx storage]} ga/*bootstrap*]
    (setup/sync-and-invalidate!
      ctx storage
      (mapv #(assoc % :namespace "test.call-inputs") definitions))
    (doseq [[fn-name args expected]
            [[:pair {:left {:value 7} :right {:value 9}} [7 9]]
             [:bound-left {:right {:value 9}} [3 9]]
             [:with-bare {:coll {:value 6} :left {:value 7} :right {:value 9}} [6 7 9]]]]
      (testing (str fn-name " accepts each independent input and delivers its own value")
        (let [{:keys [status body]} (execute-json fn-name args)]
          (is (= 200 status) body)
          (is (= "succeeded" (:status body)) body)
          (is (= expected (:result body))))))
    (testing "the unknown-argument guard still rejects an unrelated name"
      (let [{:keys [status body]} (execute-json :pair {:left {:value 7} :right {:value 9} :unrelated 1})]
        (is (= 400 status))
        (is (= "unknown-input-field" (get-in body [:error-data :code])) body)))))
