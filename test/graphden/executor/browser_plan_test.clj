(ns ^:serial graphden.executor.browser-plan-test
  "Export real fn-def records without a database or a second source language."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.java.shell :as sh]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.editor.template-compiler :as compiler]
    [graphden.executor.browser-plan :as browser]
    [graphden.executor.capabilities :as capabilities]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as rt]
    [graphden.packages.rebase :as rebase]
    [graphden.packages.records :as records]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as record-types]
    [graphden.storage.postgres.codec :as codec]
    [graphden.test-infra.account-menu-cases :as account-menu]
    [graphden.test-infra.browser-map-cases :as browser-map]
    [graphden.test-infra.browser-picker-cases :as browser-picker]
    [graphden.test-infra.browser-recents-cases :as recents]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.check :as check]
    [graphden.types.check.execution :as execution]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
      (run))))


(def ^:private primitive-defs
  [{:name :const :namespace "core.logic" :args {:value {:type :any}} :return-type :any}
   {:name :if :namespace "core.logic"
    :args {:test {:type :any} :then {:type :any} :else {:type :any :required false}} :return-type :any}
   {:name :list :namespace "core.collections" :args {:items {:type [:list :any]}} :return-type [:list :any]}])


(defn- graph-of
  ([definitions] (graph-of primitive-defs definitions))
  ([primitives definitions]
   (let [defs (into (vec primitives) (map #(assoc % :namespace "preview")) definitions)
         names (into {} (mapcat (fn [d]
                                  (let [id (ids/fn-id (:namespace d) (:name d))]
                                    [[(:name d) id]
                                     [(keyword (:namespace d) (name (:name d))) id]]))) defs)
         by-name (into {} (mapcat (fn [d]
                                    [[(:name d) d]
                                     [(keyword (:namespace d) (name (:name d))) d]])) defs)
         rows (concat (ids/boot-primitive-records)
                      (mapcat record-types/inline-fn-type-rows-from-fn-def defs)
                      (mapcat #(records/parse-fn-def % names by-name) defs))
         tables {:fn :fns :slot :slots :fn-slot :fn-slots
                 :binding :bindings :binding-list-item :list-items}]
     {:ids names
      :graph (reduce (fn [g row]
                       (if-let [table (get tables (:kind row))]
                         (update g table conj (dissoc row :kind))
                         g))
                     {:fns [] :slots [] :fn-slots [] :bindings [] :list-items []}
                     rows)})))


(defn- module-entry-definitions
  "The differential fixture exercises its listed entries, not every independent
   bootstrap entry in a package. Follow real reference positions and relocate
   the complete local closure, including qualified type aliases, together."
  [module entries]
  (let [{:keys [fns] module-ns :namespace}
        (edn/read-string (slurp (str "resources/packages/app/" module "/fns.edn")))
        by-name (into {} (map (juxt :name identity)) fns)
        local-name (fn [reference]
                     (when (and (keyword? reference)
                                (or (nil? (namespace reference)) (= module-ns (namespace reference))))
                       (let [local (keyword (name reference))]
                         (when (contains? by-name local) local))))
        reachable (loop [pending (set entries) seen #{}]
                    (if-let [entry (first pending)]
                      (let [definition (get by-name entry)
                            _ (when-not definition (throw (ex-info "Missing differential entry" {:entry entry})))
                            references (volatile! #{})]
                        (rebase/rewrite-references definition
                                                   (fn [reference]
                                                     (when-let [local (local-name reference)]
                                                       (vswap! references conj local))
                                                     reference))
                        (let [seen (conj seen entry)]
                          (recur (into (disj pending entry) (remove seen @references)) seen)))
                      seen))]
    (rebase/rebase-bundle (mapv #(assoc % :namespace module-ns)
                                (filter #(contains? reachable (:name %)) fns))
                          (constantly "preview"))))


(defn- export-fixture
  [{:keys [graph ids]} n]
  ;; Every definition in these small fixtures is supplied by this test.
  ;; Production must use the branch's fail-closed visibility classification.
  (browser/export-plan graph {} {:view (get ids n)} {:allow-fn? (constantly true)}))


(defn- function-entry
  [plan id]
  (first (filter #(= (str id) (:id %)) (:functions plan))))


(defn- failure
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest codec-distinguishes-keywords-strings-and-user-carriers-test
  (let [value {:phase "open" "phase" nil :ui/active false
               :vector ["keyword" nil "phase"]
               :carrier {"_kw" "not-a-keyword"}
               :tags [:button :ui/item "button" 0 -3]}
        wire (browser/encode-value value)
        transported (json/parse-string-strict (json/generate-string wire))]
    (is (= value (browser/decode-value transported)))
    (is (= ["keyword" "ui" "phase"] (browser/encode-value :ui/phase)))
    (is (= ["string" ":phase"] (browser/encode-value ":phase")))))


(deftest codec-rejects-lossy-and-malformed-values-test
  (doseq [value [1.5 1/3 9007199254740992N #{1} '(1 2) {1 "number-key"}]]
    (is (= :browser-plan/unsupported (:type (failure #(browser/encode-value value))))))
  (doseq [wire [["nil" 1] ["bool" "false"] ["int" 1.0] ["keyword" nil ""]
                ["map" [[["string" "x"] ["nil"]] [["string" "x"] ["bool" false]]]]
                ["vector" {}] ["unknown" nil]]]
    (is (= :browser-plan/unsupported (:type (failure #(browser/decode-value wire)))))))


(deftest result-sequences-materialize-with-a-bound-test
  (is (= ["vector" [["int" 0] ["int" 1] ["int" 2]]]
         (browser/encode-result (range 3))))
  (is (= :value-limit (:reason (failure #(browser/encode-result (range)))))))


(deftest exported-literal-preserves-the-postgres-value-test
  (let [{:keys [graph] :as fixture}
        (graph-of [{:name :state :parent :const
                    :args {:value {:value {:phase "closed" :selected nil :active false}}}}])
        roundtrip (fn [v]
                    (:value (codec/decode-row {:value (codec/encode-value v {:type :jsonb})}
                                              {:value {:type :jsonb}})))
        stored (update graph :bindings
                       #(mapv (fn [b] (update b :value roundtrip)) %))
        plan (export-fixture (assoc fixture :graph stored) :state)
        expr (get-in (last (:functions plan)) [:args 0 :expr])]
    (is (= "literal" (:kind expr)))
    (is (= {:phase "closed" :selected nil :active false}
           (browser/decode-value (:value expr))))
    (is (= [{:id (str (ids/fn-id "core.logic" :const)) :op "const"}]
           (:primitives plan)))))


(deftest literal-nil-is-not-a-free-argument-test
  (let [fixture (graph-of [{:name :nil-value :parent :const :args {:value {:value nil}}}
                           {:name :free-value :parent :const :args {:value {:as :state}}}
                           {:name :renamed-nil :parent :free-value :args {:state {:value nil}}}])
        nil-plan (export-fixture fixture :nil-value)
        free-plan (export-fixture fixture :free-value)
        renamed-nil-plan (export-fixture fixture :renamed-nil)]
    (is (= {:kind "literal" :value ["nil"]}
           (get-in (last (:functions nil-plan)) [:args 0 :expr])))
    (is (= "read" (get-in (last (:functions free-plan)) [:args 0 :expr :kind])))
    (is (= ["state"] (get-in free-plan [:inputs (str (get-in fixture [:ids :free-value])) :accepted])))
    ;; A rename retains its source's requirement until an actual binding closes
    ;; it. Explicit nil is a supplied literal, both directly and through a rename.
    (is (= ["state"] (get-in free-plan [:inputs (str (get-in fixture [:ids :free-value])) :required])))
    (doseq [[plan name] [[nil-plan :nil-value] [renamed-nil-plan :renamed-nil]]]
      (is (= {:accepted [] :required []}
             (select-keys (get-in plan [:inputs (str (get-in fixture [:ids name]))])
                          [:accepted :required]))))))


(deftest renamed-reader-and-public-argument-targets-use-slot-identities-test
  (let [{:keys [ids] :as fixture}
        (graph-of [{:name :reader :parent :const :args {:value {:as :state}}}
                   {:name :renamed :parent :reader :args {:state {:as :model}}}])
        plan (export-fixture fixture :renamed)
        f (function-entry plan (:renamed ids))
        reader (get-in f [:args 0 :expr])
        inputs (get-in plan [:inputs (str (:renamed ids))])]
    (is (= "model" (:name reader)))
    (is (not= (str (ids/slot-id (:const ids) :value)) (:slot reader)))
    (is (some #(and (= "model" (:name %)) (seq (:slots %))) (:destinations inputs)))
    (is (some #{"model"} (:accepted inputs)))))


(deftest inherited-sequence-positions-and-ref-items-survive-export-test
  (let [{:keys [ids] :as fixture}
        (graph-of [{:name :leaf :parent :const :args {:value 7}}
                   {:name :parent :parent :list :args {:items [2 0 1]}}
                   {:name :child :parent :parent :args {:items [3 :leaf]}}])
        plan (export-fixture fixture :child)
        expressions (get-in (function-entry plan (:child ids)) [:args 0 :expr :items])]
    (is (= [2 0 1 3] (mapv (comp browser/decode-value :value) (take 4 expressions))))
    (is (= {:kind "call" :fn (str (:leaf ids)) :renames []}
           (dissoc (last expressions) :item)))
    (is (= 1 (count (filter #(= (str (:leaf ids)) (:id %)) (:functions plan)))))))


(deftest positional-read-belongs-to-the-binding-owner-test
  (let [{:keys [ids] :as fixture}
        (graph-of [{:name :parent :parent :list :args {:items [{:as :state} 9]}}
                   {:name :child :parent :parent}])
        plan (export-fixture fixture :child)
        expr (get-in (function-entry plan (:child ids)) [:args 0 :expr :items 0])]
    (is (= "read" (:kind expr)))
    (is (= "state" (:name expr)))
    (is (= (str (ids/slot-id (:parent ids) :state)) (:slot expr)))))


(deftest deep-binding-is-exported-as-an-environment-entry-test
  (let [{:keys [graph ids] :as fixture}
        (graph-of [{:name :reader :parent :const :args {:value {:as :state}}}
                   {:name :outer :parent :const :args {:value :reader
                                                       :state {:value {:phase "open"}}}}])
        plan (export-fixture fixture :outer)
        f (function-entry plan (:outer ids))
        entry (first (filter #(= "state" (:name %)) (:env f)))
        impl (fn [args _ctx] (rt/resolve-arg args :value))
        lookup (assoc (lookups/build-lookups graph) :base-fns {:const impl})
        reader (eager/compile-fn (:reader ids) lookup)
        outer (eager/compile-fn (:outer ids) lookup {(:reader ids) reader})]
    (is (= {:phase "open"} (outer {} {})))
    (is (= {:phase "open"} (browser/decode-value (get-in entry [:expr :value]))))
    (is (= "call" (get-in f [:args 0 :expr :kind])))
    (is (= [] (get-in plan [:inputs (str (:outer ids)) :required])))))


(deftest cyclic-reference-is-rejected-with-a-path-test
  (let [{:keys [graph ids] :as fixture}
        (graph-of [{:name :left :parent :const :args {:value :right}}
                   {:name :right :parent :const :args {:value :left}}])
        data (failure #(export-fixture (assoc fixture :graph graph) :left))]
    (is (= :cycle (:reason data)))
    (is (= [(:left ids) (:right ids) (:left ids)] (:path data)))))


(deftest unsupported-reachable-function-fails-even-in-an-unselected-branch-test
  (let [{:keys [graph ids]} (graph-of [{:name :unsupported :args {} :return-type :any}
                                       {:name :choice :parent :if
                                        :args {:test true :then 1 :else :unsupported}}])
        data (failure #(browser/export-plan graph {} {:view (:choice ids)}
                                            {:allow-fn? (constantly true)}))]
    (is (= :unsupported-primitive (:reason data)))
    (is (= (:unsupported ids) (:fn-id data)))
    (is (= [(:choice ids) (:unsupported ids)] (:path data)))
    (is (not (contains? data :graph)))))


(deftest visibility-policy-is-required-and-applies-to-ancestors-test
  (let [{:keys [graph ids] :as fixture} (graph-of [{:name :state :parent :const :args {:value 1}}])]
    (is (= :missing-visibility-policy
           (:reason (failure #(browser/export-plan graph {} {:view (:state ids)})))))
    (is (= :visibility-denied
           (:reason (failure #(browser/export-plan graph {} {:view (:state ids)}
                                                   {:allow-fn? (fn [fid] (not= fid (:const ids)))})))))
    (testing "concealed composition is rejected even with an allowing policy"
      (let [hidden (update graph :fns
                           #(mapv (fn [f] (cond-> f (= (:id f) (:const ids)) (assoc :concealed? true))) %))]
        (is (= :concealed-function
               (:reason (failure #(export-fixture (assoc fixture :graph hidden) :state)))))))))


(deftest registry-policy-rejects-secret-and-unknown-types-test
  (let [{:keys [graph ids]} (graph-of [{:name :state :parent :const :args {:value "do-not-export"}}])
        policy #(= :plain (registry/trace-capture-class % nil))
        export #(browser/export-plan graph {} {:view (:state ids)} {:allow-fn? policy})]
    (registry/record-rich-types-raw! (:const ids) :const {:return :any :args {:value :any}})
    (is (= :visibility-denied (:reason (failure export))))
    (registry/record-rich-types-raw! (:state ids) :state {:return [:secret :text] :args {}})
    (let [data (failure export)]
      (is (= :visibility-denied (:reason data)))
      (is (not (str/includes? (pr-str data) "do-not-export"))))
    (registry/record-rich-types-raw! (:state ids) :state {:return :text :args {}})
    (is (= (str (:state ids)) (get-in (export) [:entries "view"])))))


(deftest jvm-oracle-shares-the-exported-public-rename-boundary-test
  (let [{:keys [graph ids] :as fixture}
        (graph-of [{:name :reader :parent :const :args {:value {:as :state}}}
                   {:name :renamed :parent :reader :args {:state {:as :model}}}])
        impl (fn [args _ctx] (rt/resolve-arg args :value))
        lookup (assoc (lookups/build-lookups graph) :base-fns {:const impl})
        f (eager/compile-fn (:renamed ids) lookup)
        plan (export-fixture fixture :renamed)
        input (get-in plan [:inputs (str (:renamed ids))])
        translated (runtime/translate-named-args (:renamed ids) {:model {:phase "open"}} lookup)]
    (is (= {:phase "open"} (f translated {})))
    (let [destinations (first (filter #(= "model" (:name %)) (:destinations input)))]
      (is (= #{:model} (set (filter keyword? (keys translated)))))
      (is (= (set (:slots destinations))
             (set (map str (filter uuid? (keys translated)))))))))


(def ^:private differential-definitions
  [{:name :leaf :parent :const :args {:value 7}}
   {:name :seq-parent :parent :list :args {:items [2 0 1]}}
   {:name :seq-child :parent :seq-parent :args {:items [3 :leaf]}}
   {:name :positional :parent :list :args {:items [{:as :state} 9]}}
   {:name :positional-child :parent :positional}
   {:name :positional-rename :parent :positional-child :args {:state {:as :model}}}
   {:name :read-x :parent :const :args {:value {:as :x}}}
   {:name :scalar-rename :parent :read-x :args {:x {:as :model}}}
   {:name :read-y :parent :const :args {:value {:as :y}}}
   {:name :pair :parent :list :args {:items [:read-x :read-y]}}
   {:name :forward :parent :pair :args {:x :read-y :y 12}}
   {:name :self-mask :parent :pair :args {:x :read-x :y 12}}
   {:name :boom :parent :mod :args {:dividend 1 :divisor 0}}
   {:name :choice :parent :if :args {:test {:as :condition} :then "then" :else :boom}}
   {:name :nil-test :parent :nil? :args {:value {:as :value}}}
   {:name :coalesce-value :parent :coalesce :args {:value {:as :value} :default 0}}
   {:name :coalesce-default-error :parent :coalesce :args {:value {:as :value} :default :boom}}
   {:name :lookup :parent :get
    :args {:coll {:as :state} :key {:as :key} :default "fallback"}}
   {:name :update :parent :assoc
    :args {:map {:as :state} :key {:value :selected} :value {:as :selection}}}
   {:name :equal-seq :parent :equal?
    :args {:a :seq-parent :b {:value [2 0 1]}}}
   {:name :lazy-list :parent :list :args {:items [1 :boom]}}
   {:name :get-seq :parent :get :args {:coll :lazy-list :key 0 :default "fallback"}}
   {:name :count-seq :parent :count :args {:coll :lazy-list}}
   {:name :sum :parent :add :args {:nums [-3 4 5]}}
   {:name :negative-mod :parent :mod :args {:dividend 8 :divisor -3}}
   {:name :zip :parent :zipmap :args {:keys {:value [:phase "phase"]} :vals [nil false]}}])


(def ^:private differential-cases
  [{:entry :seq-child :inputs {} :expected [2 0 1 3 7]}
   {:entry :positional-child :inputs {:state false} :expected [false 9]}
   {:entry :positional-child :inputs {:state nil} :expected [nil 9]}
   ;; The existing named-argument boundary rejects this positional rename;
   ;; exporting a broader surface here would invent different semantics.
   {:entry :positional-rename :inputs {:model "open"} :error true}
   {:entry :scalar-rename :inputs {:model "open"} :expected "open"}
   {:entry :forward :inputs {} :expected [12 12]}
   {:entry :self-mask :inputs {} :expected [nil 12]}
   {:entry :choice :inputs {:condition 0} :expected "then"}
   {:entry :choice :inputs {:condition ""} :expected "then"}
   {:entry :choice :inputs {:condition false} :error true}
   {:entry :choice :inputs {:condition nil} :error true}
   {:entry :nil-test :inputs {:value nil} :expected true}
   {:entry :nil-test :inputs {:value false} :expected false}
   {:entry :nil-test :inputs {:value 0} :expected false}
   {:entry :coalesce-value :inputs {:value nil} :expected 0}
   {:entry :coalesce-value :inputs {:value false} :expected 0}
   {:entry :coalesce-value :inputs {:value ""} :expected ""}
   {:entry :coalesce-default-error :inputs {:value 0} :expected 0}
   {:entry :coalesce-default-error :inputs {:value nil} :error true}
   {:entry :lookup :inputs {:state {:phase nil} :key :phase} :expected nil}
   {:entry :lookup :inputs {:state {:phase false} :key :phase} :expected false}
   {:entry :lookup :inputs {:state {} :key :phase} :expected "fallback"}
   {:entry :lookup :inputs {:state {:phase "keyword" "phase" "string"} :key :phase} :expected "keyword"}
   {:entry :lookup :inputs {:state {:phase "keyword" "phase" "string"} :key "phase"} :expected "string"}
   {:entry :update :inputs {:state {:selected 1 "selected" 2} :selection nil}
    :expected {:selected nil "selected" 2}}
   {:entry :equal-seq :inputs {} :expected true}
   {:entry :get-seq :inputs {} :expected "fallback"}
   {:entry :count-seq :inputs {} :error true}
   {:entry :sum :inputs {} :expected 6}
   {:entry :negative-mod :inputs {} :expected -1}
   {:entry :zip :inputs {} :expected {:phase nil "phase" false}}])


(defn- jvm-results
  [graph base-fns ids cases]
  (let [lookup (assoc (lookups/build-lookups graph) :base-fns base-fns)
        compiled (eager/compile-subset lookup {} (map :id (:fns graph)))]
    (mapv (fn [{:keys [entry inputs]}]
            (try
              ;; Same shared accepted surface that execute-with-named-args
              ;; validates before invoking translate-named-args + compiled fn.
              (when (some #(not (contains? (:accepted (surface/surface-names (get ids entry) lookup)) %))
                          (keys inputs))
                (throw (ex-info "Unknown argument" {})))
              {:value (browser/encode-result
                        ((get compiled (get ids entry))
                         (runtime/translate-named-args (get ids entry) inputs lookup) {}))}
              (catch Exception e {:error true :message (ex-message e)})))
          cases)))


(defn- browser-results
  [plan cases]
  (let [request {:plan plan
                 :cases (mapv (fn [{:keys [entry inputs operation-limit measure-operations render-tree]}]
                                (cond-> {:entry (name entry)
                                         :inputs (into {} (map (fn [[k v]] [(name k) (browser/encode-value v)])) inputs)}
                                  operation-limit (assoc :operationLimit operation-limit)
                                  measure-operations (assoc :measureOperations true)
                                  render-tree (assoc :renderTree true))) cases)}
        {:keys [exit out err]} (sh/sh "node" "tools/runtime-test/browser-plan-runner.js"
                                      :in (json/generate-string request))]
    (is (zero? exit) err)
    (when (zero? exit) (json/parse-string-strict out true))))


(defn- assert-differential!
  [graph impls ids cases]
  (let [entries (select-keys ids (map :entry cases))
        plan (browser/export-plan graph impls entries {:allow-fn? (constantly true)})
        browser (browser-results plan cases)
        jvm (jvm-results graph impls ids cases)]
    (when browser
      (is (= (count cases) (count browser)))
      (doseq [[test-case jvm-result browser-result] (map vector cases jvm browser)]
        (testing (binding [*print-length* 4 *print-level* 4]
                   (str (:entry test-case) " " (pr-str (:inputs test-case))))
          (if (:error test-case)
            (do (is (:error jvm-result)) (is (string? (:error browser-result))))
            (do
              (is (nil? (:error jvm-result)) (:message jvm-result))
              (is (nil? (:error browser-result)) (:error browser-result))
              (when (contains? test-case :sequence)
                (is (= (:sequence test-case) (:sequence browser-result))))
              (when (and (:value jvm-result) (:value browser-result))
                (is (= (:expected test-case)
                       (browser/decode-value (:value jvm-result))
                       (browser/decode-value (:value browser-result))))))))))))


(defn- map-fixture
  ([] (map-fixture browser-map/definitions))
  ([definitions]
   (let [loaded (native-packages/load-native ["web"])
         base-defs (select-keys (:base-fn-defs loaded)
                                [:const :if :list :mod :get :equal? :nil? :coalesce :count :map :filter :take :concat
                                 :vals :group-by :partition-by :sort-by :str :str-join :str-starts-with? :str-lower :str-trim
                                 :blank? :non-blank? :call :try :is-a?
                                 :str-contains? :str-clip :hiccup :zipmap :assoc :add :lte])
         type-defs (remove #(or (:parent %) (:parents %)) (:fn-defs loaded))
         primitives (into (vec type-defs) (map (fn [[n d]] (assoc d :name n))) base-defs)]
     (assoc (graph-of primitives definitions)
            :impls (into {} (map (fn [[n d]] [n (:impl d)])) base-defs)))))


(deftest browser-map-matches-jvm-for-ordinary-views-and-captures
  (let [{:keys [graph impls ids]} (map-fixture)]
    (assert-differential! graph impls ids browser-map/cases)))


(deftest static-callable-root-matches-jvm-with-captures-and-renames
  (let [{:keys [graph impls ids]}
        (map-fixture
          [{:name :root-body :parent :list :lambda-params [:input]
            :args {:items [{:as :input} {:as :caption}]}}
           {:name :root :parent :call
            :args {:func {:ref :root-body}
                   :arg {:as :request}
                   :caption {:value "captured"}}}
           {:name :renamed :parent :root :args {:request {:as :payload}}}
           {:name :closed-body :parent :const :lambda-params []
            :args {:value {:as :caption}}}
           {:name :closed :parent :call
            :args {:func {:ref :closed-body} :arg {:value nil}
                   :caption {:value "closed"}}}])]
    (assert-differential!
      graph impls ids
      [{:entry :root :inputs {:request {:name "editor"}}
        :expected [{:name "editor"} "captured"]}
       {:entry :renamed :inputs {:payload false} :expected [false "captured"]}
       {:entry :closed :inputs {} :expected "closed"}])
    (let [plan (browser/export-plan graph impls {:root (get ids :root)}
                                    {:allow-fn? (constantly true)})]
      (is (= :visibility-denied
             (:reason (failure #(browser/export-plan
                                  graph impls {:root (get ids :root)}
                                  {:allow-fn? (fn [id] (not= id (get ids :root-body)))})))))
      (is (= "closure" (get-in (function-entry plan (get ids :root)) [:args 0 :expr :kind]))))))


(deftest typed-facade-env-shadows-populated-reader-slot-in-browser
  (let [{:keys [graph impls ids]}
        (map-fixture
          [{:name :reader :parent :const :args {:value {:as :x}}}
           {:name :facade :parent :list
            :args {:x {:type :any} :items [:reader]}}
           {:name :override :parent :facade :args {:x "B"}}
           {:name :forwarding-facade :parent :facade :args {:x {:type :any}}}
           {:name :nested-override :parent :forwarding-facade :args {:x "C"}}
           {:name :root :parent :list :args {:items [:reader :override :nested-override]}}])]
    (assert-differential! graph impls ids
                          [{:entry :root :inputs {:x "A"}
                            :expected ["A" ["B"] ["C"]]}])))


(deftest sibling-assoc-values-retain-independent-references
  (let [{:keys [graph impls ids]}
        (map-fixture
          [{:name :assoc-empty :parent :assoc :args {:map {}}}
           {:name :secret-name :parent :const :args {:value "secret-leaf"}}
           {:name :where :parent :assoc-empty
            :args {:key {:value :name} :value :secret-name}}
           {:name :status-map :parent :assoc-empty
            :args {:key {:value :status} :value 200}}
           {:name :status-reader :parent :assoc
            :args {:value {:as :status :type :int}}}
           {:name :outer-status :parent :status-reader
            :args {:map :where :key {:value :status} :status 200}}
           {:name :response :parent :assoc
            :args {:map :status-map :key {:value :body} :value :where}}])]
    (assert-differential! graph impls ids
                          [{:entry :where :inputs {}
                            :expected {:name "secret-leaf"}}
                           {:entry :outer-status :inputs {}
                            :expected {:name "secret-leaf" :status 200}}
                           {:entry :response :inputs {}
                            :expected {:status 200 :body {:name "secret-leaf"}}}])))


(deftest local-environment-shadows-captured-slot-translations
  (let [{:keys [graph impls ids]}
        (map-fixture
          [{:name :left :parent :get :args {:coll {:as :inputs} :key {:value :left} :default nil}}
           {:name :right :parent :get :args {:coll {:as :inputs} :key {:value :right} :default nil}}
           {:name :envelope-inputs :parent :get :args {:coll {:as :input} :key {:value :inputs} :default nil}}
           {:name :previous-inputs :parent :get :args {:coll {:as :inputs} :key {:value :nested} :default nil}}
           {:name :callback :parent :list :lambda-params [:input]
            :args {:items [:left :right {:as :caption}] :inputs :envelope-inputs}}
           {:name :inherited-callback :parent :callback :lambda-params [:input]}
           {:name :scope-callback :parent :list :lambda-params []
            :args {:items [:left :right :previous-inputs {:as :caption}]
                   :inputs :previous-inputs}}
           {:name :source-shadow :parent :list
            :args {:items [:left :right] :inputs {:value {:left 1 :right 2}}}}
           {:name :input-constructor :parent :const :args {:value {:as :inputs}}}
           {:name :source-handler :parent :input-constructor :lambda-params []
            :args {:inputs :previous-inputs}}
           {:name :shadow-handler :parent :input-constructor :lambda-params []
            :args {:inputs :source-shadow}}
           {:name :wrapper :parent :call :lambda-params [:input]
            :args {:func {:ref :callback} :arg {:as :input}}}
           {:name :root :parent :call :args {:func {:ref :callback} :arg {:as :inputs} :caption {:value nil}}}
           {:name :false-root :parent :root :args {:caption {:value false}}}
           {:name :inherited-root :parent :call :args {:func {:ref :inherited-callback} :arg {:as :inputs} :caption false}}
           {:name :scope-root :parent :call :args {:func {:ref :scope-callback} :arg {:as :inputs} :caption false}}
           {:name :source-root :parent :call :args {:func {:ref :source-handler} :arg {:as :inputs}}}
           {:name :shadow-root :parent :call :args {:func {:ref :shadow-handler} :arg {:as :inputs}}}
           {:name :nested :parent :call :args {:func {:ref :wrapper} :arg {:as :inputs} :caption false}}
           {:name :repeated :parent :map :args {:func {:ref :callback} :coll {:as :inputs} :caption {:value nil}}}])
        input {:inputs {:left "pins" :right "trail"}}]
    (assert-differential!
      graph impls ids
      [{:entry :root :inputs {:inputs input} :expected ["pins" "trail" nil]}
       {:entry :false-root :inputs {:inputs input} :expected ["pins" "trail" false]}
       {:entry :inherited-root :inputs {:inputs input} :expected ["pins" "trail" false]}
       {:entry :scope-root :inputs {:inputs {:nested {:left "old-left" :right "old-right"
                                                      :nested "inner"}}}
        :expected ["old-left" "old-right" "inner" false]}
       {:entry :source-root :inputs {:inputs {:nested {:nested "inner"}}}
        :expected {:nested "inner"}}
       {:entry :shadow-root :inputs {:inputs {:left 10 :right 20}}
        :expected [1 2]}
       {:entry :nested :inputs {:inputs input} :expected ["pins" "trail" false]}
       {:entry :repeated :inputs {:inputs [input {:inputs {:left "next-pins" :right "next-trail"}}]}
        :expected [["pins" "trail" nil] ["next-pins" "next-trail" nil]]}])
    (let [plan (browser/export-plan graph impls {:root (:root ids)} {:allow-fn? (constantly true)})
          translation (get-in (function-entry plan (:root ids)) [:args 0 :expr :translation])]
      (is (not-any? #(= "inputs" (:name %)) translation)
          "Target-local bindings never create stale captured slot routes")
      (is (some #(= "caption" (:name %)) translation)
          "Unrelated captures retain their slot translation"))))


(deftest existing-plans-without-lambda-slots-retain-ordinary-capture-behavior
  (let [{:keys [graph impls ids]} (map-fixture)
        plan (browser/export-plan graph impls {:captured-view (:captured-view ids)}
                                  {:allow-fn? (constantly true)})
        old-plan (letfn [(copy-plan
                           [value]
                           (cond
                             (map? value)
                             (let [node (into {} (map (fn [[key item]] [key (copy-plan item)])) value)]
                               (if (= "closure" (:kind node)) (dissoc node :lambdaSlots) node))
                             (sequential? value) (mapv copy-plan value)
                             :else value))]
                   (copy-plan plan))
        results (browser-results old-plan [{:entry :captured-view
                                            :inputs {:theme false :rows [nil "next"]}}])]
    (is (not-any? #(and (map? %) (contains? % :lambdaSlots)) (tree-seq coll? seq old-plan)))
    (is (= [false [[nil false] ["next" false]]]
           (browser/decode-value (:value (first results)))))))


(deftest typed-owned-forwarding-preserves-independent-public-readers
  (let [{:keys [graph impls ids]}
        (map-fixture
          [{:name :first-key :parent :get
            :args {:coll {:as :first} :key {:value :value} :default nil}}
           {:name :second-reader :parent :const :args {:value {:as :second}}}
           {:name :second-key :parent :get
            :args {:coll :second-reader :key {:value :value} :default nil}}
           {:name :root :parent :list
            :args {:items [:first-key :second-key]
                   :first {:type :keyword-map} :second {:type :keyword-map}}}
           {:name :once-renamed :parent :root
            :args {:first {:as :left} :second {:as :right}}}
           {:name :twice-renamed :parent :once-renamed
            :args {:left {:as :left-input} :right {:as :right-input}}}])]
    (assert-differential!
      graph impls ids
      [{:entry :root :inputs {:first {:value 1} :second {:value 2}} :expected [1 2]}
       {:entry :root :inputs {:first {:value nil} :second {:value false}} :expected [nil false]}
       {:entry :twice-renamed :inputs {:left-input {:value 3} :right-input {:value 4}} :expected [3 4]}])))


(deftest typed-owned-slots-forward-without-polluting-sibling-predicates
  (let [{:keys [graph impls ids]}
        (map-fixture
          [{:name :id-valid :parent :is-a?
            :args {:value {:as :id} :type {:value :text}}}
           {:name :revision-reader :parent :const :args {:value {:as :revision}}}
           {:name :revision-valid :parent :is-a?
            :args {:value :revision-reader :type {:value :int}}}
           {:name :body :parent :list :args {:items [:id-valid :revision-valid]}}
           {:name :error :parent :const :args {:value {:value :error}}}
           {:name :root :parent :try
            :args {:body :body :on-throw :error :id {:type :text} :revision {:type :int}}}])
        lookup (assoc (lookups/build-lookups graph) :base-fns impls)
        compiled (eager/compile-subset lookup {} (map :id (:fns graph)))
        args (runtime/translate-named-args (:root ids) {:id "identity" :revision 1} lookup)]
    (is (= [true true] ((get compiled (:root ids)) args {})))
    (is (= #{"id" "revision"}
           (into #{} (keep (fn [fs]
                             (when (= (:fn-id fs) (:root ids))
                               (:name (some #(when (= (:id %) (:slot-id fs)) %) (:slots graph))))))
                 (:fn-slots graph))))))


(deftest lambda-arguments-shadow-already-populated-shared-reader-slots
  (let [{:keys [graph impls ids]}
        (map-fixture
          [{:name :body-action :parent :get
            :args {:coll {:as :body} :key {:value :action} :default nil}}
           {:name :commands :parent :get
            :args {:coll {:as :body} :key {:value :commands} :default []}}
           {:name :caption-reader :parent :const :args {:value {:as :caption}}}
           {:name :inner :parent :list :lambda-params [:body]
            :args {:items [:body-action :caption-reader]}}
           {:name :renamed :parent :inner :lambda-params [:input]
            :args {:body {:as :input}}}
           {:name :twice-renamed :parent :renamed :lambda-params [:item]
            :args {:input {:as :item}}}
           {:name :mapped :parent :map :args {:func :inner :coll :commands}}
           {:name :mapped-renamed :parent :map :args {:func :twice-renamed :coll :commands}}
           {:name :root :parent :list
            :args {:items [:body-action :caption-reader :mapped :body-action]
                   :caption false}}
           {:name :renamed-root :parent :list
            :args {:items [:body-action :caption-reader :mapped-renamed :body-action]
                   :caption false}}])]
    (let [control (with-redefs-fn
                    {#'eager/with-hof-lambda-args (fn [fa args _] (merge fa args))}
                    #(jvm-results graph impls ids
                                  [{:entry :renamed-root
                                    :inputs {:body {:action "batch" :commands [{:action "reparent"}]}}}]))]
      (is (= ["batch" false [["batch" false]] "batch"]
             (browser/decode-value (:value (first control))))
          "Pruning without per-call slot writes leaves the captured source-name stale"))
    (assert-differential!
      graph impls ids
      (vec (for [entry [:root :renamed-root]
                 [action commands expected] [["batch" [{:action "reparent"} {:action "variation"}]
                                              [["reparent" false] ["variation" false]]]
                                             ["outer" [{:action nil} {:action false}]
                                              [[nil false] [false false]]]]]
             {:entry entry :inputs {:body {:action action :commands commands}}
              :expected [action false expected action]})))))


(deftest nested-filter-captures-survive-an-intermediate-count-test
  (let [definitions
        [{:name :pins :parent :get
          :args {:coll {:as :state} :key {:value :pins} :default {:value []}}}
         {:name :trail :parent :get
          :args {:coll {:as :state} :key {:value :trail} :default {:value []}}}
         {:name :item-id :parent :get
          :args {:coll {:as :item} :key {:value :id} :default ""}}
         {:name :selected :parent :get
          :args {:coll {:as :context} :key {:value :selected} :default nil}}
         {:name :pin-id :parent :get
          :args {:coll {:as :pin} :key {:value :id} :default ""}}
         {:name :matching-pin :parent :equal? :lambda-params [:pin]
          :args {:a :pin-id :b :item-id}}
         {:name :matching-pins :parent :filter
          :args {:pred :matching-pin :coll :pins}}
         {:name :matching-pin-count :parent :count
          :args {:coll :matching-pins}}
         {:name :item-unpinned :parent :equal?
          :args {:a :matching-pin-count :b 0}}
         {:name :item-selected :parent :equal?
          :args {:a :item-id :b :selected}}
         {:name :visible-item :parent :if :lambda-params [:item]
          :args {:test :item-selected :then false :else :item-unpinned}}
         {:name :visible-trail :parent :filter
          :args {:pred :visible-item :coll :trail}}
         {:name :view :parent :list :args {:items [:selected :visible-trail]}}]
        {:keys [graph impls ids]} (map-fixture definitions)
        lookup (lookups/build-lookups graph)
        count-refs (->> (bindings/collect-bindings (:matching-pin-count ids) lookup)
                        (filter #(= :ref (:kind %)))
                        (mapv :ref-id))]
    ;; Exercise filter through count so the nested call has to retain the
    ;; outer item even when count owns the collection binding directly.
    (is (= [(:matching-pins ids)] count-refs))
    (assert-differential!
      graph impls ids
      [{:entry :view
        :inputs {:state {:pins [{:id "b"}]
                         :trail [{:id "a"} {:id "b"} {:id "c"}]}
                 :context {:selected "a"}}
        :expected ["a" [{:id "c"}]]}
       {:entry :view
        :inputs {:state {:pins [{:id "b"}]
                         :trail [{:id "a"} {:id "b"} {:id "c"} {:id "d"}]}
                 :context {:selected "a"}}
        :expected ["a" [{:id "c"} {:id "d"}]]}
       {:entry :view
        :inputs {:state {:pins [{:id "b"}]
                         :trail [{:id "d"} {:id "c"} {:id "b"} {:id "a"}]}
                 :context {:selected "a"}}
        :expected ["a" [{:id "d"} {:id "c"}]]}])))


(deftest browser-list-and-text-operations-match-jvm
  (let [definitions [{:name :item-id :parent :get :args {:coll {:as :item} :key {:value :id}}}
                     {:name :matches :parent :equal? :lambda-params [:item]
                      :args {:a :item-id :b {:as :selected}}}
                     {:name :filtered :parent :filter :args {:pred :matches :coll {:as :rows}}}
                     {:name :filter-view :parent :list :args {:items [{:as :selected} :filtered]}}
                     {:name :take-view :parent :take :args {:count {:as :limit} :coll {:as :rows}}}
                     {:name :concat-view :parent :concat :args {:colls {:as :items}}}
                     {:name :str-view :parent :str :args {:parts {:as :items}}}
                     {:name :prefix-view :parent :str-starts-with?
                      :args {:string {:as :text} :prefix {:as :prefix}}}
                     {:name :throw-predicate :parent :mod :lambda-params [:item]
                      :args {:dividend 1 :divisor {:as :item}}}
                     {:name :throw-filter :parent :filter :args {:pred :throw-predicate :coll {:as :rows}}}
                     {:name :get-filter :parent :get :args {:coll :throw-filter :key 0 :default "hidden"}}]
        {:keys [graph impls ids]} (map-fixture definitions)]
    (assert-differential!
      graph impls ids
      [{:entry :filter-view :inputs {:selected "a" :rows [{:id "a"} {:id "b"} {:id "a"}]}
        :expected ["a" [{:id "a"} {:id "a"}]]}
       {:entry :filter-view :inputs {:selected nil :rows nil} :expected [nil []]}
       {:entry :take-view :inputs {:limit 0 :rows [1 2]} :expected [] :sequence false}
       {:entry :take-view :inputs {:limit 1 :rows [nil false 3]} :expected [nil] :sequence false}
       {:entry :take-view :inputs {:limit 5 :rows [1 2]} :expected [1 2]}
       {:entry :concat-view :inputs {:items [[1 nil] nil [] [false 2]]} :expected [1 nil false 2] :sequence false}
       {:entry :str-view :inputs {:items ["Back to " :user/item nil false 23 "🙂"]}
        :expected "Back to :user/itemfalse23🙂"}
       {:entry :prefix-view :inputs {:text nil :prefix "_anon-"} :expected false}
       {:entry :prefix-view :inputs {:text "_anon-ab" :prefix "_anon-"} :expected true}
       {:entry :prefix-view :inputs {:text "name" :prefix "_anon-"} :expected false}
       {:entry :get-filter :inputs {:rows [1 0]} :error true}])
    (let [plan (browser/export-plan graph impls {:view (get ids :concat-view)} {:allow-fn? (constantly true)})]
      (is (= "Browser graph operation limit exceeded"
             (:error (first (browser-results plan [{:entry :view :inputs {:items (vec (repeat 100 []))}
                                                    :operation-limit 20}]))))))))


(def ^:private ordering-clip-definitions
  [{:name :ordered :parent :lte :args {:nums {:as :nums}}}
   {:name :clip :parent :str-clip :args {:string {:as :text} :limit {:as :limit}}}
   {:name :boom :parent :mod :args {:dividend 1 :divisor 0}}
   {:name :bad-third :parent :lte :args {:nums [2 1 :boom]}}
   {:name :bad-fourth :parent :lte :args {:nums [2 1 3 :boom]}}
   {:name :unreached-fifth :parent :lte :args {:nums [2 1 3 4 :boom]}}
   {:name :later-bad-fourth :parent :lte :args {:nums [1 2 1 :boom]}}
   {:name :later-unreached-fifth :parent :lte :args {:nums [1 2 1 3 :boom]}}
   {:name :read-number :parent :const :lambda-params [:number] :args {:value {:as :number}}}
   {:name :copied :parent :map :args {:func :read-number :coll {:as :nums}}}
   {:name :lazy-ordered :parent :lte :args {:nums :copied}}
   {:name :ordered-row :parent :lte :lambda-params [:row] :args {:nums {:as :row}}}
   {:name :ordered-map :parent :map :args {:func :ordered-row :coll {:as :rows}}}
   {:name :ordered-map-row :parent :map :lambda-params [:row]
    :args {:func :ordered-row :coll {:as :row}}}
   {:name :ordered-nested :parent :map :args {:func :ordered-map-row :coll {:as :rows}}}])


(deftest browser-ordering-preserves-jvm-variadic-and-lazy-lookahead
  (let [{:keys [graph impls ids]} (map-fixture ordering-clip-definitions)
        vectors [[[] nil] [nil nil] [[0] true] [[-7] true]
                 [[-9007199254740991 0 9007199254740991] true]
                 [[1 1 2 3] true] [[2 1] false] [[1 3 2 4] false]]
        cases (mapv (fn [[nums expected]]
                      (cond-> {:entry :ordered :inputs {:nums nums}}
                        (nil? expected) (assoc :error true)
                        (some? expected) (assoc :expected expected))) vectors)]
    (assert-differential!
      graph impls ids
      (into cases
            [{:entry :bad-third :inputs {} :error true}
             {:entry :bad-fourth :inputs {} :error true}
             {:entry :unreached-fifth :inputs {} :expected false}
             {:entry :later-bad-fourth :inputs {} :error true}
             {:entry :later-unreached-fifth :inputs {} :expected false}
             {:entry :lazy-ordered :inputs {:nums [-3 0 4]} :expected true}
             {:entry :lazy-ordered :inputs {:nums [4 0 -3]} :expected false}]))))


(deftest browser-prefix-clipping-preserves-jvm-utf16-code-units
  (let [{:keys [graph impls ids]} (map-fixture ordering-clip-definitions)
        cases [["" 0 ""] ["abc" 0 ""] ["short" 8 "short"]
               ["abcdefghijk" 8 "abcdefgh"] ["abc" 9007199254740991 "abc"]
               ["Жюри" 2 "Жю"] ["🙂x" 1 "\uD83D"] ["🙂x" 2 "🙂"]
               ["e\u0301x" 1 "e"] ["e\u0301x" 2 "e\u0301"]]]
    (assert-differential!
      graph impls ids
      (into (mapv (fn [[text limit expected]]
                    {:entry :clip :inputs {:text text :limit limit} :expected expected}) cases)
            [{:entry :clip :inputs {:text nil :limit 0} :error true}
             {:entry :clip :inputs {:text "abc" :limit -1} :error true}
             {:entry :clip :inputs {:text "abc" :limit nil} :error true}]))))


(deftest browser-ordering-consumption-shares-the-root-operation-budget
  (let [{:keys [graph impls ids]} (map-fixture ordering-clip-definitions)
        plan (browser/export-plan graph impls (select-keys ids [:ordered :copied :lazy-ordered :ordered-nested])
                                  {:allow-fn? (constantly true)})
        nums (vec (range 100))
        [small plain lazy nested] (browser-results
                                    plan [{:entry :ordered :inputs {:nums [1 2]} :operation-limit 40}
                                          {:entry :ordered :inputs {:nums nums} :operation-limit 40}
                                          {:entry :lazy-ordered :inputs {:nums nums} :operation-limit 200}
                                          {:entry :ordered-nested :inputs {:rows (vec (repeat 100 [[1 2] [2 3]]))}
                                           :operation-limit 200}])]
    (is (true? (some-> (:value small) browser/decode-value)))
    (doseq [[kind result] [[:plain plain] [:lazy lazy] [:nested nested]]]
      (is (= "Browser graph operation limit exceeded" (:error result)) (name kind)))
    (let [[mapped measured small-nested large-nested]
          (browser-results plan [{:entry :copied :inputs {:nums nums} :measure-operations true}
                                 {:entry :lazy-ordered :inputs {:nums nums} :measure-operations true}
                                 {:entry :ordered-nested :inputs {:rows (vec (repeat 10 [[1 2] [2 3]]))}
                                  :measure-operations true}
                                 {:entry :ordered-nested :inputs {:rows (vec (repeat 100 [[1 2] [2 3]]))}
                                  :measure-operations true}])]
      (is (nil? (:error measured)) (:error measured))
      (is (< (+ 100 (:operations mapped)) (:operations measured)))
      (is (nil? (:error large-nested)) (:error large-nested))
      (is (< (:operations small-nested) 200 (:operations large-nested)))
      (is (= (vec (repeat 100 [true true])) (some-> (:value large-nested) browser/decode-value)))
      (println "Ordering aggregate operation counts"
               (mapv :operations [mapped measured small-nested large-nested])))))


(defn- full-picker-case
  []
  (let [rows (mapv (fn [index]
                     (assoc browser-picker/dense-row
                            :key (str "candidate-" index)
                            :option-id (str "gd-fixture-option-" index)
                            :qualified-name (str "core.candidate-" index)
                            :label (str "candidate-" index)
                            :active (zero? index)))
                   (range 120))
        rendered (mapv (fn [{:keys [key option-id qualified-name label active]}]
                         (-> browser-picker/rendered-dense-row
                             (assoc-in [1 :key] key)
                             (assoc-in [1 :id] option-id)
                             (assoc-in [1 :data-picker-key] key)
                             (assoc-in [1 :data-fn-name] qualified-name)
                             (assoc-in [1 :aria-selected] (str active))
                             (assoc-in [1 :class] (str "fn-picker-row fn-picker-row-compat"
                                                       (when active " fn-picker-row-active")))
                             (assoc-in [3 2] label))) rows)]
    {:entry :picker-view
     :inputs {:model (-> browser-picker/full-model
                         (assoc-in [:sections 0 :rows] rows)
                         (assoc-in [:sections 0 :count] 120)
                         (assoc-in [:sections 1 :option-id] "gd-fixture-option-120"))}
     :expected (-> browser-picker/rendered-full-view
                   (assoc-in [:tree 3 0 3] rendered)
                   (assoc-in [:tree 3 0 2 4 3] 120)
                   (assoc-in [:tree 3 1 2 1 :id] "gd-fixture-option-120"))
     :operation-limit 100000}))


(defn- distributed-picker-case
  []
  (let [single (full-picker-case)
        rows (get-in single [:inputs :model :sections 0 :rows])
        rendered (get-in single [:expected :tree 3 0 3])
        sections (mapv (fn [index row]
                         {:key (str "ns-" index) :kind "group" :label (str "ns-" index)
                          :show-header true :foldable false :open true :count 1 :rows [row]})
                       (range 120) rows)
        trees (mapv (fn [index row]
                      [:div {:key (str "ns-" index) :class "fn-picker-group"}
                       [:div {:class "fn-picker-ns-header"} nil
                        [:span {:class "fn-picker-ns-name"} (str "ns-" index)]
                        [:span {:class "fn-picker-ns-count"} " · " 1 nil]]
                       [row] nil]) (range 120) rendered)]
    {:entry :picker-view
     :inputs {:model {:sections sections :empty-kind "none" :show-other-toggle false}}
     :expected {:tree [:div {:class "fn-picker-results"} nil trees nil] :styles browser-picker/styles}
     :render-tree true :operation-limit 150000}))


(deftest real-picker-matches-jvm-including-120-rows-with-all-badges
  (let [definitions (module-entry-definitions "ui-fn-picker" (map :entry browser-picker/cases))
        {:keys [graph impls ids]} (map-fixture definitions)
        full-case (full-picker-case)
        distributed (distributed-picker-case)
        plan (browser/export-plan graph impls (select-keys ids [:picker-view])
                                  {:allow-fn? (constantly true)})]
    (assert-differential! graph impls ids (conj browser-picker/cases full-case distributed))
    (let [[measured] (browser-results plan [(assoc distributed :measure-operations true)])]
      (is (nil? (:error measured)) (:error measured))
      (when-let [operations (:operations measured)]
        (println "Picker 120 namespaces, all badges: minimum operation budget" operations)
        (is (<= operations 150000))))
    (let [[default-result measured]
          (browser-results plan [(dissoc full-case :operation-limit)
                                 (assoc full-case :measure-operations true)])]
      (is (nil? (:error measured)) (:error measured))
      (when-let [operations (:operations measured)]
        (println "Picker 120 rows, all badges: minimum operation budget" operations)
        (is (<= operations 100000))
        (if (<= operations 10000)
          (is (= (:value measured) (:value default-result)))
          (is (= "Browser graph operation limit exceeded" (:error default-result))))))))


(deftest browser-map-keeps-one-budget-across-all-callbacks
  (let [{:keys [graph impls ids]} (map-fixture)
        plan (browser/export-plan graph impls (select-keys ids [:constant-map :nested-map])
                                  {:allow-fn? (constantly true)})
        cases [{:entry :constant-map :inputs {:items [1 2]} :operation-limit 100}
               {:entry :constant-map :inputs {:items (vec (range 100))} :operation-limit 100}
               {:entry :nested-map :inputs {:items (vec (repeat 10 (vec (range 10))))}
                :operation-limit 100}]
        [small large nested] (browser-results plan cases)]
    (is (= [7 7] (some-> (:value small) browser/decode-value)))
    (doseq [result [large nested]]
      (is (= "Browser graph operation limit exceeded" (:error result))))))


(deftest browser-map-callbacks-remain-static-checked-dependencies
  (let [{:keys [graph ids] :as fixture} (map-fixture)
        callback (:read-item ids)
        export #(browser/export-plan % {} {:view (:mapped ids)}
                                     {:allow-fn? (constantly true)})]
    (testing "the callback is exported and visibility is checked on its path"
      (is (some #(= (str callback) (:id %)) (:functions (export graph))))
      (let [error (failure #(browser/export-plan graph {} {:view (:mapped ids)}
                                                 {:allow-fn? (fn [id] (not= id callback))}))]
        (is (= :visibility-denied (:reason error)))
        (is (= [(:mapped ids) callback] (:path error)))))
    (testing "concealed callback is rejected before any browser execution"
      (let [hidden (update graph :fns
                           #(mapv (fn [row] (cond-> row (= callback (:id row)) (assoc :concealed? true))) %))]
        (is (= :concealed-function (:reason (failure #(export hidden)))))))
    (testing "a free callback cannot arrive as a supplied JS callable or id"
      (is (= :callable-binding (:reason (failure #(export-fixture fixture :map))))))
    (testing "a callable producer at an invoked slot has no browser proof"
      (let [callback-type [:fn {:item :any} :any :any #{:jvm-server :browser-main}]
            constructor {:return callback-type :args {:item :any}
                         :execution #{:jvm-server :browser-main}}
            root {:fn-id (:map ids) :execution #{:jvm-server :browser-main}
                  :args {:func callback-type :coll [:list :any]}}]
        (registry/record-rich-types-raw! callback :read-item constructor)
        (is (= :unknown
               (execution/derive root {:func {:bound-ref callback :type callback-type}}
                                 {callback (registry/rich-type-of-id callback)})))
        (is (= :callable-binding (:reason (failure #(export graph)))))))))


(deftest browser-map-rejects-multiple-parameters-and-callable-environments
  (doseq [authored? [true false]]
    (let [definitions [(cond-> {:name :pair :parent :list
                                :args {:items [{:as :left} {:as :right}]}}
                         authored? (assoc :lambda-params [:left :right]))
                       {:name :mapped :parent :map :args {:func :pair :coll [1]}}]
          {:keys [ids] :as fixture} (map-fixture definitions)
          cb [:fn {:item :any} :any :any #{:jvm-server :browser-main}]]
      (registry/record-rich-types-raw! (:list ids) :list
                                       {:args {:items [:list :any]} :return [:list :any] :effects #{}
                                        :execution #{:jvm-server :browser-main}})
      (registry/record-rich-types-raw! (:map ids) :map
                                       {:args {:func cb :coll [:list :any]} :return [:list :any] :effects #{}
                                        :execution #{:jvm-server :browser-main}})
      (check/check-fn-def! (assoc (first definitions) :namespace "preview"))
      (let [check-error (failure #(check/check-fn-def!
                                    (assoc (second definitions) :namespace "preview")))]
        (if authored?
          (is (= :types/check-failed (:type check-error))
              "An authored two-parameter callback is rejected by the checker")
          (do
            (is (nil? check-error))
            (is (= :unknown (:execution (registry/rich-type-of :mapped)))))))
      (let [error (failure #(export-fixture fixture :mapped))]
        (is (= (if authored? :callable-arity :normalization-failed) (:reason error))))))
  (let [cb [:fn {:item :any} :any :any #{:jvm-server :browser-main}]
        definition {:name :free-portable :parent :map :args {:func {:type cb}}}
        {:keys [ids] :as fixture} (map-fixture [definition])]
    (registry/record-rich-types-raw! (:map ids) :map
                                     {:args {:func cb :coll [:list :any]} :return [:list :any] :effects #{}
                                      :execution #{:jvm-server :browser-main}})
    (check/check-fn-def! (assoc definition :namespace "preview"))
    (is (= :unknown (:execution (registry/rich-type-of :free-portable))))
    (is (= :callable-binding (:reason (failure #(export-fixture fixture :free-portable))))))
  (let [definitions [{:name :read-item :parent :const :lambda-params [:item]
                      :args {:value {:as :item}}}
                     {:name :rows :parent :map :args {:coll [1 2]}}
                     {:name :view :parent :const :args {:value :rows :func :read-item}}]
        fixture (map-fixture definitions)]
    (is (= :callable-binding (:reason (failure #(export-fixture fixture :view)))))))


(deftest browser-runtime-matches-jvm-for-stored-compositions-test
  (let [loaded (native-packages/load-native ["core"])
        base-defs (select-keys (:base-fn-defs loaded) [:const :if :list :mod :get :assoc :equal? :nil? :coalesce :count :zipmap :add])
        type-defs (remove #(or (:parent %) (:parents %)) (:fn-defs loaded))
        primitive-rows (into (vec type-defs) (map (fn [[n d]] (assoc d :name n))) base-defs)
        {:keys [graph ids]} (graph-of primitive-rows differential-definitions)
        impls (into {} (map (fn [[n d]] [n (:impl d)])) base-defs)]
    (assert-differential! graph impls ids differential-cases)))


(deftest real-account-menu-matches-jvm-and-json-input-boundary
  (let [loaded (native-packages/load-native ["web"])
        base-defs (select-keys (:base-fn-defs loaded)
                               [:const :if :list :mod :get :assoc :equal? :count :zipmap :add :hiccup])
        type-defs (remove #(or (:parent %) (:parents %)) (:fn-defs loaded))
        refinements (native-packages/module-source "core" "refinements")
        color (first (filter #(= :color-const (:name %)) (:fns refinements)))
        primitive-rows (conj (into (vec type-defs) (map (fn [[n d]] (assoc d :name n))) base-defs)
                             (compiler/interface (assoc color :namespace (:namespace refinements))))
        cases (account-menu/cases)
        definitions (module-entry-definitions "ui-account-menu" (map :entry cases))
        impls (into {} (map (fn [[n d]] [n (:impl d)])) base-defs)]
    (testing "real common rows, dynamic native item count, all phase/keyboard transitions"
      (let [{:keys [graph ids]} (graph-of primitive-rows definitions)]
        (assert-differential! graph impls ids cases)))
    (doseq [local? [false true]]
      (testing (if local? "local reference is explicitly replaced" "shared value reaches both real consumers")
        (let [edited (mapv (fn [definition]
                             (cond-> definition
                               (= :theme-canvas-background (:name definition))
                               (assoc-in [:args :value] "#224466")
                               (and local? (= :account-menu-hover (:name definition)))
                               (assoc-in [:args :value] "#6688aa"))) definitions)
              {:keys [graph ids]} (graph-of primitive-rows edited)
              view-case (first (filter #(= :account-menu-view (:entry %)) cases))
              hover (if local? "#6688aa" "#224466")
              expected (-> account-menu/view
                           (assoc-in [:theme-tokens "--bg"] "#224466")
                           (assoc-in [:menu-tokens "--gd-account-menu-hover"] hover)
                           (assoc-in [:styles 2 :declarations "background-color"] hover)
                           (assoc-in [:styles 3 :declarations "background-color"] hover))]
          (assert-differential! graph impls ids [(assoc view-case :expected expected)]))))))


(deftest policy-exception-cannot-expose-snapshot-or-cause-test
  (let [{:keys [graph ids]} (graph-of [{:name :state :parent :const :args {:value "private-value"}}])
        thrown (try
                 (browser/export-plan graph {} {:view (:state ids)}
                                      {:allow-fn? (fn [_]
                                                    (throw (ex-info "private-value" {:graph graph})))})
                 nil
                 (catch Exception e e))]
    (is (= :normalization-failed (:reason (ex-data thrown))))
    (is (= (:state ids) (:fn-id (ex-data thrown))))
    (is (nil? (ex-cause thrown)))
    (is (not (str/includes? (str thrown (ex-data thrown)) "private-value")))))


(deftest real-recents-matches-jvm-for-selection-dedupe-and-pin-transitions
  (let [definitions (module-entry-definitions "ui-recents" (map :entry recents/cases))
        {:keys [graph impls ids]} (map-fixture definitions)]
    (assert-differential! graph impls ids recents/cases)))


(deftest browser-grouping-sorting-and-search-match-jvm
  (let [definitions [{:name :kind :parent :get :lambda-params [:item]
                      :args {:coll {:as :item} :key {:value :kind}}}
                     {:name :prefixed-kind :parent :str :lambda-params [:item]
                      :args {:parts [{:as :prefix} :kind]}}
                     {:name :grouped :parent :group-by
                      :args {:key-fn :prefixed-kind :coll {:as :rows}}}
                     {:name :partitioned :parent :partition-by
                      :args {:key-fn :prefixed-kind :coll {:as :rows}}}
                     {:name :partition-view :parent :list
                      :args {:items [{:as :prefix} :partitioned]}}
                     {:name :group-view :parent :list
                      :args {:items [{:as :prefix} :grouped]}}
                     {:name :key :parent :get :lambda-params [:item]
                      :args {:coll {:as :item} :key {:value :key}}}
                     {:name :sorted :parent :sort-by :args {:key-fn :key :coll {:as :rows}}}
                     {:name :values :parent :vals :args {:map {:as :rows}}}
                     {:name :lower :parent :str-lower :args {:string {:as :text}}}
                     {:name :trimmed :parent :str-trim :args {:string {:as :text}}}
                     {:name :contains :parent :str-contains?
                      :args {:string {:as :text} :substring {:as :needle}}}]
        {:keys [graph impls ids]} (map-fixture definitions)]
    (assert-differential!
      graph impls ids
      [{:entry :group-view :inputs {:prefix "g:" :rows [{:kind "a"} {:kind "b"} {:kind "a"}]}
        :expected ["g:" {"g:a" [{:kind "a"} {:kind "a"}] "g:b" [{:kind "b"}]}]}
       {:entry :group-view :inputs {:prefix "g:" :rows []} :expected ["g:" {}]}
       {:entry :partition-view :inputs {:prefix "g:" :rows [{:kind "a"} {:kind "b"} {:kind "a"}]}
        :expected ["g:" [[{:kind "a"}] [{:kind "b"}] [{:kind "a"}]]]}
       {:entry :partition-view :inputs {:prefix "g:" :rows [{:kind "a"} {:kind "a"}]}
        :expected ["g:" [[{:kind "a"} {:kind "a"}]]]}
       {:entry :partition-view :inputs {:prefix "g:" :rows []} :expected ["g:" []]}
       {:entry :partition-view :inputs {:prefix "g:" :rows nil} :expected ["g:" []]}
       {:entry :sorted :inputs {:rows [{:key [1 "a"]} {:key [0 "z"]} {:key [0 "a"]}]}
        :expected [{:key [0 "a"]} {:key [0 "z"]} {:key [1 "a"]}]}
       {:entry :sorted :inputs {:rows [{:key [0 0]} {:key [9]} {:key []}]}
        :expected [{:key []} {:key [9]} {:key [0 0]}]}
       {:entry :sorted :inputs {:rows [{:key 2 :id "first"} {:key 1} {:key 2 :id "second"}]}
        :expected [{:key 1} {:key 2 :id "first"} {:key 2 :id "second"}]}
       {:entry :sorted :inputs {:rows [{:key nil} {:key :a} {:key :z/a}]}
        :expected [{:key nil} {:key :a} {:key :z/a}]}
       {:entry :sorted :inputs {:rows [{:key "a"} {:key 1}]} :error true}
       {:entry :values :inputs {:rows {"one" [1]}} :expected [[1]] :sequence false}
       {:entry :lower :inputs {:text "Alpha Σ🙂"} :expected "alpha σ🙂"}
       {:entry :trimmed :inputs {:text "\t hello\n"} :expected "hello"}
       {:entry :trimmed :inputs {:text "\u00a0hello\u00a0"} :expected "\u00a0hello\u00a0"}
       {:entry :contains :inputs {:text nil :needle "x"} :expected false}
       {:entry :contains :inputs {:text "hello🙂" :needle "🙂"} :expected true}
       {:entry :contains :inputs {:text "hello" :needle "x"} :expected false}])
    (let [plan (browser/export-plan graph impls {:view (get ids :sorted)} {:allow-fn? (constantly true)})]
      (is (= "Browser graph operation limit exceeded"
             (:error (first (browser-results plan [{:entry :view :inputs {:rows (vec (repeat 100 {:key 1}))}
                                                    :operation-limit 20}]))))))))


(deftest tutorial-catalog-view-preserves-filtered-teaching-order-and-all-lesson-counts
  (let [definitions (module-entry-definitions "ui-tutorial-catalog" [:catalog-view])
        {:keys [graph impls ids]} (map-fixture definitions)
        lesson (fn [id chapter & {:keys [done stale fresh allowed text-only]
                                  :or {done false stale false fresh false allowed true text-only false}}]
                 {:id id :title (str "Lesson " id) :chapter chapter :done done :stale stale
                  :fresh fresh :allowed allowed :text-only text-only :need-short "account"
                  :done-version (if done 1 0) :version (if stale 2 1)})
        lessons [(lesson "01" "A" :done true)
                 (lesson "02" "B" :allowed false)
                 (lesson "03" "A" :fresh true)
                 (lesson "04" "A" :text-only true :stale true)]
        cases [{:entry :catalog-view :inputs {:inputs {:lessons lessons :query ""
                                                       :resume {:active true :ended false :id "03" :title "Lesson 03" :step 1 :steps 4}
                                                       :text-only-copy "text only"}}}
               {:entry :catalog-view :inputs {:inputs {:lessons lessons :query "A"
                                                       :resume {:active false :ended false :id "" :title "" :step 0 :steps 0}
                                                       :text-only-copy "text only"}}}
               {:entry :catalog-view :inputs {:inputs {:lessons lessons :query "no match"
                                                       :resume {:active false :ended false :id "" :title "" :step 0 :steps 0}
                                                       :text-only-copy "text only"}}}]
        plan (browser/export-plan graph impls {:catalog-view (get ids :catalog-view)} {:allow-fn? (constantly true)})
        browser (browser-results plan cases)
        jvm (jvm-results graph impls ids cases)]
    (doseq [[a b] (map vector jvm browser)]
      (is (nil? (:error a)) (:message a))
      (is (nil? (:error b)) (:error b))
      (when (and (:value a) (:value b))
        (is (= (browser/decode-value (:value a)) (browser/decode-value (:value b))))))
    (when-let [shown (some-> browser first :value browser/decode-value)]
      (is (= ["A" "B" "A"] (mapv :chapter (:sections shown))))
      (is (= [["01"] ["02"] ["03" "04"]]
             (mapv (fn [section] (mapv :id (:rows section))) (:sections shown))))
      (is (= "Continue 03 · Lesson 03 — step 2/4" (:resume-label shown))))
    (when-let [filtered (some-> browser second :value browser/decode-value)]
      (is (= ["A"] (mapv :chapter (:sections filtered)))))
    (when-let [empty-view (some-> browser (nth 2) :value browser/decode-value)]
      (is (empty? (:sections empty-view)))
      (is (= [:div {:class "gd-tour-hint"} "No lesson matches “no match”."] (:empty empty-view))))))


(deftest inspector-usages-transitions-match-jvm-and-browser
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-inspector/fns.edn")))
        {:keys [graph impls ids]} (map-fixture definitions)
        inputs {:surface "usages" :usages {:rows [] :count 0 :truncated false}}
        state {:query "" :handled false}
        transition (fn [current event next-state requests]
                     {:entry :inspector-update
                      :inputs {:inputs inputs :state current :event event}
                      :expected {:state next-state :requests requests}})]
    (assert-differential!
      graph impls ids
      [{:entry :inspector-initial :inputs {:inputs inputs} :expected state}
       (transition state {:kind "filter" :tab "  ABC " :key ""}
                   {:query "  ABC " :handled false} [])
       (transition {:query "abc" :handled false} {:kind "keydown" :tab "" :key "Escape"}
                   {:query "" :handled true} [])
       (transition {:query "  " :handled false} {:kind "keydown" :tab "" :key "Escape"}
                   {:query "" :handled true} [])
       (transition state {:kind "keydown" :tab "" :key "Escape"}
                   {:query "" :handled true} [{:kind "blur-filter" :tab ""}])
       (transition state {:kind "navigate" :tab "caller-id" :key ""}
                   state [{:kind "navigate" :tab "caller-id"}])
       (transition state {:kind "keydown" :tab "" :key "ArrowLeft"} state [])])))


(deftest inspector-usages-presentation-matches-jvm-and-browser
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-inspector/fns.edn")))
        {:keys [graph impls ids]} (map-fixture definitions)
        row (fn [id name] {:kind "ref-of" :fn-id id :fn-name name :fn-namespace "app" :slot-name "arg" :anonymous false})
        rows [(row "a" "alpha") (row "a" "alpha") (row "z" "_a") (row "b" "Beta")]
        inputs {:surface "usages" :usages {:rows rows :count 4 :truncated false}}
        grouped {:groups {"ref-of" (vec (concat rows (repeat 2 (assoc (row "anon" "(anonymous)") :anonymous true))))}
                 :group {:kind "ref-of" :label "Referenced by"}}
        many (mapv #(row (str %) (format "caller-%02d" %)) (range 35))]
    (assert-differential!
      graph impls ids
      [{:entry :_usages-unique-count :inputs {:inputs inputs} :expected 3}
       {:entry :_usages-display-count :inputs {:inputs inputs} :expected 4}
       {:entry :_usages-show-filter :inputs {:inputs inputs} :expected false}
       {:entry :_usages-show-filter :inputs {:inputs (assoc-in inputs [:usages :rows] (vec (take 30 many)))} :expected false}
       {:entry :_usages-show-filter :inputs {:inputs (assoc-in inputs [:usages :rows] (vec (take 31 many)))} :expected true}
       {:entry :_usage-group-visible :inputs grouped :expected [(row "a" "alpha") (row "a" "alpha") (row "b" "Beta") (row "z" "_a")]}
       {:entry :_usage-tail-text :inputs grouped :expected "… 2 anonymous"}
       {:entry :_usage-group-visible :inputs (assoc grouped :groups {"ref-of" many}) :expected (vec (take 20 many))}
       {:entry :_usage-tail-text :inputs (assoc grouped :groups {"ref-of" many}) :expected "… and 15 more"}
       {:entry :_usage-hidden :inputs {:item (row "a" "alpha") :state {:query " APP " :handled false}} :expected false}
       {:entry :_usage-hidden :inputs {:item (row "a" "alpha") :state {:query "missing" :handled false}} :expected true}])))


(deftest inspector-transitions-match-jvm-and-browser
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-inspector/fns.edn")))
        {:keys [graph impls ids]} (map-fixture definitions)
        inputs {:selected true :name "add" :namespace "core" :description ""
                :parents [] :has-return false :narrow false}
        initial {:tab "overview" :open false :handled false}
        transition (fn [state event expected requests]
                     {:entry :inspector-update
                      :inputs {:state state :inputs inputs :event event}
                      :expected {:state expected :requests requests}})]
    (assert-differential!
      graph impls ids
      [{:entry :inspector-initial :inputs {:inputs (assoc inputs :selected false)} :expected initial}
       (transition initial {:kind "selection" :tab "" :key ""}
                   (assoc initial :open true) [{:kind "load-tab" :tab "overview"}])
       (transition initial {:kind "preset" :tab "stats" :key ""}
                   (assoc initial :tab "stats") [])
       (transition initial {:kind "tab" :tab "bindings" :key ""}
                   (assoc initial :tab "bindings") [{:kind "load-tab" :tab "bindings"}])
       (transition (assoc initial :tab "bindings") {:kind "keydown" :tab "" :key "ArrowRight"}
                   {:tab "stats" :open false :handled true}
                   [{:kind "load-tab" :tab "stats"} {:kind "focus-tab" :tab "stats"}])
       (transition (assoc initial :open true) {:kind "close" :tab "" :key ""}
                   initial [{:kind "close-sheet" :tab "overview"}])
       (transition initial {:kind "keydown" :tab "" :key "ArrowLeft"}
                   {:tab "history" :open false :handled true}
                   [{:kind "load-tab" :tab "history"} {:kind "focus-tab" :tab "history"}])
       (transition (assoc initial :tab "history") {:kind "keydown" :tab "" :key "ArrowRight"}
                   {:tab "overview" :open false :handled true}
                   [{:kind "load-tab" :tab "overview"} {:kind "focus-tab" :tab "overview"}])
       (transition initial {:kind "keydown" :tab "" :key "End"}
                   {:tab "history" :open false :handled true}
                   [{:kind "load-tab" :tab "history"} {:kind "focus-tab" :tab "history"}])
       (transition (assoc initial :tab "history") {:kind "keydown" :tab "" :key "Home"}
                   {:tab "overview" :open false :handled true}
                   [{:kind "load-tab" :tab "overview"} {:kind "focus-tab" :tab "overview"}])
       (transition initial {:kind "keydown" :tab "" :key "x"} initial [])
       (transition (assoc initial :tab "bindings") {:kind "keydown" :tab "" :key "Tab"}
                   (assoc initial :tab "bindings") [])
       (transition (assoc initial :tab "bindings") {:kind "keydown" :tab "" :key "ArrowRight"
                                                    :altKey true :ctrlKey true :metaKey true :shiftKey true}
                   {:tab "stats" :open false :handled true}
                   [{:kind "load-tab" :tab "stats"} {:kind "focus-tab" :tab "stats"}])
       (transition initial {:kind "viewport" :tab "" :key ""} initial
                   [{:kind "resume-tab" :tab "overview"}])
       {:entry :inspector-update
        :inputs {:state initial :inputs (assoc inputs :narrow true) :event {:kind "viewport" :tab "" :key ""}}
        :expected {:state initial :requests []}}
       {:entry :inspector-update
        :inputs {:state initial :inputs (assoc inputs :selected false) :event {:kind "viewport" :tab "" :key ""}}
        :expected {:state initial :requests []}}])))


(deftest inspector-string-enum-lookups-survive-postgres-codec
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-inspector/fns.edn")))
        by-name (into {} (map (juxt :name identity)) definitions)
        roundtrip (fn [value]
                    (:value (codec/decode-row {:value (codec/encode-value value {:type :jsonb})}
                                              {:value {:type :jsonb}})))]
    (is (= {:overview 0} (roundtrip {"overview" 0}))
        "stored literal string-key maps cannot be used for browser string enums")
    (is (= :zipmap (:parent (by-name :_inspector-tab-indices))))
    (is (= :zipmap (:parent (by-name :_inspector-tabs-by-id))))))


(deftest inspector-compare-presentation-preserves-old-view-and-export-parity
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-inspector/fns.edn")))
        {:keys [graph impls ids]} (map-fixture definitions)
        inputs {:selected true :name "demo" :namespace "app" :description ""
                :parents [] :has-return false :narrow false
                :usages {:rows [] :count 0 :truncated false}}
        state {:tab "overview" :open false :handled false}
        diff {:change "modified" :branch "review" :effects "pure → io"
              :local true :entity "binding" :slot "x" :position ""
              :preview "" :fields []}
        field {:name "value" :old "1" :new "2" :show-name false}
        cases [{:entry :inspector-view :inputs {:inputs inputs :state state}}
               {:entry :inspector-view :inputs {:inputs inputs :state state :diff nil}}
               {:entry :inspector-view :inputs {:inputs (assoc inputs :surface "compare-head") :state state}}
               {:entry :inspector-view :inputs {:inputs (assoc inputs :surface "compare-head") :state state :diff diff}}
               {:entry :inspector-view :inputs {:inputs (assoc inputs :surface "compare-review-head") :state state :diff diff}}
               {:entry :inspector-view :inputs {:inputs (assoc inputs :surface "compare-entry") :state state
                                                :diff (assoc diff :fields [field])}}
               {:entry :inspector-view :inputs {:inputs (assoc inputs :surface "compare-entry") :state state
                                                :diff (assoc diff :fields [] :preview "added slot")}}]
        plan (browser/export-plan graph impls {:inspector-view (:inspector-view ids)} {:allow-fn? (constantly true)})
        jvm (jvm-results graph impls ids cases)
        remote (browser-results plan cases)
        values (mapv (comp browser/decode-value :value) jvm)]
    (is (= ["diff" "inputs" "state"] (get-in plan [:inputs (get-in plan [:entries "inspector-view"]) :accepted])))
    (is (= ["inputs" "state"] (get-in plan [:inputs (get-in plan [:entries "inspector-view"]) :required])))
    (doseq [[local browser] (map vector jvm remote)]
      (is (nil? (:error local)) (:message local))
      (is (nil? (:error browser)) (:error browser))
      (is (= (browser/decode-value (:value local)) (browser/decode-value (:value browser)))))
    (is (= (get-in values [0 :tree]) (get-in values [1 :tree]))
        "old view callers omit diff without changing the chrome")
    (is (= "gd-insp-chrome" (get-in values [0 :tree 1 :class])))
    (is (= "gd-diff-insp-graph-head" (get-in values [3 :tree 1 :class])))
    (is (= "branch-diff-fn-name" (get-in values [4 :tree 3 1 :class])))
    (is (= "gd-diff-insp-graph-entry" (get-in values [5 :tree 1 :class])))))


(deftest explorer-toolbar-transitions-and-action-projections-match-jvm
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-explorer/fns.edn")))
        definitions (conj definitions {:name :toolbar-actions :parent :get
                                       :args {:coll :explorer-toolbar-view :key {:value :actions}}})
        {:keys [graph impls ids]} (map-fixture definitions)
        state {:handled false}
        inputs {:selected {"tests" true "failed" true "secrets" true}
                :counts {"services" 12000 "apps" 7 "tests" 12000 "failed" 3 "lint" 9 "type-errors" 2}
                :failed 2 :authenticated true :apps-available true :fx false}
        transition (fn [kind value requests]
                     {:entry :explorer-toolbar-update :inputs {:state state :event {:kind kind :value value}}
                      :expected {:state state :requests requests}})]
    (assert-differential!
      graph impls ids
      (concat
        [{:entry :explorer-toolbar-initial :inputs {:inputs inputs} :expected state}]
        (map (fn [kind] (transition "toggle" kind [{:kind "toggle-filter" :value kind}]))
             ["all" "fn" "types" "secrets" "services" "apps" "tests"
              "failed" "type-errors" "lint"])
        [(transition "toggle" "tests" [{:kind "toggle-filter" :value "tests"}])
         (transition "toggle" "all" [{:kind "toggle-filter" :value "all"}])
         (transition "toggle" "unknown" [])
         (transition "detail" "fx" [{:kind "toggle-detail" :value "fx"}])
         (transition "detail" "unknown" [])
         (transition "select-effect" "io" [{:kind "select-effect" :value "io"}])
         (transition "remove-view" "view-id" [{:kind "remove-view" :value "view-id"}])
         (transition "unknown-filter" "io" [])
         (transition "other" "tests" [])
         {:entry :toolbar-actions :inputs {:inputs inputs}
          :expected {:secret true :dismiss true :run true}}
         {:entry :toolbar-actions :inputs {:inputs (assoc inputs :authenticated false)}
          :expected {:secret false :dismiss false :run false}}
         {:entry :toolbar-actions :inputs {:inputs (assoc inputs :counts {"tests" 0 "failed" nil})}
          :expected {:secret true :dismiss false :run false}}
         {:entry :toolbar-actions :inputs {:inputs (assoc inputs :selected {})}
          :expected {:secret false :dismiss false :run false}}]))))


(deftest explorer-toolbar-shared-button-renderer-keeps-flat-tree-and-browser-parity
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-explorer/fns.edn")))
        definitions (conj definitions {:name :toolbar-tree :parent :get
                                       :args {:coll :explorer-toolbar-view :key {:value :tree}}})
        {:keys [graph impls ids]} (map-fixture definitions)
        empty-input {:selected {} :counts {} :failed 0 :authenticated true
                     :apps-available true :fx false}
        cases (mapv (fn [inputs] {:entry :toolbar-tree :inputs {:inputs inputs}})
                    (concat
                      [empty-input
                       {:selected {"tests" true "failed" true "lint" true}
                        :counts {"tests" 12000 "failed" 3 "lint" 9}
                        :failed 3 :authenticated true :apps-available false :fx true}
                       {:selected {"secrets" true} :counts {"tests" nil "secrets" nil}
                        :failed 0 :authenticated false :apps-available false :fx false}]
                      (map (fn [kind] (assoc empty-input :selected {kind true}))
                           ["fn" "types" "secrets" "services" "apps" "tests"
                            "failed" "type-errors" "lint"])))
        exported (browser/export-plan graph impls {:toolbar-tree (:toolbar-tree ids)}
                                      {:allow-fn? (constantly true)})
        jvm (jvm-results graph impls ids cases)
        browser (browser-results exported cases)
        kinds ["all" "fn" "types" "secrets" "services" "apps"
               "tests" "failed" "type-errors" "lint"]]
    (is (= 12 (count browser)))
    (doseq [[idx jvm-result browser-result] (map vector (range) jvm browser)]
      (is (nil? (:error jvm-result)) (:message jvm-result))
      (is (nil? (:error browser-result)) (:error browser-result))
      (let [tree (browser/decode-value (:value jvm-result))
            browser-tree (browser/decode-value (:value browser-result))
            buttons (vec (drop 2 tree))]
        (is (= tree browser-tree) (str "toolbar case " idx " uses the exported graph"))
        (is (= :div (first tree)))
        (is (= "gd-explorer-kinds" (get-in tree [1 :class])))
        (is (= 11 (count buttons)) "Mapped buttons and native detail form one flat child list")
        (is (every? #(= :button (first %)) buttons))
        (is (= kinds (mapv #(get-in % [1 :data-kind]) (take 10 buttons))))
        (is (= "fx" (get-in buttons [10 1 :data-detail])))))
    (is (= "12000 · 3✗" (get-in (browser/decode-value (:value (second jvm)))
                                [8 4 2])))
    (is (true? (get-in (browser/decode-value (:value (second jvm)))
                       [7 1 :hidden])))
    (doseq [[kind result] (map vector (rest kinds) (drop 3 jvm))]
      (let [buttons (vec (drop 2 (browser/decode-value (:value result))))]
        (is (= "false" (get-in buttons [0 1 :aria-pressed])))
        (is (= [kind] (->> (take 10 buttons)
                           (filter #(= "true" (get-in % [1 :aria-pressed])))
                           (mapv #(get-in % [1 :data-kind])))))))))


(deftest explorer-compare-surfaces-preserve-old-caller-and-export-the-same-projection
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-explorer/fns.edn")))
        {:keys [graph impls ids]} (map-fixture definitions)
        input {:selected {} :counts {} :failed 0 :authenticated true
               :apps-available false :fx false}
        lens-input (assoc input :surface "diff-lens"
                          :selected {"added" true "modified" false "missing" true
                                     "inside" true "changedOnly" false
                                     "substantiveOnly" false "notes" true "effectsOnly" false})
        item-input (assoc input :surface "diff-item")
        diff (fn [kind title summary counts]
               {:kind kind :title title :summary summary :branch "review"
                :counts counts})
        cases [{:entry :explorer-toolbar-view :inputs {:inputs input}}
               {:entry :explorer-toolbar-view :inputs {:inputs input :diff nil}}
               {:entry :explorer-toolbar-view :inputs {:inputs lens-input}}
               {:entry :explorer-toolbar-view
                :inputs {:inputs item-input :diff (diff "modified" "Changed" "name ~" {})}}
               {:entry :explorer-toolbar-view
                :inputs {:inputs item-input :diff (diff "missing" "Only on review" "lost-fn" {})}}
               {:entry :explorer-toolbar-view
                :inputs {:inputs item-input :diff (diff nil "" nil {"added" 2 "modified" 1 "inside" 3})}}
               {:entry :explorer-toolbar-view
                :inputs {:inputs item-input :diff (diff nil "" nil {})}}
               {:entry :explorer-toolbar-update
                :inputs {:state {:handled false} :event {:kind "toggle-diff-lens" :value "missing"}}}]
        plan (browser/export-plan graph impls
                                  (select-keys ids [:explorer-toolbar-view :explorer-toolbar-update])
                                  {:allow-fn? (constantly true)})
        jvm (jvm-results graph impls ids cases)
        exported (browser-results plan cases)
        values (mapv (comp browser/decode-value :value) jvm)]
    (is (= (count cases) (count exported)))
    (doseq [[local remote] (map vector jvm exported)]
      (is (nil? (:error local)) (:message local))
      (is (nil? (:error remote)) (:error remote))
      (is (= (browser/decode-value (:value local))
             (browser/decode-value (:value remote)))))
    (is (= "gd-explorer-kinds" (get-in values [0 :tree 1 :class]))
        "An old toolbar caller still omits the new typed optional diff")
    (is (= (get-in values [0 :tree]) (get-in values [1 :tree]))
        "Absent and present-nil diff both preserve the old toolbar")
    (let [buttons (drop 2 (get-in values [2 :tree]))]
      (is (= ["changedOnly" "added" "modified" "missing" "inside"
              "substantiveOnly" "notes" "effectsOnly"]
             (mapv #(get-in % [1 :data-kind]) buttons)))
      (is (= ["false" "true" "false" "true" "true" "false" "true" "false"]
             (mapv #(get-in % [1 :aria-pressed]) buttons))))
    (is (= "±" (get-in values [3 :tree 3 2])))
    (is (= "name ~" (get-in values [3 :tree 2 2])))
    (is (= "−" (get-in values [4 :tree 3 2])))
    (is (= "+2 ±1 ∿3" (get-in values [5 :tree 4 2])))
    (is (= "vs review: +2 ±1 ∿3" (get-in values [5 :tree 4 1 :title])))
    (is (true? (get-in values [6 :tree 4 1 :hidden])))
    (is (= [{:kind "toggle-diff-lens" :value "missing"}]
           (get-in values [7 :requests])))))


(deftest explorer-function-row-presentation-matches-jvm-and-browser
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-explorer/fns.edn")))
        definitions (conj definitions {:name :row-tree :parent :get
                                       :args {:coll :explorer-toolbar-view :key {:value :tree}}})
        {:keys [graph impls ids]} (map-fixture definitions)
        row {:name "demo" :secret true :secret-path "/demo" :service true :service-state "running"
             :app true :app-hosts "example.test" :type true :test true :test-status "failed"
             :test-error "oops" :failed 2 :type-errors 1 :lint 3 :effects "io, time"}
        marker (fn [css-class title hidden glyph]
                 [:span {:class css-class :title title :hidden hidden} glyph])]
    (assert-differential!
      graph impls ids
      [{:entry :row-tree
        :inputs {:inputs {:surface "row" :row row :selected {} :counts {} :failed 0
                          :authenticated false :apps-available false :fx false}}
        :expected [:span {:class "gd-explorer-row"}
                   (marker "secret-lock-icon" "Secret — value lives in the vault, never in the graph DB" false "🔒")
                   (marker "fn-kind-marker kind-marker-service svc-running" "Service — running" false "⚙")
                   (marker "fn-kind-marker kind-marker-app" "App — served at example.test" false "▣")
                   (marker "fn-kind-marker kind-marker-type" "Type" false "T")
                   (marker "fn-kind-marker kind-marker-test test-failed" "Test — failed: oops" false "●")
                   (marker "fn-kind-marker kind-marker-failed" "2 unresolved failed runs" false "✕2")
                   (marker "fn-kind-marker kind-marker-type-error" "1 type error" false "⚠1")
                   (marker "fn-kind-marker kind-marker-lint" "3 lint findings — see the Lint tab or the Inspector" false "⚐3")
                   (marker "fn-kind-marker kind-marker-fx" "Effects: io, time" false "fx")
                   [:span {:class "name"} "demo"]
                   (marker "secret-path" "Secret vault path" false "/demo")]}])))


(deftest explorer-namespace-presentation-matches-jvm-and-browser
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-explorer/fns.edn")))
        definitions (conj definitions {:name :namespace-tree :parent :get
                                       :args {:coll :explorer-toolbar-view :key {:value :tree}}})
        {:keys [graph impls ids]} (map-fixture definitions)
        input (fn [projection]
                {:inputs {:surface "namespace" :namespace projection :selected {} :counts {}
                          :failed 0 :authenticated false :apps-available false :fx false}})
        ordinary {:name "demo" :expanded false :pseudo false :count 0
                  :type-errors 0 :failed 0 :lint 0}
        root {:name "(primitives)" :expanded true :pseudo true :count 512
              :type-errors 1 :failed 2 :lint 3}]
    (assert-differential!
      graph impls ids
      [{:entry :namespace-tree :inputs (input ordinary)
        :expected [:span {:class "gd-explorer-namespace"}
                   [:span {:class "ns-arrow collapsed"} "▶"]
                   [:span {:class "ns-label"} "demo"] nil nil nil nil]}
       {:entry :namespace-tree :inputs (input (assoc ordinary :expanded true))
        :expected [:span {:class "gd-explorer-namespace"}
                   [:span {:class "ns-arrow"} "▼"]
                   [:span {:class "ns-label"} "demo"] nil nil nil nil]}
       {:entry :namespace-tree :inputs (input root)
        :expected [:span {:class "gd-explorer-namespace"}
                   [:span {:class "ns-arrow"} "▼"]
                   [:span {:class "ns-label"
                           :title "Namespace-less entities — the boot-seeded primitive types, plus any top-level fn"}
                    "(primitives)"]
                   [:span {:class "ns-count"} 512]
                   [:span {:class "ns-type-error-chip" :title "1 type error in this namespace"} "⚠ 1"]
                   [:span {:class "ns-problem-chip ns-failed-chip" :title "2 unresolved failed runs in this namespace"} "✕ 2"]
                   [:span {:class "ns-problem-chip ns-lint-chip" :title "3 fns with lint findings in this namespace"} "⚐ 3"]]}])))


(deftest explorer-filter-choice-presentation-matches-jvm-and-browser
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-explorer/fns.edn")))
        definitions (conj definitions {:name :filter-tree :parent :get
                                       :args {:coll :explorer-toolbar-view :key {:value :tree}}})
        {:keys [graph impls ids]} (map-fixture definitions)
        input (fn [surface projection]
                {:inputs {:surface surface :filter projection :selected {} :counts {}
                          :failed 0 :authenticated false :apps-available false :fx false}})]
    (assert-differential!
      graph impls ids
      [{:entry :filter-tree
        :inputs (input "filter-chip" {:axis "uses" :name "core.const" :selected true :missing true})
        :expected [:span {:class "gd-filter-chip-body"}
                   [:span {:class "kind-label"} "⚠ uses core.const"]
                   [:span {:class "gd-filter-chip-x" :aria-hidden "true"} "×"]]}
       {:entry :filter-tree
        :inputs (input "filter-option" {:axis "effect" :name "io" :selected false :missing false})
        :expected [:span {:class "gd-filter-option-body"} "☐ io"]}
       {:entry :filter-tree
        :inputs (input "filter-option" {:axis "restore" :name "core.old" :selected false :missing false})
        :expected [:span {:class "gd-filter-option-body"} "↺ core.old"]}
       {:entry :filter-tree
        :inputs (input "filter-option" {:axis "uses-picker" :name "pick a fn" :selected false :missing false})
        :expected [:span {:class "gd-filter-option-body"} "+ pick a fn"]}])))


(deftest explorer-string-enum-lookups-use-zipmap
  ;; A literal map's string keys become keywords when fn-defs are stored in PG.
  ;; These dictionaries are looked up with browser-provided string enum values.
  (let [definitions (:fns (edn/read-string (slurp "resources/packages/app/ui-explorer/fns.edn")))
        by-name (into {} (map (juxt :name identity)) definitions)
        literal-string-map? (fn [source]
                              (let [value (get-in source [:args :value :value])]
                                (and (= :const (:parent source))
                                     (map? value)
                                     (some string? (keys value)))))
        offending (for [{:keys [name parent args]} definitions
                        :when (= :get parent)
                        :let [coll (:coll args)]
                        :when (or (and (keyword? coll)
                                       (literal-string-map? (get by-name coll)))
                                  (and (map? coll) (literal-string-map? {:parent :const
                                                                         :args {:value coll}})))]
                    name)]
    (is (empty? offending) (str "String-keyed enum maps cannot be :const lookup sources: " offending))
    (doseq [[name expected-keys] [[:_explorer-filter-prefixes
                                   ["namespace" "exclude" "uses" "effect" "unused" "name" "view"]]
                                  [:_explorer-filter-request-kinds
                                   ["remove-namespace" "remove-exclude" "remove-uses" "remove-effect"
                                    "remove-unused" "remove-name" "remove-view" "select-namespace"
                                    "restore-exclude" "select-effect" "select-view" "select-unused" "pick-uses"
                                    "clear-view" "apply-device-view" "apply-graph-view" "delete-device-view"
                                    "edit-graph-view" "open-graph-view" "save-device-view" "save-graph-view"
                                    "toggle-diff-lens"]]]]
      (is (= :zipmap (:parent (get by-name name))) (str name " must retain string keys through PG"))
      (is (= expected-keys (get-in by-name [name :args :keys]))))))


(deftest stored-const-of-callback-has-no-browser-proof-and-export-rejects-it
  (let [callback-type [:fn {} :int #{} #{:jvm-server :browser-main}]
        primitives [{:name :const :namespace "core.logic"
                     :args {:value {:type callback-type}} :return-type callback-type}
                    {:name :add :namespace "core.arithmetic"
                     :args {:nums {:type [:list :int]}} :return-type :int}]
        definitions [{:name :callback :parent :add :args {:nums [1]}}
                     {:name :boxed-callback :parent :const :args {:value :callback}}]
        fixture (graph-of primitives definitions)]
    (doseq [{name :name :as primitive} primitives]
      (registry/record-rich-types! name (assoc primitive :impl (fn [_ _] nil))))
    (doseq [definition definitions]
      (check/check-fn-def! (assoc definition :namespace "preview")))
    (is (= #{:jvm-server :browser-main}
           (:execution (registry/rich-type-of :callback))))
    (is (= :unknown (:execution (registry/rich-type-of :boxed-callback))))
    (is (= :callable-binding (:reason (failure #(export-fixture fixture :boxed-callback)))))))


(deftest assoc-fn-retains-a-static-callable-without-invoking-it
  (let [primitives (conj primitive-defs
                         {:name :assoc :namespace "core.collections"
                          :args {:map {:type [:map :keyword :any]} :key {:type :keyword}
                                 :value {:type :any}} :return-type [:map :keyword :any]})
        fixture (graph-of primitives
                          [{:name :callback :parent :const :lambda-params [:input]
                            :args {:value {:as :input :type :text}}}
                           {:name :record :parent :assoc
                            :args {:map {} :key {:value :view}
                                   :value {:ref :callback :type [:fn {:input :text} :text]}}}])
        plan (export-fixture fixture :record)
        entry (function-entry plan (get-in fixture [:ids :record]))
        value (first (filter #(= "value" (:name %)) (:args entry)))
        script (str "const g=require('./resources/packages/app/ui-preview/browser-runtime.js');"
                    "let s='';process.stdin.on('data',x=>s+=x);process.stdin.on('end',()=>{"
                    "const r=g.createRuntime(JSON.parse(s)).run('view');"
                    "process.stdout.write(g.invoke(r.get(g.keyword('view')),'changed binding'));});")
        result (sh/sh "node" "-e" script :in (json/generate-string plan))]
    (is (= "closure" (get-in value [:expr :kind])))
    (is (= ["input"] (get-in value [:expr :lambdaParams])))
    (is (zero? (:exit result)) (:err result))
    (is (= "changed binding" (:out result)))))


(deftest retained-server-query-is-terminal-and-cannot-feed-a-sync-consumer
  (let [server-id (ids/fn-id "core.system" :server-call)
        server-slot (ids/slot-id server-id :func)
        primitives (into primitive-defs
                         [{:name :server-call :namespace "core.system"
                           :args {:func {:type [:fn {:input :text} :text]} :arg {:type :text}}
                           :return-type :text}
                          {:name :assoc :namespace "core.collections"
                           :args {:map {:type [:map :keyword :any]} :key {:type :keyword} :value {:type :any}}
                           :return-type [:map :keyword :any]}])
        {:keys [graph ids]} (graph-of primitives
                                      [{:name :server-target :parent :const :args {:value "server-only"}}
                                       {:name :query :parent :server-call :lambda-params [:input]
                                        :args {:func {:ref :server-target} :arg {:as :input}}}
                                       {:name :record :parent :assoc
                                        :args {:map {} :key {:value :query}
                                               :value {:ref :query :type [:fn {:input :text} :text]}}}
                                       {:name :sync-consumer :parent :const :args {:value {:ref :query}}}])
        opts {:allow-fn? (constantly true)
              :server-descriptors {[(get ids :query) server-slot] {:token "opaque"}}}
        original-op capabilities/browser-op
        original-slot? capabilities/browser-callable-slot?]
    (with-redefs [capabilities/browser-op (fn [id] (if (= id server-id) "server-call" (original-op id)))
                  capabilities/browser-callable-slot? (fn [id] (or (= id server-slot) (original-slot? id)))]
      (let [plan (browser/export-plan graph {} {:root (get ids :record)} opts)
            query (function-entry plan (get ids :query))]
        (is (some #(= "server" (get-in % [:expr :kind])) (:args query)))
        (is (not-any? #(= (str (get ids :server-target)) (:id %)) (:functions plan))))
      (is (= :nested-server-call
             (:reason (failure #(browser/export-plan graph {} {:root (get ids :sync-consumer)} opts))))))))
