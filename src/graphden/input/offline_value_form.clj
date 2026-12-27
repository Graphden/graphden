(ns graphden.input.offline-value-form
  "Restore the descriptor fallback and shared editor arguments on an installed value form."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-reader-paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private form (partial ids/fn-id "app.forms"))
(def ^:private control (form :_value-form-control))
(def ^:private editor (form :value-form))
(def ^:private builder (form :build-value-form))
(def ^:private descriptor (form :_build-value-form-descriptor))


(defn- checked
  [trusted target owner]
  (let [frozen (view/collect-frozen owner target)
        prepared (compile/prepare-form frozen owner trusted)]
    (prove! prepared)
    (:analysis (compile/compile-stored (:context prepared) owner (:trusted prepared)))))


(defn- public-rows
  "The shortest read supplies the shared argument. Record subfields
   remain on that whole port, including the optional address keys."
  [owner analysis expected]
  (let [ports (for [[path {[[root via] [slot :as target]] :address :as port}]
                    (get-in analysis [:public-input :routes])
                    :when (and (seq via) (= :input-field (:kind port)) (= 1 (count target)))]
                (do
                  (prove! (and (= root owner) (seq via) (:whole-bindable? port)))
                  [(peek path) via slot]))
        emit (fn [[label readers]]
               (let [[[_ src field] & others] (sort-by (comp count second) readers)]
                 (prove! (every? #(< (count src) (count (second %))) others))
                 (for [[_ via slot] readers]
                   (merge {:id (migration/derived-id :public-root owner via [slot])
                           :fn-id owner :scope-path via :target-path [slot] :public-root true :value-present false}
                          (if (= via src)
                            {:public-name (name label)}
                            {:expression-kind "projection" :projection-scope-path src :projection-path [field]})))))]
    (prove! (= expected (frequencies (map first ports))))
    (vec (sort-by :id (mapcat emit (group-by first ports))))))


(defn- fallback
  [{:keys [stock target root member-events projected]}]
  (let [input (get-in target [:fns control :input-type-fn-id])
        existing (set (map :id (get-in target [:members input])))
        port (one (remove #(existing (:id %)) (get-in stock [:members input])))
        row (one (remove #((:by-id target) (:id %)) (get-in stock [:bindings control])))
        slot (one (:target-path row))
        scope (one (:scope-path row))
        template (get-in target [:by-id scope])
        record (get-in target [:fns descriptor :input-type-fn-id])
        member (one (filter #(= slot (:slot-id %)) (get-in target [:members record])))
        stamp (revisions/single-root-event root (member-events (:id member)))
        events (mapv #(revisions/historical-event root (projected (:id %))) (get-in target [:bindings control]))]
    (prove! (and stamp (= {:value nil} (:input-default stamp)) (every? some? events)
                 (= [builder descriptor] ((juxt :fn-id :ref-fn-id) template))
                 (= [(:slot-id port)] (:projection-path row))
                 (= "eff-type" (get-in target [:fields (:slot-id port) :name]))
                 (= "type-expr" (get-in target [:fields slot :name]))
                 (false? (get-in target [:fields slot :required]))
                 (nil? (:expression-kind row)) (= [] (:projection-scope-path row))))
    {:stamp stamp :slot slot
     :base {:owner control :input input :events events :members [port] :routes [row]}}))


(defn- lift-fallback
  "Keep the override on the control. An omitted override reads the
   computed effective type before the descriptor receives its value."
  [{:keys [base stamp slot]}]
  (let [{:keys [input members routes]} base
        source (assoc (one routes) :scope-path [] :id (migration/derived-id :fallback control slot))
        projection (assoc (one routes) :expression-kind "projection" :projection-path [slot])]
    (assoc base :routes [source projection] :births {slot stamp}
           :members (conj members {:fn-id input :slot-id slot :id (ids/fn-slot-id input slot)
                                   :position (inc (:position (one members)))}))))


(defn- witnessed
  [{:keys [target projected origins]} {:keys [route-steps]} {:keys [slot stamp]}
   {:keys [routes events owner] :as frame}]
  (let [steps (route-steps routes events false false)
        stamped (filter #(or (= [slot] (:target-path %)) (= [slot] (:projection-path %))) routes)]
    (prove! (and (seq stamped) (every? #(and (= "ref" (:expression-kind %)) (uuid? (:ref-fn-id %))) (vals steps))
                 (not-any? #(or (projected (:id %)) (get-in target [:by-id (:id %)])
                                (origins [[owner (:scope-path %)] (:target-path %)])) routes)
                 (every? (fn [id] (not (pos? (compare (:created-at (steps id)) (:created-at stamp)))))
                         (mapcat :scope-path stamped))))
    (assoc frame :steps steps :adapter-stamps (zipmap (map :id stamped) (repeat stamp)))))


(defn- proposals
  [{:keys [graph stock target] :as ctx} {:keys [contract candidate add-frame trusted] :as ops}]
  (let [{:keys [base] :as evidence} (fallback ctx)
        outer (candidate editor)]
    (prove! (and outer (every? #(migration/same-edn? (contract stock (:owner %))
                                                     (contract (add-frame target %) (:owner %))) [base outer])
                 (migration/same-edn? (contract stock builder) (contract target builder))))
    (let [inner (lift-fallback evidence)
          trial (reduce add-frame target [inner outer])
          inputs (fn [frame expected]
                   (let [i (:owner frame)
                         ports (checked trusted trial i)
                         labels (public-rows i ports expected)]
                     (witnessed ctx ops evidence (update frame :routes into labels))))
          frames [(inputs inner {:parsed 2 :request 1}) (inputs outer {:request 2 :type-expr 1})]
          final (reduce add-frame target frames)]
      (doseq [i [control editor]]
        (let [fields (get-in (checked trusted final i) [:public-input :root :fields])]
          (prove! (= (mapv :ext-name (surface/public-free-entries i graph)) (mapv :name fields)))
          (prove! (false? (:required-now? (last fields))))))
      frames)))


(defn installed
  [{installed-row :installed :keys [original target timeline] :as ctx} plan {:keys [install] :as ops}]
  (let [owners #{control editor}
        issues (filterv #(or (and (= :cross-reference-input (:code %))
                                  (owners (get-in target [:by-id (:id %) :fn-id])))
                             (= [:rename-projection-required control] ((juxt :code :id) %))) (:exceptions plan))]
    (if (and (= 4 (count issues))
             (every? #(and (installed-row %) (migration/same-edn? (installed-row %) (original %))
                           ((:reader-isolated? @timeline) %)) [control editor builder]))
      (try (install target plan (proposals ctx ops) issues)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"input" "types" "graphden.input.offline-reader-paths"}
                            (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))


(defn- builder-frame
  [{:keys [graph stock target root member-events projected origins]} {:keys [contract trusted add-frame]}]
  (let [row (one (public-rows builder (checked trusted target builder) {:type-expr 1}))
        slot (one (:target-path row))
        writer (one (:scope-path row))
        input (get-in target [:fns descriptor :input-type-fn-id])
        member (one (filter #(= slot (:slot-id %)) (get-in target [:members input])))
        stamp (revisions/single-root-event root (member-events (:id member)))
        template (revisions/single-root-event root (projected writer))
        binding (one (get-in target [:bindings descriptor]))
        edits (filter #(= [slot] (:target-path %)) (projected (:id binding)))
        activation (revisions/single-root-event root edits)
        frame {:owner builder :input (get-in target [:fns builder :input-type-fn-id])
               :routes [row] :adapter-stamps {(:id row) stamp}}]
    (prove! (and (migration/same-edn? (contract stock builder) (contract target builder))
                 stamp template activation (= {:value nil} (:input-default stamp))
                 (= [builder descriptor] ((juxt :fn-id :ref-fn-id) template))
                 (= [descriptor [] [slot]] ((juxt :fn-id :scope-path :target-path) binding))
                 (not (pos? (compare (:created-at template) (:created-at stamp))))
                 (= (mapv stamp [:created-at :change-id :change-revision])
                    (mapv activation [:created-at :change-id :change-revision]))
                 (not (or (projected (:id row)) (get-in target [:by-id (:id row)])
                          (origins [[builder [writer]] [slot]])))))
    (let [fields (get-in (checked trusted (add-frame target frame) builder) [:public-input :root :fields])
          current (get-in graph [:slot-map (one (second (:address (first fields))))])]
      (prove! (and (= [:current-value :type-expr] (mapv :name fields)
                      (mapv :ext-name (surface/public-free-entries builder graph)))
                   (= "current-value" (:name current)) (true? (:required current))
                   (= [true false] (mapv :required-now? fields)))))
    frame))


(defn installed-builder
  "Expose the descriptor argument from the revision that installed it.
   The renderer's local current-value declaration stays mandatory."
  [{:keys [target timeline] :as ctx} plan {:keys [install] :as ops}]
  (let [issues (filterv #(= [:rename-projection-required builder] ((juxt :code :id) %)) (:exceptions plan))]
    (if (and (= 1 (count issues)) (every? (:reader-isolated? @timeline) [builder descriptor]))
      (try (install target plan [(builder-frame ctx ops)] issues)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"input" "types" "graphden.input.offline-reader-paths"}
                            (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))
