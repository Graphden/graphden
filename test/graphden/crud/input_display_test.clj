(ns graphden.crud.input-display-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.input-display :as display]
    [graphden.storage.tx :as tx]
    [graphden.tenancy.context :as tenancy]))


(defn- context
  []
  (let [storage (Object.)]
    {:storage storage :invalidation-count (atom 0)
     :input-display {:storage storage :entries (atom nil)}}))


(deftest display-is-local-to-the-current-read-policy-and-storage
  (let [ctx (context)
        n (atom 0)
        read! (fn [ctx] (display/read-display ctx :root #(vector (swap! n inc))))]
    (binding [tenancy/*seams-override* (atom {:unscoped-source-replay-policy {:generation (Object.)}})]
      (is (= [1] (read! ctx) (read! ctx)))
      (is (= [2] (read! (assoc ctx :storage (Object.)))))
      (is (= [3] (read! (assoc ctx :execute-guard identity))))
      (binding [tx/*transaction-context* {}]
        (is (= [4] (read! ctx))))
      (swap! (:invalidation-count ctx) inc)
      (is (= [5] (read! ctx) (read! ctx)))
      (swap! tenancy/*seams-override* assoc :browser-source-policy-fn identity)
      (is (= [6] (read! ctx)))
      (is (= [7] (read! ctx)))
      (swap! tenancy/*seams-override* dissoc :browser-source-policy-fn)
      (swap! tenancy/*seams-override* assoc-in [:unscoped-source-replay-policy :generation] (Object.))
      (is (= [8] (read! ctx))))))


(deftest invalidation-during-a-read-prevents-stale-publication
  (let [ctx (context)]
    (binding [tenancy/*seams-override* (atom {:unscoped-source-replay-policy {:generation (Object.)}})]
      (is (= [:old] (display/read-display ctx :root #(do (swap! (:invalidation-count ctx) inc) [:old]))))
      (is (= [:new] (display/read-display ctx :root (constantly [:new]))))
      (is (= [:new] (display/read-display ctx :root (constantly [:unexpected]))))
      (doseq [i (range 100)]
        (display/read-display ctx i (constantly [i])))
      (is (<= (count (second @(get-in ctx [:input-display :entries]))) 64)))))
