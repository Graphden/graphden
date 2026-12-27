(ns graphden.input.offline-component-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-builder :as lists]
    [graphden.input.offline-component-inputs :as components]
    [graphden.input.read-view :as read-view]
    [graphden.packages.records.ids :as ids]
    [graphden.ui.migration-targets :as targets]))


(deftest component-getters-share-one-compatible-record-and-one-default
  (let [[owner carrier a b ta tb ka kb default record any] (repeatedly 11 random-uuid)
        index {:fns {owner {:input-type-fn-id carrier} a {:input-type-fn-id ta} b {:input-type-fn-id tb}}
               :members {carrier [{:position 3}] ta [{:slot-id ka} {:slot-id default}] tb [{:slot-id kb} {:slot-id default}]}
               :fields {ka {:name "input" :type-fn-id record :required false}
                        kb {:name "input" :type-fn-id record :required false}
                        default {:name "default" :type-fn-id any :required false}}}
        writers [{:id (random-uuid) :ref-fn-id a} {:id (random-uuid) :ref-fn-id b}]
        propose #(#'components/getter-fields % owner writers)
        [input fallback] (propose index)]
    (is (= [4 5] (mapv #(get-in % [:member :position]) [input fallback])))
    (is (= [[ka] [kb]] (mapv :target-path (:rows input))))
    (is (= #{[(first (sort [ka kb]))]} (set (map :projection-path (:rows input)))))
    (is (= [[default] [default]] (mapv :projection-path (:rows fallback))))
    (is (thrown? clojure.lang.ExceptionInfo (propose (assoc-in index [:fields ka :type-fn-id] any))))
    (is (thrown? clojure.lang.ExceptionInfo (propose (assoc-in index [:fields kb :required] true))))))


(deftest preinstalled-readers-are-excluded-only-from-the-reconstruction
  (let [[owner carrier slot other edge local prior unrelated] (repeatedly 8 random-uuid)
        rows [{:id local :scope-path [] :projection-path [slot]}
              {:id prior :scope-path [edge] :projection-path [slot]}
              {:id unrelated :scope-path [edge] :projection-path [other]}]
        index {:fns {owner {:input-type-fn-id carrier}}
               :members {carrier [{:slot-id slot} {:slot-id other}]}
               :bindings {owner rows} :by-id (into {} (map (juxt :id identity)) rows)}
        proof (#'components/without-captures index [{:fn-id owner :slot-id slot}])]
    (is (= #{local unrelated} (set (keys (:by-id proof)))))
    (is (= [{:slot-id other}] (get-in proof [:members carrier])))
    (is (= [prior] (mapv :id (#'components/projected-reads index owner slot))))
    (is (= index (#'components/without-captures index [])))))


(deftest installed-menu-compares-only-the-current-button-list
  (let [owner (targets/account :_account-menu-common-rows)
        slot (ids/slot-id (ids/fn-id "core.collections" :list) :items)
        edge (ids/binding-id owner slot)
        builder (:builder-id (lists/origin owner slot edge))
        items (mapv #(hash-map :ref-fn-id (targets/account %)) [:settings-row :organization-row])
        row {:id edge :fn-id owner :scope-path [] :target-path [slot] :expression-kind "ref" :ref-fn-id builder}
        index {:bindings {owner [row] builder items}}
        [actual prior inferred] (#'components/menu-builder index)]
    (is (= builder actual))
    (is (= ["[:list :any]" "[:list a]"] (mapv #(nth % 6) [prior inferred])))
    (is (= inferred (assoc prior 6 (nth inferred 6))))
    (is (thrown? clojure.lang.ExceptionInfo
          (#'components/menu-builder (assoc-in index [:bindings builder 1] (first items)))))
    (is (thrown? clojure.lang.ExceptionInfo
          (#'components/menu-builder (assoc-in index [:bindings owner 0 :ref-fn-id] (random-uuid)))))))


(deftest component-envelope-labels-must-belong-to-the-original-getter
  (let [[owner target getter carrier input fallback] (repeatedly 6 random-uuid)
        writer {:id getter :ref-fn-id target}
        label (fn [k slot]
                {:id (random-uuid) :fn-id owner :scope-path [getter] :target-path [slot]
                 :public-name k :public-root true :value-present false})
        labels [(label "input" input) (label "default" fallback)]
        stock {:bindings {owner (conj labels writer)}
               :fns {target {:input-type-fn-id carrier}}
               :members {carrier [{:slot-id input} {:slot-id fallback}]}
               :fields {input {:name "input"} fallback {:name "default"}}}
        check #(#'components/envelope-labels % owner writer)]
    (is (= labels (check stock)))
    (doseq [[k v] [[:public-name "default"] [:scope-path []] [:target-path [fallback]]
                   [:expression-kind "ref"] [:public-root false]]]
      (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in stock [:bindings owner 0 k] v)))))))


(deftest component-envelope-requires-an-exact-lexical-forward
  (let [[owner target getter carrier input fallback copy field type] (repeatedly 9 random-uuid)
        writer {:id getter :ref-fn-id target :target-path [copy]}
        relay {:scope-path [] :target-path [field] :expression-kind "projection"
               :projection-path [copy] :projection-scope-path []}
        port (fn [slot] (assoc relay :target-path [slot] :scope-path [getter] :projection-path [slot]))
        stock {:bindings {owner [writer relay (port input) (port fallback)]}
               :by-id {getter writer}
               :fns {target {:input-type-fn-id carrier}}
               :members {carrier [{:slot-id input} {:slot-id fallback}]}
               :fields {input {:name "input"} fallback {:name "default"}
                        copy {:type-fn-id type} field {:type-fn-id type}}}
        check #(#'components/lexical-labels % owner writer field)]
    (is (= ["input" "default"] (mapv :public-name (check stock))))
    (doseq [[at value] [[[:fields copy :type-fn-id] (random-uuid)]
                        [[:bindings owner 1 :projection-path] [input]]
                        [[:bindings owner 2 :scope-path] []]
                        [[:bindings owner 3 :projection-path] [input]]]]
      (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in stock at value)))))))


(deftest component-envelope-waits-for-missing-descriptors
  (let [[root owner descriptor other] (repeatedly 4 random-uuid)
        event (fn [id ms] {:branch-id root :fn-id id :id (random-uuid) :created-at (java.util.Date. ms)})
        writer (event owner 1)
        birth (event descriptor 2)
        versions [(event descriptor 4) (event other 5) writer birth (assoc (event descriptor 3) :branch-id other)]
        check #(#'components/envelope-stamp {:source {:fn-version %} :root root} owner #{owner})]
    (with-redefs [read-view/collect-frozen (constantly {:fns {owner {} descriptor {}}})]
      (is (= birth (check versions)))
      (let [edit (event owner 3)]
        (is (= edit (check (conj versions edit))))))))


(deftest catalog-section-only-forwards-the-matching-inner-reader
  (let [[owner step nested field source] (repeatedly 5 random-uuid)
        target {:by-id {step {:ref-fn-id owner}}}
        section {:owner owner :routes [{:scope-path [nested] :target-path [field] :projection-path [source]}]}
        shorten #(#'components/section-port target section %)]
    (is (= [[step] [source]] (shorten [[step nested] [field]])))
    (doseq [address [[[step step] [field]] [[nested nested] [field]] [[step nested] [source]] [[nested] [field]]]]
      (is (= address (shorten address))))))
