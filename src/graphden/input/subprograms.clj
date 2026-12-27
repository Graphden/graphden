(ns graphden.input.subprograms
  "Compile independent repeated expressions once. Each read still invokes
   its own program with the caller's runtime and arguments."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.rows :as rows]
    [graphden.input.runtime :as input]
    [graphden.input.scopes :as scopes]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(defn- expansion
  "Estimate fanout without unfolding the graph. The estimate determines
   compilation order only. The scope analyzer enforces the actual limits."
  [{:keys [fns bindings]} root]
  (let [by-owner (group-by :fn-id (vals bindings))
        children (fn [id] (concat (get-in fns [id :parent-ids]) (keep :ref-fn-id (by-owner id))))
        order (volatile! [])
        sizes (volatile! {})
        plus (fn [a b] (min 10000000 (+ a b)))]
    (letfn [(visit
              [id depth]
              (when (and (< depth 64) (not (contains? @sizes id)))
                (vswap! sizes assoc id 0)
                (doseq [child (children id)] (visit child (inc depth)))
                (vswap! order conj id)
                ;; Parent declarations contribute their references to the
                ;; current frame, without opening new frames themselves.
                (let [inherited (map #(max 0 (dec (get @sizes % 0))) (get-in fns [id :parent-ids]))
                      refs (keep :ref-fn-id (by-owner id))]
                  (vswap! sizes assoc id (reduce plus 1 (concat inherited (map #(get @sizes % 0) refs)))))))]
      (visit root 0)
      (let [uses (reduce (fn [counts id]
                           (reduce #(update %1 %2 (fnil plus 0) (get counts id 0)) counts (children id)))
                         {root 1} (reverse @order))]
        {:sizes @sizes :uses uses}))))


(defn- isolated?
  "Keep any call with scoped edits or cross-boundary reads in its caller.
   Its effective field types may depend on the enclosing projection."
  [{:keys [bindings]} target]
  (let [edges (into #{} (keep (fn [[id row]] (when (= target (:ref-fn-id row)) id))) bindings)]
    (and (seq edges)
         (not-any? (fn [row]
                     (or (= target (:resolver-fn-id row))
                         (= target (:type-override-fn-id row))
                         (some edges (rows/uuid-path (or (:projection-scope-path row) [])))
                         (some edges (rows/uuid-path (or (:scope-path row) [])))))
                   (vals bindings)))))


(defn- boundary
  [ctx id {:keys [public-input scopes status required-addresses]}]
  (let [signature (get-in scopes [[] :signature])
        fields (get-in public-input [:root :fields])
        inputs (mapv #(get-in public-input [:routes [(:name %)]]) fields)
        slots (mapv :origin-field-id inputs)]
    (when (and (= :checked status) (empty? (:lambda-params signature))
               (empty? (:call-time-effects signature))
               (or (seq fields) (empty? required-addresses))
               (every? #(= :input-field (:kind %)) inputs)
               (every? #(get-in ctx [:fields %]) slots)
               (every? (fn [{:keys [origin-field-id name]}]
                         (= name (keyword (get-in ctx [:fields origin-field-id :name])))) inputs)
               (every? #(= [[id []] [(:origin-field-id %)]] (:address %)) inputs))
      {:slots slots :args (into {} (map (juxt :name :type)) fields)
       :signature (select-keys signature [:return :effects :call-time-effects :execution])})))


(defn- input-record
  "Project the original field domains onto the new membership IDs. A
   physical slot alone can erase a nullable or structural type."
  [context owner record slots]
  (let [source (get-in context [:fns owner :input-type-fn-id])
        original (into {} (map (juxt :slot-id identity)) (get-in context [:members source]))
        domains (into {} (map (juxt :field-id identity))
                      (receipt/entries (get-in context [:fns source :constraint])))
        members (mapv (fn [position slot]
                        (assoc (select-keys (original slot) [:input-default])
                               :id (random-uuid) :fn-id record :slot-id slot :position position))
                      (range) slots)
        entries (into [] (keep (fn [{:keys [id slot-id position]}]
                                 (when-let [{:keys [type-id type]} (domains slot-id)]
                                   [(str slot-id) (str type-id) (str id) position type]))) members)]
    (-> context
        (assoc-in [:fns record] (cond-> {:id record :parent-ids [] :org-id (get-in context [:fns source :org-id])}
                                  (seq entries) (assoc :constraint [receipt/tag entries])))
        (assoc-in [:members record] members))))


(defn- install
  [{:keys [context trusted targets]} id {:keys [invoke analysis]} {:keys [slots args signature]}]
  (let [record (random-uuid)
        result (random-uuid)
        prepared (-> context
                     (input-record id record slots)
                     (assoc-in [:fns result] {:id result :parent-ids []})
                     (assoc-in [:type-bodies result] (:return signature))
                     (update-in [:fns id] assoc :parent-ids [] :input-type-fn-id record :return-type-fn-id result)
                     (update :bindings #(into {} (remove (fn [[_ r]] (= id (:fn-id r)))) %))
                     (assoc :snapshot-id (random-uuid))
                     context/build-context)
        fields (:fields (descriptor/resolve-contract prepared id))
        declared (into {} (map (juxt :name :type)) fields)
        implementation {:signature (assoc signature :args declared :fn-id id :name (keyword (get-in context [:fns id :name])))
                        :impl (fn [thunks ctx]
                                (invoke (input/record-view (update-vals thunks input/field-cell)) ctx))}]
    (when (and (= (set (keys args)) (set (keys declared)))
               (every? (fn [{:keys [name type required]}]
                         (or (= type (args name))
                             (and required (= (types/make-union [:null type]) (args name))))) fields))
      {:context prepared :trusted (assoc trusted id implementation)
       ;; Factoring a graph must not hide transitive authorization targets.
       :targets (into (or targets #{}) (map :target-fn-id) (:dependencies analysis))})))


(defn- candidates
  [{:keys [fns] :as ctx} owner trusted]
  (let [{:keys [uses sizes]} (expansion ctx owner)
        parents (into #{} (mapcat :parent-ids) (vals fns))]
    (when (> (sizes owner) scopes/max-occurrences)
      (->> uses
           (keep (fn [[id n]]
                   (let [size (get sizes id 0)]
                     (when (and (> n 1) (<= 128 size scopes/max-occurrences)
                                (not= owner id) (not (trusted id)) (not (parents id))
                                (seq (:parent-ids (fns id))))
                       [id (* (dec n) size)]))))
           (sort-by (juxt (comp - second) first))
           (map first)
           (take 16)
           (filter #(isolated? ctx %))))))


(defn prepare
  "Factor expensive repeated calls into private checked closures in the
   current snapshot. Never cache values between occurrences or requests."
  [ctx owner trusted compile-stored]
  (loop [{:keys [context trusted] :as state} {:context ctx :trusted trusted}
         tried #{}]
    (if-let [id (when (< (count tried) 4)
                  (first (remove tried (candidates context owner trusted))))]
      (let [next-state (try
                         (let [compiled (compile-stored context id trusted)]
                           (when-let [shape (boundary context id (:analysis compiled))]
                             (install state id compiled shape)))
                         (catch clojure.lang.ExceptionInfo error
                           (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                             (throw error))))]
        (recur (or next-state state) (conj tried id)))
      state)))
