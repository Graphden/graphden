(ns graphden.input.offline-view-save-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-view-save :as save]
    [graphden.packages.records.ids :as ids]))


(deftest only-replace-the-generated-parser-membership-with-its-matching-version
  (let [handler (ids/fn-id "app.views" :api-view-save-handler)
        parser (ids/fn-id "app.views" :_view-save-command)
        owner (ids/fn-id "app.views" :save-explorer-view)
        input (random-uuid)
        raw (random-uuid)
        request (random-uuid)
        port {:id (random-uuid) :fn-id input :slot-id raw :position 3}
        version (assoc port :id (random-uuid) :fn-slot-id (:id port))
        idx {:fns {handler {:input-type-fn-id input} parser {:input-type-fn-id parser} owner {:input-type-fn-id owner}}
             :members {input [port] parser [{:slot-id raw}] owner [{:slot-id request}]}
             :fields {raw {:name "request"} request {:name "request"}}}
        plan {:additions {:fn-slot [port] :fn-slot-version [version]}}]
    (is (= {:fn-slot [] :fn-slot-version []} (:additions (#'save/typed-handler plan idx))))
    (doseq [[k v] [[:fn-id (random-uuid)] [:deleted-at (java.util.Date.)] [:slot-id request] [:position 1] [:input-default {:value nil}]]]
      (is (thrown? clojure.lang.ExceptionInfo
            (#'save/typed-handler (assoc-in plan [:additions :fn-slot-version 0 k] v) idx))))))


(deftest saved-view-ports-wait-for-their-nested-list-operand
  (let [[root owner input slot edge child] (repeatedly 6 random-uuid)
        event (fn [t] {:id (random-uuid) :branch-id root :created-at (java.util.Date. t) :expression-kind "ref"})
        early (event 1)
        late (event 2)
        row {:id (random-uuid) :scope-path [edge child] :target-path [slot]}
        ctx {:root root :target {:fns {owner {:input-type-fn-id input}}}
             :member-events {} :origins {} :projected {edge [early] child [late]}}
        build #(#'save/reader-frame % owner [slot] 2 [row] early)
        frame (build ctx)]
    (is (= late (get-in frame [:adapter-stamps (:id row)])))
    (is (= 2 (get-in frame [:members 0 :position])))
    (doseq [changed [(update ctx :projected dissoc child)
                     (assoc-in ctx [:projected edge] [early late])
                     (assoc-in ctx [:origins [[owner [edge child]] [slot]]] (random-uuid))
                     (assoc-in ctx [:member-events (ids/fn-slot-id input slot)] [early])]]
      (is (thrown? clojure.lang.ExceptionInfo (build changed))))))


(deftest normalized-view-domain-retains-its-own-birth
  (let [id (random-uuid)
        stamp {:id (random-uuid) :branch-id (random-uuid) :created-at (java.util.Date.)
               :change-id (random-uuid) :change-revision 7}
        domain {:id id :constraint [:union :jsonb :keyword :uuid]}
        install #(#'save/add-domain % {} domain stamp)
        result (install {:additions {:fn [] :fn-version []}})
        version (first (get-in result [:additions :fn-version]))]
    (is (= id (:fn-id version)))
    (is (= (dissoc stamp :id) (select-keys version (keys (dissoc stamp :id)))))
    (is (= (:constraint domain) (:constraint version)))
    (is (thrown? clojure.lang.ExceptionInfo (install result)))))
