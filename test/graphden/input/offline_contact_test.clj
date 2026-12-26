(ns graphden.input.offline-contact-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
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


(deftest body-annotation-moves-only-when-the-operand-exists
  (let [[owner field writer type root input edge item] (repeatedly 8 random-uuid)
        start (java.util.Date. 1)
        added (java.util.Date. 2)
        live {:fn-id owner :id writer :slot-id field :type-override-fn-id type :value-present false}
        source (assoc live :binding-id writer :id (random-uuid) :branch-id root :created-at start)
        annotation (migration/path-binding {} live false)
        event {:id (random-uuid) :branch-id root :binding-id edge :item-id item :created-at added}
        graph {:binding-by-fn-slot {[owner field] live} :slot-map {field {:name "body"}}}
        ctx {:root root :target {:fns {owner {:input-type-fn-id input}} :fields {field {:name "body"}}}
             :graph graph :timeline (delay {:graph (constantly graph)})
             :source {:binding-version [source] :binding-list-item-version [event]}
             :histories {:binding {writer [source]}}
             :projected {writer [(migration/path-binding {} source true)] item [event]}
             :list-paths (delay {item {:event event :path [edge item]}})
             :origins {[[owner []] [field]] writer}}
        move (fn [c]
               (with-redefs [routes/supplied-reader-ownership (constantly {:readers [{:slot-id field :uses [item]}]})]
                 (#'contact/body-frame c (constantly #{owner}) annotation)))
        {:keys [transition edits]} (move ctx)]
    (is (= {:scope-path [edge item]} (edits writer)))
    (is (= [added writer type [edge item]]
           (mapv transition [:created-at :input-binding-id :type-override-fn-id :scope-path])))
    (is (thrown? clojure.lang.ExceptionInfo (move (assoc-in ctx [:projected item 0 :created-at] start))))
    (is (thrown? clojure.lang.ExceptionInfo (move (assoc-in ctx [:origins [[owner [edge item]] [field]]] (random-uuid)))))))
