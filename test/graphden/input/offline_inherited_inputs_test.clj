(ns graphden.input.offline-inherited-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as compile]
    [graphden.input.offline-native-links :as links]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(deftest narrowed-keyword-literal-must-match-the-physical-native-port
  (let [[owner local native] (repeatedly 3 random-uuid)
        type-id (ids/primitive-fn-id :keyword)
        graph {:fn-map {type-id {:id type-id :name "keyword" :parent-ids []}}
               :slot-map {native {:type-fn-id (ids/primitive-fn-id :any)} local {:type-fn-id type-id}}}
        check (fn [model value]
                (#'links/checked-native-literal? {:graph model} owner local native {:value value}))]
    (binding [registry/*rich-types-override* (atom {:by-id {}})]
      (is (check graph :status))
      (is (not (check graph "status")))
      (is (not (check (assoc-in graph [:slot-map native :type-fn-id] (ids/primitive-fn-id :text)) :status)))
      (is (not (check (assoc-in graph [:fn-map type-id :constraint] [:not= :status]) :status))))))


(deftest inherited-callback-writer-needs-one-reader-and-a-matching-parent-field
  (let [[owner parent via step item target reader-field] (repeatedly 7 random-uuid)
        row {:id (random-uuid) :fn-id owner :expression-kind "ref" :scope-path [] :target-path [target]}
        graph {:fn-map {owner {:parent-ids [parent]}}}
        reader {:slot-id reader-field :uses [via item] :callbacks [via]}
        uses {item {:path [step item]}}
        to [[parent [via]] [target]]
        analysis {:status :checked :public-input {:routes {[:body :fn] {:kind :input-field :address to}}}
                  :projections [{:from [[parent [via step item]] [reader-field]] :source to}]}
        moves (fn [model readers]
                (with-redefs [view/collect-frozen (constantly {})
                              compile/analyze-stored (constantly {:analysis analysis})
                              surface/surface-names (constantly {:accepted #{}})
                              paths/original-reads (constantly readers)]
                  (#'aliases/closed-child-moves {:bindings {owner [row]}} model uses (fn [f] (f)) {} owner)))]
    (is (= [[row (assoc row :scope-path [via])]] (moves graph [reader])))
    (doseq [readers [[] [reader reader] [(assoc reader :callbacks [])]
                     [(assoc reader :slot-id (random-uuid))]]]
      (is (thrown? clojure.lang.ExceptionInfo (moves graph readers))))
    (is (thrown? clojure.lang.ExceptionInfo (moves (assoc graph :children-by-fn {owner [(random-uuid)]}) [reader])))))
