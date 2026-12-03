(ns graphden.input.named-callable-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.source :as source]
    [graphden.input.source-named-types :as named]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.input.stored-named-types-test :as fixtures]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.input-rows :as stored]
    [graphden.types.core :as types]))


(deftest named-callable-evidence-preserves-physical-rows-and-the-complete-contract
  (let [forms [{:namespace "alpha" :name :item :type {:label :text}}
               {:namespace "beta" :name :item :type {:label :int}}
               {:namespace "alpha" :name :f :fn-type [{:arg :item} :bool]}
               {:namespace "alpha" :name :g :fn-type [{:arg :item} :bool #{:storage} #{:jvm-server}]}
               {:namespace "alpha" :name :bundle :type {:read :f :write :g}}]
        prepared (parse/prepare-module forms {} {})
        package (snapshot/package-index prepared forms)
        entries (into {} (map (juxt :identity identity)) (:definitions (source/verify-module (source/plan-module forms prepared) prepared)))
        named-id (ids/fn-id "alpha" :f)
        rows-path [named-id :v2 :declaration-records]
        fn-rows (get-in entries rows-path)
        [companion] (remove #(= named-id (:id %)) fn-rows)
        bundle (ids/fn-id "alpha" :bundle)
        records (mapcat #(get-in % [:v2 :declaration-records]) (vals entries))
        cold (stored/collect records bundle (constantly nil))
        definition (fn [e] ((named/lookup package e) :alpha/f))
        rejects (fn [e] (try (definition e) nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))
        aliases (named/evidence {} (named/lookup package entries) {:bundle :alpha/bundle})
        expected {:read [:fn {:arg {:label :text}} :bool :any :unknown]
                  :write [:fn {:arg {:label :text}} :bool #{:storage} #{:jvm-server}]}]
    (is (= 2 (count fn-rows)))
    (is (uuid? (:id companion)))
    (is (= fn-rows (:rows (definition entries))))
    (is (= expected (context/call-with-types aliases #(types/resolve-alias :bundle))))
    (is (= expected (:type (descriptor/resolve-descriptor cold bundle))))
    (is (= named-id (:id (:row (definition (update-in entries rows-path #(vec (reverse %))))))))
    (doseq [changed [(update-in entries rows-path #(filterv (fn [r] (not= named-id (:id r))) %))
                     (update-in entries rows-path #(filterv (fn [r] (= named-id (:id r))) %))
                     (update-in entries rows-path conj companion)
                     (assoc-in entries [named-id :v2 :source :fn-type 0 :arg] :beta/item)
                     (assoc-in entries [named-id :source :fn-type 1] :text)
                     (update-in entries rows-path #(mapv (fn [r] (if (= named-id (:id r)) (assoc-in r [:constraint 3] #{}) r)) %))
                     (update-in entries rows-path #(mapv (fn [r] (if (= (:id companion) (:id r)) (assoc-in r [:constraint 2] :text) r)) %))]]
      (is (= :named-callable-evidence-required (rejects changed))))
    (let [g (ids/fn-id "alpha" :g)
          altered (update-in entries [g :v2 :declaration-records] #(mapv (fn [r] (if (= g (:id r)) (assoc-in r [:constraint 4] #{:browser-main}) r)) %))]
      (is (= :named-callable-evidence-required
             (try ((named/lookup package altered) :alpha/g) nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest named-callable-field-invokes-the-checked-graph-from-source-and-storage
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {}) types/*type-aliases-override* (atom {})]
    (let [forms [{:name :pred :fn-type [{:item :text} :text]}
                 {:name :bundle :type {:run :pred}}
                 {:name :echo :args {:item :text} :return-type :text}
                 {:name :make :parent :bundle :args {:run :echo}}
                 {:name :call :args {:config :bundle} :return-type :text}
                 {:name :root :parent :call :args {:config :make}}]
          ds (fixtures/fixture forms :root {:echo (fn [args _] (runtime/resolve-arg args :item))
                                            :call (fn [args _] ((:run (runtime/resolve-arg args :config)) "checked"))})]
      (doseq [program ((juxt :source :stored) ds)]
        (is (= "checked" ((:invoke program) {} {})))))))


(deftest named-callable-annotation-preserves-the-inherited-target-and-named-contract
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (let [forms '[{:name :callback :fn-type [{} :text]}
                  {:name :result :args {} :return-type :text :lambda-params []}
                  {:name :apply-callback :args {:value :any} :return-type :text}
                  {:name :callable :parent :apply-callback :args {:value {:as :value :type [:fn {:arg b} c]}}}
                  {:name :nullary :parent :callable :args {:value {:as :value :type :callback}}}
                  {:name :root :parent :nullary :args {:value {:ref :result}}}]
          {:keys [source stored frozen prepared]} (fixtures/fixture forms :root
                                                                    {:result (fn [_ _] "named")
                                                                     :apply-callback (fn [args _] ((runtime/resolve-arg args :value)))})
          module "empty-record-fixture"
          slot (ids/slot-id (ids/fn-id module :apply-callback) :value)
          parent (ids/binding-id (ids/fn-id module :callable) slot)
          child (ids/binding-id (ids/fn-id module :nullary) slot)]
      (is (= [slot] (get-in frozen [:bindings parent :target-path]) (get-in frozen [:bindings child :target-path])))
      (is (= (ids/fn-id module :callback) (get-in frozen [:bindings child :type-override-fn-id])))
      (doseq [p [source stored]]
        (is (= "named" ((:invoke p) {} {}))))
      (let [originals (mapv #(assoc % :namespace module) forms)
            package (snapshot/package-index prepared originals)
            child-id (ids/fn-id module :nullary)
            entry (some #(when (= child-id (:identity %)) %)
                        (:definitions (source/verify-module (source/plan-module originals prepared) prepared)))
            config [:v2 :configurations [:value]]
            signatures (:by-id @registry/*rich-types-override*)]
        (doseq [tampered [(update-in entry config dissoc :named-callable-parent-binding)
                          (assoc-in entry (conj config :named-callable-parent-binding) child)
                          (assoc-in entry (conj config :type-override-fn-id) (ids/primitive-fn-id :any))]]
          (is (= :configuration-evidence-required
                 (try (snapshot/freeze-invocation (assoc-in package [:closure-baselines child-id] tampered) child-id signatures)
                      nil
                      (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))))
