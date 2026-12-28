(ns graphden.input.pinned-list-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.context :as context]
    [graphden.input.list-constructor :as constructor]
    [graphden.input.pinned-list :as pinned]
    [graphden.packages.records.ids :as ids]))


(deftest every-fragment-preserves-the-concrete-list-descriptor
  (let [source {:input-format 2 :namespace "example"
                :fns [{:name :join :input {:parts {:type [:list :text] :required true}} :return-type :text}
                      {:name :prefix :parent :join :bind {:parts [:list-builder {:items [[:value "a"]] :tail :open}]}}
                      {:name :suffix :parent :prefix :bind {:parts [:list-builder {:items [[:value "b"]] :tail :closed}]}}]}
        {:keys [records generated list-type-id]} (pinned/prepare source (ids/fn-id "example" :join) {:parts [:list :text]})
        grouped (group-by :kind records)
        index #(into {} (map (juxt :id identity)) (grouped %))
        ctx (context/build-context {:fns (index :fn) :fields (index :slot)
                                    :members (group-by :fn-id (:fn-slot grouped))})]
    (is (= 2 (count generated)))
    (doseq [[id {:keys [owner]}] generated]
      (is (= owner (get-in ctx [:fns id])))
      (is (= list-type-id (:return-type-fn-id owner)))
      (is (= [:list :text] (get-in (constructor/implementation ctx id {}) [:root-entry :return]))))))
