(ns graphden.input.offline-branch-inputs
  "Restore the named operands of archived branch commands and their apply
   steps. Proposals come from open reference leaves. Acceptance requires the
   original physical readers and writers at every revision."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-forwarded-defaults :as defaults]
    [graphden.input.offline-forwarded-inputs :as forwarded]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


;; Resolve a referenced command before its caller. The anonymous step is the
;; review-state reset during merge. It has a literal nil and a delayed reader.
(def ^:private commands (first callback-map/archived-branch-commands))


(def ^:private review-policy-commands (second callback-map/archived-branch-commands))


(def ^:private command-routes
  (into [(ids/fn-id "app.mcp" :mcp-route)]
        (map (partial ids/fn-id "app.routes"))
        [:api-branches-root :api-branch-merge :api-branch-policy :api-branch-propose
         :api-branch-archive :api-branch-review-policy :api-branch-comments]))


(defn- prove!
  [ok]
  (when-not ok
    (throw (ex-info "Unproved branch command input" {:type ::unproved}))))


(defn- only
  [rows]
  (prove! (= 1 (count rows)))
  (first rows))


(defn- projection
  [owner field {[[root via] path] :address}]
  (prove! (and (= owner root) (seq via) (= 1 (count path))))
  {:id (migration/derived-id :branch-reader owner via path)
   :fn-id owner :scope-path via :target-path path :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [field]})


(defn- new-operand
  "Only lift optional, untyped lexical leaves. Keep the concrete UUID and
   declared domain of every input that already exists."
  [index owner input name routes position]
  (let [field (ids/slot-id owner name)
        any (ids/primitive-fn-id :any)]
    (prove! (and (seq routes) (nil? (get-in index [:fields field]))
                 (every? (fn [route]
                           (let [leaf (get-in index [:fields (:origin-field-id route)])]
                             (= [(clojure.core/name name) any false nil]
                                (mapv leaf [:name :type-fn-id :required :org-id])))) routes)))
    [{:id field :type-fn-id any :name (clojure.core/name name) :required false}
     {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position position}]))


(defn- proposal
  [index owner names trusted]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members input])
        local (group-by #(keyword (get-in index [:fields (:slot-id %) :name])) members)
        analysis (:analysis (compile/compile-stored (view/collect-frozen owner index) owner trusted))
        leaves (group-by :name (for [[path route] (get-in analysis [:public-input :routes])
                                     :when (and (= :input-field (:kind route)) (> (count path) 1))]
                                 route))
        offset (inc (reduce max -1 (map :position members)))]
    (prove! (and (seq names) (= :checked (:status analysis))
                 (= input (migration/derived-id :input-type owner))
                 (nil? (get-in index [:fns input :constraint]))
                 (nil? (get-in index [:fns owner :org-id]))))
    (mapv
      (fn [name position]
        (let [routes (leaves name)
              existing (when (local name) (only (local name)))
              [slot member] (when-not existing (new-operand index owner input name routes (+ offset position)))
              field (:slot-id (or existing member))]
          {:slot slot :member member
           :move (when (and existing (not= position (:position existing)))
                   [(:id existing) [existing position]])
           :rows (mapv (partial projection owner field) (sort-by :address routes))}))
      names (range))))


(defn- plan-commands
  [index graph with-original trusted edit-commands]
  (loop [[owner & more] edit-commands current index changes []]
    (if owner
      (let [names (with-original #(:names (surface/surface-names owner graph)))
            entries (proposal current owner names trusted)
            rows (mapcat :rows entries)
            ;; Only the referenced roots need to expose their newly closed
            ;; leaves while the next caller is being proposed.
            patched (-> current
                        (update-in [:bindings owner] into rows)
                        (update :by-id into (map (juxt :id identity)) rows))]
        (recur more patched (into changes entries)))
      changes)))


(def ^:private nullable-types
  (into #{(ids/primitive-fn-id :any)}
        (map #(ids/fn-id "core.refinements" %)) [:nullable-text :nullable-uuid :nullable-bool]))


(defn- optional-fields
  [graph index edit-commands]
  (let [fields (:fields index)
        originals (for [owner edit-commands
                        {:keys [slot-id]} (get-in graph [:fn-slots-by-fn owner])
                        :let [field (fields slot-id)]
                        :when (and (:source-slot-id field) (nullable-types (:type-fn-id field)))]
                    field)]
    (into {}
          (map (fn [{:keys [id required] :as row}]
                 (let [current (if required (defaults/optional-field-id id) id)]
                   (prove! (and (nil? (:org-id row)) (or (= id current) (nil? (fields current)))))
                   [id (assoc row :id current :required false)])))
          originals)))


(defn- executable-route?
  [index route trusted]
  (try
    (fn? (:invoke (compile/compile-stored (view/collect-frozen route index) route trusted)))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        false
        (throw error)))))


(defn- preserve-command-routes!
  [before after trusted]
  (doseq [route command-routes
          :when (and (get-in before [:fns route]) (executable-route? before route trusted))]
    (prove! (executable-route? after route trusted))))


(defn- replay-group
  [source plan {:keys [births graph latest cuts]} with-original trusted edit-commands]
  (let [birth (get births (first edit-commands))]
    (prove! (and (pos-int? birth) (= #{birth} (set (map births edit-commands))) (<= birth latest) (contains? cuts latest)
                 (= 1 (count (:branch source))) (nil? (get-in source [:branch 0 :base-branch-id]))
                 (empty? (:branch-merge source))))
    (let [index (ordinary/index-target ((revisions/structured-target-at source plan) latest) {})
          changes (plan-commands index (graph latest) with-original trusted edit-commands)
          proposed (changes/install source plan index changes edit-commands :branch-member-version)
          fields (optional-fields (graph latest) index edit-commands)
          replacements (update-vals fields :id)
          defaulted (defaults/install-defaults source proposed index fields)
          _ (prove! defaulted)
          candidate (callbacks/replay-branch-command-forwarding source defaulted)
          copied (set (vals replacements))
          changed (into #{} (keep (fn [row]
                                    (when (or (some copied (:target-path row))
                                              (some copied (:projection-path row)))
                                      (:id row)))) (get-in candidate [:additions :input-binding]))
          at (revisions/structured-target-at source candidate)
          lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))]
      (preserve-command-routes! index (ordinary/index-target (at latest) {}) trusted)
      (doseq [cut (subseq cuts >= birth)]
        (let [after (ordinary/index-target (at cut) {})
              storage (assoc after :bindings (:by-id after))
              uses (scoped/list-uses source (:by-id after) lists (get-in source [:branch 0 :id]))
              original (graph cut)]
          (doseq [row-id (into changed (map :id) (mapcat :rows changes))]
            (let [row (get-in after [:by-id row-id])]
              (prove! row)
              (inputs/validate-row! storage row)))
          (doseq [id edit-commands]
            (prove! (forwarded/checked? original after id replacements uses with-original trusted)))))
      candidate)))


(defn- replay-candidate
  [source history with-original trusted plan edit-commands]
  (let [family (set edit-commands)
        pending? (fn [{:keys [id code entity]}]
                   (and (= :fn entity) (= :rename-projection-required code) (family id)))]
    (if-not (and (:graph history) (= family (set (map :id (filter pending? (:exceptions plan))))))
      plan
      (try
        (update (replay-group source plan history with-original trusted edit-commands) :exceptions #(filterv (complement pending?) %))
        (catch clojure.lang.ExceptionInfo error
          (let [type (:type (ex-data error))]
            (if (or (= ::paths/unsupported type) (= ::unproved type) (contains? #{"input" "types" "compile"} (some-> type namespace)))
              plan
              (throw error))))))))


(defn replay
  "Restore each command group only when its addresses, history and public
   readers agree. A rejected group leaves its own diagnoses open."
  [source plan history with-original trusted]
  (reduce (partial replay-candidate source history with-original trusted) plan [commands review-policy-commands]))
