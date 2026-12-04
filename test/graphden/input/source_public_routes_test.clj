(ns ^:serial graphden.input.source-public-routes-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.interface :as interface]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as rt]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-public-routes :as public-routes]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.types.core :as types]))


(defn- staged
  [pkg root roots impls entry]
  (let [n (get-in entry [:source :namespace])
        module {:namespace n :fns [(dissoc (:source entry) :namespace :source-file)]}
        source (pr-str (assoc module :input-format 2 :fns [(dissoc (:proposed entry) :namespace :source-file)]))]
    (execution/compile-staged-module pkg root roots impls
                                     {:legacy-module module :bytes (String/.getBytes ^String source "UTF-8") :sha256 (ids/digest-hex "SHA-256" source)
                                      :visible-fn-ids (set (keys (:declarations pkg)))})))


(deftest original-list-reads-in-a-shared-producer
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (let [n "test.public.routed-read"
          id (partial ids/fn-id n)
          observed (atom [])
          consume (atom true)
          append-test (atom false)
          forms (into (into (vec (fixtures/declarations "packages/core/hof/fns.edn" #{:map}))
                            (fixtures/declarations "packages/core/refinements/fns.edn" #{:url}))
                      (map #(assoc % :namespace n))
                      [{:name :fixed-url :args {} :return-type :text}
                       {:name :other :args {:cache :url} :return-type :text}
                       {:name :items :args {} :return-type [:list :text]}
                       {:name :read :args {:value :any} :return-type :any}
                       {:name :choose :args {:values {:type [:list :any]}} :return-type :any}
                       {:name :pair :args {:item :any :left :any :right :any :extra :any :other :any} :return-type :any}
                       {:name :saw-tail :args {} :return-type :bool :effects #{:io}}
                       {:name :message-reader :parent :read :args {:value {:as :message}}}
                       {:name :producer :parent :choose :args {:values [:message-reader :saw-tail]}}
                       {:name :child-producer :parent :producer :args {:values [{:value false}]}}
                       {:name :left :parent :read :args {:value {:as :state}}}
                       {:name :right :parent :read :args {:value {:as :state}}}
                       {:name :extra :parent :read :args {:value {:as :state}}}
                       {:name :callback :parent :pair :lambda-params [:item] :args {:left :left :right :right :extra :extra :other :other}}
                       {:name :root :parent :map :args {:func :callback :coll :items :state {:ref :producer :type :any} :cache {:ref :fixed-url :type :url}}}])
          _ (sync/register-type-aliases! forms)
          native-impl {:fixed-url {:impl (fn [_ _] "https://example.invalid/")}
                       :other {:impl (fn [a _] (rt/resolve-arg a :cache))}
                       :items {:impl (fn [_ _] (if @consume ["a" "b"] []))}
                       :read {:impl (fn [a _] (rt/resolve-arg a :value))}
                       :pair {:impl (fn [a _] (mapv #(rt/resolve-arg a %) [:left :right :extra :other]))}
                       :choose {:impl (fn [a _] (swap! observed conj :choose) ((if @append-test vec first) (rt/resolve-arg a :values)))}
                       :saw-tail {:impl (fn [_ _] (swap! observed conj :tail) true)}}
          natives (into (select-keys @fixtures/web-base-definitions [:map])
                        (keep (fn [{:keys [name] :as d}] (when-let [f (native-impl name)] [name (merge f d)]))) forms)
          _ (doseq [[name d] natives] (registry/record-rich-types! (ids/fn-id (:namespace d) name) name d))
          prep (parse/prepare-module forms {} {})
          rows (parse/parse-prepared-module prep)
          rs (group-by :kind rows)
          raw {:fns (:fn rs) :slots (:slot rs) :fn-slots (:fn-slot rs) :bindings (:binding rs) :list-items (:binding-list-item rs)}
          g (lookups/build-lookups raw)
          legacy (eager/compile-all (assoc g :base-fns (registry/compute-base-fns-map natives)))
          original (fn [target in] (interface/execute-with-named-args {:compiled-registry (atom legacy) :graph-cache (atom raw)} target in))
          roots (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          impls (into {} (map (fn [[k f]] [(ids/fn-id (:namespace f) k) (:impl f)])) natives)
          trusted (into {} (map (fn [[k f]] [k {:signature (roots k) :impl f}])) impls)
          root (id :root)
          terminal (atom nil)
          prove public-routes/terminal-reader
          result (with-redefs [public-routes/terminal-reader (fn [& args] (let [r (apply prove args)] (when r (reset! terminal args)) r))]
                   (cert/verify-plan prep forms {:definitions [] :legacy-graph g} roots))
          pkg (:package result)
          entry (get-in pkg [:closure-baselines root])]
      (is (= :authored-source-equivalent (:verification entry)) (:blocked result))
      (is (some? @terminal))
      (when-let [[snap owner {:keys [graph route] :as candidate} index certify] @terminal]
        (let [[[_ path] [tail]] (:address (val route))
              at (pop path)
              builder (get-in graph [:scopes path :fn-id])
              fragment (get-in snap [:source-list-fragments builder])
              {:keys [owner-id target-id binding-id]} fragment
              parent (get-in graph [:scopes at :fn-id])
              fact (fn [snap candidate index]
                     (try (prove snap owner candidate index certify)
                          (catch clojure.lang.ExceptionInfo e
                            (when-not (= :input/list-builder (:type (ex-data e))) (throw e))
                            nil)))
              change #(assoc candidate :graph %)
              source (:row (fact snap candidate index))]
          (is (= [[owner (:scope-path source)] [tail]] [[owner (into (:prefix candidate) path)] (:target-path source)]))
          (is (= ["value" true []] ((juxt :expression-kind :value-present :value) source)))
          (is (not= (:id source) binding-id))
          (doseq [[changed-snap changed-route original]
                  [[(assoc-in snap [:source-list-fragments builder :builder-id] (random-uuid)) candidate index]
                   [(update-in snap [:source-list-fragments builder :items] #(vec (rseq %))) candidate index]
                   [(assoc-in snap [:bindings binding-id :ref-fn-id] (random-uuid)) candidate index]
                   [snap (change (assoc-in graph [:scopes at :signature-source :base-fn-id] (random-uuid))) index]
                   [snap (change (assoc-in graph [:scopes at :signature-source :root-entry :physical-abi :arguments :values :field-id] (random-uuid))) index]
                   [snap candidate (assoc-in index [:graph :slot-map target-id :type-fn-id] (random-uuid))]
                   [snap candidate (assoc-in index [:graph :binding-by-fn-slot [owner-id target-id] :list-append] false)]
                   [snap candidate (update index :original-frames disj [parent (:prefix candidate) []])]]]
            (is (nil? (fact changed-snap changed-route original))))
          (let [reader (first (:readers ((:source-public-input-readers snap) :message)))
                occurrence (first (filter #(= :message (:name (val %))) (get-in graph [:public-input :routes])))
                present (assoc candidate :route occurrence)]
            (is (public-routes/covered-public-reads? index #{:message} (set (:prefix candidate)) [{:readers [reader]}]))
            (is (not (public-routes/covered-public-reads? index #{:message} (set (:prefix candidate)) [])))
            (is (public-routes/original-route? snap present reader))
            (is (not (public-routes/original-route? snap present (assoc reader :fn-id (random-uuid)))))
            (is (not (public-routes/original-route? snap present (update reader :uses conj (random-uuid)))))
            (is (not (public-routes/original-route? (update snap :source-list-fragments dissoc builder) present reader))))))
      (when entry
        (let [graph (:context (snapshot/freeze-invocation pkg root roots))
              tables (select-keys graph [:fns :fields :members :bindings])
              runs [(execution/compile-package pkg root roots impls) (staged pkg root roots impls entry)
                    (compiled/compile-stored (context/build-context tables) root trusted)]]
          (let [terminal (some #(when (:list-terminal %) %) (get-in entry [:captured-inputs :readers]))
                proposal (:proposed entry)
                initializer (some #(when (= :cache (:source-field %)) %) (get-in entry [:captured-inputs :initializers]))
                local (id :root)
                lower source-context/lower-declarations]
            (is (= {:type :url} (get-in proposal [:configure [(:field initializer)]])))
            (let [pin (ids/fn-id "core.refinements" :url)
                  row (:row initializer)
                  physical [root (:slot-id initializer)]]
              (is (= pin (:type-override-fn-id row)))
              (is (= (:id row) (ids/binding-id root (:slot-id initializer))))
              (doseq [[key replacement] [[:type-override-fn-id (random-uuid)] [:ref-fn-id (random-uuid)] [:id (random-uuid)]]]
                (let [changed (assoc-in pkg [:legacy-graph :binding-by-fn-slot physical key] replacement)]
                  (is (= :configuration-evidence-required
                         (try (snapshot/freeze-invocation changed root roots) nil
                              (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))))
            (is (thrown? clojure.lang.ExceptionInfo (staged pkg root roots impls (assoc-in entry [:proposed :bind (:public-path terminal)] [:value [false]]))))
            (is (thrown? clojure.lang.ExceptionInfo (staged pkg root roots impls (update-in entry [:proposed :configure] dissoc [(:field initializer)]))))
            (let [forged (with-redefs [source-context/lower-declarations
                                       (fn [env definition]
                                         (let [[form rows] (lower env definition)]
                                           [form (mapv (fn [r]
                                                         (if (= (ids/slot-id local :message) (:id r))
                                                           (assoc r :source-slot-id (random-uuid)) r)) rows)]))]
                           (first (:definitions (source/verify-module {:definitions [entry]} (:prepared pkg)))))]
              (is (not= :authored-source-equivalent (:verification forged)))
              (is (= :owner-value-origin-mismatch (get-in forged [:blockers 0 :code])))))
          (doseq [invoke (cons (partial original root) (map (fn [p] #((:invoke p) % {})) runs))
                  [frame expected] [[{} nil] [{:message nil} nil] [{:message false} false] [{:message true} true]]]
            (reset! observed [])
            (is (= (repeat 2 [expected expected expected "https://example.invalid/"]) (vec (invoke frame))))
            (is (= [:choose] @observed))
            (reset! consume false)
            (reset! observed [])
            (is (= [] (vec (invoke frame))))
            (is (empty? @observed))
            (reset! consume true))
          (let [child (id :child-producer)
                entry (or (get-in pkg [:closure-baselines child])
                          (some #(when (= child (:identity %)) %) (get-in result [:plan :definitions])))
                frozen (:context (snapshot/freeze-invocation pkg child roots))
                programs [(execution/compile-package pkg child roots impls) (staged pkg child roots impls entry)
                          (compiled/compile-stored (context/build-context (select-keys frozen [:fns :fields :members :bindings])) child trusted)]]
            (reset! append-test true)
            (is (= [false true false] (original child {:message false})))
            (doseq [{:keys [analysis invoke]} programs]
              (let [routes (get-in analysis [:public-input :routes])
                    fields (filter #(= :input-field (:kind (val %))) routes)
                    frame (reduce (fn [m [path r]] (assoc-in m path (case (:name r) :message false :tail []))) {} fields)]
                (is (= [false true false] (invoke frame {})))
                (let [tail (first (keep (fn [[path r]] (when (= :tail (:name r)) path)) fields))]
                  (is (= [false true false :extra] (invoke (assoc-in frame tail [:extra]) {}))))))))))))
