(ns graphden.input.offline-response-domains-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-response-domains :as domains]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(deftest original-header-requires-verified-operand-history
  (let [[helper builder writer operand] (repeatedly 4 random-uuid)
        header {:Content-Type "text/html; charset=utf-8"}
        item {:binding-id writer :id operand :position 1 :value header}
        frame [{:id helper} [] [] [] [item]]
        row {:id operand :fn-id builder :scope-path [] :target-path [(random-uuid)]
             :value-present true :expression-kind "value" :value header}
        index {:by-id {writer {:ref-fn-id builder} operand row} :bindings {builder [row]}}
        ctx {:installed {helper frame} :original {helper (update-in frame [4 0 :value] update-keys name)}
             :target index :stock index :verified-map-items #{operand}}
        check #(#'domains/header-operand % helper (fn [g id] (get-in g [:bindings id])))]
    (is (= item (check ctx)))
    (doseq [changed [(dissoc ctx :verified-map-items)
                     (assoc-in ctx [:original helper 4 0 :value] {"Content-Type" "application/json"})
                     (assoc-in ctx [:target :by-id writer :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:stock :bindings builder 0 :value] {})
                     (update-in ctx [:installed helper 4] conj item)]]
      (is (nil? (check changed))))))


(deftest output-receipt-keeps-the-local-identity-and-event
  (let [[root output] (repeatedly 2 random-uuid)
        owner (ids/fn-id "web.crud" :html-error-response)
        row {:id output :anonymous-hash "original"}
        event {:fn-id output :id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        birth (assoc event :fn-id owner :id (random-uuid) :return-type-fn-id output)
        members (mapv (fn [n] {:id (random-uuid) :fn-id output :slot-id (random-uuid) :position n}) (range 3))
        slots (into {} (map (fn [{:keys [slot-id]}] [slot-id {:id slot-id}])) members)
        versions (into {} (map (fn [{:keys [id]}] [id [(assoc event :id (random-uuid) :fn-slot-id id)]])) members)
        index {:fns {owner {:return-type-fn-id output} output row} :members {output members} :fields slots}
        constraint [receipt/tag []]
        ctx {:root root :source {:fn [row {:id owner :return-type-fn-id output}]}
             :histories {:fn {owner [birth] output [event]} :fn-slot versions}
             :target index :stock (assoc-in index [:fns output :constraint] constraint)}
        domain #(#'domains/result-domain % {})]
    (is (= [(assoc row :constraint constraint) (assoc event :constraint constraint)] (domain ctx)))
    (is (nil? (#'domains/result-domain ctx {:changes {:fn [row]}})))
    (doseq [changed [(assoc-in ctx [:source :slot] [{:type-fn-id output}])
                     (assoc-in ctx [:source :fn-version] [{:fn-id (random-uuid) :return-type-fn-id output}])
                     (assoc-in ctx [:source :binding-version] [{:type-override-fn-id output}])
                     (assoc-in ctx [:histories :fn output 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:histories :fn output 0 :created-at] #inst "2026-01-02")
                     (assoc-in ctx [:stock :members output 0 :position] 4)
                     (assoc-in ctx [:stock :fields] {})]]
      (is (nil? (domain changed))))))
