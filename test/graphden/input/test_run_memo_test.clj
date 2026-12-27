(ns graphden.input.test-run-memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.package-identity :as package]
    [graphden.input.test-run-memo :as memo]
    [graphden.input.test-selection-abi :as selection]
    [graphden.packages.records.ids :as ids]))


(deftest direct-test-batches-use-one-whole-request-in-one-call
  (let [id (partial ids/fn-id "app.test-api")
        owner (id :_tests-run)
        root [owner []]
        [a b] (repeatedly 2 #(vector owner [(random-uuid)]))
        request [a [:request]]
        leaf [a [:request :uri]]
        copies [a b]
        roles [:fn-ids :timeout-ms :platform?]
        args {:request :any :selected-ids [:list :uuid] :timeout-ms :any}
        execute (id :_tests-execute-selected)
        native {:base-fn-id execute
                :root-entry {:fn-id execute :name :_tests-execute-selected :namespace "app.test-api"
                             :args args :return :any :effects #{:db}}
                :argument-paths (into {} (map #(vector % [(ids/slot-id execute %)])) (keys args))}
        analysis {:fn-id owner
                  :public-input {:routes {[:request] {:address request :kind :input-field :required true :whole-bindable? true}
                                          [:request :uri] {:address leaf :kind :input-field}}}
                  :scopes {[] {:bindings {[root [:vals]] {:origin-fn-id (id :_tests-run-apply)}}}
                           (second a) {:signature-source native}
                           (second b) {:signature-source native}}}
        cells (merge {request {:op :record :fields [[:uri leaf]] :type {:uri :text}}
                      leaf {:op :supplied :type :text}
                      [b [:request]] {:op :read :source request :type {:uri :text}}}
                     (into {} (for [scope copies] [[root [(random-uuid)]] {:op :invoke :target-id (id :_tests-results) :scope scope}]))
                     (into {} (for [role roles] [[root [role]] {:op :invoke :target-id (random-uuid) :scope [owner [(random-uuid)]]}]))
                     (into {} (for [scope copies role roles] [[scope [role]] {:op :read :source [root [role]]}])))
        plan {:scopes {a native b native} :expressions cells :whole-record-inputs {request :any}}
        check (fn [model plan]
                (with-redefs [package/known? (constantly true)
                              selection/request-field-read? (fn [_ _ _ address field] (= address [root [field]]))]
                  (memo/reads plan model)))]
    (is (= {a [root [:fn-ids]] b [root [:fn-ids]]} (check analysis plan)))
    (doseq [changed [(assoc-in plan [:expressions leaf :op] :invoke)
                     (assoc-in plan [:expressions [b [:request]] :source] [root [:another]])
                     (assoc-in plan [:expressions [a [:fn-ids]] :source] [root [:platform?]])
                     (assoc-in plan [:value-obligations [b [:request]]] :text)
                     (assoc-in plan [:closures [root [:handler]]] {:scope a})
                     (assoc-in plan [:scopes b :root-entry :effects] #{:http})
                     (update plan :whole-record-inputs dissoc request)]]
      (is (nil? (check analysis changed))))
    (is (nil? (check (assoc-in analysis [:public-input :routes [:request] :required] false) plan)))
    (is (nil? (check (assoc-in analysis [:scopes [] :bindings] {}) plan)))))


(deftest computed-selection-uses-one-pure-call-and-two-empty-options
  (let [[owner target] (repeatedly 2 random-uuid)
        root [owner []]
        scope [owner [(random-uuid)]]
        a [root [:ids]]
        b [root [:platform]]
        c [root [:timeout]]
        writer (fn [expr] {:origin-fn-id owner :binding-id (random-uuid) :expression expr})
        empty-option #(writer {:kind :value :value nil})
        analysis {:fn-id owner :scopes {[] {:bindings {a (writer {:kind :ref :fn-id target})
                                                       b (empty-option) c (empty-option)}}}}
        plan {:scopes {scope {:root-entry {:effects #{}}}}
              :expressions {a {:op :invoke :scope scope :target-id target}
                            b {:op :literal :value nil} c {:op :literal :value nil}}}
        check #(#'memo/selection-at % analysis root)]
    (with-redefs [package/known? #{target}]
      (is (= {:anchor a :cells #{a b c}} (check plan)))
      (is (nil? (check (assoc-in plan [:scopes scope :root-entry :effects] #{:db}))))
      (is (nil? (check (assoc-in plan [:expressions b :value] false))))
      (is (nil? (check (assoc-in plan [:expressions c :op] :supplied))))
      (is (nil? (check (assoc-in plan [:expressions a :target-id] (random-uuid)))))
      (is (nil? (check (assoc-in plan [:expressions a :resolver-call?] true)))))))


(deftest nested-selection-requires-one-enclosing-batch-outside-callbacks
  (let [[owner applied id child] (repeatedly 4 random-uuid)
        root [owner [id]]
        copies [[owner [id child]] [owner [id (random-uuid)]]]
        writer {:origin-fn-id (ids/fn-id "app.test-api" :_tests-run-apply)}
        node {:fn-id applied :bindings {[root [:vals]] writer}}
        analysis {:fn-id owner :scopes {[id] node}}
        check #(#'memo/selection-owner %1 %2 %3)]
    (with-redefs [package/known? #{applied}]
      (is (= root (check {} analysis copies)))
      (is (nil? (check {} analysis (conj copies [owner [(random-uuid)]]))))
      (is (nil? (check {} (assoc-in analysis [:scopes []] node) copies)))
      (is (nil? (check {:closures {:callback {:scope root}}} analysis copies)))
      (is (nil? (check {} (assoc-in analysis [:scopes [id] :fn-id] (random-uuid)) copies))))))
