(ns graphden.input.coalesced-lookup-comparison-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.ir :as ir]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(defn- native
  [module name args return]
  (let [id (ids/fn-id module name)]
    {:base-fn-id id :root-entry {:fn-id id :namespace module :name name :args args :return return :effects #{}}
     :argument-paths (into {} (map (fn [arg] [arg [(ids/slot-id id arg)]])) (keys args))}))


(defn- operand
  [scopes scope arg]
  [scope (get-in scopes [scope :argument-paths arg])])


(defn- invoke
  [{:keys [scopes] :as state} [source arg [_ path :as child] type result]]
  (let [edge (peek path) target (random-uuid) at (operand scopes source arg)]
    (-> state
        (assoc-in [:analysis :scopes path :fn-id] target)
        (assoc-in [:analysis :scopes path :signature :return] result)
        (assoc-in [:analysis :scopes path :signature-source] (scopes child))
        (assoc-in [:analysis :scopes (second source) :bindings at]
                  {:address at :binding-id edge :origin-fn-id (first source) :expected-type type
                   :reference {:mode :value :actual-type result} :expression {:kind :ref :fn-id target}})
        (assoc-in [:analysis ::ir/input-bindings edge]
                  {:id edge :fn-id (first source) :target-path (second at) :expression-kind "ref" :ref-fn-id target})
        (assoc-in [:expressions at] {:op :invoke :type type :scope child :target-id target :binding-id edge}))))


(defn- literal
  [{:keys [scopes] :as state} [scope arg value type]]
  (let [address (operand scopes scope arg)]
    (-> state
        (assoc-in [:analysis :scopes (second scope) :bindings address]
                  {:binding-id (random-uuid) :expression {:kind :value :value value}
                   :reference {:mode :literal :actual-type type}})
        (assoc-in [:expressions address] {:op :literal :type type :value value}))))


(deftest comparison-literal-leaves-optional-lookup-results-dynamic
  (let [owner (random-uuid) root [owner []]
        child (fn [[owner path]] [owner (conj path (random-uuid))])
        first-choice (child root) second-choice (child first-choice)
        by-path (child first-choice) by-key (child second-choice) fallback (child second-choice)
        choice (assoc-in (native "core.logic" :coalesce '{:value [:union :null a] :default b} '[:union a b]) [:root-entry :nil-fallback?] true)
        optional [:union :null :text]
        scopes {root (assoc-in (native "core.logic" :equal? '{:a a :b a} :bool) [:root-entry :control-op] :compare-equal)
                first-choice choice second-choice choice
                by-path (assoc-in (native "core.collections" :get-in
                                          '{:map [:union :null [:map a :any]] :path [:list [:union :int :keyword :text]] :default :any} :any) [:root-entry :lookup-mode] :path)
                by-key (assoc-in (native "core.collections" :get '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any} :any) [:root-entry :lookup-mode] :key)
                fallback (native "web.crud" :_query-param-raw {:query-string optional :param-name :text} optional)}
        address (operand scopes root :a)
        analysis {:substitution {(variables/type-in-scope root 'a) :text}
                  :scopes {[] {:signature-source (scopes root)
                               :declared-contract {:fields [{:id (first (second address)) :type 'a}]}
                               :configured-contract {:fields (mapv (fn [arg]
                                                                     {:id (first (second (operand scopes root arg)))
                                                                      :type :text}) [:a :b])}}}}
        calls [[root :a first-choice :text :any]
               [first-choice :value by-path :any :any] [first-choice :default second-choice :any :any]
               [second-choice :value by-key :any :any] [second-choice :default fallback optional optional]]
        state (reduce literal (reduce invoke {:scopes scopes :analysis analysis} calls)
                      [[root :b "1" :text] [by-path :default nil :null] [by-key :default nil :null]])
        check (fn [{:keys [analysis expressions scopes]}]
                (#'ir/literal-lookup-comparison-read-type analysis expressions scopes address :text))
        edge (peek (second first-choice))]
    (is (= :any (check state)))
    (is (= [nil false "1"] (mapv (validator/build (check state)) [nil false "1"])))
    (let [reader-path (second by-key)
          closed-paths (-> state
                           (assoc-in [:scopes by-key] (scopes by-path))
                           (assoc-in [:analysis :scopes reader-path :signature-source] (scopes by-path)))
          closed-paths (literal closed-paths [by-key :default nil :null])
          fallback-path (second fallback)
          alt (native "app.test" :maybe-text {:index :int} optional)]
      (is (= :any (check closed-paths)))
      (is (= :any (check (-> closed-paths
                             (assoc-in [:scopes fallback] alt)
                             (assoc-in [:analysis :scopes fallback-path :signature-source] alt)))))
      (is (nil? (check (assoc-in closed-paths [:expressions (operand (:scopes closed-paths) by-key :default) :value] "default")))))
    (doseq [[path stale] [[[:analysis ::ir/input-bindings edge :type-override-fn-id] (random-uuid)]
                          [[:analysis :scopes [] :declared-contract :fields 0 :type] :text]
                          [[:analysis ::ir/input-bindings edge :target-path] [(random-uuid)]]
                          [[:analysis :scopes [] :metadata-proofs] {:proof {:address address}}]
                          [[:expressions address :binding-id] (random-uuid)]
                          [[:expressions (operand scopes by-key :default) :value] "not empty"]
                          [[:scopes by-path :root-entry :effects] #{:rd}]
                          [[:analysis :scopes (second fallback) :signature :return] :any]
                          [[:scopes second-choice :root-entry :return] :any]]]
      (is (nil? (check (assoc-in state path stale)))))))
