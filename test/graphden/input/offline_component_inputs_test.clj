(ns graphden.input.offline-component-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-builder :as lists]
    [graphden.input.offline-component-inputs :as components]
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
