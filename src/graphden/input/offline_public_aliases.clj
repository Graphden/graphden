(ns graphden.input.offline-public-aliases
  "Recover a flat archived input from the checked routes of nested references."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forwarded-defaults :as defaults]
    [graphden.input.offline-html-page :as html]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-request-aliases :as request]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(defn terminal
  "Resolve an original use through the checked projection chain."
  [links uses owner {:keys [slot-id item-id] :as reader}]
  (prove! (nil? item-id))
  (let [[via path] (scoped/replay-address uses [(:uses reader) [slot-id]])]
    (loop [at [[owner via] path] seen #{}]
      (prove! (not (seen at)))
      (if-let [source (links at)]
        (recur source (conj seen at))
        at))))


(defn- exposed
  [analysis]
  (into {} (keep (fn [{:keys [kind address whole-bindable? required]}]
                   (when (and (= kind :input-field) (= 1 (count (second address))))
                     (prove! whole-bindable?)
                     (let [[[_ via] path] address
                           node (descriptor/find-node (get-in analysis [:scopes via :configured-contract]) path)]
                       (prove! (and node (nil? (:default-source node)) (nil? (:default node))))
                       [address {:required required :default? (contains? node :default)}]))))
        (vals (get-in analysis [:public-input :routes]))))


(defn- bound-field
  [idx graph owner {:keys [fn-id slot-id]}]
  (let [optional (defaults/optional-field-id slot-id)
        input (get-in idx [:fns owner :input-type-fn-id])
        members (filter #(= optional (:slot-id %)) (get-in idx [:members input]))]
    (if (seq members)
      (let [writer (get-in graph [:binding-by-fn-slot [owner slot-id]])
            row (paths/local-row idx owner optional)]
        (prove! (and (defaults/established? idx fn-id)
                     (= {:value nil} (:input-default (one members)))
                     (= (:id writer) (:id row)) (uuid? (:ref-fn-id writer))
                     (= (:ref-fn-id writer) (:ref-fn-id row))))
        optional)
      slot-id)))


(defn- evidence
  [idx graph uses proved owner analysis]
  (let [members (aliases/aliases graph owner)
        {:keys [names accepted]} (surface/surface-names owner graph)
        links (into {} (map (juxt :from :source)) (:projections analysis))
        resolve-site (partial terminal links uses owner)
        ports (exposed analysis)
        readers (fn [id label] (:readers (routes/supplied-reader-ownership graph id label)))
        routes (mapv (fn [label]
                       (let [sites (readers owner label)
                             targets (set (map resolve-site sites))]
                         (prove! (and (seq targets) (every? #(= (name label) (get-in idx [:fields (one (second %)) :name])) targets)))
                         [label targets])) names)
        addresses (mapcat second routes)]
    (prove! (and (seq members) (= accepted (set names))
                 (= (count addresses) (count ports)) (= (set addresses) (set (keys ports)))))
    ;; An inherited alias may already be bound by this child. Its archived
    ;; uses must still terminate on the same field in this particular child.
    (doseq [{:keys [id fn-id slot-id] :as m} members :when (not (proved id))]
      (let [sites (readers fn-id (keyword (get-in idx [:fields slot-id :name])))]
        (prove! (and (seq sites) (= #{[[owner []] [(bound-field idx graph owner m)]]} (set (map resolve-site sites)))))))
    {:routes routes :ports ports :members members}))


(defn- proposal
  [idx owner {:keys [routes ports]}]
  (let [input (get-in idx [:fns owner :input-type-fn-id])
        current (get-in idx [:members input])
        position (inc (reduce max -1 (keep :position current)))]
    (mapv (fn [offset [label targets]]
            (let [roots (filter #(empty? (second (first %))) targets)
                  field (if (seq roots)
                          (one (second (one roots)))
                          (one (set (map (comp one second) targets))))
                  required (boolean (some (comp :required ports) targets))
                  defaults (set (map (comp :default? ports) targets))
                  _ (prove! (= 1 (count defaults)))
                  rows (vec (for [[[_ via] path] (sort targets) :when (seq via)]
                              (paths/project owner field [via path])))]
              (when (empty? roots)
                (prove! (not-any? #(= (name label) (get-in idx [:fields (:slot-id %) :name])) current)))
              (cond-> {:rows rows :field field :required required}
                (empty? roots)
                (assoc :member (cond-> {:id (ids/fn-slot-id input field) :fn-id input :slot-id field
                                        :position (+ position offset)}
                                 (defaults true) (assoc :input-default {:value nil}))))))
          (range) routes)))


(defn- analysis
  [idx owner trusted]
  (:analysis (compile/compile-stored (view/collect-frozen owner idx) owner trusted)))


(defn installed-port
  "Preserve the compiler's public identity when a single argument fans out
   to distinct occurrences. Only the original source may strengthen a
   synthetic optional alias into a required public field."
  [{:keys [graph list-uses trusted]} idx owner]
  (let [a (analysis idx owner trusted)
        {:keys [routes ports]} (evidence idx graph list-uses #{} owner a)
        [label targets] (one routes)
        {:keys [slot-id ext-name optional? captured?]} (one (surface/public-free-entries owner graph))
        field (get-in idx [:fields slot-id])
        shape (juxt :type-fn-id :name :required)
        source (get-in idx [:fields (:source-slot-id field)])
        strengthen? (false? (:required field))
        dest (if strengthen? (migration/derived-id :installed-alias-field owner slot-id) slot-id)
        ;; The parser's three request reads can already lead to a single
        ;; projected input. Keep the public identity from the original reader.
        parser (ids/fn-id "web.crud" :parse-json-body)
        leader (or (first (filter #(= [slot-id] (second %)) targets))
                   (when (and (= :request label) (= 1 (count targets))
                              (= slot-id (ids/slot-id (ids/fn-id "web.crud" :_request-body) :request))
                              (= [(migration/derived-id :json-request-field parser)] (second (first targets)))
                              (= parser (get-in idx [:by-id (peek (second (ffirst targets))) :ref-fn-id])))
                     (first targets)))]
    (prove! (and (= :checked (:status a)) leader (= label ext-name) (false? optional?) (not captured?)
                 (uuid? (:type-fn-id field)) (nil? (:org-id field))
                 (or (true? (:required field))
                     (and strengthen? (true? (:required source)) (= (:type-fn-id source) (:type-fn-id field))))
                 (every? (fn [[[_ via] [slot] :as address]]
                           (and (seq via) (= (shape field) (shape (get-in idx [:fields slot])))
                                (= {:default? false :required (:required field)} (ports address)))) targets)))
    (let [{:keys [member]} (one (proposal idx owner {:routes [[label #{leader}]] :ports ports}))
          input (:fn-id member)]
      (cond-> {:member (assoc member :id (ids/fn-slot-id input dest) :slot-id dest)
               :rows (mapv (fn [[[_ via] path]] (paths/project owner dest [via path])) (sort targets))}
        strengthen? (assoc :slot (assoc field :id dest :required true :source-slot-id slot-id))))))


(defn- moves
  [uses local-proposal]
  (let [ports (into {} (map (juxt (juxt :scope-path :target-path) :projection-path)) (mapcat :rows local-proposal))]
    (vec (for [[row n] uses
               :let [via (:scope-path row)
                     dest (ports [(subvec via n) (:target-path row)])]
               :when dest]
           (do (prove! (contains? #{"projection" "value"} (:expression-kind row)))
               [row (assoc row :scope-path (subvec via 0 n) :target-path dest)])))))


(defn callers
  "Group enclosing rows by referenced function, retaining each prefix length."
  [idx pending]
  (reduce (fn [out row]
            (reduce-kv (fn [out n edge]
                         (let [id (get-in idx [:by-id edge :ref-fn-id])]
                           (if (pending id) (update out id (fnil conj []) [row (inc n)]) out)))
                       out (:scope-path row)))
          {} (vals (:by-id idx))))


(defn relocate
  "Move a binding and its version together, retaining the archived origin."
  [plan [prior moved]]
  (let [id (:id prior)
        address (juxt (juxt :fn-id :scope-path) :target-path)
        origins (get-in plan [:mapping :binding-origins])
        origin (origins (address prior))
        rewrite (fn [r]
                  (prove! (= (address prior) (address r)))
                  (merge r (select-keys moved [:scope-path :target-path])))]
    (prove! (and (or (nil? origin) (= id origin)) (not (contains? origins (address moved)))))
    (cond-> (-> plan
                (update-in [:additions :input-binding] changes/revise :id id rewrite)
                (update-in [:additions :input-binding-version] changes/revise :input-binding-id id rewrite))
      origin (update-in [:mapping :binding-origins] #(assoc (dissoc % (address prior)) (address moved) id)))))


(defn- observe
  [idx graph uses proved original owner trusted]
  (let [checked (analysis idx owner trusted)]
    (prove! (= :checked (:status checked)))
    (original #(evidence idx graph uses proved owner checked))))


(defn- verify!
  [idx owner trusted proof changes moved]
  (let [a (analysis idx owner trusted)
        fields (get-in a [:public-input :root :fields])
        links (into {} (map (juxt :from :source)) (:projections a))]
    (prove! (and (= :checked (:status a))
                 (= (mapv first (:routes proof)) (mapv :name fields))
                 (= (mapv :required changes) (mapv :required fields))
                 (= (mapv #(vector [owner []] [(:field %)]) changes) (mapv :address fields))))
    (doseq [{:keys [scope-path target-path projection-path]} (mapcat :rows changes)]
      (prove! (= [[owner []] projection-path] (links [[owner scope-path] target-path]))))
    (doseq [row (concat (mapcat :rows changes) (map second moved))]
      (let [stored (get-in idx [:by-id (:id row)])]
        (prove! (= row (select-keys stored (keys row))))
        (inputs/validate-row! (assoc idx :bindings (:by-id idx)) stored)))))


(defn- attempt
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo error
         (when-not (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
                                "input" "types" "compile"}
                              (some-> error ex-data :type namespace))
           (throw error)))))


(defn- mounted-selector
  "Keep the original lookup on a single optional reference. Its fallback
   must be the same field supplied by the immediately enclosing caller."
  [idx owner proof changes [row n]]
  (let [{:keys [fn-id id scope-path target-path]} row
        decl (get-in idx [:fns fn-id])
        [_ _ _ locals prior] (one (callback/entries decl))
        entry (one (filter #(= (str id) (first %)) (get-in decl [:constraint 2])))
        parent (get-in idx [:by-id (first scope-path) :ref-fn-id])
        caller-field (paths/slot idx parent (name (first (one (:routes proof)))))
        port (one (:rows (one changes)))
        dest (migration/derived-id :forwarded-field owner (:scope-path port) (one target-path))]
    (prove! (and (= 2 n) (= owner (get-in idx [:by-id (second scope-path) :ref-fn-id]))
                 (= [(subvec scope-path n) target-path] ((juxt :scope-path :target-path) port))
                 (= target-path (:projection-path port))
                 (callback/packed? decl) (locals id) (= dest (get prior id dest))
                 (= callback/selector-id (:ref-fn-id row))
                 (= id (migration/derived-id :callback-envelope-lookup fn-id scope-path target-path))
                 (= [(str id) ["uuid" (str (one target-path))] nil [1 (str caller-field)]] entry)
                 (uuid? (:ref-fn-id (paths/local-row idx parent caller-field)))))
    {:handler fn-id :claims {id dest} :changes (assoc-in changes [0 :rows 0 :id] dest)}))


(defn- claim
  [idx graph uses proved original owner trusted consumers]
  (let [proof (observe idx graph uses proved original owner trusted)
        proposal-rows (proposal idx owner proof)
        mounted (when (and (= 1 (count consumers)) (:ref-fn-id (ffirst consumers))
                           (some #(not= (:slot-id %) (bound-field idx graph owner %)) (:members proof)))
                  (mounted-selector idx owner proof proposal-rows (first consumers)))
        changes (or (:changes mounted) proposal-rows)
        moved (if mounted [] (moves consumers changes))
        targets (set (map (juxt :fn-id :scope-path :target-path) (map second moved)))
        additions (vec (mapcat :rows changes))
        trial (reduce (fn [t {:keys [fn-id] :as member}] (update-in t [:members fn-id] (fnil conj []) member))
                      (-> idx
                          (update-in [:bindings owner] into additions)
                          (update :by-id into (map (juxt :id identity) additions)))
                      (keep :member changes))]
    (prove! (and (= (count targets) (count moved))
                 (not-any? (comp targets (juxt :fn-id :scope-path :target-path)) (vals (:by-id idx)))))
    (verify! trial owner trusted proof changes [])
    {:owner owner :changes changes :moved moved :proof proof :mounted mounted}))


(defn- restore
  [source plan {:keys [graph cuts births]} idx original trusted uses claims]
  (let [moved (mapcat :moved claims)
        owners (mapv :owner claims)
        resolved (set owners)
        proved (get-in plan [:mapping :proved-rename-memberships] #{})
        annotated (reduce (fn [p {:keys [handler claims]}]
                            (let [attach (partial request/attach claims)]
                              (-> p
                                  (update-in [:changes :fn] changes/revise :id handler attach)
                                  (update-in [:changes :fn-version] changes/revise :fn-id handler attach))))
                          plan (keep :mounted claims))
        candidate (changes/install source (reduce relocate annotated moved) idx (mapcat :changes claims)
                                   owners :public-alias-version)
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)]
    (doseq [cut cuts
            :let [active (filter #(<= (births (:owner %)) cut) claims)]
            :when (seq active)]
      (let [prior (ordinary/index-target (before cut) {})
            current (ordinary/index-target (after cut) {})]
        (doseq [{:keys [owner proof changes moved mounted]} active]
          (when mounted
            (prove! (= (births owner) (births (:handler mounted))))
            (prove! (= mounted (mounted-selector prior owner proof changes (one (get (callers prior #{owner}) owner))))))
          (prove! (= proof (observe prior (graph cut) uses proved original owner trusted)))
          (verify! current owner trusted proof changes moved))
        (doseq [caller (distinct (map (comp :fn-id second) (mapcat :moved active)))]
          (prove! (= :checked (:status (analysis current caller trusted)))))))
    (update candidate :exceptions
            #(filterv (fn [{:keys [code id]}] (not (and (= code :rename-projection-required) (resolved id)))) %))))


(defn- inherited?
  [idx graph proved owner]
  (let [members (aliases/aliases graph owner)
        writers (into #{} (keep (fn [{:keys [scope-path target-path expression-kind]}]
                                  (when (and (empty? scope-path) (contains? #{"ref" "value"} expression-kind))
                                    target-path))) (get-in idx [:bindings owner]))]
    (and (seq members)
         (every? (fn [{:keys [id fn-id slot-id]}]
                   (and (not= owner fn-id) (or (proved id) (writers [slot-id]) (writers [(defaults/optional-field-id slot-id)])))) members))))


(defn replay
  "Check the child's own inherited uses without granting proofs to siblings."
  [source plan {:keys [graph latest cuts births] :as history} original trusted]
  (let [pending (into #{} (keep #(when (= :rename-projection-required (:code %)) (:id %))) (:exceptions plan))]
    (if (and (seq pending) graph (= 1 (count (:branch source))))
      (let [idx (ordinary/index-target source plan)
            parents (set (mapcat :parent-ids (vals (:fns idx))))
            consumers (callers idx pending)
            uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                   (get-in source [:branch 0 :id]))
            proved (get-in plan [:mapping :proved-rename-memberships] #{})
            versions (group-by :fn-id (:fn-version source))
            g (graph latest)
            claims (vec (keep (fn [id]
                                (let [[row & others] (versions id)]
                                  (when (and (not (parents id)) row (empty? others) (nil? (:deleted-at row))
                                             (= (births id) (:change-revision row)) (contains? cuts (births id))
                                             (inherited? idx g proved id))
                                    (attempt #(claim idx g uses proved original id trusted (consumers id))))))
                              (sort pending)))]
        (or (when (seq claims) (attempt #(restore source plan history idx original trusted uses claims))) plan))
      plan)))


(defn- option-bound?
  [idx a owner writer {:keys [field reader]}]
  (let [row (get-in idx [:by-id (:id writer)])
        target [(migration/derived-id :public-html-field field)]
        root [[owner []] target]
        [edge & others] (filter #(= root (:source %)) (:projections a))
        via (second (first (:from edge)))]
    (and (= field (:slot-id writer))
         (= (:id writer) (get-in a [:scopes [] :bindings root :binding-id]))
         (= [owner [] target] (mapv row [:fn-id :scope-path :target-path]))
         (if (:list-append writer)
           (= ["ref" (:builder-id (builder/origin owner field))] ((juxt :expression-kind :ref-fn-id) row))
           (and (:value-present writer) (:value-present row) (= "value" (:expression-kind row))
                (migration/same-edn? (:value writer) (:value row))))
         edge (empty? others) (= (:fn-id reader) (get-in a [:scopes via :fn-id])))))


(defn- closed-page?
  [idx graph original trusted page proved options id writers]
  (let [a (analysis idx id trusted)
        ms (aliases/aliases graph id)
        fields (set (map :field (vals options)))]
    (and (seq ms) (= [page] (get-in graph [:fn-map id :parent-ids]))
         (every? #(or (proved (:id %)) (and (= page (:fn-id %)) (fields (:slot-id %)))) ms)
         (= {:names [] :accepted #{}} (original #(surface/surface-names id graph)))
         (= :checked (:status a)) (empty? (get-in a [:public-input :root :fields]))
         (every? (fn [[k opt]] (option-bound? idx a id (writers k) opt)) options))))


(defn replay-pages
  "Check the migrated option fields for fully supplied pages. List builders
   keep their archived identity even though the public field UUID changes."
  [source plan {:keys [graph latest cuts births] :as history} original trusted]
  (let [page (ids/fn-id "web.html" :html-page)
        pending (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan))
        owners (when graph (filter #(= [page] (get-in (graph latest) [:fn-map % :parent-ids])) pending))]
    (if-let [options (when (and (seq owners) (= 1 (count (:branch source)))) (original #(html/original-options history)))]
      (let [proved (get-in plan [:mapping :proved-rename-memberships] #{})
            writers (into {} (keep (fn [id]
                                     (when-let [ws (original #(html/original-option-writers history id options))]
                                       (when (and (= (set (keys ws)) (set (keys options))) (contains? cuts (births id)))
                                         [id ws])))) owners)
            target (revisions/structured-target-at source plan)
            verified (reduce
                       (fn [remaining cut]
                         (if (some #(<= (births %) cut) (keys remaining))
                           (let [idx (ordinary/index-target (target cut) {})
                                 g (graph cut)]
                             (into {} (filter (fn [[id ws]]
                                                (or (< cut (births id))
                                                    (attempt #(closed-page? idx g original trusted page proved options id ws)))))
                                   remaining))
                           remaining))
                       writers (rseq cuts))]
        (update plan :exceptions #(filterv (fn [{:keys [code id]}]
                                             (not (and (= :rename-projection-required code) (contains? verified id)))) %)))
      plan)))


(defn- closed-child-moves
  [idx graph uses original trusted owner]
  (let [parent (one (get-in graph [:fn-map owner :parent-ids]))
        parent-view (view/collect-frozen parent idx)
        checked (:analysis (compile/analyze-stored parent-view parent trusted))
        links (into {} (map (juxt :from :source)) (:projections checked))
        leaves (keep #(when (= :input-field (:kind %)) (:address %))
                     (vals (get-in checked [:public-input :routes])))
        rows (get-in idx [:bindings owner])]
    (prove! (and (= :checked (:status checked)) (empty? (get-in graph [:children-by-fn owner]))
                 (= (count leaves) (count rows) (count (set leaves)))
                 (empty? (original #(:accepted (surface/surface-names owner graph))))))
    (mapv (fn [{:keys [scope-path target-path expression-kind] :as row}]
            (prove! (and (= [] scope-path) (#{"value" "ref"} expression-kind)))
            (let [reader (one (original #(paths/original-reads graph row)))
                  [[root via] target :as address] (paths/terminal links uses parent reader)]
              (prove! (and (= root parent) (seq via) (= target target-path)
                           (seq (:callbacks reader)) (some #{address} leaves)))
              [row (assoc row :scope-path via)]))
          rows)))


(defn replay-closed-children
  "Place complete bindings of a newly introduced leaf inside inherited callbacks.
   Each archived writer must have one reader matching a distinct checked field.
   Older revisions or descendants need independent evidence."
  [source plan {:keys [births graph latest]} original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        groups (group-by :fn-id (filter #(pending (:id %)) (:binding source)))]
    (if (and graph (seq groups) (= 1 (count (:branch source))))
      (let [idx (ordinary/index-target source plan)
            versions (group-by :binding-id (:binding-version source))
            uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                   (get-in source [:branch 0 :id]))]
        (reduce
          (fn [prior [owner writers]]
            (or (attempt
                  (fn []
                    (let [ids (set (map :id writers))]
                      (prove! (and (= latest (births owner))
                                   (= ids (set (map :id (get-in idx [:bindings owner]))))
                                   (every? (fn [id]
                                             (let [v (one (versions id))]
                                               (and (= latest (:change-revision v)) (nil? (:deleted-at v))))) ids)))
                      (let [local-moves (closed-child-moves idx (graph latest) uses original trusted owner)
                            candidate (reduce relocate prior local-moves)
                            current (ordinary/index-target source candidate)
                            a (:analysis (compile/compile-stored (view/collect-frozen owner current) owner trusted))]
                        (prove! (and (= :checked (:status a)) (empty? (get-in a [:public-input :root :fields]))))
                        (doseq [[_ row] local-moves]
                          (prove! (= row (get-in current [:by-id (:id row)])))
                          (inputs/validate-row! (assoc current :bindings (:by-id current)) row))
                        (update candidate :exceptions
                                #(filterv (fn [{:keys [code id]}] (not (and (= :cross-reference-input code) (ids id)))) %))))))
                prior))
          plan (sort-by key groups)))
      plan)))
