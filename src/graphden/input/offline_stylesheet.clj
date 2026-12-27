(ns graphden.input.offline-stylesheet
  "Restore the nullable CSS argument across the nested GET handler."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forwarded-inputs :as forwarded]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private handler (ids/fn-id "app.page" :stylesheet-handler))
(def ^:private route (ids/fn-id "app.page" :stylesheet-route))
(def ^:private css (ids/slot-id handler :css))


(defn- relocate
  "The original handler binding now lives inside a generated route list."
  [index claim]
  (let [row (one (:reads claim))
        edge (one (:scope-path row))
        ref (get-in index [:by-id edge])
        scope (conj (:scope-path ref) edge)]
    (prove! (and (= [route "ref" handler] (mapv ref [:fn-id :expression-kind :ref-fn-id]))
                 (= [css] (:target-path row) (:projection-path row))
                 (vector? (:scope-path ref)) (seq (:scope-path ref))))
    (assoc claim :reads [(assoc row :scope-path scope
                                :id (migration/derived-id :archived-ordinary-lexical-reader (:writer claim) scope [css]))])))


(defn- project-body
  [plan index field original-type]
  (let [body (:source-slot-id field)
        id (ids/binding-id handler body)
        input (get-in index [:fns handler :input-type-fn-id])
        port (:id (one (filter #(= css (:slot-id %)) (get-in index [:members input]))))
        project (fn [r]
                  (prove! (= [handler [] [body] nil false original-type]
                             (mapv r [:fn-id :scope-path :target-path :expression-kind :value-present :type-override-fn-id])))
                  (assoc r :expression-kind "projection" :projection-scope-path [] :projection-path [css]
                         :type-override-fn-id nil))
        optional (fn [r]
                   (prove! (and (= css (:slot-id r)) (nil? (:input-default r))))
                   (assoc r :input-default {:value nil}))]
    (prove! (and (= ["css" false (ids/fn-id "core.refinements" :css-source)]
                    (mapv field [:name :required :type-fn-id]))
                 (= "body" (get-in index [:fields body :name]))
                 (= field (get-in index [:fields css]))
                 (not-any? #(= css (:id %)) (get-in plan [:changes :slot]))))
    (-> plan
        (update-in [:changes :slot] (fnil conj []) (assoc field :type-fn-id (ids/fn-id "core.refinements" :nullable-text)))
        (update-in [:additions :fn-slot] changes/revise :id port optional)
        (update-in [:additions :fn-slot-version] changes/revise :fn-slot-id port optional)
        (update-in [:additions :input-binding] changes/revise :id id project)
        (update-in [:additions :input-binding-version] changes/revise :input-binding-id id project))))


(defn- restore
  [source plan {:keys [graph cuts births latest] :as history} original trusted writer]
  (let [index (ordinary/index-target source plan)
        owner (:fn-id writer)
        field (get-in (graph latest) [:slot-map css])
        birth (one (set (map births [owner route handler])))
        trace (partial ordinary/stable-value-readers
                       (fn [_ {:keys [uses callbacks fn-id slot-id]}]
                         (and (= [handler css] [fn-id slot-id])
                              (= [[owner (one (get-in index [:by-id (one uses) :target-path])) handler (one uses)]] callbacks))))
        claim (one (original #(ordinary/inherited-capture-claims source index history trace [writer])))]
    (prove! (and (contains? cuts birth) (:value-present writer) (string? (:value writer))
                 claim (empty? (:inputs claim)) (empty? (:heirs claim))))
    (let [moved (relocate index claim)
          read-row (one (:reads moved))
          candidate (ordinary/install-group source (project-body plan index field (ids/primitive-fn-id :any)) [moved] (constantly true))
          _ (prove! candidate)
          at (revisions/structured-target-at source candidate)]
      (doseq [cut (subseq cuts >= birth)]
        (let [g (graph cut)
              current (ordinary/index-target (at cut) {})
              storage (assoc current :bindings (:by-id current))
              analysis (:analysis (compile/compile-stored (view/collect-frozen owner current) owner trusted))]
          (prove! (and (= field (get-in g [:slot-map css])) (= [] (get-in g [:fn-map handler :lambda-params]))
                       (= [route] (get-in g [:fn-map owner :parent-ids]))
                       (= :checked (:status analysis)) (empty? (get-in analysis [:public-input :root :fields]))
                       (forwarded/checked? g current handler :public {} original trusted)))
          (doseq [id [(:id writer) (:id read-row) (ids/binding-id handler (:source-slot-id field))]]
            (inputs/validate-row! storage (get-in current [:by-id id])))))
      (update candidate :exceptions #(filterv (fn [e] (not= [:rename-projection-required handler] ((juxt :code :id) e))) %)))))


(defn replay
  [source plan history original trusted]
  (let [pending (into #{} (map (juxt :code :id)) (:exceptions plan))]
    (if (and (:graph history) (= 1 (count (:branch source))) (pending [:rename-projection-required handler]))
      (try
        (restore source plan history original trusted
                 (one (filter #(and (= css (:slot-id %)) (pending [:cross-reference-input (:id %)])) (:binding source))))
        (catch clojure.lang.ExceptionInfo error
          (let [type (:type (ex-data error))]
            (if (or (= ::paths/unsupported type) (contains? #{"input" "types" "compile"} (some-> type namespace)))
              plan
              (throw error)))))
      plan)))


(defn- installed-route
  [{:keys [graph stock target root timeline projected origins histories] :as ctx} plan
   {:keys [analyze install resolve-plan]} issue]
  (let [field (get-in target [:fields css])
        writer (one (filter #(= [css] (:target-path %)) (vals (:by-id target))))
        owner (:fn-id writer)
        edge (one (filter #(= handler (:ref-fn-id %)) (get-in target [:bindings route])))
        scope [(:id edge)]
        address [[route scope] [css]]
        label {:fn-id route :id (migration/derived-id :stylesheet-port route scope)
               :target-path [css] :scope-path scope :value-present false :public-name "css" :public-root true}
        relay (paths/project owner css [scope [css]])
        call (one (filter #(= (:target-path edge) (:projection-path %)) (get-in target [:bindings route])))
        start (revisions/single-root-event root (projected (:id edge)))
        birth (revisions/single-root-event root (projected (:id call)))
        literal (revisions/single-root-event root (projected (:id writer)))
        before (revisions/single-root-event root (get-in histories [:binding (:id writer)]))
        input (get-in target [:fns owner :input-type-fn-id])
        member {:id (ids/fn-slot-id input css) :fn-id input :slot-id css :input-default {:value nil} :position 2}
        pending {:code :cross-reference-input :id (:id writer) :entity :binding}
        reader (one (routes/captured-readers graph route :css))]
    (prove! (and (some #{pending} (:exceptions plan)) (every? (:reader-isolated? @timeline) [handler route owner])
                 (= [route] (get-in target [:fns owner :parent-ids]))
                 (= [] (get-in target [:fns handler :lambda-params]) (:scope-path writer) (:scope-path edge))
                 (= [scope css] [(:uses reader) (:slot-id reader)])
                 (= "ref" (:expression-kind edge)) (= "value" (:expression-kind writer)) (string? (:value writer))
                 (= (:id writer) (origins [[owner []] [css]]))
                 (not (origins address)) (not (origins [[owner scope] [css]]))
                 (not-any? projected [(:id label) (:id relay)])
                 (not (get-in ctx [:member-events (:id member)]))
                 (= #{0 1} (set (map :position (get-in target [:members input]))))
                 (= (ids/fn-id "core.refinements" :nullable-text) (get-in stock [:fields css :type-fn-id]))
                 (= [[route (one (:target-path call)) handler (:id edge)]] (:callbacks reader))
                 start birth (not (pos? (compare (:created-at start) (:created-at birth))))
                 literal before (neg? (compare (:created-at birth) (:created-at literal)))
                 (migration/same-edn? literal (migration/path-binding {} before true))))
    (let [updated (project-body plan target field (:type-fn-id field))
          frames [{:owner route :routes [label] :adapter-stamps {(:id label) birth}}
                  {:owner owner :input input :members [member] :events [literal] :routes [relay]
                   :adapter-stamps {(:id relay) literal}}]
          candidate (install target updated frames [issue pending])
          after (:target (resolve-plan candidate))]
      (doseq [id [handler route owner]]
        (let [a (analyze after id)
              fields (get-in a [:public-input :root :fields])]
          (prove! (and (= :checked (:status a))
                       (= (mapv :ext-name (surface/public-free-entries id graph)) (mapv :name fields))
                       (not-any? :required fields)
                       (or (not= id route) (= address (get-in a [:public-input :routes [:css] :address])))))))
      candidate)))


(defn installed
  "Expose the captured stylesheet at route construction, including nil."
  [ctx plan ops]
  (if-let [issue (some #(when (= [:rename-projection-required handler] ((juxt :code :id) %)) %) (:exceptions plan))]
    (try (installed-route ctx plan ops issue)
         (catch clojure.lang.ExceptionInfo e
           (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e))))
    plan))
