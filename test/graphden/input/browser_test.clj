(ns graphden.input.browser-test
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.java.shell :as sh]
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.browser-plan :as wire]
    [graphden.executor.registry.core :as registry]
    [graphden.input.analysis :as analysis]
    [graphden.input.browser :as browser]
    [graphden.input.compile :as jvm]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.input.field-default :as field-default]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.mapped-sequence :as mapped-sequence]
    [graphden.input.module :as module]
    [graphden.input.obligations :as obligations]
    [graphden.input.source-primitive :as primitive]
    [graphden.packages.native-abi :as native-abi]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.test-infra.browser-plan :refer [run-browser]]
    [graphden.test-infra.input-rows :as stored-rows]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.check :as check]
    [graphden.types.core :as types]))


(deftest nested-collection-checks-retain-every-record-field-type-on-the-wire
  (let [wire (#'browser/supplied-type! [:list [:union :null {:required :bool :name :text}]])]
    (is (= {:listOf {:anyOf ["null" {:recordFields [[nil "name" "text"] [nil "required" "bool"]]}]}} wire))
    (is (thrown? clojure.lang.ExceptionInfo (#'browser/supplied-type! [:union :null {:invalid 'free}])))))


(def ^:private definitions
  {:root {:input {:coll {:name :text :unsafe :int} :key :keyword :default :any}
          :return :any
          :bindings {[:coll :name] {:ref :name}
                     [:coll :unsafe] {:ref :unsafe}
                     [:key] {:value :name}
                     [:default] {:value nil}}}
   :name {:input {:value :text}
          :return :text
          :bindings {[:value] {:value "Ada"}}}
   :unsafe {:input {:dividend :int :divisor :int}
            :return :int
            :bindings {[:dividend] {:value 1} [:divisor] {:value 0}}}})


(def ^:private loaded (delay (:base-fn-defs (native-packages/load-native ["core"]))))


(defn- checked-model
  [source]
  (let [{:keys [analysis context]} (fixture/model source :root)
        functions (into {} (map (fn [[target base-name]] [target (get-in @loaded [base-name :impl])]))
                        {:root :get :name :const :unsafe :mod})
        implementations (fixture/implementations source functions)]
    {:analysis analysis
     :options {:context context
               :snapshot-id (:snapshot-id context)
               :allow-fn? (constantly true)
               :implementations (-> implementations
                                    (assoc-in [(fixture/id :root) :base-fn-id] (ids/fn-id "core.collections" :get))
                                    (assoc-in [(fixture/id :name) :base-fn-id] (ids/fn-id "core.logic" :const))
                                    (assoc-in [(fixture/id :unsafe) :base-fn-id] (ids/fn-id "core.arithmetic" :mod)))}}))


(defn- rejection
  [analysis options]
  (try (browser/export-closed analysis options)
       nil
       (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(defn- agrees-with-browser
  [source expected]
  (let [{:keys [analysis options]} (checked-model source)
        invoke (jvm/compile-checked analysis options)
        plan (browser/export-closed analysis options)]
    (is (= expected (invoke {} nil)))
    (is (= 2 (:format plan)))
    (is (= plan (browser/export-closed analysis options)))
    (is (= [{:value (wire/encode-value expected) :sequence false}]
           (run-browser plan [{}])))))


(deftest browser-lowers-the-same-checked-nested-input-as-jvm
  (agrees-with-browser definitions "Ada"))


(deftest browser-checks-text-enum-members-at-the-supplied-field
  (doseq [domain [[:refine :text [:in ["z" "a"]]]
                  [:refine :text {:constraint [:in #{"z" "a"}]}]]]
    (let [source (-> definitions
                     (assoc-in [:root :input :coll :name] domain)
                     (update-in [:root :bindings] dissoc [:coll :name]))
          {:keys [analysis options]} (checked-model source)
          invoke (jvm/compile-named analysis options)
          inputs [{:coll {:name "a"}} {:coll {:name "wrong"}} {:coll {:name :a}}]
          [valid & invalid] (run-browser (browser/export-named analysis options) inputs)]
      (is (= {:textEnum ["a" "z"]} (#'browser/supplied-type! domain)))
      (is (= "a" (invoke (first inputs) {})))
      (is (= {:value (wire/encode-value "a") :sequence false} valid))
      (doseq [[input result] (map vector (rest inputs) invalid)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match" (invoke input {})))
        (is (= "Value does not match the required graph input type" (:error result)))))))


(deftest browser-omits-unconfigured-empty-record-fields
  (agrees-with-browser (-> definitions
                           (assoc-in [:root :input :coll :empty] {})
                           (assoc-in [:root :optional] #{[:coll :empty]})
                           (assoc-in [:root :bindings [:key] :value] :empty)
                           (assoc-in [:root :bindings [:default] :value] "missing"))
                       "missing"))


(defn- invocation-error
  [invoke args]
  (try (invoke args nil)
       nil
       (catch clojure.lang.ExceptionInfo error
         (:code (ex-data error)))))


(deftest explicitly-supplied-empty-records-are-present
  (let [base (-> definitions
                 (assoc-in [:root :input :coll :empty] {})
                 (assoc-in [:root :bindings [:key] :value] :empty)
                 (assoc-in [:root :bindings [:default] :value] "missing"))
        given {:coll {:empty {}}}]
    (doseq [optional? [false true]]
      (let [source (cond-> base optional? (assoc-in [:root :optional] #{[:coll :empty]}))
            {:keys [analysis options]} (checked-model source)
            invoke (jvm/compile-named analysis options)
            [absent present] (run-browser (browser/export-named analysis options) [{} given])]
        (is (= {} (invoke given nil)))
        (is (= {:value (wire/encode-value {}) :sequence false} present))
        (if optional?
          (do (is (= "missing" (invoke {} nil)))
              (is (= {:value (wire/encode-value "missing") :sequence false} absent)))
          (do (is (= :missing-required-input (invocation-error invoke {})))
              (is (= "Missing graph input field" (:error absent)))
              (is (= :browser-input-validation-required (rejection analysis options)))))))))


(deftest supplied-optional-records-require-their-own-required-fields
  (let [source (-> definitions
                   (assoc-in [:root :input :coll :profile] {:name :text :note :text})
                   (assoc-in [:root :optional] #{[:coll :profile] [:coll :profile :note]})
                   (assoc-in [:root :bindings [:key] :value] :profile)
                   (assoc-in [:root :bindings [:default] :value] "missing"))
        {:keys [analysis options]} (checked-model source)
        invoke (jvm/compile-named analysis options)
        incomplete {:coll {:profile {:note "gift"}}}
        present {:coll {:profile {:name "Ada"}}}
        [absent refused success] (run-browser (browser/export-named analysis options) [{} incomplete present])]
    (is (= "missing" (invoke {} nil)))
    (is (= {:value (wire/encode-value "missing") :sequence false} absent))
    (is (= :missing-required-input (invocation-error invoke incomplete)))
    (is (= "Missing graph input field" (:error refused)))
    (is (= {:name "Ada"} (invoke present nil)))
    (is (= {:value (wire/encode-value {:name "Ada"}) :sequence false} success))))


(deftest export-refuses-unproved-browser-execution
  (let [{:keys [analysis options]} (checked-model definitions)
        restricted (fixture/id :unsafe)]
    (is (= :browser-visibility-policy-required (rejection analysis (dissoc options :allow-fn?))))
    (is (= :browser-visibility-denied (rejection analysis (assoc options :allow-fn? #(not= restricted %)))))
    (is (= :unsupported-browser-primitive
           (rejection analysis (assoc-in options [:implementations restricted :base-fn-id] restricted))))
    (testing "unvalidated input never becomes an untyped read"
      (let [{:keys [analysis options]} (checked-model (update-in definitions [:name :bindings] dissoc [:value]))]
        (is (= :browser-input-validation-required (rejection analysis options)))))))


(deftest browser-routes-required-reference-inputs-through-nested-groups
  (let [source (update-in definitions [:name :bindings] dissoc [:value])
        {:keys [analysis options]} (checked-model source)
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        args {:coll {:name {:value "Grace"}}}
        [success missing wrong unknown bad-record]
        (run-browser plan [args {} {:coll {:name {:value 1}}}
                           {:coll {:name {:value "Grace" :extra nil}}} {:coll false}])]
    (is (= "Grace" (invoke args nil)))
    (is (= {:value (wire/encode-value "Grace") :sequence false} success))
    (is (= "Missing graph input field" (:error missing)))
    (is (= "Value does not match the required graph input type" (:error wrong)))
    (is (= "Unknown graph input field" (:error unknown)))
    (is (= "Expected a graph input record" (:error bad-record)))))


(deftest named-browser-fields-distinguish-absence-nil-and-false
  (let [source (-> definitions
                   (assoc-in [:root :input :coll :flag] :any)
                   (assoc-in [:root :optional] #{[:coll :flag]})
                   (assoc-in [:root :bindings [:key] :value] :flag)
                   (assoc-in [:root :bindings [:default] :value] "missing"))
        {:keys [analysis options]} (checked-model source)
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        inputs [{} {:coll {:flag nil}} {:coll {:flag false}}]
        expected ["missing" nil false]]
    (is (= expected (mapv #(invoke % nil) inputs)))
    (is (= (mapv #(hash-map :value (wire/encode-value %) :sequence false) expected)
           (run-browser plan inputs)))))


(deftest browser-retains-the-nil-read-of-a-verified-optional-rename
  (let [source {:root {:input {:value :any :alias :any} :optional #{[:alias]} :return :any}}
        owner (fixture/id :root)
        [alias-id] (fixture/field-path :root [:alias])
        [target] (fixture/field-path :root [:value])
        binding-id (ids/binding-id owner target)
        row {:id binding-id :fn-id owner :scope-path [] :target-path [target]
             :expression-kind "projection" :projection-scope-path [] :projection-path [alias-id]}
        {:keys [context]} (fixture/model source :root)
        context (assoc-in context [:bindings binding-id] row)
        analyze (fn [ctx] (analysis/analyze-effective-input ctx owner {:check-expression check/check-input-binding}))
        verified (assoc-in context [:source-optional-renames binding-id]
                           {:origin-fn-id owner :source-id alias-id :target-id target})
        checked (analyze verified)
        native (get @loaded :const)
        implementation {:base-fn-id (ids/fn-id "core.logic" :const)
                        :impl (:impl native) :argument-paths {:value [target]}
                        :root-entry {:args {:value :any} :return :any}}
        options {:context verified :snapshot-id (:snapshot-id verified)
                 :allow-fn? (constantly true) :implementations {owner implementation}}
        plan (browser/export-named checked options)
        invoke (jvm/compile-named checked options)
        inputs [{} {:alias nil} {:alias false} {:alias 42}]]
    (is (= [[[owner []] [alias-id]]] (:required-addresses (analyze context))))
    (is (empty? (:required-addresses checked)))
    (is (= [nil nil false 42] (mapv #(invoke % nil) inputs)))
    (is (= (mapv #(hash-map :value (wire/encode-value %) :sequence false) [nil nil false 42])
           (run-browser plan inputs)))))


(deftest browser-checks-primitive-reference-obligations-only-when-read
  (let [source (-> definitions
                   (assoc-in [:name :return] :any)
                   (assoc-in [:name :input :value] :any)
                   (assoc-in [:name :bindings [:value] :value] 42))
        {:keys [analysis options]} (checked-model source)
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        [result] (run-browser plan [{}])]
    (is (= [:field-read] (mapv :trigger (:obligations analysis))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not match" (invoke {} nil)))
    (is (= "Value does not match the required graph input type" (:error result)))
    (agrees-with-browser (-> source
                             (assoc-in [:root :bindings [:key] :value] :missing)
                             (assoc-in [:root :bindings [:default] :value] "fallback"))
                         "fallback")))


(deftest named-browser-input-checks-a-union-of-wire-primitives
  (let [source {:root {:input {:value [:union :null :text]} :return :any}}
        {:keys [analysis context]} (fixture/model source :root)
        implementations (fixture/implementations source {:root (get-in @loaded [:const :impl])})
        options {:context context :snapshot-id (:snapshot-id context) :allow-fn? (constantly true)
                 :implementations (assoc-in implementations [(fixture/id :root) :base-fn-id]
                                            (ids/fn-id "core.logic" :const))}
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        args (fn [value] {:value value})
        values [nil "Ada"]
        [null-result text-result invalid] (run-browser plan (mapv args (conj values false)))]
    (is (= values (mapv #(invoke (args %) nil) values)))
    (is (= [{:value ["nil"] :sequence false} {:value ["string" "Ada"] :sequence false}]
           [null-result text-result]))
    (is (= "Value does not match the required graph input type" (:error invalid)))))


(deftest browser-and-jvm-run-the-same-checked-callback-plan
  (let [source {:root {:input {:func [:fn {:item :text} :text #{}] :coll [:list :text]}
                       :return [:list :text]
                       :bindings {[:func] {:ref :callback}}}
                :callback {:input {:string :text} :return :text}}
        {:keys [analysis context]} (fixture/model source :root)
        functions {:root (get-in @loaded [:map :impl]) :callback (get-in @loaded [:str-lower :impl])}
        implementations (-> (fixture/implementations source functions)
                            (assoc-in [(fixture/id :root) :base-fn-id] (ids/fn-id "core.hof" :map))
                            (assoc-in [(fixture/id :callback) :base-fn-id] (ids/fn-id "core.strings" :str-lower)))
        options {:context context :snapshot-id (:snapshot-id context)
                 :implementations implementations :allow-fn? (constantly true)}
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        args {:coll ["ONE" "TWO" "ONE"]}
        expected (invoke args nil)
        [result bad-member] (run-browser plan [args {:coll ["one" 2]}])]
    (is (= ["one" "two" "one"] expected))
    (is (= {:value (wire/encode-result expected) :sequence true} result))
    (is (= "Value does not match the required graph input type" (:error bad-member)))))


(deftest exposed-callback-captures-match-in-browser-and-jvm
  (let [source {:root {:input {:func [:fn {:a :text} :bool #{}] :coll [:list :text]}
                       :return [:list :bool] :bindings {[:func] {:ref :callback}}}
                :callback {:input {:a :text :b :text} :return :bool}}
        {:keys [analysis context]} (fixture/model source :root)
        functions {:root (get-in @loaded [:map :impl]) :callback (get-in @loaded [:equal? :impl])}
        implementations (-> (fixture/implementations source functions)
                            (assoc-in [(fixture/id :root) :base-fn-id] (ids/fn-id "core.hof" :map))
                            (assoc-in [(fixture/id :callback) :base-fn-id] (ids/fn-id "core.logic" :equal?)))
        options {:context context :snapshot-id (:snapshot-id context)
                 :implementations implementations :allow-fn? (constantly true)}
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        args (fn [capture] {:coll ["Ada" "Bea" "Ada"] :func {:b capture}})
        cases (mapv args ["Ada" "Bea" "Ada"])
        expected [[true false true] [false true false] [true false true]]
        results (vec (run-browser plan (conj cases {:coll ["Ada"]})))]
    (is (= expected (mapv #(invoke % nil) cases)))
    (is (= (mapv #(hash-map :value (wire/encode-result %) :sequence true) expected)
           (pop results)))
    (is (some? (:error (peek results))))))


(deftest browser-and-jvm-route-the-same-record-callback-argument
  (let [item {:value :any :details {:flag :any}}
        source {:root {:input {:func [:fn {:coll item} :any #{}] :coll [:list :any]}
                       :return [:list :any] :bindings {[:func] {:ref :callback}}}
                :callback {:input {:coll item :key :keyword :default :any}
                           :optional #{[:coll :details]} :return :any
                           :bindings {[:key] {:value :value} [:default] {:value "missing"}}}}
        {:keys [analysis context]} (fixture/model source :root)
        functions {:root (get-in @loaded [:map :impl]) :callback (get-in @loaded [:get :impl])}
        implementations (-> (fixture/implementations source functions)
                            (assoc-in [(fixture/id :root) :base-fn-id] (ids/fn-id "core.hof" :map))
                            (assoc-in [(fixture/id :callback) :base-fn-id] (ids/fn-id "core.collections" :get)))
        options {:context context :snapshot-id (:snapshot-id context)
                 :implementations implementations :allow-fn? (constantly true)}
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        valid {:coll [{:value nil} {:value false :details {:flag nil}} {:value "next"}]}
        missing {:coll [{:value nil :details {}}]}
        extended {:coll [{:value false :extra false}]}
        expected [nil false "next"]
        [result missing-member extended-record] (run-browser plan [valid missing extended])]
    (is (= expected (invoke valid nil)))
    (is (= :missing-required-input (invocation-error invoke missing)))
    (is (= [false] (vec (invoke extended nil))))
    (is (= {:value (wire/encode-result expected) :sequence true} result))
    (is (= "Missing graph input field" (:error missing-member)))
    (is (= {:value (wire/encode-result [false]) :sequence true} extended-record))
    (let [{:keys [analysis context]} (fixture/model (assoc-in source [:callback :bindings [:key] :value] :extra) :root)
          options (assoc options :context context :snapshot-id (:snapshot-id context))
          invoke (jvm/compile-named analysis options)
          [without-extra with-extra] (run-browser (browser/export-named analysis options) [valid extended])]
      (is (= ["missing" "missing" "missing"] (vec (invoke valid nil))))
      (is (= [false] (vec (invoke extended nil))))
      (is (= (wire/encode-result ["missing" "missing" "missing"]) (:value without-extra)))
      (is (= (wire/encode-result [false]) (:value with-extra))))))


(deftest named-browser-map-input-is-an-opaque-value
  (let [source (-> definitions
                   (assoc-in [:root :input :coll] [:map :keyword :any])
                   (update-in [:root :bindings] select-keys [[:key] [:default]]))
        {:keys [analysis options]} (checked-model source)
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        expected {:ref "data" :value false}
        args {:coll {:name expected}}
        [result invalid] (run-browser plan [args {:coll {"name" expected}}])]
    (is (= expected (invoke args nil)))
    (is (= {:value (wire/encode-value expected) :sequence false} result))
    (is (= "Value does not match the required graph input type" (:error invalid)))))


(defn- projected-default-model
  [field]
  (let [source (-> definitions
                   (assoc-in [:root :optional] #{[:default]})
                   (assoc-in [:root :bindings [:key] :value] :missing)
                   (update-in [:root :bindings] dissoc [:default]))
        {:keys [options]} (checked-model source)
        owner (fixture/id :root)
        row {:id (fixture/id :projected-default) :fn-id owner :scope-path []
             :target-path (fixture/field-path :root [:default])
             :value-present false :projection-scope-path []
             :projection-path (fixture/field-path :root [:coll field])}
        ctx (assoc-in (:context options) [:bindings (:id row)] row)]
    {:analysis (analysis/analyze-effective-input ctx owner {:check-expression check/check-input-binding})
     :options (assoc options :context ctx)}))


(deftest browser-and-jvm-use-the-same-lazy-field-default
  (let [{:keys [analysis options]} (projected-default-model :name)
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        inputs [{} {:default nil} {:default false} {:default "provided"}]
        expected ["Ada" nil false "provided"]]
    (is (= expected (mapv #(invoke % nil) inputs)))
    (is (= (mapv wire/encode-value expected) (mapv :value (run-browser plan inputs)))))
  (let [{:keys [analysis options]} (projected-default-model :unsafe)
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        [overridden forced] (run-browser plan [{:default nil} {}])]
    (is (nil? (invoke {:default nil} nil)))
    (is (= (wire/encode-value nil) (:value overridden)))
    (is (some? (:error forced)))))


(deftest browser-and-jvm-use-the-same-whole-record-default
  (doseq [coll-type [:any {:name :text :unsafe :int}]]
    (let [stored {:name "Ada" :unsafe 3}
          supplied {:name "Grace" :unsafe 2}
          source (-> definitions
                     (assoc-in [:root :input :coll] coll-type)
                     (assoc-in [:root :input :default] {:name :text :unsafe :int})
                     (assoc-in [:root :optional] #{[:default]})
                     (update-in [:root :bindings] dissoc [:default] [:coll :name] [:coll :unsafe])
                     (assoc-in [:root :bindings [:coll] :value] stored)
                     (assoc-in [:root :bindings [:key] :value] :missing))
          {:keys [options]} (checked-model source)
          owner (fixture/id :root)
          row {:id (fixture/id :whole-record-default) :fn-id owner :scope-path []
               :target-path (fixture/field-path :root [:default])
               :value-present false :projection-scope-path []
               :projection-path (fixture/field-path :root [:coll])}
          context (assoc-in (:context options) [:bindings (:id row)] row)
          checked (analysis/analyze-effective-input context owner {:check-expression check/check-input-binding})
          options (assoc options :context context)
          invoke (jvm/compile-named checked options)
          plan (browser/export-named checked options)
          [default overridden empty-record invalid explicit-nil]
          (run-browser plan [{} {:default supplied} {:default {}} {:default (assoc supplied :name false)} {:default nil}])]
      (is (= stored (invoke {} nil)))
      (is (= supplied (invoke {:default supplied} nil)))
      (is (= (wire/encode-value stored) (:value default)))
      (is (= (wire/encode-value supplied) (:value overridden)))
      (is (= "Missing graph input field" (:error empty-record)))
      (is (= "Value does not match the required graph input type" (:error invalid)))
      (is (= "Expected a graph input record" (:error explicit-nil))))))


(defn- shipped-declaration
  [module name]
  (let [source (native-packages/module-source "core" module)]
    (assoc (some #(when (= name (:name %)) %) (:fns source)) :namespace (:namespace source))))


(defn- native-records
  [natives types]
  (let [names (into {} (for [{path :namespace :keys [name]} (concat natives types)] [name (ids/fn-id path name)]))
        records (reduce (fn [rows base]
                          (let [source {:input-format 2 :namespace (:namespace base) :fns [(dissoc base :namespace)]}]
                            (into rows (stored-rows/parse-module rows names source))))
                        (if (seq types) (vec (parse/parse-module types)) []) natives)]
    [records names]))


(defn- native-context
  [base types]
  (let [[records names] (native-records [base] types)]
    [(stored-rows/collect records (names (:name base)) (constantly nil)) records]))


(defn- default-graph
  [fallback]
  (let [outer (shipped-declaration "collections" :assoc)
        outer-id (ids/fn-id (:namespace outer) :assoc)
        predicate (shipped-declaration "strings" :str-starts-with?)
        pred-id (ids/fn-id (:namespace predicate) :str-starts-with?)
        input (assoc (:input predicate) :string {:required false :type field-default/nullable-text :default fallback})
        staged {:input-format 2 :namespace (:namespace predicate)
                :fns [{:name (:name predicate) :input input :return-type (:return-type predicate)}]}
        parsed (primitive/prepare staged pred-id)
        union (shipped-declaration "refinements" :nullable-text)
        rows (group-by :kind (into (:declaration-records parsed) (parse/parse-module [union])))
        [ctx] (native-context outer [])
        child (ids/fn-id "test.input" :starts-with-a)
        wrapper (ids/fn-id "test.input" :assoc-result)
        value-row (fn [id base key value]
                    (let [slot (ids/slot-id base key)]
                      {:id (ids/binding-id id slot) :fn-id id :scope-path [] :target-path [slot]
                       :value-present true :expression-kind "value" :value value}))
        target (ids/slot-id outer-id :value)
        bindings [(value-row child pred-id :prefix "A") (value-row wrapper outer-id :map {})
                  (value-row wrapper outer-id :key "answer")
                  {:id (ids/binding-id wrapper target) :fn-id wrapper :scope-path [] :target-path [target]
                   :expression-kind "ref" :ref-fn-id child :value-present false}]
        index (fn [rs] (into {} (map (juxt :id identity)) rs))
        ctx (-> ctx
                (update :fns merge (index (:fn rows)))
                (assoc-in [:fns child] {:id child :parent-ids [pred-id] :input-type-fn-id (:input-type-id parsed)})
                (assoc-in [:fns wrapper] {:id wrapper :parent-ids [outer-id] :input-type-fn-id (get-in ctx [:fns outer-id :input-type-fn-id])})
                (update :fields merge (index (:slot rows)))
                (update :members merge (group-by :fn-id (:fn-slot rows)))
                (update :bindings merge (index bindings)))
        trusted (binding [registry/*rich-types-override* (atom {})
                          types/*type-aliases-override* (atom {:nullable-text field-default/nullable-text})]
                  (into {} (for [[id name] [[pred-id :str-starts-with?] [outer-id :assoc]]
                                 :let [raw (get @loaded name)
                                       registered (registry/record-rich-types! id name raw)]]
                             [id {:impl (:impl raw) :signature (get-in registered [:by-id id])}])))]
    {:context ctx :trusted trusted :child child :wrapper wrapper
     :visible #{outer-id pred-id child wrapper}}))


(deftest browser-defaults-use-checked-public-field-presence
  (doseq [fallback ["Ada" nil]
          :let [{:keys [context trusted child wrapper visible]} (default-graph fallback)]
          [root value wrap] [[child identity identity] [wrapper #(hash-map :value %) #(hash-map "answer" %)]]]
    (let [{:keys [analysis implementations]} (jvm/analyze-stored context root trusted)
          options {:snapshot-id (:snapshot-id context) :context context :implementations implementations
                   :allow-fn? #(contains? visible %)}
          plan (browser/export-named analysis options)
          inputs [{} (value {:string nil}) (value {:string "Ada"}) (value {:string "Bea"})]
          expected (mapv wrap [(some? fallback) false true false])
          invoke (jvm/compile-named analysis options)
          results (vec (run-browser plan (conj inputs (value {:string false}))))]
      (is (= :checked (:status analysis)))
      (is (= expected (mapv #(invoke % nil) inputs)))
      (is (= (mapv wire/encode-value expected) (mapv :value (pop results))))
      (is (= "Value does not match the required graph input type" (:error (peek results))))
      (is (thrown? clojure.lang.ExceptionInfo (invoke (value {:string false}) nil)))
      (is (= :browser-input-validation-required (rejection analysis options)))
      (is (= :browser-visibility-denied
             (try (browser/export-named analysis (assoc options :allow-fn? (constantly false)))
                  nil
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest browser-keeps-nested-record-member-defaults-closed
  (let [source (-> definitions
                   (assoc-in [:root :input :coll :label] field-default/nullable-text)
                   (assoc-in [:root :optional] #{[:coll] [:coll :label]})
                   (update-in [:root :bindings] select-keys [[:key] [:default]])
                   (assoc-in [:root :bindings [:key] :value] :label))
        {:keys [options]} (checked-model source)
        field (peek (fixture/field-path :root [:coll :label]))
        record (fixture/id [:root :type [:coll]])
        ctx (-> (:context options)
                (assoc :snapshot-id (random-uuid))
                (assoc-in [:fns field-default/nullable-text-id] {:constraint field-default/nullable-text})
                (assoc-in [:fields field :type-fn-id] field-default/nullable-text-id)
                (update-in [:members record] (fn [rows]
                                               (mapv #(if (= field (:slot-id %)) (assoc % :input-default {:value "Ada"}) %) rows))))
        analyze #(analysis/analyze-effective-input % (fixture/id :root) {:check-expression check/check-input-binding})
        graph (analyze ctx)
        options (assoc options :context ctx :snapshot-id (:snapshot-id ctx))
        plain (update-in ctx [:members record] #(mapv (fn [row] (dissoc row :input-default)) %))
        invoke (jvm/compile-named graph options)
        siblings {:name "other" :unsafe 3}]
    (is (= :checked (:status graph)))
    (is (nil? ((jvm/compile-named (analyze plain) (assoc options :context plain)) {} nil)))
    (is (= "Ada" (invoke {:coll siblings} nil)))
    (is (nil? (invoke {:coll (assoc siblings :label nil)} nil)))
    (is (= "given" (invoke {:coll (assoc siblings :label "given")} nil)))
    (is (thrown? clojure.lang.ExceptionInfo (invoke {:coll (assoc siblings :label false)} nil)))
    (is (nil? (invoke {} nil)))
    (is (= :missing-required-input
           (try (invoke {:coll {}} nil) nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
    (is (= :browser-field-default-unsupported
           (try (browser/export-named graph options)
                nil
                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))))


(def ^:private loaded-hiccup (delay (:base-fn-defs (native-packages/load-native ["core" "web"]))))


(defn- stored-default-projection
  "A stored child of canonical hiccup projects an authored record into its
   optional attributes. Only the shipped primitive carries native code."
  [selected fallback]
  (let [web-source (native-packages/module-source "web" "html")
        web-def (fn [name] (assoc (some #(when (= name (:name %)) %) (:fns web-source)) :namespace (:namespace web-source)))
        base (web-def :hiccup)
        base-id (ids/fn-id (:namespace base) :hiccup)
        owner (ids/fn-id "test.input" :render-record)
        source (edn/read-string (slurp (io/resource "packages/nesteddefaultfixture/structured/fns.edn")))
        source (-> source (assoc :namespace "test.input") (assoc-in [:fns 0 :name] :render-record)
                   (assoc-in [:fns 0 :input :left :type :label :default] fallback))
        shape {:id :text :label field-default/nullable-text :hint field-default/nullable-text}
        parsed (primitive/prepare source owner {:left shape :right shape})
        union (shipped-declaration "refinements" :nullable-text)
        rows (group-by :kind (into (:declaration-records parsed) (parse/parse-module [union])))
        types [(shipped-declaration "refinements" :keyword-or-text) (web-def :hiccup-node)]
        [ctx declarations] (native-context base types)
        definition {:name :render-record :namespace "test.input" :parent :hiccup
                    :input (get-in source [:fns 0 :input])
                    :bind {:tag [:value "span"] :children [:value []] :attrs [:project [selected]]}}
        input-id (:input-type-id parsed)
        owner-row (assoc (parse/composed-declaration-record definition [base-id] nil) :input-type-fn-id input-id)
        index (fn [rs] (into {} (map (juxt :id identity)) rs))
        ctx (-> ctx
                (update :fns merge (index (:fn rows)))
                (assoc-in [:fns owner] owner-row)
                (update :fields merge (index (:slot rows)))
                (update :members merge (group-by :fn-id (:fn-slot rows))))
        binding-ctx {:fn-id owner :scope [owner []] :input-type-id input-id
                     :contract (:contract (inheritance/declared-view ctx owner))
                     :binding-id (fn [_ path] (ids/binding-id owner (peek path)))
                     :name->id {:hiccup base-id} :origin-ledger {} :declaration-records [owner-row]}
        authored (module/parse-module-v2 {:input-format 2 :namespace "test.input" :fns [definition]}
                                         {:context-for (constantly binding-ctx)})
        ctx (update ctx :bindings merge (index (get-in authored [:definitions 0 :bindings])))
        native (get @loaded-hiccup :hiccup)
        signature (binding [registry/*rich-types-override* (atom {})
                            types/*type-aliases-override* (atom {})]
                    (sync/register-type-aliases! types)
                    (let [registered (registry/record-rich-types! base-id :hiccup native)]
                      (get (native-abi/with-physical-abis (:by-id registered) declarations) base-id)))
        trusted {base-id {:signature signature :impl (:impl native)}}
        {:keys [analysis implementations]} (jvm/analyze-stored ctx owner trusted)]
    {:analysis analysis :context ctx :snapshot-id (:snapshot-id ctx) :implementations implementations :trusted trusted
     :allow-fn? #(contains? (:fns ctx) %) :owner owner :input (:input-type-id parsed)}))


(deftest browser-checks-defaults-at-their-stored-occurrences
  (doseq [[selected fallback] [[:left "Ada"] [:left nil] [:right "Ada"]]]
    (let [{:keys [analysis] :as options} (stored-default-projection selected fallback)
          invoke (jvm/compile-named analysis options)
          plan (browser/export-named analysis options)
          other (if (= selected :left) :right :left)
          attrs #(cond-> {:id "S" :label %} (= selected :left) (assoc :hint nil))
          defaulted [:span (attrs (if (= selected :right) "Bea" fallback))]
          inputs [{} {selected {:id "S"}} {selected {:id "S" :label nil}} {selected {:id "S" :label "given"}}
                  {other {:id "T"}} {selected {:id "S"} other {:id "T" :label "unrelated"}}
                  {selected {:id "S" :hint "supplied"}}]
          expected [[:span] defaulted [:span (attrs nil)] [:span (attrs "given")]
                    [:span] defaulted [:span (assoc (peek defaulted) :hint "supplied")]]
          invalid [{selected {}} {selected {:id "S" :label false}} {selected {:id "S" :hint false}}]
          results (run-browser plan (into inputs invalid))]
      (is (= :checked (:status analysis)))
      (is (= expected (mapv #(invoke % nil) inputs)))
      (is (= (mapv wire/encode-value expected) (mapv :value (take (count inputs) results))))
      (doseq [[bad result] (map vector invalid (drop (count inputs) results))]
        (is (:error result))
        (is (thrown? clojure.lang.ExceptionInfo (wire/encode-value (invoke bad nil))))))))


(deftest browser-rechecks-occurrence-ownership-and-disclosure
  (let [{:keys [analysis owner input context trusted implementations] :as options} (stored-default-projection :left "Ada")
        left (ids/slot-id owner :left)
        record (get-in context [:fields left :type-fn-id])
        leaf (ids/slot-id record :label)
        change-member (fn [opts type slot f]
                        (update-in opts [:context :members type]
                                   (fn [members] (mapv #(if (= slot (:slot-id %)) (f %) %) members))))
        refusal (fn [opts]
                  (try (browser/export-named analysis opts) nil
                       (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (is (not (contains? implementations input)))
    (is (= :invalid-field-default
           (try (jvm/analyze-stored context input trusted) nil
                (catch clojure.lang.ExceptionInfo ex (:code (ex-data ex))))))
    (doseq [id [owner input record field-default/nullable-text-id]]
      (is (= :browser-field-default-unsupported (refusal (assoc options :allow-fn? #(not= id %)))))
      (is (= :browser-field-default-unsupported (refusal (update-in options [:context :fns] dissoc id)))))
    (doseq [opts [(assoc-in options [:context :snapshot-id] (random-uuid))
                  (change-member options input left #(assoc-in % [:input-default :members 0 :value] "different"))
                  (change-member options input left #(assoc-in % [:input-default :members 0 :target-path] [(str left)]))
                  (change-member options input left #(assoc % :id (random-uuid)))
                  (change-member options record leaf #(assoc % :input-default {:value "shared"}))
                  (assoc-in options [:context :fns field-default/nullable-text-id :constraint] :any)
                  (assoc-in options [:context :fields leaf :required] true)]]
      (is (= :browser-field-default-unsupported (refusal opts))))))


(defn- with-read-checks
  [model path checks]
  (let [address (fixture/address :root [] :root path)
        diagnostics (mapv #(hash-map :code :runtime-type-obligation :expected-type % :address address) checks)]
    (update model :analysis #(obligations/separate (assoc % :diagnostics diagnostics)))))


(deftest independent-read-types-survive-analysis-edn-and-both-compilers
  (let [source {:root {:input {:coll :any :key :int :default :any} :return :any
                       :bindings {[:key] {:value 0} [:default] {:value nil}}}}
        model (checked-model source)
        {:keys [analysis options]} (with-read-checks model [:coll] [:jsonb [:list :any] :jsonb])
        receipt (:obligations analysis)
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        [accepted scalar dictionary] (run-browser plan [{:coll ["first"]} {:coll "scalar"} {:coll {:id 1}}])]
    (is (= receipt (:obligations (:analysis (with-read-checks model [:coll] [[:list :any] :jsonb])))))
    (is (= receipt (edn/read-string (pr-str receipt))))
    (is (= [[[:list :any] [:jsonb]]] (mapv (juxt :expected-type :additional-types) receipt)))
    (is (= "first" (invoke {:coll ["first"]} nil)))
    (doseq [value ["scalar" {:id 1} (lazy-seq (throw (AssertionError. "sequence was forced")))]]
      (is (thrown? clojure.lang.ExceptionInfo (invoke {:coll value} nil))))
    (is (= ["string" "first"] (:value accepted)))
    (is (and (:error scalar) (:error dictionary)))))


(deftest materialized-keyword-record-checks-presence-without-forcing-unread-fields
  (let [rich {:name :text :unused :int}
        source {:root {:input {:coll rich :key :keyword :default :any} :return :any
                       :optional #{[:coll :unused]}
                       :bindings {[:key] {:value :name} [:default] {:value nil}}}}
        {:keys [analysis options]} (with-read-checks (checked-model source) [:coll]
                                     [[:union :null [:map :keyword :any]] rich])
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        good {:coll {:name "Alice" :unused false}}
        missing {:coll {:name "Alice"}}
        bad {:coll {:name false :unused 1}}
        [accepted absent incorrect] (run-browser plan [good missing bad])]
    (is (= [[rich [[:union :null [:map :keyword :any]]]]]
           (mapv (juxt :expected-type :additional-types) (:obligations analysis))))
    (is (= "Alice" (invoke good nil)))
    (is (= ["string" "Alice"] (:value accepted)))
    (doseq [input [missing bad]]
      (is (thrown? clojure.lang.ExceptionInfo (invoke input nil))))
    (is (and (:error absent) (:error incorrect)))
    (let [read-extra (assoc-in source [:root :bindings [:key] :value] :query-params)
          plain (checked-model read-extra)
          {:keys [analysis options]} (with-read-checks plain [:coll] [rich [:map :keyword :any]])
          extra {:coll {:name "Alice" :unused 2 :query-params {:q false}}}
          invalid (assoc-in extra [:coll "non-keyword"] 1)
          [found bad-key] (run-browser (browser/export-named analysis options) [extra invalid])]
      (is (= {:q false} ((jvm/compile-named analysis options) extra nil)))
      (is (= (wire/encode-value {:q false}) (:value found)))
      (is (:error bad-key))
      (is (= :unknown-input-field (invocation-error (jvm/compile-named (:analysis plain) (:options plain)) extra)))
      (is (:error (first (run-browser (browser/export-named (:analysis plain) (:options plain)) [extra])))))))


(deftest materialized-request-record-retains-a-present-nullable-query
  (let [record-type {:query-string [:union :null :text]}
        source {:root {:input {:coll record-type :key :keyword :default :any} :return :any
                       :bindings {[:key] {:value :query-string} [:default] {:value "missing"}}}}
        {:keys [analysis options]} (with-read-checks (checked-model source) [:coll]
                                     [[:union :null [:map :keyword :any]] record-type])
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        inputs (mapv (fn [value] {:coll {:query-string value}}) [nil "" "q=1" 42])
        results (run-browser plan (conj inputs {:coll {}}))]
    (is (= [nil "" "q=1"] (mapv #(invoke % nil) (take 3 inputs))))
    (is (= [nil "" "q=1"] (mapv #(wire/decode-value (:value %)) (take 3 results))))
    (is (every? :error (drop 3 results)))
    (is (thrown? clojure.lang.ExceptionInfo (invoke (peek inputs) nil)))
    (is (thrown? clojure.lang.ExceptionInfo (invoke {:coll {}} nil)))))


(defn- installed-program
  [resource natives types label]
  (let [source (edn/read-string (slurp (io/resource resource)))
        [records names] (native-records natives types)
        owner (ids/fn-id (:namespace source) label)
        all (into records (stored-rows/parse-module records names source))
        context (stored-rows/collect all owner (constantly nil))]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              types/*type-aliases-override* (atom {})]
      (sync/register-type-aliases! (into (vec types) (map #(assoc % :namespace (:namespace source))) (:fns source)))
      (doseq [{:keys [name]} natives]
        (registry/record-rich-types! (names name) name (get @loaded name)))
      (let [roots (native-abi/with-physical-abis (:by-id @registry/*rich-types-override*) records)
            trusted (into {} (for [{:keys [name]} natives :let [id (names name)]]
                               [id {:signature (roots id) :impl (get-in @loaded [name :impl])}]))
            {:keys [analysis implementations]} (jvm/analyze-stored context owner trusted)]
        [analysis {:context context :snapshot-id (:snapshot-id context) :allow-fn? (constantly true)
                   :implementations implementations}]))))


(deftest native-whole-record-lookup-retains-open-keys-and-validates-fields-on-demand
  (let [[checked options] (installed-program "fixtures/structured-input/browser-lookup.edn"
                                             [(shipped-declaration "collections" :get)] [] :open-lookup)
        invoke (jvm/compile-named checked options)
        plan (browser/export-named checked options)
        data {:present "yes" :unused false "present" 17}
        cases [{:record data :by "present"} {:record data :by :present}
               {:record data :by :unused} {:record (dissoc data :present) :by "present"}]
        results (run-browser plan cases)
        ;; The browser graph-value codec has a narrower key domain than
        ;; native ECMAScript Map. Exercise the runtime's ordinary host entry.
        js (str "const g=require('./resources/packages/app/ui-preview/browser-runtime.js');"
                "const p=JSON.parse(require('fs').readFileSync(0,'utf8'));"
                "const m=new Map([[g.keyword('present'),'yes'],[g.keyword('unused'),false],[7,17]]);"
                "console.log(JSON.stringify(g.createRuntime(p).run('root',{record:m,by:7})));")
        host (sh/sh "node" "-e" js :in (json/generate-string plan))]
    (is (= [17 "yes"] (mapv #(invoke % nil) (take 2 cases))))
    (is (= [["int" 17] ["string" "yes"]] (mapv :value (take 2 results))))
    (is (= 17 (invoke {:record (assoc data 7 17) :by 7} nil)))
    (is (zero? (:exit host)) (:err host))
    (is (= 17 (json/parse-string (:out host))))
    (doseq [bad (drop 2 cases)] (is (thrown? clojure.lang.ExceptionInfo (invoke bad nil))))
    (is (every? :error (drop 2 results)))))


(deftest browser-and-jvm-validate-empty-map-elements
  (let [source (-> definitions
                   (assoc-in [:root :input :coll] [:list :empty-map])
                   (assoc-in [:root :input :key] :int)
                   (update-in [:root :bindings] dissoc [:coll :name] [:coll :unsafe])
                   (assoc-in [:root :bindings [:key] :value] 0))
        {:keys [analysis options]} (checked-model source)
        invoke (jvm/compile-named analysis options)
        plan (browser/export-named analysis options)
        [valid invalid nil-element empty-list]
        (run-browser plan [{:coll [{} {}]} {:coll [{:extra 1}]} {:coll [nil]} {:coll []}])]
    (is (= {} (invoke {:coll [{} {}]} nil)))
    (is (thrown? clojure.lang.ExceptionInfo (invoke {:coll [{:extra 1}]} nil)))
    (is (= (wire/encode-value {}) (:value valid)))
    (is (= "Value does not match the required graph input type" (:error invalid)))
    (is (= "Value does not match the required graph input type" (:error nil-element)))
    (is (= (wire/encode-value nil) (:value empty-list)))))


(defn- filter-entry-graph
  []
  (let [natives (for [[module names] [["hof" [:map :filter]] ["logic" [:coalesce :if :nil? :const]]]
                      name names]
                  (shipped-declaration module name))
        [checked options] (installed-program "fixtures/structured-input/browser-filter.edn" natives
                                             [(shipped-declaration "refinements" :keyword-map)] :example)]
    [(browser/export-named checked options) (jvm/compile-named checked options)]))


(deftest browser-checks-the-flat-filter-argument-at-predicate-entry
  (let [[plan invoke] (filter-entry-graph)
        wrap (fn [items] {:coll {:coll {:items items}}})
        row {:name "Ada"}
        invalid (wrap [{"bad" 0}])
        [accepted empty-input bad-keys wrong-container unknown]
        (run-browser plan [(wrap [row]) (wrap nil) invalid (wrap false) {:other true}])
        [predicate] (filter #(= "checked-entry-closure" (:kind %)) (tree-seq coll? seq plan))]
    (is (string? (:entryCell predicate)))
    (is (= (:entryCell predicate) (:fnId bad-keys)))
    (is (= "Value does not match the required graph input type" (:error bad-keys) (:error wrong-container)))
    (is (= "Unknown graph input field" (:error unknown)))
    (is (identical? row (first (invoke (wrap [row]) nil))))
    (is (= (wire/encode-result [row]) (:value accepted)))
    (is (= (wire/encode-result (invoke (wrap nil) nil)) (:value empty-input)))
    (doseq [input [invalid (wrap false)]]
      (is (= :execution-error/type-mismatch
             (try (invoke input nil) nil (catch clojure.lang.ExceptionInfo ex (:type (ex-data ex)))))))))


(deftest checked-map-elements-are-lists-on-the-wire
  (is (= {:listOf "text"} (#'browser/supplied-type! (mapped-sequence/->ElementCheck :text)))))


(deftest projected-computed-list-retains-its-element-check-on-the-wire
  (let [domain [:list [:map :keyword :any]]
        source {:root {:input {:coll [:union :null domain] :key :int :default :any :computed domain}
                       :return :any :bindings {[:computed] {:ref :name} [:key] {:value 0} [:default] {:value nil}}}
                :name {:input {:value :any} :return domain}}
        {:keys [options]} (checked-model source)
        owner (fixture/id :root)
        target (fixture/field-path :root [:coll])
        row {:id (ids/binding-id owner (first target)) :fn-id owner :scope-path [] :target-path target
             :expression-kind "projection" :projection-scope-path [] :projection-path (fixture/field-path :root [:computed])}
        ctx (assoc-in (:context options) [:bindings (:id row)] row)
        checked (analysis/analyze-effective-input ctx owner {:check-expression check/check-input-binding})
        opt (assoc options :context ctx)
        plan (browser/export-named checked opt)
        [valid invalid] (run-browser plan [{:computed {:value [{:ok false}]}} {:computed {:value [{"bad" false}]}}])]
    (is (= {:ok false} (wire/decode-value (:value valid))))
    (is (some? (:error invalid)))
    (is (some #{{:listOf {:mapOf ["keyword" "any"]}}} (tree-seq coll? seq plan)))))


(deftest browser-checks-bounded-refinements-before-invocation
  (doseq [[domain accepted rejected]
          [[[:refine :text [:matches "^ID(?:[a-z]{3}|[0-9]{2})(?![\\s\\S])"]]
            ["IDabc" "ID42"] ["IDab" "IDabc\n" "IDABC" "IDab3" "id42"]]
           [[:refine :int [:>= 3]] [3 42] [2 -1 "3"]]]]
    (let [source (-> definitions
                     (assoc-in [:root :input :coll :name] domain)
                     (update-in [:root :bindings] dissoc [:coll :name]))
          {:keys [analysis options]} (checked-model source)
          invoke (jvm/compile-named analysis options)
          inputs (mapv #(hash-map :coll {:name %}) (concat accepted rejected))
          results (run-browser (browser/export-named analysis options) inputs)]
      (doseq [[input result] (map vector inputs results)]
        (if (some #{(get-in input [:coll :name])} accepted)
          (is (= (:value result) (wire/encode-value (invoke input {}))))
          (do
            (is (thrown? clojure.lang.ExceptionInfo (invoke input {})))
            (is (= "Value does not match the required graph input type" (:error result))))))))
  (doseq [pattern ["(a+)+" "^X(?:[z-a]{1})(?![\\s\\S])" "^X(?:[a-z]{3}|.*)(?![\\s\\S])" "^X(?:[a-z]{999})(?![\\s\\S])"]]
    (is (thrown? clojure.lang.ExceptionInfo (#'browser/supplied-type! [:refine :text [:matches pattern]])))))


(deftest shared-browser-entries-retain-their-checked-root-identity
  (let [{:keys [analysis options]} (checked-model definitions)
        id (fixture/id :root)
        reads (atom [])
        prepare (fn [root] (swap! reads conj root) [analysis options])
        plan (browser/export-entries {:root id :view id} prepare)]
    (is (= [id] @reads))
    (is (= {:root (str id) :view (str id)} (:entries plan)))
    (is (= #{(str id)} (set (keys (:inputs plan)))))
    (is (= [{:value (wire/encode-value "Ada") :sequence false}] (run-browser plan [{}])))
    (is (thrown? clojure.lang.ExceptionInfo (browser/export-entries {:view (random-uuid)} prepare)))))


(deftest list-plans-use-declared-operand-order-and-reject-an-open-tail
  (let [scope [(random-uuid) []]
        paths {:a [(random-uuid)] :b [(random-uuid)] :tail [(random-uuid)]}
        source {:generated-list {:operands [:b :a] :append-only? true} :argument-paths paths}
        wire {:scope-ids {scope "entry"}
              :address-ids (into {} (map (fn [[k path]] [[scope path] (name k)])) paths)
              :expressions {[scope (:tail paths)] {:op :literal :value []}}}
        emit #(#'browser/scope-plan % {} [scope source])]
    (is (= ["b" "a"] (mapv :fn (get-in (emit wire) [:args 0 :expr :items]))))
    (is (thrown? clojure.lang.ExceptionInfo (emit (assoc wire :expressions {}))))
    (is (thrown? clojure.lang.ExceptionInfo (emit (assoc-in wire [:expressions [scope (:tail paths)] :value] [1]))))))


(deftest generated-sequences-require-their-verified-visible-owner
  (let [id (random-uuid)
        owner (random-uuid)
        policy {:allow-fn? #(= owner %) :allow-list? #(= [id owner] [%1 %2])}
        scope {:target-id id :base-fn-id id :root-entry {:effects #{}}
               :generated-list {:owner-id owner :append-only? true}}
        check #'browser/scope-primitive!]
    (is (= "field-value" (:id (check policy scope))))
    (doseq [[access subject] [[(dissoc policy :allow-list?) scope]
                              [(assoc policy :allow-fn? (constantly false)) scope]
                              [policy (dissoc scope :generated-list)]
                              [policy (assoc scope :target-id (random-uuid))]
                              [policy (assoc-in scope [:generated-list :owner-id] (random-uuid))]
                              [policy (assoc-in scope [:root-entry :effects] #{:db})]]]
      (is (thrown? clojure.lang.ExceptionInfo (check access subject))))))
