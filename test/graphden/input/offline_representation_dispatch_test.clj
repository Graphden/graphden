(ns graphden.input.offline-representation-dispatch-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-representation-dispatch :as dispatch]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest preserve-local-forwarding
  (let [link (random-uuid)
        holder (random-uuid)
        field (random-uuid)
        source (random-uuid)
        edge {:scope-path [link] :target-path [field] :expression-kind "projection"
              :projection-scope-path [] :projection-path [field]}
        call (random-uuid)
        owner (random-uuid)
        receive (fn [parent edges]
                  (#'dispatch/receiver
                   {:target {:by-id {call {:ref-fn-id holder} link {:fn-id parent}} :bindings {holder edges}}}
                   owner source {:uses [call link] :slot-id field}))
        row (receive holder [edge])]
    (is (= [[call] [field] [] [source]] (mapv row [:scope-path :target-path :projection-scope-path :projection-path])))
    (is (nil? (receive owner [edge])))
    (is (nil? (receive holder [edge edge])))
    (doseq [change [{:projection-path [source]} {:projection-scope-path [link]}
                    {:scope-path [call]} {:target-path [source]} {:expression-kind "ref"}]]
      (is (nil? (receive holder [(merge edge change)]))))))


(deftest absent-execution-is-local-to-the-wrapper
  (let [field (random-uuid)
        ctx {:list-paths (delay {})
             :target {:fields {field {:id field :name "exec" :required true :source-slot-id (random-uuid)
                                      :type-fn-id (ids/fn-id "core.refinements" :nullable-keyword-map)}}}}
        routes (mapv (fn [n] {:scope-path [n] :target-path [field] :projection-path [field]}) [1 2])
        frame {:owner (random-uuid) :input (random-uuid) :members [{:slot-id field}] :routes routes}
        sites #{[:exec [[1] [field]]] [:exec [[2] [field]]]}
        project (fn [context proposal]
                  (with-redefs-fn {#'dispatch/supplied-sites (constantly sites)}
                    #(#'dispatch/optional-execution context proposal)))
        result (project ctx frame)
        member (first (:members result))
        copy (:slot-id member)]
    (is (not= field copy))
    (is (false? (get-in result [:slots copy :required])))
    (is (= {:value nil} (:input-default member)))
    (is (= [[copy] [copy]] (mapv :projection-path (:routes result))))
    (is (nil? (project (assoc-in ctx [:target :fields field :type-fn-id] (random-uuid)) frame)))
    (is (nil? (project (assoc-in ctx [:target :fields copy] {}) frame)))
    (is (nil? (project ctx (assoc-in frame [:routes 0 :scope-path] [3]))))
    (is (nil? (project ctx (assoc-in frame [:routes 0 :projection-path] [copy]))))))


(deftest historical-dispatch-requires-the-parent-to-fail-at-the-same-readers
  (let [sort-key (ids/fn-id "app.forms" :_dispatch-sort-key)
        failure {:type :compile/invalid-lambda-params :fn-id sort-key :declared [:pair] :unknown [:pair]}
        graph {:fn-map {:child {:parent-ids [:parent]}}}
        answer (fn [error] {:answers {:query {:error (ex-info "Incomplete callback" error)}}})
        checked (fn [error sites]
                  (with-redefs [routes/origin-cell-index
                                (fn [_ parent {:keys [value]}]
                                  (when (= :parent parent)
                                    (assoc (answer error) :readers-by-origin {{:value value} sites})))]
                    (#'dispatch/same-blocked-dispatch? graph :child (answer failure) #{:one :two})))]
    (is (checked failure #{:two :one}))
    (is (not (checked failure #{:one})))
    (is (not (checked (assoc failure :fn-id (random-uuid)) #{:one :two})))
    (is (not (checked (assoc failure :unknown []) #{:one :two})))))
