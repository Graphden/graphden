(ns graphden.crud.structured-template-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.structured-authoring :as authoring]
    [graphden.crud.structured-run :as run]
    [graphden.input.migration :as migration]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(deftest pure-json-results-are-bounded-and-unambiguous
  (let [signature {:execution #{:jvm-server} :effects #{} :return :jsonb}
        graph {:compiled-input? true :status :checked :public-input {:root {:type {:string :text}}}
               :scopes {[] {:signature signature :signature-source {:root-entry signature}}}}
        execute (fn [model result]
                  (let [plan (#'run/prepare-run {} {:analysis model :invoke (constantly result)})]
                    ((:invoke plan) {:string "input"} {})))]
    (doseq [result [nil false 1 "text" {:rows [false nil {"title" "ok"}]}]]
      (is (= result (execute graph result))))
    (doseq [invalid [{:name true "name" false} {:value (random-uuid)} [(Object.)] [Double/NaN]]]
      (is (thrown? clojure.lang.ExceptionInfo (execute graph invalid))))
    (doseq [unsafe [(assoc graph :status :unknown)
                    (assoc-in graph [:scopes [] :signature :effects] #{:db})
                    (assoc-in graph [:scopes [] :signature :args] {:key [:secret :text]})
                    (assoc-in graph [:scopes [:secret] :signature] (assoc signature :return [:secret :text]))]]
      (is (thrown? clojure.lang.ExceptionInfo (execute unsafe {})) (pr-str unsafe)))))


(deftest open-selectors-require-pure-matching-input-and-result-variables
  (let [template? (fn [args result effects]
                    (#'run/parameter-template?
                     {:args args :return result :effects effects}
                     {:fields (mapv (fn [[k t]] {:name k :type t}) args)}))]
    (is (template? '{:value a} 'a #{}))
    (is (template? '{:value [:union :null a] :default b} '[:union a b] #{}))
    (is (not (template? '{:value a} 'b #{})))
    (is (not (template? '{:value a} 'a #{:env})))
    (is (not (template? '{:value a :other :any} 'a #{})))
    (is (not (template? '{:value a} '[:union a :any] #{})))
    (is (not (template? '{:value a :other [:fn {} :text #{}]} 'a #{})))
    (is (not (#'run/parameter-template? {:args '{:value a} :return 'a :effects #{}}
                                        {:fields [{:name :value :type :any}]})))))


(deftest pure-generic-inputs-can-be-bound-before-run
  (let [check (fn [t result effects]
                (#'run/check-template!
                 {:args {:x t} :return result :effects effects :execution #{:jvm-server}}
                 {:type {:x t} :fields [{:name :x :type t}]}))]
    (doseq [t ['a :any [:list :any]]]
      (is (check t :text #{}))
      (is (thrown? clojure.lang.ExceptionInfo (check t :text #{:env})))
      (if (= t 'a)
        (is (thrown? clojure.lang.ExceptionInfo (check t :any #{})))
        (is (check t :any #{})))
      (is (thrown? clojure.lang.ExceptionInfo (#'run/check-input-contract! t))))
    (is (thrown? clojure.lang.ExceptionInfo (check 'a 'b #{})))))


(deftest extending-an-empty-child-checks-its-original-donor
  (let [[parent child input t] (repeatedly 4 random-uuid)
        field (ids/slot-id parent "value")
        member (ids/fn-slot-id parent field)
        projected (migration/derived-id :membership parent member)
        graph {:fns {parent {:id parent :return-type-fn-id t :input-type-fn-id input}
                     child {:id child :input-type-fn-id input :parent-ids [parent]}
                     input {:id input}}
               :members {parent [{:id member :slot-id field :position 0}]
                         input [{:id projected :slot-id field :position 0}]}
               :fields {field {:name "value" :type-fn-id t}}}
        seen (atom [])
        ctx {:base-fns (with-meta {} {::owned/primitive-input-types {parent input}})
             :execute-guard (fn [_ id] (swap! seen conj id))}
        allowed? #(#'authoring/extension-contract? ctx % child)]
    (with-redefs [owned/owned-fn-id? (set [parent input t])]
      (is (allowed? graph))
      (is (= [parent] @seen))
      (is (not (allowed? (assoc-in graph [:fns child :parent-ids] [child]))))
      (is (not (allowed? (assoc-in graph [:fns child :input-type-fn-id] t))))
      (let [declared (assoc-in graph [:fns child :return-type-fn-id] t)]
        (is (allowed? declared))
        (is (allowed? (assoc-in declared [:fns child :lambda-params] ["value"])))
        (is (not (allowed? (assoc-in declared [:fns child :base-fn-id] parent))))
        (is (not (allowed? (assoc-in declared [:fns child :constraint] [:>= 0]))))
        (with-redefs [run/authorable-package-root? (constantly false)]
          (is (not (#'authoring/extendable? ctx declared child nil)))))
      (let [configured (assoc graph :bindings {(random-uuid) {:fn-id child}})]
        (with-redefs [run/authorable-package-root? (fn [& _] (throw (AssertionError. "Unexpected template fallback")))]
          (is (not (#'authoring/extendable? ctx configured child {:runnable nil})))
          (is (not (#'authoring/extendable? ctx configured child nil)))))
      (is (not (allowed? (update-in graph [:members input] empty)))))))


(deftest editor-fields-do-not-broaden-run-or-substitute-a-different-type
  (doseq [t [[:secret :text] [:list :jsonb]]]
    (let [template (fn [declared]
                     (#'run/check-template!
                      {:args {:field declared} :return :int :effects #{:network} :execution #{:jvm-server}}
                      {:type {:field t} :fields [{:name :field :type t}]}))]
      (is (template t))
      (is (thrown? clojure.lang.ExceptionInfo (template :text)))
      (is (thrown? clojure.lang.ExceptionInfo (#'run/check-input-contract! t))))))


(deftest open-templates-project-only-declared-parameters
  (let [args '{:transform [:fn {:entry t} r] :values [:union :null [:list t]]}
        check (fn [result effects]
                (#'run/check-template!
                 {:args args :return result :effects effects :execution #{:jvm-server}}
                 {:type args :fields (mapv (fn [[k t]] {:name k :type t}) args)}))]
    (is (check '[:list r] #{}))
    (is (thrown? clojure.lang.ExceptionInfo (check '[:list undeclared] #{})))
    (is (thrown? clojure.lang.ExceptionInfo (check '[:list r] #{:network})))
    (is (thrown? clojure.lang.ExceptionInfo (check '[:secret r] #{})))
    (is (thrown? clojure.lang.ExceptionInfo (#'run/check-input-contract! '[:list r])))))


(deftest extending-a-vault-template-does-not-publish-its-marked-result
  (let [args {:credential [:secret :text]}
        scope {:signature {:args args :return [:secret :int] :effects #{:network} :execution #{:jvm-server}}
               :signature-source {:root-entry {:args args :return :int}}
               :configured-contract {:type args :fields [{:name :credential :type [:secret :text]}]}}
        check #'run/check-package-template!]
    (is (check scope))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in scope [:signature-source :root-entry :return] :text))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in scope [:signature-source :root-entry :args] {}))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in scope [:signature :return] [:secret :text]))))
    (is (thrown? clojure.lang.ExceptionInfo (#'run/check-input-contract! (get-in scope [:signature :return]))))))


(deftest unbound-callback-requires-a-verified-native-execution-target
  (let [args '{:f [:fn {:entry t} r :any :unknown] :xs [:list t]}
        scope {:signature {:args args :return '[:list r] :effects #{} :execution :unknown}
               :signature-source {:root-entry {:effects #{} :execution #{:jvm-server}}}
               :configured-contract {:type args :fields (mapv (fn [[k t]] {:name k :type t}) args)}}
        check #'run/check-package-template!]
    (is (check scope))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in scope [:signature-source :root-entry :execution] :unknown))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in scope [:signature :effects] #{:network}))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in scope [:signature :return] '[:list other]))))))


(deftest only-public-callback-obligations-allow-editing-without-compilation
  (let [address [[(random-uuid) []] [(random-uuid)]]
        t '[:fn {:item v} r :any :unknown]
        field {:kind :input-field :address address :type t}
        obligation {:id [address :value-type :field-read] :address address :kind :value-type
                    :trigger :field-read :expected-type t}
        graph {:public-input {:root {:fields [field]}} :obligations [obligation]}
        inspect #(#'run/open-callback-analysis % {:address address :code :supplied-callable-validation-required})]
    (is (::run/open-callback? (inspect graph)))
    (is (nil? (:compiled-input? (inspect graph))))
    (doseq [patch [{:address [[(random-uuid) []] []]} {:expected-type :any}
                   {:additional-types [:text]} {:kind :other} {:trigger :invoke}]]
      (is (not (::run/open-callback? (inspect (update-in graph [:obligations 0] merge patch))))))))


(deftest callback-map-inspection-requires-the-exact-public-domain
  (let [address [[(random-uuid) []] [(random-uuid)]]
        domain [:map :keyword [:fn {:item :text} :int #{} #{:browser-main}]]
        graph {:public-input {:root {:fields [{:kind :input-field :address address :type domain}]}}}
        failure {:address address :domain domain :code :callback-map-validation-required}
        inspect #(#'run/open-callback-analysis graph %)]
    (is (::run/open-callback? (inspect failure)))
    (is (nil? (inspect (assoc failure :address [[(random-uuid) []] []]))))
    (is (nil? (inspect (assoc-in failure [:domain 2 4] #{:jvm-server}))))))


(deftest internal-handles-require-the-original-native-contract
  (let [signature {:args {:port :int} :return [:fn {} :bool #{} #{:jvm-server}]
                   :effects #{} :execution #{:jvm-server}}
        scope {:signature signature :signature-source {:root-entry signature}
               :configured-contract {:fields [{:name :port :type :int}]}}
        check #'run/check-package-template!]
    (is (check scope))
    (doseq [[path value] [[[:signature :effects] :unknown]
                          [[:signature :execution] #{:browser}]
                          [[:signature-source :root-entry :effects] :unknown]
                          [[:signature-source :root-entry :args] {}]
                          [[:signature-source :root-entry :return] :text]
                          [[:configured-contract :fields] []]]]
      (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in scope path value))) (str path)))))


(deftest extending-a-function-can-declare-but-not-grant-effects
  (let [child {:name "example" :parent-ids [(random-uuid)]}
        accepted? #'authoring/child-declaration?]
    (doseq [expected [nil [] #{} ["network"] ["db" "process"]]]
      (is (accepted? (assoc child :expects-effects expected))))
    (doseq [expected ["network" [nil] ["made-up"] {:db true}]]
      (is (not (accepted? (assoc child :expects-effects expected)))))
    (is (not (accepted? (assoc child :effects #{:network}))))))


(deftest partially-specialized-results-keep-only-checked-open-variables
  (let [frozen {:bindings {(random-uuid) {:expression-kind "value" :value 1}}}
        analysis {:status :checked :compiled-input? true
                  :public-input {:root {:fields [{:name :fallback :type 't}]}}
                  :scopes {[] {:signature {:args {:fallback 't} :effects #{} :execution #{:jvm-server}
                                           :return '[:union :int t]}}}}
        accepts? #(run/authorable-partial? frozen (update-in analysis [:scopes [] :signature] merge %))]
    (is (accepts? {}))
    (doseq [change [{:effects #{:network}} {:execution #{:browser-main}} {:return '[:union :int u]}
                    {:return '[:union [:secret :text] t]} {:return :int}]]
      (is (not (accepts? change))))
    (is (not (run/authorable-partial? frozen (assoc analysis :compiled-input? false))))
    (is (not (run/authorable-partial? {:bindings {:edge {:expression-kind "ref"}}} analysis)))))


(deftest projected-callback-obligations-must-read-an-identical-public-type
  (let [scope [(random-uuid) []]
        source [scope [(random-uuid)]]
        target [scope [(random-uuid)]]
        t '[:fn {:item :text} :int #{} [:execution-var E]]
        graph {:root-scope scope
               :public-input {:root {:fields [{:kind :input-field :address source :type t}]}}
               :projections [{:from target :source source :actual-type t}]
               :obligations [{:id [target :value-type :field-read] :address target
                              :kind :value-type :trigger :field-read :expected-type t}]}
        failure {:address target :code :runtime-obligations-required}
        inspect #'run/open-callback-analysis]
    (is (::run/open-callback? (inspect graph failure)))
    (is (nil? (:compiled-input? (inspect graph failure))))
    (is (nil? (inspect (dissoc graph :projections) failure)))
    (is (nil? (inspect (assoc-in graph [:projections 0 :actual-type] :any) failure)))
    (is (nil? (inspect (assoc graph :root-scope [(random-uuid) []]) failure)))
    (is (nil? (inspect graph (assoc failure :address source))))
    (is (nil? (inspect graph (assoc failure :code :invalid-obligation))))
    (is (::run/open-callback? (inspect (dissoc graph :obligations)
                                       {:address source :code :supplied-callable-validation-required})))))


(deftest deferred-reference-read-needs-the-exact-value-edge
  (let [owner (random-uuid)
        target (random-uuid)
        id (random-uuid)
        address [[owner []] [(random-uuid)]]
        t [:list :any]
        entry {:binding-id id :expression {:kind :ref :fn-id target} :expected-type t
               :reference {:mode :value :actual-type t}}
        edge {:from address :to [owner [id]] :binding-id id :target-fn-id target :mode :value}
        graph {:fn-id owner :scopes {[] {:bindings {address entry}} [id] {:fn-id target}} :dependencies [edge]}
        allowed? #(#'run/referenced-read? % address t)]
    (is (allowed? graph))
    (doseq [changed [(assoc graph :dependencies [])
                     (assoc-in graph [:dependencies 0 :mode] :graph-callable)
                     (assoc-in graph [:scopes [id] :fn-id] (random-uuid))
                     (assoc-in graph [:scopes [] :bindings address :reference :actual-type] [:list :text])]]
      (is (not (allowed? changed))))))


(deftest closure-read-needs-an-exact-local-parameter-projection
  (let [scope [(random-uuid) [(random-uuid)]]
        source [scope [(random-uuid)]]
        target [scope [(random-uuid)]]
        graph {:projections [{:from target :source source :actual-type :text}]
               :closures {:callback {:callable-type [:fn {:item :text} :int #{} #{:browser-main}]
                                     :call-sites [{:target source :parameter :item :value-path []}]}}}
        accepted? #(#'run/parameter-read? % target :text)]
    (is (accepted? graph))
    (doseq [[path value] [[[:projections 0 :actual-type] :any]
                          [[:closures :callback :callable-type 1 :item] :int]
                          [[:closures :callback :call-sites 0 :target] target]
                          [[:closures :callback :call-sites 0 :value-path] [:nested]]]]
      (is (not (accepted? (assoc-in graph path value)))))))


(deftest opaque-execution-requires-compiled-jvm-evidence-for-every-scope
  (let [sig {:effects #{} :execution #{:jvm-server}}
        scope {:signature (assoc sig :execution :unknown) :signature-source {:root-entry sig}}
        graph {:compiled-input? true :scopes {[] scope [:nested] scope}}
        check #'run/check-data-execution!]
    (is (nil? (check graph)))
    (doseq [[path value] [[[:compiled-input?] false]
                          [[:scopes [:nested] :signature-source :root-entry] nil]
                          [[:scopes [:nested] :signature-source :root-entry :execution] #{:browser-main}]
                          [[:scopes [:nested] :signature :execution] #{:browser-main}]
                          [[:scopes [] :signature :effects] :unknown]]]
      (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in graph path value)))))))
