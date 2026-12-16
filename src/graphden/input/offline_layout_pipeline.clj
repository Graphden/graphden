(ns graphden.input.offline-layout-pipeline
  "Move the handler's proved layout reads down to their shared computation."
  (:require
    [graphden.input.layout-reads :as layout]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(def ^:private app (partial ids/fn-id "app.layout"))
(def ^:private compute (app :_compute-layout))
(def ^:private fetch (app :get-layout-data))
(def ^:private handler (app :_layout-api-handler))
(def ^:private node (app :_layout-node-with-strip-facts))
(def ^:private parsed (ids/slot-id compute :parsed))
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- move
  [idx]
  (let [callers (get (public/callers idx #{fetch}) fetch)
        local (filter #(seq (:scope-path %)) (get-in idx [:bindings fetch]))
        prior (paths/slot idx fetch "parsed")
        writer (paths/local-row idx fetch prior)
        prefix (one (set (map (fn [[row n]] (subvec (:scope-path row) 0 n)) callers)))]
    (prove! (and (= [compute] (get-in idx [:fns fetch :parent-ids]))
                 (= (app :_parse-layout-request) (:ref-fn-id writer))
                 (= 19 (count callers)) (= 4 (count local)) (= 2 (count prefix))
                 (= 3 (count (filter #(= [prior] (:projection-path %)) local)))))
    (into {(:id writer) [writer (assoc writer :target-path [parsed])]}
          (concat
            (for [[row n] callers
                  :let [trim (fn [via] (prove! (= prefix (vec (take n via)))) (subvec via n))]]
              (do
                (prove! (= handler (:fn-id row)))
                [(:id row) [row (cond-> (assoc row :fn-id compute :scope-path (trim (:scope-path row)))
                                  (:projection-scope-path row) (update :projection-scope-path trim))]]))
            (for [row local]
              [(:id row) [row (cond-> (assoc row :fn-id compute)
                                 (= [prior] (:projection-path row)) (assoc :projection-path [parsed]))]])))))


(defn- relocate
  [plan edits]
  (let [origins (get-in plan [:mapping :binding-origins])
        shape (juxt address :ref-fn-id :expression-kind :projection-path :projection-scope-path :type-override-fn-id)
        rewrite (fn [key rows]
                  (prove! (= (zipmap (keys edits) (repeat 1)) (frequencies (filter edits (map key rows)))))
                  (mapv (fn [row]
                          (if-let [[prior after] (edits (key row))]
                            (do (prove! (and (= (shape row) (shape prior)) (nil? (:deleted-at row))))
                                (merge row (select-keys after [:fn-id :scope-path :target-path :projection-path :projection-scope-path])))
                            row)) rows))]
    (prove! (and (= 24 (count edits) (count (set (map (comp address second val) edits))))
                 (every? (fn [[id [before after]]]
                           (and (= id (origins (address before))) (not (contains? origins (address after))))) edits)))
    (-> plan
        (update-in [:additions :input-binding] (partial rewrite :id))
        (update-in [:additions :input-binding-version] (partial rewrite :input-binding-id))
        (assoc-in [:mapping :binding-origins]
                  (reduce (fn [acc [id [before after]]]
                            (assoc (dissoc acc (address before)) (address after) id)) origins edits)))))


(defn- declare-parse
  [source plan idx]
  (let [prior (paths/slot idx fetch "parsed")
        field (assoc (get-in idx [:fields prior]) :id parsed :source-slot-id nil)
        input (fn [id] (get-in idx [:fns id :input-type-fn-id]))
        member (fn [id] {:id (ids/fn-slot-id (input id) parsed) :fn-id (input id) :slot-id parsed :position 3})
        old (one (filter #(and (= prior (:slot-id %)) (= (input fetch) (:fn-id %))) (get-in plan [:additions :fn-slot])))
        version (one (filter #(= (:id old) (:fn-slot-id %)) (get-in plan [:additions :fn-slot-version])))
        stripped (-> plan
                     (update-in [:additions :fn-slot] #(filterv (complement #{old}) %))
                     (update-in [:additions :fn-slot-version] #(filterv (complement #{version}) %)))
        add (changes/install source stripped idx [{:slot field :member (member compute)} {:member (member fetch)}]
                             [compute fetch] :layout-parse-member)]
    (prove! (and (= (ids/primitive-fn-id :any) (:type-fn-id field))
                 (= 3 (:position old) (:position version)) (nil? (:deleted-at version))))
    (reduce (fn [p owner]
              (let [claim [(str parsed) (str (:type-fn-id field)) (str (:id (member owner))) 3 layout/parsed]
                    attach (fn [row] (prove! (nil? (:constraint row))) (assoc row :constraint [receipt/tag [claim]]))]
                (-> p
                    (update-in [:additions :fn] changes/revise :id (input owner) attach)
                    (update-in [:additions :fn-version] changes/revise :fn-id (input owner) attach))))
            add [compute fetch])))


(defn- proposal
  [edits idx graph uses original _]
  (let [readers (original #(:readers (routes/supplied-reader-ownership graph node :item)))
        item (paths/slot idx node "item")
        rows (for [reader readers :when (seq (:uses reader))] [(:slot-id reader) (:uses reader)])]
    (prove! (and (= 5 (count readers)) (= 4 (count rows))
                 (every? (fn [[id [_ after]]]
                           (= (address after) (address (get-in idx [:by-id id])))) edits)))
    [{:callers [handler (ids/fn-id "app.routes" :layout-api)]
      :changes [{:rows (vec (sort-by :id (for [[slot path] rows]
                                           (paths/project node item (scoped/replay-address uses [path [slot]])))))}]}]))


(defn replay
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (= 1 (count (:branch source))) (pending compute) (pending fetch))
      (try
        (let [idx (ordinary/index-target source plan)
              edits (move idx)
              _ (prove! (= 1 (count (set (map (:births history) [compute fetch handler node])))))
              base (declare-parse source (relocate plan edits) idx)
              candidate (mounted/replay source base history original trusted
                                        {:operations {compute true fetch true} :companions {node true}
                                         :labels {compute [:graph :parsed] fetch [:parsed] node [:test :then :item]}
                                         :observe-at (partial proposal edits) :version-kind :layout-node-item})]
          (if (identical? candidate base) plan candidate))
        (catch clojure.lang.ExceptionInfo error
          (if (= "graphden.input.offline-reader-paths" (some-> error ex-data :type namespace)) plan (throw error))))
      plan)))
