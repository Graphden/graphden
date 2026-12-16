(ns graphden.input.offline-command-inputs
  "Share the archived command parser across HTTP and editor callers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-shared-readers :as shared]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-route-scopes :as partitions]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private parser (ids/fn-id "app.inheritance" :parse-inheritance-command))
(def ^:private wire (ids/fn-id "app.inheritance" :_inheritance-command))
(def ^:private intent (ids/fn-id "app.editor" :_inheritance-intent-command))
(def ^:private operation (ids/fn-id "app.inheritance" :apply-inheritance))
(def ^:private application (ids/fn-id "app.inheritance" :_inheritance-apply))
(def ^:private surfaces {parser [:body] wire [:request] intent [:request]
                         operation [:command :request] application [:request]})


(defn- sites
  [idx graph uses owner label]
  (set (for [{:keys [slot-id] :as site} (:readers (routes/supplied-reader-ownership graph owner label))]
         (paths/alias-source idx (scoped/replay-address uses [(:uses site) [slot-id]])))))


(defn- copies
  [idx id rows]
  (mapv (fn [{:keys [scope-path target-path projection-path]}]
          (let [row (one (filter #(= [scope-path target-path] ((juxt :scope-path :target-path) %))
                                 (get-in idx [:bindings id])))]
            (prove! (callback/exact-projection-fallback? [] projection-path row))
            (dissoc row :author-id :author-label))) rows))


(defn- editor-input
  "The query reader has a local nullable revision of the request field.
   Carry its type token to the new membership with that membership's own ID."
  [idx paths]
  (let [via (one (set (map #(subvec (first %) 0 (min 3 (count (first %)))) paths)))
        reader (get-in idx [:by-id (peek via) :ref-fn-id])
        field (paths/slot idx reader "request")
        from (get-in idx [:fns reader :input-type-fn-id])
        original (one (filter #(= field (:slot-id %)) (get-in idx [:members from])))
        constraint (get-in idx [:fns from :constraint])
        entry (one (receipt/entries constraint))
        input (get-in idx [:fns intent :input-type-fn-id])
        position (inc (reduce max -1 (keep :position (get-in idx [:members input]))))
        id (ids/fn-slot-id input field)]
    (prove! (and (= 3 (count paths) (count via)) (= receipt/tag (first constraint))
                 (= {:value nil} (:input-default original))
                 (= [field (:id original) (:position original) (get-in idx [:fields field :type-fn-id])]
                    (mapv entry [:field-id :membership-id :position :type-id]))
                 (nil? (get-in idx [:fns input :constraint]))
                 (not-any? #(= "request" (get-in idx [:fields (:slot-id %) :name])) (get-in idx [:members input]))))
    {:member {:fn-id input :slot-id field :id id :position position :input-default (:input-default original)}
     :constraint (-> constraint (assoc-in [1 0 2] (str id)) (assoc-in [1 0 3] position))
     :rows [(paths/project intent field [via [field]])]}))


(defn- proposal
  [idx graph uses]
  (let [read-at (partial sites idx graph uses)
        project (fn [id label]
                  (mapv (partial paths/project id (paths/slot idx id (name label))) (sort (read-at id label))))
        bodies (project parser :body)
        commands (project operation :command)
        request (project operation :request)
        editor (editor-input idx (read-at intent :request))
        via (:id (paths/local-row idx application (paths/slot idx application "command")))
        relay [[via] [(paths/slot idx wire "request")]]
        roots (aliases/aliases graph parser)
        applies (aliases/aliases graph operation)]
    (prove! (and (= 78 (count bodies)) (= 2 (count commands)) (= 1 (count request))
                 (= #{wire intent} (set (get-in graph [:children-by-fn parser])))
                 (= #{application} (set (get-in graph [:children-by-fn operation])))
                 (= #{(paths/slot idx parser "body")} (set (map :slot-id roots)))
                 (= (set (map :slot-id applies)) (set (map #(paths/slot idx operation %) ["command" "request"])))
                 (= wire (get-in idx [:by-id via :ref-fn-id]))
                 (= (conj (read-at operation :request) relay) (read-at application :request))
                 (= roots (aliases/aliases graph intent) (aliases/aliases graph wire))
                 (= applies (aliases/aliases graph application))))
    (doseq [[id labels] surfaces]
      (prove! (= {:names labels :accepted (set labels)} (surface/surface-names id graph))))
    {:editor editor
     :rows (conj (into bodies (concat commands request))
                 (paths/project application (paths/slot idx application "request") relay))
     :removed (into (copies idx application commands) (mapcat #(copies idx % bodies)) [wire intent])}))


(defn- install
  [source plan idx {:keys [editor rows removed]}]
  (let [input (get-in editor [:member :fn-id])
        update-type (fn [row]
                      (prove! (nil? (:constraint row)))
                      (assoc row :constraint (:constraint editor)))
        ids (set (map :id removed))]
    (prove! (and (= (count ids) (count removed)) (not-any? (comp ids :id) (:binding source))
                 (not-any? #(some ids (concat (:scope-path %) (:projection-scope-path %))) (vals (:by-id idx)))))
    (-> (changes/install source (shared/prune plan removed) idx [editor {:rows rows}] [intent] :command-input-version)
        (update-in [:additions :fn] changes/revise :id input update-type)
        (update-in [:additions :fn-version] changes/revise :fn-id input update-type))))


(defn- check!
  [idx trusted id labels]
  (let [ctx (view/collect-frozen id idx)
        parts (partitions/command-partitions ctx id)
        _ (prove! (or (= operation id) (= 7 (count parts))))
        frozen (cond-> ctx parts (assoc ::partitions/partitions parts))
        a (:analysis (compile/compile-stored frozen id trusted))]
    (prove! (and (= :checked (:status a))
                 (= labels (mapv :name (get-in a [:public-input :root :fields])))))))


(defn- restore
  [source plan {:keys [births latest cuts graph]} original trusted]
  (let [idx (ordinary/index-target source plan)
        birth (one (set (map births (keys surfaces))))
        uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                               (get-in source [:branch 0 :id]))
        observe (fn [t cut] (original #(proposal t (graph cut) uses)))
        edits (observe idx latest)
        candidate (install source plan idx edits)
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)]
    (prove! (contains? cuts birth))
    (doseq [cut (subseq cuts >= birth)]
      (let [current (ordinary/index-target (after cut) {})
            storage (assoc current :bindings (:by-id current))]
        (prove! (= edits (observe (ordinary/index-target (before cut) {}) cut)))
        (prove! (not-any? (comp (:by-id current) :id) (:removed edits)))
        (doseq [row (concat (:rows edits) (get-in edits [:editor :rows]))]
          (let [stored (get-in current [:by-id (:id row)])]
            (prove! (= row (select-keys stored (keys row))))
            (inputs/validate-row! storage stored)))
        (doseq [[id labels] surfaces] (check! current trusted id labels))))
    (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= code :rename-projection-required) (contains? surfaces id)))) %))))


(defn replay
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (= 1 (count (:branch source))) (every? pending (keys surfaces)))
      (try (restore source plan history original trusted)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                              "input" "types" "compile"} (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))
