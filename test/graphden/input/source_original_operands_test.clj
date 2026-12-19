(ns ^:serial graphden.input.source-original-operands-test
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
    [graphden.input.source-certification :as cert]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-original-operands :as operands]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-snapshot :as snap]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.native-packages :as native-packages]
    [graphden.types.core :as types]))


(defn- feedback-forms
  []
  (into [] (mapcat (fn [[path names]] (fixtures/declarations (str "packages/" path "/fns.edn") names)))
        [["core/refinements" #{:keyword-map}] ["core/collections" #{:get :first}]
         ["core/logic" #{:coalesce}] ["storage/pg" #{:pg-query}]
         ["app/feedback" #{:_fb-count-row :_fb-count-n :_fb-recent-total}]]))


(defn- staged-program
  [package owner roots impls entry]
  (let [module {:namespace "app.feedback" :fns [(dissoc (:source entry) :namespace :source-file)]}
        source (pr-str (assoc module :input-format 2 :fns [(dissoc (:proposed entry) :namespace :source-file)]))]
    (execution/compile-staged-module package owner roots impls
                                     {:legacy-module module :bytes (String/.getBytes ^String source "UTF-8")
                                      :sha256 (ids/digest-hex "SHA-256" source)
                                      :visible-fn-ids (set (keys (:declarations package)))})))


(deftest original-value-operand-retains-its-native-type-and-inline-identity
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})
            types/*type-aliases-override* (atom {:keyword-map [:map :keyword :any]})]
    (let [forms (feedback-forms)
          observed (atom [])
          db-result (atom nil)
          implementations (assoc (select-keys (:base-fn-defs (native-packages/load-native ["core"])) [:first :get :coalesce])
                                 :pg-query {:impl (fn [args _]
                                                    (rt/resolve-arg args :hsql)
                                                    (swap! observed conj :query)
                                                    (@db-result))})
          natives (into {} (keep (fn [{:keys [name] :as f}] (when-let [impl (implementations name)] [name (merge f impl)]))) forms)
          _ (doseq [[name f] natives] (registry/record-rich-types! (ids/fn-id (:namespace f) name) name f))
          prepared (parse/prepare-module forms {} {})
          rows (parse/parse-prepared-module prepared)
          grouped (group-by :kind rows)
          raw {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped) :bindings (:binding grouped)
               :list-items (:binding-list-item grouped)}
          graph (lookups/build-lookups raw)
          roots (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          impls (into {} (map (fn [[name f]] [(ids/fn-id (:namespace f) name) (:impl f)])) natives)
          owner (ids/fn-id "app.feedback" :_fb-recent-total)
          old (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
          original #(interface/execute-with-named-args {:compiled-registry (atom old) :graph-cache (atom raw)} owner {})
          index (routes/origin-cell-index graph owner)
          {:keys [reader origin]} (first (:reads index))
          native-slot (ids/slot-id (ids/fn-id "core.collections" :first) :coll)
          {:keys [binding]} (first (get-in index [:initializers origin]))
          read-contract (fn [index roots reader slot] ((operands/original-reader index roots) reader slot))
          producer-base (ids/fn-id "storage.pg" :pg-query)
          actual (atom nil)
          prove operands/retained-read?
          result (with-redefs [operands/retained-read?
                               (fn [& args] (let [accepted (apply prove args)] (when accepted (reset! actual args)) accepted))]
                   (cert/verify-plan prepared forms {:legacy-graph graph} roots))
          package (:package result)
          entry (get-in package [:closure-baselines owner])]
      (is (:complete? index))
      (is (some? @actual))
      (when-let [[original before after certificates prior replacement] @actual]
        (let [address (:address prior)
              scope-path (second (:scope prior))
              check #(prove original before % certificates prior %2)]
          (is (false? (boolean (check (assoc-in after [:scopes scope-path :bindings address :reference :actual-type]
                                                (:expected-type replacement)) replacement))))
          (is (false? (boolean (check after (assoc replacement :additional-types [:text])))))
          (is (false? (boolean (check after (assoc replacement :expected-type :any)))))
          (is (false? (boolean (check (assoc-in after [:scopes scope-path :signature-source :root-entry :effects] #{:io}) replacement))))
          (is (false? (boolean (check (assoc-in after [:scopes scope-path :bindings address :reference :source]
                                                [[owner []] [(random-uuid)]]) replacement))))))

      (is (= (:id binding) (:id (read-contract index roots reader native-slot))))
      (is (nil? (read-contract index roots (assoc reader :uses []) native-slot)))
      (is (nil? (read-contract index roots (assoc reader :slot-id (random-uuid)) native-slot)))
      (is (nil? (read-contract (assoc-in index [:graph :slot-map native-slot :type-fn-id] (random-uuid)) roots reader native-slot)))
      (is (nil? (read-contract index (assoc-in roots [producer-base :fn-id] (random-uuid)) reader native-slot)))
      (is (nil? (read-contract index (assoc-in roots [producer-base :return] 'private-return) reader native-slot)))
      (is (nil? (read-contract index (assoc-in roots [producer-base :physical-abi :return-type-id] (random-uuid)) reader native-slot)))
      (is (nil? (read-contract (assoc-in index [:initializers origin] [(assoc-in (first (get-in index [:initializers origin]))
                                                                                 [:binding :ref-fn-id] (random-uuid))])
                               roots reader native-slot)))
      (is (= :authored-source-equivalent (:verification entry)) (:blocked result))
      (when entry
        (let [tables (select-keys (:context (snap/freeze-invocation package owner roots)) [:fns :fields :members :bindings])
              trusted (into {} (map (fn [[id f]] [id {:signature (get roots id) :impl f}])) impls)
              runs [(execution/compile-package package owner roots impls) (staged-program package owner roots impls entry)
                    (compiled/compile-stored (context/build-context tables) owner trusted)]
              frames (into {} (map (fn [[target path _]] [path target])) (:original-frames index))]
          (is (= (:ref-fn-id binding) (get-in tables [:bindings (:id binding) :ref-fn-id])))
          (doseq [p runs]
            (is (= frames (update-vals (get-in p [:analysis :scopes]) :fn-id))))
          (doseq [invoke (cons original (map (fn [p] #((:invoke p) {} {})) runs))
                  [result rows effects] [[55 (constantly [{:n 55}]) [:query]] [0 (constantly []) [:query]]
                                         [0 (constantly [{:n nil}]) [:query]] [0 (constantly [{:n false}]) [:query]]
                                         [72 #(lazy-seq (swap! observed conj :head)
                                                        (cons {:n 72} (lazy-seq (swap! observed conj :tail) (list {:n 82}))))
                                          [:query :head]]]]
            (reset! db-result rows)
            (reset! observed [])
            (is (= result (invoke)))
            (is (= effects @observed)))
          (doseq [p runs]
            (reset! db-result #(lazy-seq (list {"extra" 66})))
            (is (= [{:path [0 0 :key] :code :type-mismatch}]
                   (try ((:invoke p) {} {}) nil (catch clojure.lang.ExceptionInfo e (:errors (ex-data e))))))))))))
