(ns graphden.input.offline-marketplace-readers
  "Recover the package argument shared by catalog lookups and their callbacks."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-conditional-requests :as requests]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private text-type (ids/primitive-fn-id :text))
(def ^:private attrs (ids/slot-id (ids/fn-id "web.html" :hiccup) :attrs))


(defn- latest
  [events]
  (prove! (every? some? events))
  (last (sort-by (juxt :created-at :id) events)))


(defn- package-addresses
  [{:keys [graph] :as ctx} repeated-capture? owner analysis {:keys [captured?]}]
  (let [raw (if captured?
              (routes/captured-readers graph owner :pkg-name)
              (:readers (routes/supplied-reader-ownership graph owner :pkg-name)))
        uses (requests/item-paths ctx raw)
        expand (partial paths/terminal {} uses owner)
        sites (mapv #(assoc % :uses (second (first (expand %)))) raw)
        {active true other false} (group-by #(boolean (get-in analysis [:scopes (:uses %)])) sites)
        links (into {} (map (juxt :from :source)) (concat (:projections analysis) (:input-routes analysis)))
        reached (set (map (partial paths/terminal links {} owner) active))
        fields (filter #(= :input-field (:kind %)) (vals (get-in analysis [:public-input :routes])))]
    ;; A renamed callback may be reached again through the inherited port.
    ;; Require an actual projection between those two occurrences.
    (prove! (and (seq active) (= :checked (:status analysis))
                 (every? (fn [site] (some #(repeated-capture? graph owner analysis % site) active)) other)
                 (= reached (set (map :address fields)))
                 (every? #(and (:required %) (:whole-bindable? %) (= :text (:type %))) fields)))
    reached))


(defn- labels
  [owner field addresses]
  (let [[[_ via] path] (first (sort (filter #(= [field] (second %)) addresses)))]
    (prove! (and (seq via) (every? (fn [[[id scope] target]]
                                     (and (= owner id) (seq scope) (= 1 (count target)))) addresses)))
    (mapv (fn [[[_ scope] target]]
            (let [base {:fn-id owner :scope-path scope :target-path target :public-root true :value-present false}]
              (if (= [scope target] [via path])
                (assoc base :id (migration/derived-id :public-root owner via path) :public-name "pkg-name")
                (assoc base :id (migration/derived-id :public-reader owner scope target)
                       :expression-kind "projection" :projection-scope-path via :projection-path path))))
          (sort addresses))))


(defn- attributes
  "Table cells read the caller's optional attributes, independently of
   the enclosing row's own computed class and version."
  [{:keys [graph] :as ctx} owner analysis {:keys [captured? optional? slot-id via]}]
  (let [sites (routes/captured-readers graph owner :attrs)
        uses (requests/item-paths ctx sites)
        address (partial paths/terminal {} uses owner)
        expected (set (map address sites))
        reads (filter #(and (= :dependency-input (:role %)) (= [attrs] (second (:from %)))) (:input-routes analysis))
        from-row? (fn [{[[_ [edge]]] :from :keys [source]}]
                    (= [[owner [edge]] [attrs]] source))]
    (prove! (and captured? optional? (= attrs slot-id) (seq sites)
                 (every? from-row? reads)
                 (= expected (set (map :from reads))) (= (count sites) (count expected))
                 (every? (fn [site]
                           (let [[_ _ child edge] (one (:callbacks site))]
                             (and (= via child) (= edge (first (:uses site)))
                                  (= #{attrs} (routes/native-reader-slots graph site))))) sites)))
    (mapv (fn [[[_ scope] path]]
            (assoc (paths/project owner attrs [scope path])
                   :id (migration/derived-id :cell-attributes owner scope path)))
          (sort expected))))


(defn- moved-frame
  "A lone writer may be renamed to the approved alias of the same slot,
   or an inherited annotation may belong at both original read sites."
  [{:keys [target stock graph root projected origins] :as ctx} owner issue]
  (let [id (:id issue)
        row (one (get-in target [:bindings owner]))
        old (one (:target-path row))
        event (revisions/single-root-event root (projected id))
        input (get-in target [:fns owner :input-type-fn-id])
        expected (get-in stock [:by-id id])
        rows (remove #(= id (:id %)) (get-in stock [:bindings owner]))
        prior (set (map :id (get-in target [:members input])))
        added (remove #(prior (:id %)) (get-in stock [:members input]))
        steps (into {} (for [edge (set (mapcat :scope-path (cons expected rows)))]
                         [edge (requests/step ctx edge)]))
        base {:owner owner :input input :routes (vec rows) :members (vec added) :events [event] :steps steps}]
    (prove! (and event (= (:created-at event) (:created-at (latest (cons event (vals steps)))))
                 (= id (:id row) (origins [[owner []] [old]])) (empty? (:scope-path row))
                 (= id (:id expected)) (not-any? (comp (:by-id target) :id) rows)))
    (if (:ref-fn-id row)
      (let [field (:slot-id (one added))
            slot (get-in stock [:fields field])
            original (get-in target [:fields old])
            sites (paths/original-reads graph row)
            uses (requests/item-paths ctx sites)
            addresses (map (partial paths/terminal {} uses owner) sites)]
        (prove! (and (= field (ids/slot-id owner :card)) (= "item" (:name slot)) (uuid? (:source-slot-id slot))
                     (= (select-keys original [:name :source-slot-id :type-fn-id :required])
                        (select-keys slot [:name :source-slot-id :type-fn-id :required]))
                     (nil? (get-in target [:fields field])) (= [field] (:target-path expected))
                     (= (count sites) (count rows) 2)
                     (= (set addresses) (set (map (fn [r] [[owner (:scope-path r)] (:target-path r)]) rows)))
                     (every? #(= ["projection" [] [field]]
                                 ((juxt :expression-kind :projection-scope-path :projection-path) %)) rows)))
        (assoc base :slots {field slot} :births {field event} :edits {id {:target-path [field]}}))
      (let [other (one rows)]
        (prove! (and (empty? added) (= text-type (:type-override-fn-id row) (:type-override-fn-id other))
                     (= [old] (:target-path expected) (:target-path other))
                     (not-any? :expression-kind [row other]) (seq (:scope-path expected))
                     (seq (:scope-path other))))
        (assoc base :edits {id {:scope-path (:scope-path expected)}})))))


(defn- label-frame
  [{:keys [graph target projected] :as ctx} {:keys [analyze repeated-capture?]} owner]
  (let [[entry & rest-entries] (surface/public-free-entries owner graph)
        input (get-in target [:fns owner :input-type-fn-id])
        a (analyze target owner)
        reached (package-addresses ctx repeated-capture? owner a entry)
        names (when-not (= reached #{[[owner []] [(:slot-id entry)]]})
                (labels owner (:slot-id entry) reached))
        cells (when (seq rest-entries) (attributes ctx owner a (one rest-entries)))
        all (into (vec names) cells)
        steps (into {} (for [id (set (mapcat :scope-path all))] [id (requests/step ctx id)]))
        destination #(requests/destination-event ctx %)
        birth (fn [r] (latest (cons (destination r) (map steps (:scope-path r)))))
        leader (when names (birth (one (filter :public-name names))))
        stamps (into {} (map (fn [r] [(:id r) (latest [leader (birth r)])]) names))
        stamps (into stamps (map (juxt :id birth)) cells)
        members (get-in target [:members input])]
    (prove! (and (not-any? (comp projected :id) all)
                 (or (empty? cells) (not-any? #(= attrs (:slot-id %)) members))))
    (cond-> {:owner owner :input input :routes all :adapter-stamps stamps}
      (seq cells)
      (assoc :members [{:fn-id input :slot-id attrs :id (ids/fn-slot-id input attrs)
                        :position (inc (apply max (map :position members)))}]
             :births {attrs (first (sort-by (juxt :created-at :id) (map birth cells)))}))))


(defn- helpers
  [{:keys [stock target]} {:keys [candidate]} dependencies]
  (for [owner (sort dependencies)
        :let [input (get-in stock [:fns owner :input-type-fn-id])
              missing (remove (set (map :slot-id (get-in target [:members input])))
                              (map :slot-id (get-in stock [:members input])))]
        :when (and (= 2 (count missing)) (some #(= "pkg-name" (get-in stock [:fields % :name])) missing)
                   (some (fn [{:keys [id target-path]}]
                           (and (= target-path [(migration/derived-id :lexical-field id)])
                                (some #{(first target-path)} missing)))
                         (get-in stock [:bindings owner])))
        :let [frame (candidate owner)]
        :when frame]
    frame))


(defn- restore
  [{:keys [graph target stock installed original] :as ctx} plan
   {:keys [install analyze closure candidate contract resolve-plan] :as ops}]
  (let [namespace-id (get-in graph [:fn-map (ids/fn-id "app.marketplace" :_mki-rows) :namespace-id])
        groups (group-by #(get-in target [:by-id (:id %) :fn-id])
                         (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        pairs (for [[owner issues] (sort-by (comp str key) groups)
                    :when (and namespace-id (= namespace-id (get-in graph [:fn-map owner :namespace-id]))
                               (installed owner) (migration/same-edn? (installed owner) (original owner))
                               (empty? (get-in graph [:children-by-fn owner]))
                               (= :pkg-name (:ext-name (first (surface/public-free-entries owner graph)))))
                    :let [family (closure owner)]
                    :when family
                    :let [frame (or (candidate owner) (moved-frame ctx owner (one issues)))]]
                [frame issues family])]
    (if (seq pairs)
      (let [support (helpers ctx ops (set (mapcat last pairs)))
            frames (into (mapv first pairs) support)
            trial (install target plan frames (mapcat second pairs))
            current (resolve-plan trial)
            interim (:target current)]
        (prove! (and interim (every? #(migration/same-edn? (contract stock (:owner %)) (contract interim (:owner %))) frames)))
        (let [extra (mapv #(label-frame current ops (:owner (first %))) pairs)
              result (install interim trial extra [])
              after (:target (resolve-plan result))]
          (prove! after)
          (doseq [[{:keys [owner members edits]} issues] pairs
                  issue issues]
            (let [id (:id issue)
                  r (get-in after [:by-id id])]
              (prove! (and (= owner (:fn-id r))
                           (or (and (get-in edits [id :scope-path]) (= text-type (:type-override-fn-id r)))
                               (some #(= [(:slot-id %)] (:target-path r)) members))))))
          (doseq [{:keys [owner routes]} (concat extra support)]
            (let [analysis (analyze after owner)
                  entries (surface/public-free-entries owner graph)
                  fields (get-in analysis [:public-input :root :fields])]
              (prove! (and (= :checked (:status analysis))
                           (= (mapv :ext-name entries) (mapv :name fields))
                           (= (mapv (comp not :optional?) entries) (mapv :required fields))
                           (every? #(= % (select-keys (get-in after [:by-id (:id %)]) (keys %))) routes)))))
          result))
      plan)))


(defn replay
  "Keep catalog helper ports, their call sites and shared public labels together."
  [ctx plan ops]
  (try
    (restore ctx plan ops)
    (catch clojure.lang.ExceptionInfo e
      (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e)))))
