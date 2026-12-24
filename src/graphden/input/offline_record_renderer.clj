(ns graphden.input.offline-record-renderer
  "Recover the record iterator's positional field and its shared recursive render state."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private form (partial ids/fn-id "app.forms"))
(def ^:private label (form :_form-field-label-el))
(def ^:private renderer (form :_render-field))
(def ^:private record-renderer (form :_render-record))
(def ^:private field-name (ids/slot-id label :field-name))
(def ^:private nullable (ids/fn-id "core.refinements" :nullable-text))
(def ^:private parameters [:input :self])


(defn- corrected-label
  "The original name lookup can return nil. Require the exact approved
   correction on both the field and the label's third operand."
  [before after]
  (let [field (one (nth before 2))
        operand (one (filter #(= 2 (:position %)) (nth before 4)))
        change #(if (= % operand) (assoc-in % [:value :type] :nullable-text) %)]
    (and (= [field-name "field-name" (ids/primitive-fn-id :text) false]
            ((juxt :id :name :type-fn-id :required) field))
         (= {:as :field-name :type :text} (:value operand))
         (migration/same-edn? after (-> before (assoc-in [2 0 :type-fn-id] nullable)
                                        (update 4 #(mapv change %)))))))


(defn- label-field
  [{:keys [source installed original stock target]} plan]
  (let [prior (get-in target [:fields field-name])
        field (assoc prior :type-fn-id nullable)
        member? #(= field-name (:slot-id %))
        written (filter member? (:binding-version source))]
    (prove! (and (installed label) (original label) (corrected-label (installed label) (original label))
                 (= field (get-in stock [:fields field-name]))
                 (= prior (one (filter #(= field-name (:id %)) (:slot source))))
                 (nil? (:org-id prior))
                 (= [label] (mapv :fn-id (filter member? (:fn-slot-version source))))
                 (= [[renderer (form :_render-field-name)]] (mapv (juxt :fn-id :ref-fn-id) written))
                 (not-any? #(= field-name (:source-slot-id %)) (:slot source))
                 (not-any? #(= field-name (:id %)) (get-in plan [:changes :slot]))
                 (= #{label (get-in target [:fns label :input-type-fn-id])}
                    (set (map :fn-id (filter member? (mapcat val (:members target))))))))
    field))


(defn- stored-event
  [{:keys [root projected]} id]
  (let [event (revisions/single-root-event root (projected id))]
    (prove! event)
    event))


(defn- route-event
  [ctx route]
  (last (sort-by (juxt :created-at :id) (map (partial stored-event ctx) (:scope-path route)))))


(defn- projected-arguments
  [ctx target analyze owner names events]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        start (inc (apply max (map :position (get-in target [:members input]))))
        analysis (analyze target owner)
        leaves (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))
        groups (group-by :name leaves)
        local #(ids/slot-id owner %)
        slot (fn [k]
               (let [fields (map #(get-in target [:fields (one (second (:address %)))]) (groups k))
                     field (first fields)]
                 (prove! (and (seq fields) (not (get-in target [:fields (local k)]))
                              (every? #(and (= (name k) (:name %)) (nil? (:org-id %))
                                            (false? (:required %)) (= (:type-fn-id field) (:type-fn-id %))) fields)))
                 (assoc field :id (local k) :source-slot-id nil)))
        member (fn [k n] {:id (ids/fn-slot-id input (local k)) :slot-id (local k) :fn-id input :position n})
        routes (mapv (fn [{:keys [name address]}]
                       (let [[[_ via] path] address]
                         (paths/project owner (local name) [via path]))) (sort-by :address leaves))
        births (into {} (map (fn [k] [(local k) (events k)])) names)]
    (prove! (and (= :checked (:status analysis)) (= (set names) (set (keys groups)))))
    {:owner owner :input input :births births :members (mapv member names (iterate inc start))
     :slots (into {} (map (juxt :id identity)) (map slot names)) :routes routes
     :steps (partial stored-event ctx)}))


(defn- relay
  [target fields stamp owner edge]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        start (inc (apply max (map :position (get-in target [:members input]))))]
    {:owner owner :input input :events [stamp] :steps {edge stamp}
     :members (mapv (fn [k n] {:id (ids/fn-slot-id input k) :fn-id input :slot-id k :position n})
                    fields (iterate inc start))
     :routes (mapv #(paths/project owner % [[edge] [%]]) fields)}))


(defn- check-reads!
  [ctx analysis owner graph names]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        fields (into {} (map (juxt :name :address)) (get-in analysis [:public-input :root :fields]))
        terminal (partial paths/terminal links @(:list-paths ctx) owner)]
    (prove! (= {:names names :accepted (set names)} (surface/surface-names owner graph)))
    (mapv (fn [k]
            (let [reads (:readers (routes/supplied-reader-ownership graph owner k))]
              (prove! (and (seq reads) (fields k) (every? #(= (fields k) (terminal %)) reads)))
              (count reads))) names)))


(defn- prior-link
  "Before the list operands arrive the callback captures the state directly
   in its recursive lookup. It has no named render-state argument yet."
  [{:keys [timeline]} owner link early]
  (let [graph ((:graph @timeline) (:created-at early))
        field (one (:projection-path link))
        writer (get-in graph [:binding-by-fn-slot [owner field]])
        trace (routes/historical-reference-readers graph owner writer)
        reader (one (one (vals (:readers-by-origin trace))))
        edge (one (:scope-path link))]
    (prove! (and (:complete? trace) (= :render-state (:name reader))
                 (= (form :_render-recursion) (:fn-id reader))
                 (= edge (first (:uses reader)) (last (one (:callbacks reader))))
                 (= 3 (count (:uses reader)))))
    (ordinary/projection-version early (assoc link :scope-path (:uses reader) :target-path [(:slot-id reader)]))))


(defn- restore-record
  [{:keys [target installed original timeline] :as ctx} plan issues
   {:keys [candidate add-frame analyze closure install resolve-plan]}]
  (let [field (label-field ctx plan)
        prepared (assoc-in target [:fields field-name] field)
        base (candidate (assoc ctx :target prepared) renderer)
        _ (prove! base)
        wrapper (one (get-in target [:bindings record-renderer]))
        collect (:ref-fn-id wrapper)
        call (one (get-in target [:bindings collect]))
        iterator (:ref-fn-id call)
        invoke (one (filter #(= renderer (:ref-fn-id %)) (get-in target [:bindings iterator])))
        early (stored-event ctx (:id invoke))
        step (candidate ctx iterator)
        late (last (sort-by (juxt :created-at :id) (map (partial route-event ctx) (:routes step))))
        owners [renderer iterator collect record-renderer]
        family (closure record-renderer)]
    (prove! (and (= ["field"] (get-in target [:fns renderer :lambda-params]))
                 (= 11 (count (:routes step))) (= 4 (count (:routes base)))
                 (pos-int? (:change-revision early)) (= (:change-revision early) (:change-revision late))
                 (= (:change-id early) (:change-id late)) (neg? (compare (:created-at early) (:created-at late)))
                 (seq family)
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) owners)
                 (every? #(= (:created-at early) (:created-at (stored-event ctx (:id %))))
                         (mapcat (:bindings target) owners))))
    (let [base (assoc base :response-field field)
          g (add-frame target base)
          args (projected-arguments ctx g analyze renderer [:field :render-state] {:field early :render-state late})
          h (add-frame g args)
          state (paths/slot h renderer "render-state")
          source (:slot-id (one (:members step)))
          link (paths/project iterator source [[(:id invoke)] [state]])
          captured (assoc step :routes [link] :adapter-stamps {(:id link) late}
                          :prior-readers [(prior-link ctx iterator link early)])
          mapped (projected-arguments ctx (add-frame h captured) analyze iterator parameters (constantly early))
          fields (mapv :slot-id (:members mapped))
          frames [base args captured mapped (relay target fields early collect (:id call))
                  (relay target fields early record-renderer (:id wrapper))]
          result (install target plan frames issues)
          after (:target (resolve-plan result))
          cuts (subseq (revisions/closure-cuts ctx (set family)) >= (:created-at early))
          analyses (into {} (map (fn [id] [id (analyze after id)])) owners)]
      (prove! (and (= field (get-in after [:fields field-name]))
                   (= (:created-at early) (first cuts)) (= (:created-at late) (second cuts))))
      (doseq [owner owners
              :let [a (analyses owner)
                    names (if (= renderer owner) [:field :render-state] parameters)]]
        (prove! (and (= :checked (:status a)) (= names (mapv :name (get-in a [:public-input :root :fields])))))
        (doseq [cut cuts]
          (let [first-field? (and (= renderer owner) (= cut (:created-at early)))
                counts (check-reads! ctx a owner ((:graph @timeline) cut) (if first-field? [:field] names))]
            (prove! (= (cond first-field? [1] (= renderer owner) [15 11] :else [2 1]) counts)))))
      result)))


(defn replay
  "Keep the first field read at the binding batch and add the recursive
   environment at the list batch of the same original change."
  [{:keys [target] :as ctx} plan ops]
  (let [[caller & others] (keep #(when (= renderer (:ref-fn-id %)) (:fn-id %)) (vals (:by-id target)))
        owners #{renderer caller}
        issues (filterv #(and (= :cross-reference-input (:code %))
                              (owners (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (if-not (and caller (empty? others) (= 3 (count issues)))
      plan
      (try
        (restore-record ctx plan issues ops)
        (catch clojure.lang.ExceptionInfo e
          (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e)))))))


(def ^:private builder (form :build-form))


(defn- state-route
  [{:keys [target timeline] :as ctx} cuts row]
  (let [field (one (:projection-path row))
        key-name (get-in target [:fields field :name])
        edge (one (:scope-path row))
        input (get-in target [:by-id edge])
        state (:ref-fn-id input)
        operand (one (filter #(= (:target-path row) (:projection-path %)) (get-in target [:bindings state])))
        stamp (stored-event ctx (:id operand))
        birth (stored-event ctx edge)
        expected [(:scope-path row) (one (:target-path row)) []]]
    (prove! (and (= "projection" (:expression-kind row) (:expression-kind operand))
                 (= [] (:projection-scope-path row) (:projection-scope-path operand))
                 (= builder (:fn-id row) (:fn-id input))
                 (= "input" (get-in target [:fields (one (:target-path input)) :name]))
                 (= key-name (get-in target [:fields (one (:target-path row)) :name]))
                 (= (:change-id birth) (:change-id stamp)) (pos-int? (:change-revision stamp))
                 (= (:change-revision birth) (:change-revision stamp))
                 (neg? (compare (:created-at birth) (:created-at stamp)))))
    (doseq [cut (subseq cuts >= (:created-at birth))]
      (let [graph ((:graph @timeline) cut)
            readers (:readers (routes/supplied-reader-ownership graph builder (keyword key-name)))]
        (if (neg? (compare cut (:created-at stamp)))
          (prove! (empty? readers))
          (prove! (= expected ((juxt :uses :slot-id :callbacks) (one readers)))))))
    [(:id row) stamp]))


(defn replay-builder
  "Bind the initial recursive state when its two list operands exist.
   Check the same shared bounds computation used by the editor at boot."
  [{:keys [target installed original] :as ctx} plan trusted {:keys [candidate closure install resolve-plan]}]
  (let [issues (filter #(= [:rename-projection-required builder] ((juxt :code :id) %)) (:exceptions plan))]
    (if-not (and (= 1 (count issues)) (installed builder)
                 (migration/same-edn? (installed builder) (original builder)))
      plan
      (try
        (let [frame (candidate ctx builder)
              family (closure builder)
              _ (prove! (and frame (seq family) (= 2 (count (:routes frame)))
                             (not-any? seq (map frame [:edits :members :slots :defaults]))
                             (= #{"form" "current-value"}
                                (set (map #(get-in target [:fields (one (:projection-path %)) :name]) (:routes frame))))))
              cuts (revisions/closure-cuts ctx (set family))
              stamps (into {} (map (partial state-route ctx cuts)) (:routes frame))
              result (install target plan [(assoc frame :adapter-stamps stamps)] issues)
              after (:target (resolve-plan result))
              frozen (view/collect-frozen builder after)
              prepared (compile/prepare-form frozen builder trusted)]
          (prove! prepared)
          (let [analysis (:analysis (compile/compile-stored (:context prepared) builder (:trusted prepared)))]
            (prove! (and (= :checked (:status analysis))
                         (= [:form :current-value] (mapv :name (get-in analysis [:public-input :root :fields]))))))
          result)
        (catch clojure.lang.ExceptionInfo e
          (if (or (= ::paths/unsupported (:type (ex-data e)))
                  (contains? #{"input" "types"} (some-> e ex-data :type namespace))) plan (throw e)))))))
