(ns ^:serial graphden.input.public-cells-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.env-writer-open-test :as fixture]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-public-cells :as cells]
    [graphden.input.source-scope :as scope]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]))


(defn- programs
  []
  (let [{:keys [entry root prepared signatures impls result] :as sample} (fixture/fixture [:list :text])
        plans (into [] (keep #(when-let [receipt (:public-receipt %)] (cells/plan (:source entry) root receipt)))
                    (get-in entry [:captured-inputs :anchors]))
        candidate (-> entry (assoc-in [:captured-inputs :public-cells] plans)
                      (assoc :proposed (source/captured-input-proposal
                                         (get-in entry [:captured-inputs :baseline :proposed])
                                         (get-in entry [:captured-inputs :anchors])
                                         (get-in entry [:captured-inputs :readers]) plans)))
        original (assoc prepared :graphden.input.source-legacy-readers/frozen-roots signatures)
        checked (first (:definitions (source/verify-module {:definitions [candidate]} original)))
        _ (is (= :authored-source-equivalent (:verification checked)) (pr-str (:blockers checked)))
        package (assoc-in (:package result) [:closure-baselines root] checked)
        get-id (ids/fn-id "core.collections" :get)
        get-calls (atom 0)
        impls (update impls get-id (fn [impl] (fn [args ctx] (swap! get-calls inc) (impl args ctx))))
        normal (execution/compile-package package root signatures impls)
        cold (fixture/runtimes (assoc sample :impls impls :result (assoc result :package package)))
        skipped (fixture/runtimes (assoc sample :root (:skip sample) :impls impls :result (assoc result :package package)))
        legacy-module {:namespace (get-in entry [:source :namespace]) :fns [(dissoc (:source entry) :namespace :source-file)]}
        staged-text (pr-str (assoc legacy-module :input-format 2 :fns [(dissoc (:proposed checked) :namespace :source-file)]))
        staged (execution/compile-staged-module package root signatures impls
                                                {:legacy-module legacy-module :bytes (String/.getBytes ^String staged-text "UTF-8")
                                                 :sha256 (ids/digest-hex "SHA-256" staged-text) :visible-fn-ids (set (keys (:declarations package)))})
        original-package (update (:package result) :closure-baselines dissoc root)
        scoped (#'snapshot/scoped-analysis original-package root signatures (#'snapshot/plan-entry original-package root))
        capture (scope/owner-value-input (:entry scoped) (:paths scoped) (:context scoped) (:analyze scoped))
        resolved (get-in checked [:legacy-leaf :public-cells])
        capture (assoc capture :public-cells resolved :readers (cells/materialized-readers root (:readers capture) resolved))]
    (is (nil? (scope/verify-captured-inputs (:before capture) (:analysis normal) capture)))
    (assoc sample :checked checked :context original :get-calls get-calls :capture capture
           :normal-program normal :skip-invokes [(:normal skipped) (:cold skipped)] :invokes [(:invoke normal) (:cold cold) (:invoke staged)])))


(deftest optional-public-values-use-one-ordinary-cell-through-staged-and-cold
  (let [{:keys [invokes calls get-calls]} (programs)]
    (doseq [invoke invokes [args expected] [[{} [[[nil] [nil] [nil]]]]
                                            [{:seed ["x" "y"]} [[["x" "y"] ["x" "y"] ["x" "y"]]
                                                                [["x" "y"] ["x" "y"] ["x" "y"]]]]]]
      (reset! calls 0) (reset! get-calls 0)
      (is (= expected (vec (invoke args {}))))
      (is (= 1 @calls)) (is (<= @get-calls 1)))
    (doseq [invoke invokes bad [nil false ["x" 1]]]
      (is (thrown? clojure.lang.ExceptionInfo (vec (invoke {:seed bad} {})))))))


(deftest generated-cells-do-not-authorize-changed-source-or-missing-original-guards
  (let [{:keys [checked context normal-program capture]} (programs)
        verify #(first (:definitions (source/verify-module {:definitions [%]} context)))
        field (get-in checked [:captured-inputs :public-cells 0 :field])]
    (doseq [bad [(assoc-in checked [:captured-inputs :public-cells 0 :present-type] :any)
                 (assoc-in checked [:proposed :bind field 1 :bind :coll] [:value {:not-empty true}])
                 (update-in checked [:proposed :bind] dissoc [field :raw])]]
      (is (not= :authored-source-equivalent (:verification (verify bad)))))
    (let [cell (first (get-in checked [:legacy-leaf :public-cells]))
          definition (assoc (:helper-source cell) :fn-id (:helper-id cell))
          name (keyword (:namespace definition) (clojure.core/name (:name definition)))
          original (-> context (update :fn-defs conj definition)
                       (assoc-in [:defs-by-name name] definition)
                       (assoc-in [:name->id name] (:helper-id cell)))]
      (is (not= :authored-source-equivalent
                (:verification (first (:definitions (source/verify-module {:definitions [checked]} original)))))))
    (let [after (:analysis normal-program)
          old (set (:obligations (:before capture)))
          check (first (filter #(and (old %) (not= :any (:expected-type %))) (:obligations after)))]
      (is (some? check))
      (is (thrown? clojure.lang.ExceptionInfo
            (scope/verify-captured-inputs (:before capture)
                                          (update after :obligations #(remove #{check} %)) capture))))))


(deftest opaque-cell-presence-requires-the-typed-source-and-exact-helper
  (let [{:keys [normal-program capture]} (programs)
        after (:analysis normal-program)
        [plan] (:public-cells capture)
        scope [(:fn-id after) [(get-in plan [:writer-row :id])]]
        raw (get-in plan [:raw-projection :row :target-path])
        source (get-in plan [:raw-projection :row :projection-path])]
    (doseq [changed [(assoc-in after [:scopes (second scope) :bindings [scope raw] :reference :actual-type] :any)
                     (update-in after [:scopes (second scope) :bindings] dissoc [scope raw])
                     (assoc-in after [:scopes (second scope) :signature :graphden.input.signatures/optional-identity :type] :any)
                     (update-in after [:scopes [] :configured-contract :fields]
                                (fn [fields] (mapv #(if (= source [(:id %)]) (assoc % :type :any) %) fields)))]]
      (is (false? (cells/retained? changed [plan]))))))


(deftest an-unused-optional-cell-does-not-force-a-bad-leaf-or-producer
  (let [{:keys [skip-invokes calls get-calls]} (programs)]
    (doseq [invoke skip-invokes]
      (reset! calls 0) (reset! get-calls 0)
      (is (= "skipped" (invoke {:ignored {:seed ["x" 1]}} {})))
      (is (zero? @calls)) (is (zero? @get-calls)))))
