(ns graphden.input.source-captured-writer-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-external :as external]))


(defn- fixture
  []
  (let [[root caller callback producer cb-slot cb-id consumer writer field parameter left right argument] (repeatedly 13 random-uuid)
        caller-scope [root []] callback-scope [root [cb-id]]
        writer-path [cb-id consumer] scope [root writer-path]
        writer-row {:id writer :fn-id caller :scope-path writer-path :target-path [field]
                    :expression-kind "ref" :ref-fn-id producer}
        sites (mapv (fn [leaf]
                      {:target [[root [cb-id consumer writer argument]] [leaf]]
                       :value-path [:shared (if (= leaf left) :left :right)]}) [left right])
        from [caller-scope [cb-slot]]
        expected [:fn {:item :any} :any #{} :unknown]
        callable [:fn {:item :any} :text #{} #{:jvm-server}]
        closure {:parameters [:item] :captures [] :call-sites [{:target [callback-scope [parameter]] :parameter :item :value-path []}]
                 :external-captures sites :callable-type callable}
        edge {:from from :to callback-scope :mode :graph-callable :binding-id cb-id :target-fn-id callback}
        binding {:binding-id writer :origin-fn-id caller :expression {:kind :ref :fn-id producer}
                 :reference {:mode :value} :lexical-value-owner caller-scope}
        graph {:scopes {[] {:fn-id caller}
                        [cb-id] {:fn-id callback}
                        writer-path {:bindings {[scope [field]] binding}}}
               :public-input {:bindings {from {:origin-fn-id caller :expected-type expected
                                               :reference {:mode :graph-callable :capture-resolved? true :callable-type callable}}}}
               :closures {from closure}}
        snapshot {:bindings {writer writer-row}
                  :source-scoped-references {writer {:row writer-row :address [[caller writer-path] [field]]}}
                  :source-callback-readers (fn [slot target id]
                                             (when (= [cb-slot callback cb-id] [slot target id])
                                               {:parameters [:item] :positional {parameter :item} :captured {field :shared}}))}]
    {:graph graph :snapshot snapshot :edge edge :sites sites :writer writer :producer producer
     :binding-path [:scopes writer-path :bindings [scope [field]]] :from from}))


(deftest a-captured-writer-keeps-its-exact-producer-and-caller-frame
  (let [{:keys [graph snapshot edge sites writer binding-path from]} (fixture)
        prove (fn [g s] (every? #(external/captured-input? g s edge (:target %)) sites))]
    (is (prove graph snapshot))
    (is (not (prove (assoc-in graph (conj binding-path :expression :fn-id) (random-uuid)) snapshot)))
    (is (not (prove graph (assoc-in snapshot [:bindings writer :ref-fn-id] (random-uuid)))))
    (is (not (prove (assoc-in graph (conj binding-path :lexical-value-owner) [(ffirst from) [(random-uuid)]]) snapshot)))
    (is (not (prove graph (assoc-in snapshot [:source-scoped-references writer :row :scope-path] []))))
    (let [altered (update-in graph [:closures from :external-captures 0 :target 0 1] assoc 2 (random-uuid))]
      (is (not (prove altered snapshot))))
    (is (not (prove (assoc-in graph [:closures from :external-captures 0 :value-path] [:other :left]) snapshot)))))
