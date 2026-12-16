(ns graphden.input.stored-marketplace
  "Compile the closed catalog once across repeated optional filter arms.
   Invoke it on each selected read, with that invocation's execution context."
  (:require
    [graphden.input.context :as context]
    [graphden.input.package-identity :as package]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private market (partial ids/fn-id "app.marketplace"))
(def ^:private cards (market :marketplace-cards))
(def ^:private routes #{(market :api-marketplace-index) (market :partial-marketplace)})
(def ^:private sequence-id (ids/primitive-fn-id :sequence))


(defn- independent?
  [{:keys [fns bindings]}]
  (let [refs (filter #(= cards (:ref-fn-id %)) (vals bindings))
        edges (set (map :id refs))]
    (and (= 2 (count edges))
         (every? #(and (= "ref" (:expression-kind %)) (= [] (:scope-path %))
                       (package/known? (:fn-id %))) refs)
         (not-any? #(some #{cards} (:parent-ids %)) (vals fns))
         (not-any? #(or (= cards (:resolver-fn-id %))
                        (some edges (:scope-path %))
                        (some edges (:projection-scope-path %))) (vals bindings)))))


(defn- prepared-context
  [frozen]
  (let [descriptor (random-uuid)]
    (-> frozen
        (assoc-in [:fns descriptor] {:id descriptor :parent-ids []})
        (assoc-in [:members descriptor] [])
        (update-in [:fns sequence-id] #(or % {:id sequence-id}))
        (update-in [:fns cards] assoc :input-type-fn-id descriptor :parent-ids [] :return-type-fn-id sequence-id)
        (update :bindings #(into {} (remove (fn [[_ r]] (= cards (:fn-id r)))) %))
        (assoc :snapshot-id (random-uuid))
        context/build-context)))


(defn prepare
  [frozen owner trusted compile-stored]
  (when (and (routes owner) (every? package/known? [owner cards])
             (not (contains? trusted cards)) (independent? frozen))
    (let [index (update frozen :bindings #(group-by :fn-id (vals %)))
          {:keys [invoke analysis]} (compile-stored (view/collect-frozen cards index) cards trusted)
          signature (get-in analysis [:scopes [] :signature])]
      (when (and (= :checked (:status analysis))
                 (empty? (get-in analysis [:public-input :root :fields]))
                 (empty? (:required-addresses analysis))
                 (vector? (:return signature)) (= :list (first (:return signature)))
                 (= #{:db} (:effects signature)) (= #{} (:call-time-effects signature))
                 (= #{:jvm-server} (:execution signature)))
        {:context (prepared-context frozen)
         :trusted (assoc trusted cards
                         {:signature (merge {:fn-id cards :name :marketplace-cards :args {}}
                                            (select-keys signature [:return :effects :call-time-effects :execution]))
                          :impl (fn [_ ctx] (invoke {} ctx))})}))))
