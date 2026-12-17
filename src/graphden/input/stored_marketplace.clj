(ns graphden.input.stored-marketplace
  "Compile the closed catalog once across repeated optional filter arms.
   Invoke it on each selected read, with that invocation's execution context."
  (:require
    [graphden.input.context :as context]
    [graphden.input.package-identity :as package]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private market (partial ids/fn-id "app.marketplace"))


(def ^:private catalogs
  (let [signed [(market :marketplace-cards) 2]
        public [(market :storefront-cards) 1]]
    {(market :api-marketplace-index) signed
     (market :partial-marketplace) signed
     (market :marketplace-listing) signed
     (market :marketplace-root) signed
     (market :storefront-listing) public
     (market :storefront-body) public}))


(def ^:private sequence-id (ids/primitive-fn-id :sequence))


(defn- independent?
  [{:keys [fns bindings]} cards expected]
  (let [refs (filter #(= cards (:ref-fn-id %)) (vals bindings))
        edges (set (map :id refs))]
    (and (= expected (count edges))
         (every? #(and (= "ref" (:expression-kind %)) (= [] (:scope-path %))
                       (package/known? (:fn-id %))) refs)
         (not-any? #(some #{cards} (:parent-ids %)) (vals fns))
         (not-any? #(or (= cards (:resolver-fn-id %))
                        (some edges (:scope-path %))
                        (some edges (:projection-scope-path %))) (vals bindings)))))


(defn- prepared-context
  [frozen cards]
  (let [descriptor (random-uuid)]
    (-> frozen
        (assoc-in [:fns descriptor] {:id descriptor :parent-ids []})
        (assoc-in [:members descriptor] [])
        (update-in [:fns sequence-id] #(or % {:id sequence-id}))
        (update-in [:fns cards] assoc :input-type-fn-id descriptor :parent-ids [] :return-type-fn-id sequence-id)
        (update :bindings #(into {} (remove (fn [[_ r]] (= cards (:fn-id r)))) %))
        (assoc :snapshot-id (random-uuid))
        context/build-context)))


(defn- prepare-catalog
  [frozen owner trusted compile-stored [cards expected]]
  (when cards
    (when (and (every? package/known? [owner cards])
               (not (contains? trusted cards)) (independent? frozen cards expected))
      (let [index (update frozen :bindings #(group-by :fn-id (vals %)))
            {:keys [invoke analysis]} (compile-stored (view/collect-frozen cards index) cards trusted)
            signature (get-in analysis [:scopes [] :signature])]
        (when (and (= :checked (:status analysis))
                   (empty? (get-in analysis [:public-input :root :fields]))
                   (empty? (:required-addresses analysis))
                   (vector? (:return signature)) (= :list (first (:return signature)))
                   (= #{:db} (:effects signature)) (= #{} (:call-time-effects signature))
                   (= #{:jvm-server} (:execution signature)))
          {:context (prepared-context frozen cards)
           :trusted (assoc trusted cards
                           {:signature (merge {:fn-id cards :name (keyword (get-in frozen [:fns cards :name])) :args {}}
                                              (select-keys signature [:return :effects :call-time-effects :execution]))
                            :impl (fn [_ ctx] (invoke {} ctx))})})))))


(defn prepare
  [frozen owner trusted compile-stored]
  (prepare-catalog frozen owner trusted compile-stored (catalogs owner)))


(defn prepare-fragment
  "Reuse the same closed catalog for a standalone section of its route.
   Only a single matching catalog may participate in this compilation."
  [frozen owner trusted compile-stored]
  (let [[candidate & others] (filter (fn [[cards _]] (get-in frozen [:fns cards])) (set (vals catalogs)))]
    (when (and candidate (empty? others) (not (catalogs owner))
               (not= owner (first candidate))
               (uuid? (get-in frozen [:fns owner :namespace-id]))
               (= (get-in frozen [:fns owner :namespace-id]) (get-in frozen [:fns (first candidate) :namespace-id])))
      (prepare-catalog frozen owner trusted compile-stored candidate))))
