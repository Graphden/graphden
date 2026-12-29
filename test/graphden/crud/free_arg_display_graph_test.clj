(ns ^:integration ^:serial graphden.crud.free-arg-display-graph-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.structured-run :as run]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.installed-stock :as installed]))


(def ^:dynamic *graph* nil)


(use-fixtures :once
  (setup/create-container-fixture)
  (fn [f]
    (let [graph (setup/bootstrap-crud-graph-from-golden!*
                  "free-arg-display" ["core" "web"])]
      (binding [*graph* graph]
        (try (f) (finally (setup/close-graph! graph)))))))


(defn- display
  [fn-id]
  (installed/execute-with-named-args (:ctx *graph*) (ids/fn-id "web.crud" :free-arg-entries)
                                     {:fn-id fn-id}))


(deftest public-holes-retain-canonical-identities-and-requiredness-test
  (let [target (ids/fn-id "core.collections" :get)
        rows (display target)
        by-name (into {} (map (juxt :name identity)) rows)]
    (is (= #{:coll :key :default} (set (keys by-name))))
    (is (= (run/public-free-slots (:ctx *graph*) target)
           (into {} (map (juxt :name :slot-id)) rows)))
    (is (true? (get-in by-name [:default :optional?])))
    (is (false? (get-in by-name [:coll :optional?])))
    (is (every? false? (map :captured? rows)))
    (is (every? nil? (map :via rows))))
  (let [rows (display nil)]
    (is (= [] rows))
    (is (vector? rows)))
  (is (= {:entries [] :via-names {}} (run/free-arg-facts {} nil))))


(deftest editor-shows-the-public-name-and-omits-bound-inputs-test
  (let [{:keys [ctx storage]} *graph*
        floor (ids/fn-id "core.arithmetic" :floor)
        number (ids/slot-id floor :number)
        exposed (:id (setup/create-composed-fn! storage "free-policy-root" floor))
        bound (:id (setup/create-composed-fn! storage "free-policy-bound" floor))]
    (setup/create-input! storage exposed [number] {:public-name "amount" :value-present false})
    (setup/create-input! storage bound [number] {:expression-kind "value" :value-present true :value 4})
    (is (= {:amount number} (run/public-free-slots ctx exposed)))
    (is (= [{:name :amount :slot-id number :optional? false :captured? false :via nil}]
           (display exposed)))
    (is (= {} (run/public-free-slots ctx bound)))
    (is (= [] (display bound)))))


(deftest display-joins-one-fact-batch-with-explicit-false-flags-test
  (let [slot (random-uuid) target (random-uuid) calls (atom 0)]
    (with-redefs [run/free-arg-facts
                  (fn [_ _]
                    (swap! calls inc)
                    {:entries [{:ext-name :outer :slot-id slot :optional? true
                                :captured? nil :via target}]
                     :via-names {target "target"}})]
      (let [rows (display (random-uuid))]
        (is (= [{:name :outer :slot-id slot :optional? true :captured? false :via "target"}]
               rows))
        (is (vector? rows))
        (is (= slot (get-in rows [0 :slot-id]))))
      (is (= 1 @calls)))))
