(ns graphden.input.offline-editor-queries
  "Restore the version and execution history panels from their archived handler reads."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-method-captures :as captures]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-validation-inputs :as validation]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def panels
  [[:partial-fn-versions :_partial-fn-versions-handler [:request :storage-query]]
   [:partial-execute-history :_partial-execute-history-handler [:storage-query :fn-id :request]]])


(defn- reader-labels
  [owner trigger [label fields]]
  (let [[leader & readers] (sort-by (fn [{:keys [type required path]}]
                                      [(not (map? type)) (not required) (count path) path]) fields)
        [[_ source] path] (:address leader)]
    (for [field (cons leader readers)
          :let [[[_ via] target] (:address field)
                root? (and (= leader field) (not= label :trigger))]]
      (merge {:id (migration/derived-id (if root? :public-root :public-reader) owner via target)
              :fn-id owner :scope-path via :target-path target :public-root true :value-present false}
             (cond
               root? {:public-name (name label)}
               (= label :trigger) {:expression-kind "projection" :projection-scope-path [] :projection-path [trigger]}
               :else {:expression-kind "projection" :projection-scope-path source :projection-path path})))))


(defn- panel-labels
  [owner entries analysis trigger]
  (let [fields (for [[path route] (get-in analysis [:public-input :routes]) :when (and (= :input-field (:kind route)) (= 1 (count (second (:address route)))))]
                 (assoc route :path path))
        groups (group-by (comp peek :path) fields)]
    (when (and (= :checked (:status analysis))
               (= (count entries) (count groups))
               (= (set (map :ext-name entries)) (set (keys groups)))
               (every? (fn [{[[root via] target] :address}]
                         (and (= root owner) (seq via) (= 1 (count target)))) fields)
               (if trigger (= [[trigger]] (mapv (comp second :address) (:trigger groups)))
                   (not (:trigger groups))))
      (into [] (mapcat (partial reader-labels owner trigger)) (sort-by key groups)))))


(defn- trigger-frame
  [{:keys [target graph member-events]} caller owner writer slot labels]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        members (get-in target [:members input])
        id (ids/fn-slot-id input slot)
        sites (routes/captured-readers graph caller :trigger)
        label (first (filter #(= [slot] (:target-path %)) labels))
        selector-id (migration/derived-id :callback-envelope-lookup owner (:scope-path label) [slot])]
    (when (and label (seq sites)
               (every? #(and (= slot (:slot-id %)) (= :trigger (:name %))
                             (= [caller (:slot-id writer) owner (:id writer)] (first (:callbacks %)))) sites)
               (= "trigger" (get-in target [:fields slot :name])) (false? (get-in target [:fields slot :required]))
               (not-any? #(= slot (:slot-id %)) members) (not (get member-events id)))
      {:member {:id id :fn-id input :slot-id slot :input-default {:value nil}
                :position (inc (reduce max -1 (map :position members)))}
       :prepare (fn [proposal]
                  (when-let [changed (captures/capture-selectors proposal #{(str selector-id)} slot :trigger slot)]
                    (assoc proposal :constraint changed)))})))


(defn- same-inputs?
  [graph analyze target id]
  (let [analysis (analyze target id)
        fields (get-in analysis [:public-input :root :fields])]
    (and (= :checked (:status analysis))
         (= (mapv (juxt :ext-name (comp not :optional?)) (surface/public-free-entries id graph))
            (mapv (juxt :name :required-now?) fields)))))


(defn- mount
  [{:keys [graph]} {:keys [analyze install resolve-plan]} trial
   {{caller :fn-id owner :ref-fn-id writer :id} :source :keys [scope activation direct-relays]} member]
  (when-let [{:keys [target projected origins]} (resolve-plan trial)]
    (let [defaults (validation/request-defaults caller (conj scope writer) direct-relays activation)
          address (juxt (juxt :fn-id :scope-path) :target-path)
          frames (cond-> [defaults] member (conj {:owner owner :members [member] :events [activation]}))]
      (when (and (seq direct-relays) (= (count direct-relays) (count (:routes defaults)))
                 (not-any? #(or (projected (:id %)) (origins (address %))) (:routes defaults)))
        (let [plan (install target trial frames [])
              t (:target (resolve-plan plan))
              labels (when (and t member) (public/labels caller {(:slot-id member) :trigger} (analyze t caller)))
              marker {:owner caller :routes labels :adapter-stamps (zipmap (map :id labels) (repeat activation))}
              result (if (seq labels) (install t plan [marker] []) plan)
              after (if (seq labels) (:target (resolve-plan result)) t)]
          (when (and after (or (not member) (seq labels))
                     (every? (partial same-inputs? graph analyze after) [owner caller]))
            result))))))


(defn replay
  [{:keys [graph target installed original] :as ctx} plan {:keys [trusted analyze family] :as ops}
   [method handler parameters]]
  (let [caller (ids/fn-id "app.routes" method)
        owner (ids/fn-id "app.editor" handler)
        [writer & more] (filter #(= owner (:ref-fn-id %)) (get-in graph [:bindings-by-fn caller]))]
    (or
      (when (and writer (empty? more)
                 (some #(= [:cross-reference-input (:id writer)] ((juxt :code :id) %)) (:exceptions plan))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) [caller owner]))
        (let [entries (surface/public-free-entries owner graph)
              ports (surface/public-free-entries caller graph)
              trigger (when (= method :partial-execute-history) (:slot-id (first ports)))
              labels (panel-labels owner entries (analyze target owner) trigger)
              {:keys [prepare member]} (when trigger (trigger-frame ctx caller owner writer trigger labels))]
          (when (and (seq labels)
                     (if trigger (and prepare (= [[:trigger true true]] (mapv (juxt :ext-name :captured? :optional?) ports)))
                         (empty? ports)))
            (when-let [[trial proposal] (callbacks/install-editor-query ctx plan trusted writer (family caller)
                                                                        labels parameters (or prepare identity))]
              (mount ctx ops trial proposal member)))))
      plan)))
