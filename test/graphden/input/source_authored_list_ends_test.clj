(ns graphden.input.source-authored-list-ends-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.format :as format]
    [graphden.input.list-builder :as builder]
    [graphden.input.source :as source]
    [graphden.input.source-list :as source-list]
    [graphden.input.source-list-ends :as ends]
    [graphden.input.source-reader-writers :as writers]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(def table-definition
  {:namespace "example" :name :table :parent :core.collections/zipmap
   :args {:keys ["first"] :vals ["one"]}})


(def definitions
  [{:namespace "core.collections" :name :zipmap
    :args {:keys {:type '[:list k]} :vals {:type '[:list v]}} :return-type '[:map k v]}
   table-definition
   {:namespace "example" :name :identity :args {:value {:type :any}} :return-type :any}
   {:namespace "example" :name :read-table :parent :identity :args {:value :table}}])


(defn- prepare
  [forms]
  (let [prepared (parse/prepare-module forms {} {})
        by-kind (group-by :kind (parse/parse-prepared-module prepared))
        graph (lookups/build-lookups {:fns (:fn by-kind) :slots (:slot by-kind) :fn-slots (:fn-slot by-kind)
                                      :bindings (:binding by-kind) :list-items (:binding-list-item by-kind)})
        incoming (delay (writers/incoming-uses graph))
        context (assoc prepared ::source-list/authored-terminals (memoize (partial ends/authored-terminals graph incoming)))
        plan (source/verify-module (source/plan-module forms context) context)]
    {:graph graph :incoming incoming :plan plan
     :table (first (filter #(= table-definition (:source %)) (:definitions plan)))}))


(deftest fixed-uses-write-the-generated-continuation-into-the-declaration
  (let [owner (ids/fn-id "example" :table)
        slot (ids/slot-id (ids/fn-id "core.collections" :zipmap) :keys)
        {:keys [graph incoming table]} (prepare definitions)
        origin (builder/origin owner slot)
        uses (get @incoming owner)
        changed (assoc-in graph [:bindings-by-fn owner 0 :id] (random-uuid))]
    (is (= :authored-source-equivalent (:verification table)))
    (is (= {:keys [:list-builder {:tail :closed :items [[:value "first"]]}]
            :vals [:list-builder {:tail :closed :items [[:value "one"]]}]}
           (get-in table [:proposed :bind])))
    (is (= origin (select-keys (get (ends/authored-terminals graph incoming owner) slot) (keys origin))))
    (is (nil? (ends/authored-terminals graph (delay {owner [(assoc (first uses) :kind :list-item)]}) owner)))
    (is (nil? (ends/authored-terminals graph (delay {owner [(assoc-in (first uses) [:row :id] (random-uuid))]}) owner)))
    (is (nil? (ends/authored-terminals changed incoming owner)))))


(deftest an-extending-descendant-retains-the-open-contribution
  (let [child {:namespace "example" :name :more :parent :table :args {:keys ["second"] :vals ["two"]}}
        {:keys [table]} (prepare (conj definitions child))]
    (is (= :authored-source-equivalent (:verification table)))
    (is (= [:open :open] (mapv #(get-in table [:proposed :bind % 1 :tail]) [:keys :vals])))))


(deftest proven-inline-subtraction-retains-its-original-source-body
  (let [body {:parent :core.arithmetic/sub :args {:nums [7 1]}}
        forms [{:namespace "core.arithmetic" :name :sub
                :args {:nums {:type [:list :numeric]}} :return-type :numeric}
               {:namespace "example" :name :identity :args {:value {:type :any}} :return-type :any}
               {:namespace "example" :name :answer :parent :identity :args {:value body}}]
        {:keys [plan]} (prepare forms)
        entry (peek (:definitions plan))
        inline (get-in entry [:proposed :bind :value 1])]
    (is (= :authored-source-equivalent (:verification entry)) (:blockers entry))
    (is (= :closed (get-in inline [:bind :nums 1 :tail])))
    (is (= body (format/inline-origin inline)))))


(deftest list-occurrences-retain-their-exact-item-and-binding-evidence
  (let [forms (conj definitions
                    {:namespace "example" :name :collect :args {:items {:type [:list :any]}} :return-type :any}
                    {:namespace "example" :name :collected :parent :collect :args {:items [:table]}})
        {:keys [graph incoming table]} (prepare forms)
        owner (ids/fn-id "example" :table)
        occurrence (first (filter #(= :list (:kind %)) (get @incoming owner)))
        altered (fn [path value] (delay (assoc @incoming owner [(assoc-in occurrence path value)])))]
    (is (= :authored-source-equivalent (:verification table)))
    (is (= [:closed :closed] (mapv #(get-in table [:proposed :bind % 1 :tail]) [:keys :vals])))
    (is (seq (ends/authored-terminals graph incoming owner)))
    (doseq [[path value] [[[:owner] (random-uuid)] [[:binding-id] (random-uuid)]
                          [[:row :id] (random-uuid)] [[:row :position] 9]
                          [[:row :ref-fn-id] (random-uuid)] [[:row :value] "changed"]]]
      (is (nil? (ends/authored-terminals graph (altered path value) owner))))))


(deftest generic-tables-allow-read-only-descendants-and-keep-live-values
  (let [table-source (assoc table-definition :args {:keys [{:value :flag}] :vals [:live]})
        child {:namespace "example" :name :child :parent :table :args {}}
        forms (-> definitions
                  (assoc 1 table-source)
                  (conj {:namespace "example" :name :live :args {} :return-type :bool} child))
        {:keys [graph incoming plan]} (prepare forms)
        owner (ids/fn-id "example" :table)
        entry (first (filter #(= table-source (:source %)) (:definitions plan)))
        fragment (get (ends/authored-terminals graph incoming owner)
                      (ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals))]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= [:closed :closed] (mapv #(get-in entry [:proposed :bind % 1 :tail]) [:keys :vals])))
    (is (= [[:ref :live]] (get-in entry [:proposed :bind :vals 1 :items])))
    (is (= (ids/fn-id "example" :live) (get-in fragment [:items 0 :fn-id])))
    (let [extended (conj forms {:namespace "example" :name :grandchild :parent :child
                                :args {:keys [{:value :second}] :vals [false]}})
          {:keys [graph incoming]} (prepare extended)]
      (is (nil? (ends/authored-terminals graph incoming owner))))))


(deftest positional-inputs-retain-their-identity-and-the-verified-list-end
  (let [marker {:as :reading :type :text :required false :description "Optional observed value"}
        table (assoc table-definition :args {:keys [{:value :item} {:value :literal}]
                                             :vals [marker {:value 123}]})
        forms (assoc definitions 1 table)
        {:keys [graph incoming plan]} (prepare forms)
        owner (ids/fn-id "example" :table)
        slot (ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals)
        binding (ids/binding-id owner slot)
        [reader literal] (:items (get (ends/authored-terminals graph incoming owner) slot))
        entry (first (filter #(= table (:source %)) (:definitions plan)))]
    (is (= :authored-source-equivalent (:verification entry)) (pr-str (:blockers entry)))
    (is (= [:list-builder {:tail :closed :items [[:project [:reading] (select-keys marker [:required :description])] [:value 123]]}]
           (get-in entry [:proposed :bind :vals])))
    (is (= {:id (ids/binding-list-item-id binding 0) :position 0 :kind :projection :source-id (ids/slot-id owner :reading)
            :required false :description "Optional observed value"}
           reader))
    (is (= {:id (ids/binding-list-item-id binding 1) :position 1 :kind :value :value 123} literal))
    (let [flagged (assoc-in graph [:items-by-binding binding 0 :literal] true)]
      (is (= {:id (:id reader) :position 0 :kind :value :value marker}
             (get-in (ends/authored-terminals flagged incoming owner) [slot :items 0]))))
    (let [derived {:namespace "example" :name :more :parent :table :args {:vals ["more"]}}
          {:keys [graph incoming]} (prepare (conj forms derived))]
      (is (nil? (ends/authored-terminals graph incoming owner))))))
