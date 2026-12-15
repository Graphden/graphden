(ns graphden.input.offline-contact-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-contact :as contact]
    [graphden.input.offline-layout-domains :as layout]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest only-an-absent-event-can-be-closed-at-the-get-callback
  (let [[field owner slot edge item constructor via] (repeatedly 7 random-uuid)
        target (ids/fn-id "app.contact-demo" :_contact-demo-page-handler)
        index {:by-id {edge {:fn-id owner :ref-fn-id target :target-path [slot] :scope-path [via]
                             :expression-kind "ref"}}}
        reader {:slot-id field :callbacks [[owner slot target edge]] :uses [item edge (random-uuid)]}
        hit {:origin {:kind :absent} :reader reader}
        paths {item {:path [constructor item]}}
        close-event (fn [hits]
                      (with-redefs [routes/forwarding-origin-index (fn [& _] {:complete? true :reads hits})
                                    surface/surface-names (fn [& _] {:names []})]
                        (#'contact/omitted-event {} index paths field)))
        row (close-event [hit])]
    (is (= [constructor item via edge] (:scope-path row)))
    (is (= [field] (:target-path row)))
    (is (= [true nil] (mapv row [:value-present :value])))
    (is (thrown? clojure.lang.ExceptionInfo (close-event [hit hit])))
    (is (thrown? clojure.lang.ExceptionInfo (close-event [(assoc hit :origin {:kind :supplied :value nil})])))
    (is (thrown? clojure.lang.ExceptionInfo (close-event [(assoc-in hit [:reader :uses] [item])])))))


(deftest children-receipt-preserves-the-component-specific-attrs-contract
  (let [domain [:list :hiccup-node]
        public [{:name :attrs :type {:attrs :any} :required-now? false}
                {:name :children :type domain :required-now? false}]
        checked? #(#'layout/component-inputs? %1 domain %2)]
    (is (checked? :card public))
    (is (not (checked? :form public)))
    (is (not (checked? :card (assoc-in public [1 :type] [:list :text]))))
    (is (not (checked? :card (assoc-in public [1 :required-now?] true))))))
