(ns graphden.input.offline-retry-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.ir :as ir]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.input.offline-retry :as retry]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]))


(deftest step-parameters-require-both-the-original-function-and-its-event
  (let [id (ids/fn-id "core.concurrency" :_retry-step)
        event (random-uuid)
        source {:fn [{:id id}] :fn-version [{:id event :fn-id id}]}
        change #(assoc % :input-type-fn-id (migration/derived-id :input-type id) :lambda-params ["input" "self"])
        plan {:mapping {:retry-step event} :changes (update-vals source #(mapv change %))}]
    (is (= id (retry/verified-step source plan)))
    (is (nil? (retry/verified-step source (dissoc plan :mapping))))
    (doseq [path [[:mapping :retry-step] [:changes :fn 0 :lambda-params] [:changes :fn-version 0 :input-type-fn-id]]]
      (is (thrown? clojure.lang.ExceptionInfo (retry/verified-step source (assoc-in plan path (random-uuid))))))))


(deftest projected-nullary-requires-the-actual-checked-result-and-effects
  (let [id (random-uuid)
        address [[id [(random-uuid)]] [(random-uuid)]]
        source [[id []] [(random-uuid)]]
        expressions {address {:op :read :source source} source {:op :closure}}
        closures {source {:parameters []}}
        actual [:fn {} :text #{:db} #{:jvm-server}]
        reference {:mode :graph-callable :actual-type actual :callable-type actual :capture-resolved? true}
        valid? (fn [ref expected]
                 (#'ir/projected-nullary? {:scopes {[] {:bindings {source {:reference ref}}}}}
                                          expressions closures address expected))]
    (is (valid? reference [:fn {} :text :any :unknown]))
    (is (not (valid? reference [:fn {} :int :any :unknown])))
    (is (not (valid? reference [:fn {} :text #{} :unknown])))
    (is (not (valid? (dissoc reference :capture-resolved?) actual)))
    (is (not (valid? (assoc reference :mode :value) actual)))))


(deftest installed-callback-parameters-survive-storage-without-changing-birth
  (doseq [[owner params] [[(ids/fn-id "core.concurrency" :_retry-step) ["input" "self"]]
                          [(ids/fn-id "app.server" :_metrics-prometheus-handler) []]]]
    (let [branch (random-uuid)
          event (random-uuid)
          source {:fn [{:id owner :lambda-params nil}]
                  :fn-version [{:id event :fn-id owner :branch-id branch :created-at 1 :lambda-params nil}]}
          stamp {:id (random-uuid) :branch-id branch :created-at 2}
          plan {:changes (update-vals source #(mapv (fn [row] (assoc row :input-type-fn-id (migration/derived-id :input-type owner))) %))}
          activated (revisions/activate-function plan stamp owner :lambda-params params)
          version (first (get-in activated [:additions :fn-version]))
          result (cond-> activated
                   (seq params) (assoc :mapping {:retry-step event :retry-step-activation (:id version)}))
          edits (fn [entity] (first (#'offline/editable-function-fields result entity (get-in result [:changes entity]) source)))]
      (is (= params (:lambda-params (edits :fn))))
      (is (nil? (:lambda-params (edits :fn-version))))
      (is (= [2 params] ((juxt :created-at :lambda-params) version)))
      (is (nil? (revisions/activate-function plan (assoc stamp :created-at 1) owner :lambda-params params)))
      (when (seq params)
        (is (thrown? clojure.lang.ExceptionInfo
              (retry/verified-step source (assoc-in result [:mapping :retry-step-activation] (random-uuid)))))))))
