(ns graphden.input.offline-callback-frames-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.offline-callback-frames :as frames]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(deftest nested-callbacks-read-the-parameters-of-their-own-invocation
  (let [module "nested.callback"
        id #(ids/fn-id module %)
        forms [{:name :pass :args {:body :any} :return-type :any}
               {:name :store :args {:handler [:fn {:arg 'b} 'c]} :return-type :any}
               {:name :invoke-inner :args {:request :text :nested [:fn {:part :text} :text]} :return-type :text}
               {:name :render :args {:part :text} :return-type :text}
               {:name :inner :parent :render :lambda-params [:part]}
               {:name :outer :parent :invoke-inner :lambda-params [:request] :args {:nested :inner}}
               {:name :route :parent :pass :args {:body :store :handler :outer}}]
        grouped (group-by :kind (parse/parse-prepared-module (parse/prepare-module (mapv #(assoc % :namespace module) forms) {} {})))
        graph (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped) :bindings (:binding grouped)})
        owner (id :route)
        writer (ids/binding-id owner (ids/slot-id (id :store) :handler))
        nested (ids/binding-id (id :outer) (ids/slot-id (id :invoke-inner) :nested))
        index (routes/origin-cell-index graph owner)
        stamp (zipmap (concat (keys (:fn-map graph)) (vals (ids/primitive-fn-ids))) (repeat 1))
        proof #(get (frames/evidence graph owner %1 (delay %2) {writer 2}) writer)
        tamper (fn [key value]
                 (update index :reads #(into #{} (map (fn [input-read]
                                                        (if (= nested (peek (get-in input-read [:origin :edge])))
                                                          (assoc-in input-read key value) input-read))) %)))]
    (is (:complete? index))
    (is (= #{writer nested} (set (map peek (proof index stamp)))))
    (is (nil? (proof (tamper [:reader :slot-id] (ids/slot-id (id :invoke-inner) :request)) stamp)))
    (is (nil? (proof (tamper [:origin :uses] []) stamp)))
    (is (nil? (proof (assoc index :complete? false) stamp)))
    (is (nil? (proof index (assoc stamp (id :inner) 3))))
    (let [type-id (get-in graph [:slot-map (ids/slot-id (id :invoke-inner) :nested) :type-fn-id])]
      (is (nil? (proof index (assoc stamp type-id Long/MAX_VALUE)))))))


(deftest ordinary-value-writers-can-contain-verified-callbacks
  (let [module "nested.producer"
        id (partial ids/fn-id module)
        forms [{:name :pass :args {:body :any} :return-type :any}
               {:name :consume :args {:value :text} :return-type :text}
               {:name :invoke-inner :args {:nested [:fn {:part :text} :text]} :return-type :text}
               {:name :render :args {:part :text} :return-type :text}
               {:name :inner :parent :render :lambda-params [:part]}
               {:name :producer :parent :invoke-inner :args {:nested :inner}}
               {:name :route :parent :pass :args {:body :consume :value :producer}}]
        grouped (group-by :kind (parse/parse-prepared-module (parse/prepare-module (mapv #(assoc % :namespace module) forms) {} {})))
        graph (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped) :bindings (:binding grouped)})
        owner (id :route)
        writer (ids/binding-id owner (ids/slot-id (id :consume) :value))
        nested (ids/binding-id (id :producer) (ids/slot-id (id :invoke-inner) :nested))
        index (routes/origin-cell-index graph owner)
        stamp (zipmap (concat (keys (:fn-map graph)) (vals (ids/primitive-fn-ids))) (repeat 1))
        proof #(get (frames/evidence graph owner %1 (delay %2) {writer 2}) writer)]
    (is (:complete? index))
    (is (= #{nested} (set (map peek (proof index stamp)))))
    (is (nil? (proof (dissoc index :invocations) stamp)))
    (is (nil? (proof index (assoc stamp (id :inner) 3))))))
