(ns graphden.input.enclosing-request-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.ir :as ir]
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]))


(deftest nested-query-keeps-the-exact-ancestor-request-cell
  (let [[owner handler inner query slot other-slot] (repeatedly 6 random-uuid)
        frame [owner [handler]]
        callback [owner [handler inner]]
        reader [owner [handler inner query]]
        target [reader [slot]]
        type-id (migration/derived-id :query-request-type (ids/fn-id "web.ring-adapter" :ring-request-shape))
        type [:union :null {:uri :text}]
        field-path [:scopes (second reader) :configured-contract :fields]
        field {:id slot :type-id type-id :type type :name :request}
        analysis (assoc-in {} field-path [field])
        site {:frame frame :parameter :request :value-path []}
        sites {target [site]}
        expression {:op :supplied :type type}
        expressions {target expression}
        capture {:target target :value-path [:row :request]}
        keep-request (fn [analysis sites expressions routes capture]
                       (#'ir/enclosing-query-request analysis sites expressions routes callback capture))]
    (is (= [target frame] (keep-request analysis sites expressions {} capture)))
    (testing "A name or an equivalent record shape cannot establish slot identity"
      (is (nil? (keep-request analysis {[reader [other-slot]] [site]} expressions {} capture)))
      (is (nil? (keep-request (assoc-in analysis (into field-path [0 :type-id]) (random-uuid))
                              sites expressions {} capture)))
      (is (nil? (keep-request (assoc-in analysis (into field-path [0 :type]) :any)
                              sites {target (assoc expression :type :any)} {} capture)))
      (is (nil? (keep-request analysis sites expressions {} (assoc capture :value-path [:row :item])))))
    (testing "Only one whole value from an active ancestor qualifies"
      (doseq [changed [(update sites target conj site)
                       (assoc-in sites [target 0 :frame] [owner [inner]])
                       (assoc-in sites [target 0 :value-path] [:uri])
                       (assoc-in sites [target 0 :parameter] :item)]]
        (is (nil? (keep-request analysis changed expressions {} capture)))))
    (testing "Defaults and independent public routing retain their checked behavior"
      (is (nil? (keep-request analysis sites {target (assoc expression :default {})} {} capture)))
      (is (nil? (keep-request analysis sites {target (assoc expression :default-source target)} {} capture)))
      (is (nil? (keep-request analysis sites expressions {target [[[:request] {:kind :input-field}]]} capture))))))
