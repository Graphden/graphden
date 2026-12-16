(ns graphden.input.offline-public-aliases
  "Recover a flat archived input from the checked routes of nested references."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as html]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(defn- terminal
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
    (doseq [{:keys [id fn-id slot-id]} members :when (not (proved id))]
      (let [sites (readers fn-id (keyword (get-in idx [:fields slot-id :name])))]
        (prove! (and (seq sites) (= #{[[owner []] [slot-id]]} (set (map resolve-site sites)))))))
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


(defn- moves
  [uses proposal]
  (let [ports (into {} (map (juxt (juxt :scope-path :target-path) :projection-path)) (mapcat :rows proposal))]
    (vec (for [[row n] uses
               :let [via (:scope-path row)
                     dest (ports [(subvec via n) (:target-path row)])]
               :when dest]
           (do (prove! (contains? #{"projection" "value"} (:expression-kind row)))
               [row (assoc row :scope-path (subvec via 0 n) :target-path dest)])))))


(defn- callers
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


(defn- claim
  [idx graph uses proved original owner trusted consumers]
  (let [proof (observe idx graph uses proved original owner trusted)
        changes (proposal idx owner proof)
        moved (moves consumers changes)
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
    {:owner owner :changes changes :moved moved :proof proof}))


(defn- restore
  [source plan {:keys [graph cuts births]} idx original trusted uses claims]
  (let [moved (mapcat :moved claims)
        owners (mapv :owner claims)
        resolved (set owners)
        proved (get-in plan [:mapping :proved-rename-memberships] #{})
        candidate (changes/install source (reduce relocate plan moved) idx (mapcat :changes claims)
                                   owners :public-alias-version)
        before (revisions/structured-target-at source plan)
        after (revisions/structured-target-at source candidate)]
    (doseq [cut cuts
            :let [active (filter #(<= (births (:owner %)) cut) claims)]
            :when (seq active)]
      (let [prior (ordinary/index-target (before cut) {})
            current (ordinary/index-target (after cut) {})]
        (doseq [{:keys [owner proof changes moved]} active]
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
                   (and (not= owner fn-id) (or (proved id) (writers [slot-id])))) members))))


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
