(ns graphden.input.offline-uninstall
  "Share the pin and removal result across the uninstall handler's response branches."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private handler (registry :_uninstall-handler))
(def ^:private result (registry :_uninstall-after-apply))


(defn- forward
  "Only collapse the error branch when its envelope projections account for
   exactly the archived reads. Keep the success predicate on its own edge."
  [{:keys [owner member reads] :as claim} edge alias envelope projections]
  (let [{nested true direct false} (group-by #(= edge (first (:scope-path %))) reads)
        expected (mapv #(vector (into [edge] (:scope-path %)) (:target-path %)) projections)]
    (prove! (and (= 1 (count direct)) (seq nested)
                 (= (count nested) (count expected) (count (set expected)))
                 (= (set expected) (set (map (juxt :scope-path :target-path) nested)))
                 (every? #(= ["projection" [] [envelope]]
                             (mapv % [:expression-kind :projection-scope-path :projection-path]))
                         projections)))
    (assoc claim :reads [(first direct) (paths/project owner (:slot-id member) [[edge] [alias]])])))


(defn- evidence
  [idx graph proved claim]
  (let [edge (paths/local-row idx result (paths/slot idx result "else"))
        error (:ref-fn-id edge)
        parent (one (get-in idx [:fns error :parent-ids]))
        member (one (remove #(proved (:id %)) (aliases/aliases graph error)))
        alias (paths/slot idx error "outcome")
        envelope (paths/slot idx error "envelope")
        row (paths/local-row idx error envelope)
        field (get-in graph [:slot-map alias])
        projections (filter #(= [envelope] (:projection-path %)) (get-in idx [:bindings parent]))
        readers #(set (:readers (routes/supplied-reader-ownership graph %1 %2)))]
    (prove! (and (= [result] (get-in idx [:fns (:owner claim) :parent-ids]))
                 (= [error alias] ((juxt :fn-id :slot-id) member))
                 (= envelope (:source-slot-id field))
                 (= (:id row) (get-in graph [:binding-by-fn-slot [error envelope] :id]))
                 (= [nil false nil (:type-fn-id field)]
                    (mapv row [:expression-kind :value-present :ref-fn-id :type-override-fn-id]))
                 (seq (readers error :outcome))
                 (= (readers error :outcome) (readers parent :envelope))))
    {:error error :member (:id member) :row (dissoc row :author-id :author-label) :alias alias
     :claim (forward claim (:id edge) alias envelope projections)}))


(defn- restore
  [source plan {:keys [births latest graph cuts] :as history} original trusted writers]
  (let [idx (ordinary/index-target source plan)
        claims (original #(ordinary/inherited-value-claims source idx history writers))
        grouped (group-by :owner claims)
        outcome (one (remove #(= handler (:owner %)) claims))
        _ (prove! (and (= "outcome" (:name outcome)) (= #{"pin-row" "pkg-name"} (set (map :name (grouped handler))))
                       (every? (comp empty? :heirs) claims)))
        proved (get-in plan [:mapping :proved-rename-memberships])
        observe (fn [index cut] (original #(evidence index (graph cut) proved outcome)))
        {:keys [error row alias member claim] :as proof} (observe idx latest)
        birth (one (set (map births [handler result error (:owner claim)])))
        _ (prove! (and (contains? cuts birth)
                       (some #(= [:rename-projection-required error] ((juxt :code :id) %)) (:exceptions plan))))
        rewrite #(assoc % :expression-kind "projection" :projection-scope-path [] :projection-path [alias])
        base (-> plan
                 (update-in [:additions :input-binding] changes/revise :id (:id row) rewrite)
                 (update-in [:additions :input-binding-version] changes/revise :input-binding-id (:id row) rewrite))
        group (conj (vec (grouped handler)) claim)
        candidate (ordinary/install-group source base group (constantly true))]
    (prove! candidate)
    (let [before (revisions/structured-target-at source plan)
          after (revisions/structured-target-at source candidate)]
      (doseq [cut (subseq cuts >= birth)]
        (let [prior (ordinary/index-target (before cut) {})
              current (ordinary/index-target (after cut) {})
              stored (get-in current [:by-id (:id row)])]
          (prove! (and (= proof (observe prior cut))
                       (= (rewrite row) (dissoc stored :author-id :author-label))
                       (ordinary/verifies-inherited-values? prior group trusted current)))
          (inputs/validate-row! (assoc current :bindings (:by-id current)) stored)
          (doseq [id [error handler (registry :api-packages-uninstall)]]
            (let [analysis (:analysis (compile/compile-stored (view/collect-frozen id current) id trusted))]
              (prove! (and (= :checked (:status analysis))
                           (or (not= id error)
                               (= [:outcome] (mapv :name (get-in analysis [:public-input :root :fields]))))))))))
      (-> candidate
          (update-in [:mapping :proved-rename-memberships] conj member)
          (update :exceptions #(filterv (fn [e] (not= [:rename-projection-required error] ((juxt :code :id) e))) %))))))


(defn replay
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :cross-reference-input (:code %)) (:id %)) (:exceptions plan)))
        producers (set (map registry [:_pin-row :_uninstall-pkg-name :_uninstall-do]))
        writers (filterv #(and (pending (:id %)) (producers (:ref-fn-id %))) (:binding source))]
    (if (and (:graph history) (= 1 (count (:branch source))) (= 3 (count writers))
             (= producers (set (map :ref-fn-id writers))))
      (try (restore source plan history original trusted writers)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes" "input" "types" "compile"}
                            (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))
