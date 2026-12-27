(ns graphden.input.offline-cleanup-callback-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as maps]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest usage-selectors-preserve-opposite-priorities-before-a-shared-fallback
  (let [[writer owner envelope call via where eq field] (repeatedly 8 random-uuid)
        query (ids/fn-id "web.crud" :ref-owner-bindings)
        fallback {:kind :writer :fn-id (ids/fn-id "app.secrets" :_delete-secret-usages)}
        select (fn [slot order source]
                 (let [id (migration/derived-id :archived-reference-query-target query [via] [slot])
                       link {:fn-id query :id id :scope-path [via] :target-path [slot]
                             :expression-kind "projection" :value-present false
                             :projection-scope-path [] :projection-path [source]}
                       trace {:steps [[[[call via] [slot]] id]] :address [[call] [field]]}]
                   (with-redefs-fn {#'maps/reader-address (constantly [[call via] [slot]])
                                    #'maps/forwarding-path (constantly trace)
                                    #'maps/read-fallback (constantly {:expression-kind "projection" :value-present false
                                                                      :projection-scope-path [] :projection-path [field]})}
                     #(#'maps/usage-selection {:rows {id link}} writer owner envelope
                                              {:reader {:slot-id slot} :keys order :fallback fallback}))))
        named (select where [:target-fn-id where] field)
        physical (select eq [eq :target-fn-id] field)
        keys-used #(mapv :value (subvec (:rows %) 2 4))]
    (is (= [:target-fn-id where] (keys-used named)))
    (is (= [eq :target-fn-id] (keys-used physical)))
    (is (= (:link named) (:link physical)))
    (is (not= (:forwarded named) (:forwarded physical)))
    (is (nil? (select eq [where :target-fn-id] field)))
    (is (nil? (select where [:target-fn-id where] (random-uuid))))))


(deftest branch-default-needs-both-keys-in-each-state
  (let [states (mapv (partial ids/fn-id "storage.branches") [:_branch-chain-initial-state :_branch-chain-next-state])
        [ks vs] (repeatedly 2 random-uuid)
        graph {:fn-map (zipmap states (repeat {:parent-ids [(ids/fn-id "core.collections" :zipmap)]}))
               :slot-map {ks {:name "keys"} vs {:name "vals"}}
               :bindings-by-fn (into {} (for [id states] [id [{:id [id ks] :slot-id ks} {:id [id vs] :slot-id vs}]]))
               :items-by-binding (into {} (mapcat (fn [id]
                                                    [[[id ks] [{:value :chain} {:value :cur}]]
                                                     [[id vs] [{} {}]]]) states))}]
    (is (routes/branch-state-keys? graph))
    (doseq [id states]
      (is (not (routes/branch-state-keys? (assoc-in graph [:items-by-binding [id ks] 1 :value] :other))))
      (is (not (routes/branch-state-keys? (update-in graph [:items-by-binding [id vs]] pop)))))))
