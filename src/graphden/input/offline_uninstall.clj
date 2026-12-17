(ns graphden.input.offline-uninstall
  "Share the pin and removal result across the uninstall handler's response branches."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-mounted-inputs :as mounted]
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
  [{:keys [owner member reads] :as claim} edge input-alias envelope projections]
  (let [{nested true direct false} (group-by #(= edge (first (:scope-path %))) reads)
        expected (mapv #(vector (into [edge] (:scope-path %)) (:target-path %)) projections)]
    (prove! (and (= 1 (count direct)) (seq nested)
                 (= (count nested) (count expected) (count (set expected)))
                 (= (set expected) (set (map (juxt :scope-path :target-path) nested)))
                 (every? #(= ["projection" [] [envelope]]
                             (mapv % [:expression-kind :projection-scope-path :projection-path]))
                         projections)))
    (assoc claim :reads [(first direct) (paths/project owner (:slot-id member) [[edge] [input-alias]])])))


(defn- evidence
  [idx graph proved claim]
  (let [edge (paths/local-row idx result (paths/slot idx result "else"))
        error (:ref-fn-id edge)
        parent (one (get-in idx [:fns error :parent-ids]))
        member (one (remove #(proved (:id %)) (aliases/aliases graph error)))
        input-alias (paths/slot idx error "outcome")
        envelope (paths/slot idx error "envelope")
        row (paths/local-row idx error envelope)
        field (get-in graph [:slot-map input-alias])
        projections (filter #(= [envelope] (:projection-path %)) (get-in idx [:bindings parent]))
        readers #(set (:readers (routes/supplied-reader-ownership graph %1 %2)))]
    (prove! (and (= [result] (get-in idx [:fns (:owner claim) :parent-ids]))
                 (= [error input-alias] ((juxt :fn-id :slot-id) member))
                 (= envelope (:source-slot-id field))
                 (= (:id row) (get-in graph [:binding-by-fn-slot [error envelope] :id]))
                 (= [nil false nil (:type-fn-id field)]
                    (mapv row [:expression-kind :value-present :ref-fn-id :type-override-fn-id]))
                 (seq (readers error :outcome))
                 (= (readers error :outcome) (readers parent :envelope))))
    {:error error :member (:id member) :row (dissoc row :author-id :author-label) :alias input-alias
     :claim (forward claim (:id edge) input-alias envelope projections)}))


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
        {:keys [error row member claim] input-alias :alias :as proof} (observe idx latest)
        birth (one (set (map births [handler result error (:owner claim)])))
        _ (prove! (and (contains? cuts birth)
                       (some #(= [:rename-projection-required error] ((juxt :code :id) %)) (:exceptions plan))))
        rewrite #(assoc % :expression-kind "projection" :projection-scope-path [] :projection-path [input-alias])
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


(def ^:private removal (registry :remove-package-pin-from-row))
(def ^:private action (registry :_uninstall-do))
(def ^:private lookup (registry :remove-package-pin))


(defn- lift-pin
  [pin supplied inner outer]
  (let [via (:scope-path outer)
        prefix (when (seq via) (pop via))]
    (prove! (and (seq prefix)
                 (= ["projection" [] [pin] [pin] false]
                    (mapv inner [:expression-kind :projection-scope-path :projection-path :target-path :value-present]))
                 (= ["projection" [] [supplied] [pin] false]
                    (mapv outer [:expression-kind :projection-scope-path :projection-path :target-path :value-present]))
                 (= [(peek via)] (:scope-path inner))))
    {:drop [inner] :moves [{:move [outer (assoc outer :scope-path prefix)]}]}))


(defn- row-inputs
  [idx graph uses archived trusted]
  (let [pin (paths/slot idx lookup "pin-row")
        request (paths/slot idx (ids/fn-id "web.ring-adapter" :ring-request) "request")
        supplied (paths/slot idx handler "pin-row")
        writer (fn [id field]
                 (dissoc (one (filter #(and (= [field] (:projection-path %))
                                            (or (= id lookup)
                                                (some (fn [edge] (= action (get-in idx [:by-id edge :ref-fn-id])))
                                                      (:scope-path %)))) (get-in idx [:bindings id])))
                         :author-id :author-label))
        inner (writer lookup pin)
        outer (writer handler supplied)
        addresses (fn [id]
                    (let [a (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))
                          links (into {} (map (juxt :from :source)) (:projections a))]
                      (prove! (= :checked (:status a)))
                      (fn [label]
                        (let [reads (archived #(:readers (routes/supplied-reader-ownership graph id label)))
                              [[owner via] target] (one (set (map #(paths/terminal links uses id %) reads)))]
                          (prove! (= id owner))
                          [via target]))))
        act (addresses action)
        [via target :as req] (act :request)
        member (fn [id field position rows]
                 (let [input (get-in idx [:fns id :input-type-fn-id])]
                   {:member {:fn-id input :slot-id field :position position :id (ids/fn-slot-id input field)}
                    :rows rows}))]
    (prove! (and (= [removal] (get-in idx [:fns action :parent-ids]))
                 (= [removal] (get-in idx [:fns lookup :parent-ids]))
                 (= action (get-in idx [:by-id (last (butlast (:scope-path outer))) :ref-fn-id]))
                 (= (registry :_unpin-id) (get-in idx [:by-id (one (:scope-path inner)) :ref-fn-id]))
                 (= ((addresses removal) :pin-row) (act :pin-row) [(:scope-path inner) [pin]])
                 (= (registry :_uninstall-pkg-name) (get-in idx [:by-id (first via) :ref-fn-id]))
                 (= ["request" (ids/fn-id "web.ring-adapter" :ring-request-shape)]
                    (mapv (get-in idx [:fields request]) [:name :type-fn-id])
                    (mapv (get-in idx [:fields (one target)]) [:name :type-fn-id]))))
    [(assoc (lift-pin pin supplied inner outer)
            :callers [lookup handler (registry :api-packages-uninstall)]
            :changes [(member removal pin 3 [(paths/project removal pin [(:scope-path inner) [pin]])])
                      (member action pin 3 [])
                      (member action request 4 [(paths/project action request req)])])]))


(defn replay-row
  "Share the exact pin with the inherited removal and forward the handler's selected row."
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {removal true action true}
                   :labels {removal [:pkg-name :pin-row] action [:pin-row :request]}
                   :version-kind :uninstall-row-version :observe-at row-inputs}))
