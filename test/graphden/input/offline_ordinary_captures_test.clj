(ns graphden.input.offline-ordinary-captures-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(deftest direct-capture-requires-the-archived-cell-and-parameter
  (let [[owner slot edge port callback override writer] (repeatedly 7 random-uuid)
        source [[owner []] [slot]]
        address [[owner []] [port]]
        claim {:owner owner :writer writer :override override :member {:slot-id slot}
               :reader {:edge edge :port port :callback callback :parameter :item}}
        capture {:role :capture :from [[owner [edge]] [slot]] :source source :via edge}
        policy {:address source :binding-id writer :type-override-fn-id override :status :checked :type-policy :accepted}
        analysis {:status :checked :closures {address {:parameters [:item] :captures [capture]}}
                  :scopes {[edge] {:fn-id callback} [] {:metadata-proofs {writer policy}}}}
        check #(#'ordinary/same-capture? % claim)]
    (is (check analysis))
    (is (not (check (assoc-in analysis [:closures address :parameters] [:name]))))
    (is (not (check (assoc-in analysis [:closures address :captures 0 :source] address))))
    (is (not (check (assoc-in analysis [:closures address :captures 0 :via] (random-uuid)))))
    (is (not (check (assoc-in analysis [:scopes [edge] :fn-id] (random-uuid)))))
    (is (not (check (assoc-in analysis [:scopes [] :metadata-proofs writer :type-policy] :rejected))))
    (is (not (check (update-in analysis [:scopes [] :metadata-proofs] dissoc writer))))
    (is (#'ordinary/same-capture? (update analysis :scopes dissoc []) (dissoc claim :override)))))


(deftest closed-input-needs-the-complete-projection-set
  (let [[edge child a b other slot port writer] (repeatedly 8 random-uuid)
        rows (mapv (fn [id]
                     {:scope-path [id] :target-path [slot] :expression-kind "projection"
                      :projection-scope-path [] :projection-path [port]}) [a b])
        claim {:writer writer :reads (mapv #(assoc % :scope-path [edge %2]) rows [a b])}
        collapse #(#'ordinary/closed-port {:by-id {edge {:ref-fn-id child}} :bindings {child %}} claim)
        moved (:reads (collapse rows))]
    (is (= 1 (count moved)))
    (is (= [[edge] [port]] ((juxt :scope-path :target-path) (first moved))))
    (is (= claim (collapse (pop rows))))
    (is (= claim (collapse (conj rows (assoc (first rows) :scope-path [other])))))
    (is (= claim (collapse (assoc-in rows [0 :projection-scope-path] [other]))))
    (is (= claim (collapse (assoc-in rows [1 :target-path] [other]))))))


(deftest lookup-default-follows-the-same-supplied-value-through-one-identity-use
  (let [forms [{:name :get :namespace "core.collections"
                :args {:coll :any :key :any :default :any} :return-type :any}
               {:name :const :namespace "core.logic" :args {:value :any} :return-type :any}
               {:name :fallback :namespace "fixture" :parent :const :args {:value {:as :value}}}
               {:name :replace-item :namespace "fixture" :parent :get
                :args {:coll {:value {:a 1}} :key {:as :value} :default :fallback}}]
        inspect (fn [defs modify]
                  (let [rows (group-by :kind (parse/parse-prepared-module (parse/prepare-module defs {} {})))
                        graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                                      :bindings (:binding rows) :list-items (:binding-list-item rows)})
                        owner (ids/fn-id "fixture" :replace-item)
                        port (ids/slot-id (ids/fn-id "core.collections" :get) :default)
                        writer (get-in graph [:binding-by-fn-slot [owner port]])]
                    (#'ordinary/lookup-readers graph owner (modify writer))))]
    (is (= 2 (count (inspect forms identity))))
    (is (nil? (inspect forms #(assoc % :id (random-uuid)))))
    (is (nil? (inspect forms #(assoc % :ref-fn-id (random-uuid)))))
    (is (nil? (inspect (assoc-in forms [2 :args :value] {:as :other}) identity)))
    (is (nil? (inspect (assoc-in forms [2 :args :value] {:value nil}) identity)))))


(deftest only-a-complete-literal-request-may-use-the-shared-parser-port
  (let [[edge field parser a b c] (repeatedly 6 random-uuid)
        physical (mapv #(hash-map :fn-id % :slot-id % :uses [edge %]) [a b c])
        port [[edge] [field] parser #{field}]
        history {::ordinary/parser {:reader (constantly port)}}
        literal {:value-present true}
        ports #(#'ordinary/capture-ports %1 {} %2 %3)]
    (is (= #{[[edge] [field] parser nil]} (ports history literal physical)))
    (is (= 2 (count (ports history literal (pop physical)))))
    (is (= 3 (count (ports history {:ref-fn-id a} physical))))
    (is (= 3 (count (ports history literal (assoc-in physical [0 ::ordinary/default-source?] true)))))
    (doseq [alternate [nil [[b] [field] parser #{field}]]]
      (let [changed (assoc-in history [::ordinary/parser :reader] #(if (= a (:fn-id %)) alternate port))]
        (is (= 3 (count (ports changed literal physical))))))))
