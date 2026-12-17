(ns graphden.input.source-writer-cells-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-writer-cells :as writers]))


(defn- model
  []
  (let [owner (random-uuid)
        producer (random-uuid)
        consumer (random-uuid)
        physical (random-uuid)
        specs [[:nil [:value nil]] [:false [:value false]] [:text [:value "original"]] [:ref [:ref producer]]]
        cells (mapv (fn [[field [op value :as expression]]]
                      (let [id (random-uuid)
                            slot (random-uuid)
                            row (cond-> {:id id :fn-id owner :slot-id slot :value-present (= :value op)}
                                  (= op :value) (assoc :value value)
                                  (= op :ref) (assoc :ref-fn-id value))
                            origin {:kind :writer :writer-kind (if (= op :value) :value :ref) :fn-id owner
                                    :slot-id slot :binding-id id :uses [] :callbacks []}
                            declaration {:origin origin :binding row :mode (if (= op :value) :literal :value)
                                         :writer {:ref-id (when (= op :ref) value)} :environment {}}
                            reads (set (for [use-id [(random-uuid) (random-uuid)]]
                                         {:fn-id consumer :slot-id physical :name field :uses [use-id] :callbacks []}))]
                        {:field field :expression expression :binding row :origin origin :declaration declaration :readers reads})) specs)
        ref-cell (peek cells)
        text-cell (nth cells 2)
        dependency {:origin (:origin text-cell) :reader {:fn-id producer :slot-id (random-uuid)
                                                         :uses [(get-in ref-cell [:binding :id])] :callbacks []}}
        index {:complete? true :owner owner :entry {:mode :named}
               :initializers (into {} (map #(vector (:origin %) #{(:declaration %)})) cells)
               :invocations {(:origin ref-cell) #{{:evaluation :captured-value
                                                   :frame {:fn-id producer :uses [(get-in ref-cell [:binding :id])] :callbacks []}}}}
               :readers-by-origin (into {} (map (juxt :origin :readers)) cells)
               :reads #{dependency}}
        ids (into {} (map #(vector (get-in % [:binding :id]) (random-uuid))) cells)
        anchor (fn [{:keys [binding expression]}]
                 {:field (keyword (str "_initializer_" (:id binding))) :type :any :expression expression
                  :row {:id (:id binding) :fn-id owner :scope-path [] :target-path [(ids (:id binding))]}})]
    {:owner owner :cells cells :index index :anchor anchor}))


(deftest all-four-distinct-writers-form-one-unordered-draft
  (let [{:keys [owner cells index anchor]} (model)
        plan (writers/plan index owner cells anchor)]
    (is (= :draft (:status plan)))
    (is (= 4 (count (:cells plan))))
    (is (= 8 (count (:readers plan))))
    (is (= #{[:value nil] [:value false] [:value "original"] [:ref (get-in (peek cells) [:binding :ref-fn-id])]}
           (set (map #(get-in % [:anchor :expression]) (:cells plan)))))
    (is (= (set (map #(get-in % [:binding :id]) cells)) (:original-binding-ids plan)))
    (is (= 4 (count (set (map #(get-in % [:anchor :field]) (:cells plan))))))
    (is (= #{(:origin (nth cells 2))} (:dependencies (first (filter #(= :value (get-in % [:evaluation :mode])) (:cells plan))))))
    (is (= plan (writers/plan index owner (reverse cells) anchor)))))


(deftest no-partial-writer-group-or-unproved-initializer-frame
  (let [{:keys [owner cells index anchor]} (model)
        origin (:origin (peek cells))]
    (doseq [changed [(assoc index :complete? false)
                     (update index :initializers dissoc origin)
                     (assoc-in index [:initializers origin] #{(assoc (:declaration (peek cells)) :mode :callback)})
                     (assoc-in index [:invocations origin] #{{:evaluation :captured-value
                                                              :frame {:fn-id (get-in (peek cells) [:binding :ref-fn-id])
                                                                      :uses [(get-in (peek cells) [:binding :id])] :callbacks [:unproved-frame]}}})]]
      (let [plan (writers/plan changed owner cells anchor)]
        (is (= :incomplete (:status plan)))
        (is (not (contains? plan :cells)))))
    (is (= :incomplete (:status (writers/plan index owner (pop cells) anchor))))
    (is (= :incomplete (:status (writers/plan index owner (conj cells (first cells)) anchor))))
    (is (= :incomplete (:status (writers/plan index owner (assoc-in cells [0 :binding :value] false) anchor))))))


(deftest repeated-physical-slot-keeps-every-use-path
  (let [{:keys [owner cells index anchor]} (model)
        plan (writers/plan index owner cells anchor)
        resolve-reader (fn [{:keys [uses slot-id]}] [[owner uses] [slot-id]])
        projected (writers/projections plan resolve-reader (fn [entry] {:id (random-uuid) :entry entry}))]
    (is (= :draft (:status projected)))
    (is (= 8 (count (:rows projected))))
    (is (= 8 (count (:addresses projected))))
    (is (= :incomplete (:status (writers/projections plan (constantly nil) identity))))
    (is (= :incomplete (:status (writers/projections plan #(assoc (resolve-reader %) 0 [owner []]) identity))))
    (is (= :incomplete (:status (writers/projections plan resolve-reader (constantly nil)))))))


(deftest only-one-immediate-value-use-can-own-a-closed-callback
  (let [owner (random-uuid)
        child (random-uuid)
        slot (random-uuid)
        edge (random-uuid)
        row {:id (random-uuid) :fn-id owner :slot-id slot :ref-fn-id (random-uuid)}
        origin {:kind :writer :fn-id owner :binding-id (:id row) :uses [] :callbacks []}
        declaration {:mode :callback :binding row :callable {:row row :captured {}}}
        reader {:fn-id child :slot-id slot :name :handler :uses [edge] :callbacks []}
        index {:complete? true :owner owner :graph {:fn-map {(:ref-fn-id row) {:parent-ids []}}}
               :initializers {origin [declaration]} :readers-by-origin {origin #{reader}}}
        dependency {:binding-id edge :mode :value :from [[owner []] [(random-uuid)]]
                    :to [owner [edge]] :target-fn-id child}
        accepted? #(writers/single-callback-reader? %1 {:dependencies [%2]} row :handler [[[owner [edge]] [slot]]])]
    (is (accepted? index dependency))
    (is (not (accepted? (assoc index :complete? false) dependency)))
    (is (not (accepted? (assoc-in index [:initializers origin 0 :callable :captured] {slot :item}) dependency)))
    (is (not (accepted? (update-in index [:readers-by-origin origin] conj (assoc reader :uses [(random-uuid)])) dependency)))
    (is (not (accepted? index (assoc dependency :mode :callback))))
    (is (not (accepted? index (assoc dependency :target-fn-id (random-uuid)))))))
