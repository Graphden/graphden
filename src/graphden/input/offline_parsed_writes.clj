(ns graphden.input.offline-parsed-writes
  "Keep create and update arguments on the validated parsed value. Each
   callback lookup retains its own UUID key and original fallback."
  (:refer-clojure :exclude [selector])
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-request-aliases :as request]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(defn- crud
  [k]
  (ids/fn-id "web.crud" k))


(defn- profile
  [action]
  (let [id #(crud (keyword (str %1 action %2)))
        text (ids/primitive-fn-id :text)
        nullable (ids/fn-id "core.refinements" :nullable-keyword-map)]
    {:owner (id "_" "-apply-result") :parent (id "try-apply-" "")
     :handler (id "" "-entity-handler") :process (id "process-" "-entity")
     :apply-stage (id "_" "-apply") :parser (id "_" "-parsed")
     :arguments (cond-> {:entity-type [(crud :_apply-entity-type-str) text]
                         :entity-data [(crud :_parsed-entity-data) nullable]
                         :form-data [(crud :_parsed-form-data) nullable]
                         :type-str [(crud :_parsed-type-str) text]}
                  (= "update" action) (assoc :id-uuid [(crud :_update-parsed-id-uuid) (ids/primitive-fn-id :uuid)]))}))


(defn- reader
  [idx graph {:keys [owner parent arguments]} {:keys [uses slot-id fn-id callbacks item-id]}]
  (let [lookup (one (filter #(= "key" (get-in idx [:fields (first (:target-path %)) :name]))
                            (get-in idx [:bindings fn-id])))
        label (:value lookup)
        [producer type] (arguments label)
        field (ids/slot-id parent label)
        id (ids/binding-id owner field)
        archived (get-in graph [:binding-by-fn-slot [owner field]])
        current (get-in idx [:by-id id])]
    (prove! (and type (= id (first uses) (:id archived))
                 (= producer (:ref-fn-id archived) (:ref-fn-id current))
                 (= [owner [] [field] "ref" nil false]
                    (mapv current [:fn-id :scope-path :target-path :expression-kind :type-override-fn-id :value-present]))
                 (= type (get-in idx [:fields field :type-fn-id]))
                 (= fn-id (get-in idx [:by-id (peek uses) :ref-fn-id]))
                 (= (if (= label :entity-type) 2 1) (count uses))
                 (= "parsed" (get-in idx [:fields slot-id :name]))
                 (empty? callbacks) (nil? item-id)))
    {:label label :binding id :type type :via uses :slot slot-id}))


(defn- selector
  [idx handler prefix fallback {:keys [via slot]} port]
  (let [scope (into prefix via)
        id (migration/derived-id :callback-envelope-lookup handler scope [slot])
        row (get-in idx [:by-id id])
        decl (get-in idx [:fns handler])
        [_ _ _ locals prior] (one (callback/entries decl))
        entry (one (filter #(= (str id) (first %)) (get-in decl [:constraint 2])))]
    (prove! (and (callback/packed? decl) (locals id) (= (:id port) (get prior id (:id port)))
                 (= [handler scope [slot] callback/selector-id]
                    (mapv row [:fn-id :scope-path :target-path :ref-fn-id]))
                 (= [(str id) ["uuid" (str slot)] nil [1 (str fallback)]] entry)))
    [id (:id port)]))


(defn- proposal
  [idx graph {:keys [owner parent handler process parser apply-stage arguments] :as spec} proved]
  (let [members (aliases/aliases graph owner)
        _ (prove! (and (= [parent] (get-in graph [:fn-map owner :parent-ids]))
                       (= (set (map #(ids/slot-id parent %) (keys arguments))) (set (map :slot-id members)))
                       (every? #(proved (:id %)) members)
                       (= {:names [:parsed] :accepted #{:parsed}} (surface/surface-names owner graph))))
        sites (:readers (routes/supplied-reader-ownership graph owner :parsed))
        reads (sort-by :slot (map (partial reader idx graph spec) sites))
        _ (prove! (= (set (keys arguments)) (set (map :label reads))))
        field (:slot (first reads))
        input (get-in idx [:fns owner :input-type-fn-id])
        current (get-in idx [:members input])
        member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field
                :position (inc (reduce max -1 (keep :position current)))}
        rows (mapv (fn [{:keys [via slot]}]
                     (assoc (paths/project owner field [via [slot]])
                            :id (migration/derived-id :forwarded-field owner via slot))) reads)
        entity (one (filter #(= :entity-type (:label %)) reads))
        capture (one (filter #(and (= [(:slot entity)] (:target-path %)) (= 5 (count (:scope-path %)))
                                   (= (:via entity) (subvec (:scope-path %) 3))) (get-in idx [:bindings handler])))
        via (subvec (:scope-path capture) 0 3)
        fallback (one (:projection-path capture))
        writer (paths/local-row idx process fallback)]
    (prove! (and (= (count reads) (count arguments))
                 (not-any? #(= "parsed" (get-in idx [:fields (:slot-id %) :name])) current)
                 (= [process apply-stage owner] (mapv #(get-in idx [:by-id % :ref-fn-id]) via))
                 (= parser (:ref-fn-id writer)) (= "parsed" (get-in idx [:fields fallback :name]))
                 (callback/original-capture? capture)
                 (callback/exact-projection-fallback? [(first via)] [fallback] capture)))
    {:member member :rows rows
     :move [(dissoc capture :author-id :author-label)
            (assoc (dissoc capture :author-id :author-label) :scope-path via :target-path [field])]
     :types (into {} (map (juxt :binding :type)) reads)
     :claims (into {} (keep (fn [[input-read row]]
                              (when (not= :entity-type (:label input-read))
                                (selector idx handler via fallback input-read row)))) (map vector reads rows))}))


(defn- install
  [source plan idx {:keys [handler owner]} {:keys [member rows move types claims]}]
  (let [tag (fn [key copies]
              (reduce-kv (fn [result id type]
                           (changes/revise result key id #(assoc % :type-override-fn-id type))) copies types))
        attach (partial request/attach claims)]
    (-> (changes/install source (public/relocate plan move) idx [{:member member :rows rows}] [owner] :parsed-write-version)
        (update-in [:additions :input-binding] (partial tag :id))
        (update-in [:additions :input-binding-version] (partial tag :input-binding-id))
        (update-in [:changes :fn] changes/revise :id handler attach)
        (update-in [:changes :fn-version] changes/revise :fn-id handler attach))))


(defn- restore
  [source plan {:keys [graph latest cuts births]} original trusted {:keys [owner handler] :as spec}]
  (let [idx (ordinary/index-target source plan)
        birth (births owner)
        proved (get-in plan [:mapping :proved-rename-memberships] #{})
        observe (fn [t cut] (original #(proposal t (graph cut) spec proved)))
        edits (observe idx latest)
        candidate (install source plan idx spec edits)
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)]
    (prove! (and (= birth (births handler)) (contains? cuts birth)))
    (doseq [cut (subseq cuts >= birth)]
      (let [current (ordinary/index-target (after cut) {})
            a (:analysis (compile/compile-stored (view/collect-frozen owner current) owner trusted))]
        (prove! (= edits (observe (ordinary/index-target (before cut) {}) cut)))
        (prove! (and (= :checked (:status a)) (= [:parsed] (mapv :name (get-in a [:public-input :root :fields])))
                     (= [[owner []] [(get-in edits [:member :slot-id])]] (get-in a [:public-input :routes [:parsed] :address]))))
        (doseq [[id type] (:types edits)] (prove! (= type (get-in current [:by-id id :type-override-fn-id]))))
        (doseq [row (conj (:rows edits) (second (:move edits)))]
          (let [stored (get-in current [:by-id (:id row)])]
            (prove! (= row (select-keys stored (keys row))))
            (inputs/validate-row! (assoc current :bindings (:by-id current)) stored)))))
    (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= code :rename-projection-required) (= owner id)))) %))))


(defn replay
  [source plan {:keys [graph] :as history} original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and graph (= 1 (count (:branch source))))
      (reduce (fn [p spec]
                (try (restore source p history original trusted spec)
                     (catch clojure.lang.ExceptionInfo error
                       (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                                        "input" "types" "compile"} (some-> error ex-data :type namespace))
                         p
                         (throw error)))))
              plan (filter (comp pending :owner) (map profile ["create" "update"])))
      plan)))
