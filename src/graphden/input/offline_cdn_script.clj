(ns graphden.input.offline-cdn-script
  "Restore the flat head and script URL arguments of the archived CDN helper."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as html]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.field-receipt :as receipt]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private wrapper (ids/fn-id "web.html" :with-cdn-script))
(def ^:private page (ids/fn-id "app.page" :with-htmx))
(def ^:private editor (ids/fn-id "app.editor" :_head-htmx))
(def ^:private example (ids/fn-id "web.tests" :_anon-98d4ac886ee9aafb))
(def ^:private head (ids/slot-id wrapper :head))
(def ^:private url (ids/slot-id wrapper :url))
(def ^:private fallback (ids/slot-id (ids/fn-id "core.collections" :get) :default))
(def ^:private family #{wrapper page editor example})
(def ^:private stamp (juxt :branch-id :change-id :change-revision :created-at :author-id :author-label))
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- prove!
  [ok]
  (when-not ok (throw (ex-info "Unproved CDN script inputs" {:type ::unproved}))))


(defn- only
  [[one & more]]
  (prove! (and one (empty? more)))
  one)


(defn- reader-sites
  [graph owner field]
  (let [entries (surface/surface-entries owner graph)
        trace (fn [args]
                (let [result (routes/forwarding-origin-index graph owner (surface/translate-arguments entries args))]
                  (when-not (:complete? result)
                    (let [errors (keep :error (vals (:answers result)))]
                      (throw (ex-info "Incomplete CDN reader trace"
                                      {:type ::unproved
                                       :missing-owner? (and (seq errors)
                                                            (every? #(= :owner (:reason (ex-data %))) errors))}))))
                  (:reads result)))
        marker (Object.)
        sites (fn [reads] (filter #(identical? marker (get-in % [:origin :value])) reads))
        readers (mapv :reader (sites (trace {field marker})))]
    (prove! (and (seq readers) (= (count readers) (count (set readers)))
                 (every? #(and (= field (:name %)) (empty? (:callbacks %))) readers)))
    (doseq [[args mode] [[{} :absent] [{field nil} :supplied]]
            :let [hits (filter (comp (set readers) :reader) (trace args))]]
      (prove! (and (= (frequencies readers) (frequencies (map :reader hits)))
                   (every? #(and (= mode (get-in % [:origin :kind])) (nil? (get-in % [:origin :value]))) hits))))
    (set readers)))


(defn- archived
  [graph]
  (let [{:keys [fns edges] :as asset} (html/asset-graph graph)
        children (filter #(some family (:parent-ids %)) (vals (:fn-map graph)))
        public (into {} (for [owner family]
                          [owner (mapv (juxt :ext-name (complement :optional?))
                                       (surface/public-free-entries owner graph))]))
        sites (fn [owner k] (reader-sites graph owner k))
        native? (fn [reader path slot]
                  (and (= path (:uses reader)) (= #{slot} (set (routes/native-reader-slots graph reader)))))
        defaults {page (sites page :default) editor (sites editor :default)}]
    (prove! (and asset (= wrapper (:wrapper fns)) (= editor (:htmx fns))
                 (= (disj family wrapper) (set (map :id children))) (every? #(= [wrapper] (:parent-ids %)) children)
                 (= {wrapper [[:head true] [:url true]] page [[:head true] [:default false]]
                     editor [[:default false]] example []} public)
                 (every? #(native? (only (sites % :head)) [] (:slot-id (:collection edges))) [wrapper page])
                 (native? (only (sites wrapper :url)) (mapv (comp :id edges) [:item :element-attrs])
                          (:slot-id (:value edges)))
                 (= {page 2 editor 4} (update-vals defaults count))
                 (every? #(= fallback (:slot-id %)) (mapcat val defaults))))
    (assoc asset :public public :defaults defaults
           :writers (mapcat (:bindings-by-fn graph) [page editor example]))))


(defn- mirror
  [writer]
  (if (= editor (:fn-id writer))
    (migration/derived-id :html-assets-expression editor (:id writer))
    (:id writer)))


(defn- check-writers!
  [source plan index {:keys [writers edges fns]} writer-stamp emitted-id]
  (let [context {:branch (get-in source [:branch 0 :id])
                 :writers (group-by :binding-id (:binding-version source))
                 :functions (group-by :fn-id (:fn-version source))}
        stored (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
        copies (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        slots (group-by :fn-id writers)
        projected #{(:id (:value edges)) (:id (:collection edges))}
        row-keys [:fn-id :scope-path :target-path :expression-kind :value :value-present :ref-fn-id
                  :projection-path :projection-scope-path :type-override-fn-id :required :resolver-fn-id :terminal]]
    (prove! (= 5 (count writers)))
    (prove! (= {page #{url} editor #{head url} example #{head url}}
               (update-vals slots #(set (map :slot-id %)))))
    (prove! (= (:url fns) (:ref-fn-id (only (slots page)))))
    (prove! (every? :value-present (slots example)))
    (doseq [w (concat writers (map edges [:item :collection :tag :children :element-attrs :map :key :value]))
            :let [version (writer-stamp context w)
                  id (emitted-id w)
                  row (get-in index [:by-id id])
                  copy (only (copies id))]]
      (prove! (and version (= (stamp version) (stamp copy)) (nil? (:deleted-at copy))
                   (= id (get-in plan [:mapping :binding-origins (address row)]))
                   (= (mapv row row-keys) (mapv (stored id) row-keys))
                   (= (:id version) (:id (only (copies (:id w)))))
                   (= [[(:fn-id w) []] [(:slot-id w)]] (address row))
                   (migration/same-edn? (mapv row row-keys) (mapv copy row-keys))
                   (if (projected id)
                     (and (= "projection" (:expression-kind row)) (= [] (:projection-scope-path row))
                          (= (:slot-id w) (get-in index [:fields (only (:projection-path row)) :source-slot-id])))
                     (and (= (if (:value-present w) "value" "ref") (:expression-kind row))
                          (= (:ref-fn-id w) (:ref-fn-id row))
                          (migration/same-edn? (:value w) (:value row))
                          (not-any? row [:resolver-fn-id :type-override-fn-id :required :terminal]))))))))


(defn- checked-domains
  [index owner]
  (let [id (get-in index [:fns owner :input-type-fn-id])]
    (receipt/checked (get-in index [:fns id]) (get-in index [:members id]) (:fields index)
                     #(records/resolve-type-ref % {}))))


(defn- ordered-copy
  [source plan index]
  (let [input (get-in index [:fns wrapper :input-type-fn-id])
        members (get-in index [:members input])
        member (only (filter #(= url (:slot-id %)) members))
        id (:id member)
        origin (get-in plan [:mapping :memberships id :id])
        old (only (filter #(= origin (:id %)) (:fn-slot source)))
        before (only (filter #(= origin (:fn-slot-id %)) (:fn-slot-version source)))
        copy (only (filter #(= id (:fn-slot-id %)) (get-in plan [:additions :fn-slot-version])))
        shape (juxt :slot-id :position :input-default)
        domain (checked-domains index wrapper)
        constraint (get-in index [:fns input :constraint])
        descriptor (only (filter #(= input (:id %)) (get-in plan [:additions :fn])))
        version (only (filter #(= input (:fn-id %)) (get-in plan [:additions :fn-version])))
        physical (only (filter #(= id (:id %)) (get-in plan [:additions :fn-slot])))]
    ;; Only head carries a precise field receipt. The original URL membership
    ;; and the binding domain both stay intact.
    (prove! (and (= #{head} (set (keys domain)))
                 (= constraint (:constraint descriptor) (:constraint version))
                 (= [head] (mapv :field-id (receipt/entries constraint)))
                 (= wrapper (:owner (only (receipt/bindings constraint))))
                 (= (domain head) (:domain (first (receipt/bindings constraint))))
                 (= input (:fn-id physical)) (= (shape physical) (shape member))
                 (every? #(nat-int? (:position %)) members)
                 (= (ids/primitive-fn-id :text) (get-in index [:fields url :type-fn-id]))
                 (= input (migration/derived-id :input-type wrapper))
                 (= wrapper (:fn-id old) (:fn-id before) (get-in plan [:mapping :input-types input]))
                 (= id (migration/derived-id :membership wrapper origin))
                 (= (:id copy) (migration/derived-id :membership-version wrapper (:id before)))
                 (= input (:fn-id copy)) (= (stamp before) (stamp copy))
                 (nil? (:deleted-at before)) (nil? (:deleted-at copy))
                 (= [url 0 nil] (shape old) (shape before) (shape copy) (shape member))
                 (= 1 (:position (only (filter #(= head (:slot-id %)) members))))))
    (let [position (inc (apply max (map :position members)))
          move (fn [k rows] (mapv #(if (= id (k %)) (assoc % :position position) %) rows))]
      (-> plan
          (update-in [:additions :fn-slot] #(move :id %))
          (update-in [:additions :fn-slot-version] #(move :fn-slot-id %))))))


(defn- projection
  [owner via target field]
  {:id (migration/derived-id :cdn-script-projection owner via target)
   :fn-id owner :scope-path via :target-path [target] :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [field]})


(defn- default-claims
  [index {:keys [defaults writers]} paths emitted-id activation]
  (let [roots (into {} (map (juxt :id emitted-id)) writers)]
    (mapv (fn [owner]
            (let [input (get-in index [:fns owner :input-type-fn-id])
                  members (get-in index [:members input])
                  reads (for [{:keys [uses]} (sort-by :uses (defaults owner))
                              :let [root (roots (first uses))
                                    [scope] (scoped/replay-address paths [uses [fallback]])]]
                          (do (prove! (= owner (get-in index [:by-id root :fn-id])))
                              (projection owner (assoc scope 0 root) fallback fallback)))]
              (prove! (not-any? #(= "default" (get-in index [:fields (:slot-id %) :name])) members))
              {:owner owner :name "default" :stamp (activation owner reads)
               :member {:id (ids/fn-slot-id input fallback) :fn-id input :slot-id fallback}
               :position (inc (apply max (map :position members))) :reads (vec reads)}))
          [page editor])))


(defn- private-script
  "The standalone attrs helper requires an absolute URL. The wrapper accepts
   relative paths too. Its private instance reads the text at assoc.value."
  [plan index {:keys [fns edges]}]
  (let [versions (group-by :fn-id (get-in plan [:changes :fn-version]))
        stamps (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        local #(migration/derived-id :cdn-script-instance wrapper (fns %))
        node (fn [role input-role]
               (assoc (dissoc (get-in index [:fns (fns role)]) :author-id :author-label)
                      :id (local role) :name (str "_private-cdn-" (name role))
                      :input-type-fn-id (get-in index [:fns (fns input-role) :input-type-fn-id])))
        nodes [(node :tag :tag) (node :attrs :assoc)]
        node-versions (mapv (fn [role row]
                              (let [v (only (versions (fns role)))]
                                (prove! (nil? (:deleted-at v)))
                                (assoc (merge v (select-keys row [:name :input-type-fn-id]))
                                       :fn-id (:id row) :id (migration/derived-id :cdn-script-version (:id row) (:id v)))))
                            [:tag :attrs] nodes)
        field-keys [:tag :children :element-attrs :map :key]
        edge (comp :id edges)
        copy-id #(migration/derived-id :cdn-script-expression wrapper (edge %))
        copies (mapv (fn [k]
                       (let [owner (if (#{:map :key} k) :attrs :tag)]
                         (cond-> (assoc (dissoc (get-in index [:by-id (edge k)]) :author-id :author-label)
                                        :id (copy-id k) :fn-id (local owner))
                           (= k :element-attrs) (assoc :ref-fn-id (local :attrs))))) field-keys)
        link (projection wrapper [(edge :item) (copy-id :element-attrs)] (:slot-id (:value edges)) url)
        rows (conj copies link)
        history (mapv (fn [k r] (ordinary/projection-version (only (stamps (edge k))) (dissoc r :org-id :kind)))
                      (conj field-keys :item) rows)]
    {:fn nodes :fn-version node-versions :input-binding rows :input-binding-version history}))


(defn- install
  [source plan index spec claims]
  (let [additions (private-script plan index spec)
        item (get-in spec [:edges :item :id])
        redirect (fn [k rows]
                   (prove! (= 1 (count (filter #(= item (k %)) rows))))
                   (mapv #(if (= item (k %)) (assoc % :ref-fn-id (:id (first (:fn additions)))) %) rows))
        origins (get-in plan [:mapping :binding-origins])
        rows (:input-binding additions)
        ids (map :id (mapcat val additions))
        added (set ids)
        names (set (map (juxt :namespace-id :name) (:fn additions)))]
    (prove! (and (= (count ids) (count added)) (= (count rows) (count (set (map address rows))))
                 (not-any? (comp origins address) rows)
                 (not-any? (comp (set (map address rows)) address) (vals (:by-id index)))
                 (not-any? (comp names (juxt :namespace-id :name)) (vals (:fns index)))
                 (not-any? (comp added :id)
                           (mapcat #(concat (source %) (get-in plan [:additions %])) (keys additions)))))
    (let [candidate (-> (ordered-copy source plan index)
                        (update-in [:additions :input-binding] #(redirect :id %))
                        (update-in [:additions :input-binding-version] #(redirect :input-binding-id %))
                        (update :additions #(merge-with into % additions))
                        (update-in [:mapping :binding-origins] into (map (juxt address :id)) rows))]
      (ordinary/install-group source candidate claims some?))))


(defn- check-owner!
  [index trusted owner {:keys [public edges]} claims]
  (let [result (compile/compile-stored (view/collect-frozen owner index) owner trusted)
        {:keys [status public-input projections scopes]} (:analysis result)
        fields (get-in public-input [:root :fields])
        source (fn [id] [[owner []] [id]])
        link (only (filter #(= [url] (:projection-path %)) (get-in index [:bindings wrapper])))
        head-link (get-in index [:by-id (:id (:collection edges))])
        reads (mapcat :reads (filter #(= owner (:owner %)) claims))]
    (prove! (and (= :checked status) (= (public owner) (mapv (juxt :name :required-now?) fields))
                 (= [head] (:projection-path head-link))
                 (= [(:slot-id (:value edges))] (:target-path link))))
    (doseq [{:keys [id scope-path target-path projection-path]} (into [head-link link] reads)
            :let [reader [[owner scope-path] target-path]
                  from (source (only projection-path))
                  binding (get-in scopes [scope-path :bindings reader])]]
      (prove! (and (= id (:binding-id binding)) (= from (get-in binding [:reference :source]))
                   (some #(and (= reader (:from %)) (= from (:source %))) projections))))))


(defn- verify!
  [before after trusted spec claims]
  (let [private (map :ref-fn-id (filter #(= "ref" (:expression-kind %)) (get-in after [:bindings wrapper])))
        attrs (keep :ref-fn-id (get-in after [:bindings (only private)]))
        storage (assoc after :bindings (:by-id after))]
    (doseq [id (into family [(only private) (only attrs)]) row (get-in after [:bindings id])]
      (inputs/validate-row! storage row))
    (doseq [owner family
            :let [input (get-in before [:fns owner :input-type-fn-id])]]
      (prove! (and (= (checked-domains before owner) (checked-domains after owner))
                   (= (get-in before [:fns input :constraint]) (get-in after [:fns input :constraint]))))
      (check-owner! after trusted owner spec claims))))


(defn- replay-group
  [source plan {:keys [cuts latest births graph]} with-original trusted]
  (let [birth (get births wrapper)
        original (fn [cut] (with-original #(archived (graph cut))))
        spec (original latest)
        _ (prove! (and (pos-int? birth) (= #{birth} (set (map births family)))
                       (contains? cuts latest) (<= birth latest)
                       (= 1 (count (:branch source))) (nil? (get-in source [:branch 0 :base-branch-id]))
                       (empty? (:branch-merge source))))
        at (revisions/structured-target-at source plan)
        index (ordinary/index-target (at latest) {})
        paths (scoped/list-uses source (:by-id index) (into #{} (map :binding-id) (:binding-list-item source))
                                (get-in source [:branch 0 :id]))
        versions (group-by :fn-id (:fn-version source))
        claims (default-claims index spec paths mirror (fn [owner _] (only (versions owner))))]
    (check-writers! source plan index spec ordinary/archived-writer-stamp mirror)
    (let [candidate (install source plan index spec claims)]
      (prove! candidate)
      (let [after (revisions/structured-target-at source candidate)]
        (doseq [cut (subseq cuts >= birth)]
          (prove! (= spec (original cut)))
          (verify! (if (= latest cut) index (ordinary/index-target (at cut) {}))
                   (ordinary/index-target (after cut) {}) trusted spec claims)))
      candidate)))


(defn replay
  "Restore the helper and all three heirs at once. The existing editor page
   keeps its separately checked private instance and its nested input ABI."
  [source plan history with-original trusted]
  (let [issue? (fn [{:keys [id code entity]}]
                 (and (= :fn entity) (= :rename-projection-required code) (family id)))]
    (if-not (and (:graph history) (= family (set (map :id (filter issue? (:exceptions plan))))))
      plan
      (try
        (update (replay-group source plan history with-original trusted) :exceptions #(filterv (complement issue?) %))
        (catch clojure.lang.ExceptionInfo error
          (let [type (:type (ex-data error))]
            (if (or (= ::unproved type) (contains? #{"input" "types" "compile"} (some-> type namespace)))
              plan
              (throw error))))))))


(defn- installed-stamp
  [root {:keys [writers functions]} {:keys [id fn-id slot-id]}]
  (let [event (revisions/historical-event root (writers id))
        owner (revisions/historical-event root (functions fn-id))]
    (when (and event owner (= id (ids/binding-id fn-id slot-id))
               (= fn-id (:fn-id event)) (= slot-id (:slot-id event))
               (not-any? #(or (:author-id %) (:author-label %)) [event owner])
               (not (pos? (compare (:created-at owner) (:created-at event)))))
      event)))


(defn- activation
  "The last list operand completes the default paths. Never use the earlier
   function creation time or a later unrelated edit."
  [{:keys [root projected]} _ reads]
  (let [events (mapv #(revisions/historical-event root (projected %))
                     (distinct (mapcat :scope-path reads)))]
    (prove! (and (seq events) (every? some? events)))
    (last (sort-by (juxt :created-at :id) events))))


(defn- stable-defaults!
  [{:keys [timeline] :as ctx} closure spec {:keys [owner] birth :stamp}]
  (let [expected (get-in spec [:defaults owner])
        at (:graph @timeline)
        cuts (subseq (revisions/closure-cuts ctx closure) >= (:created-at birth))]
    (prove!
      (reduce (fn [seen cut]
                (try
                  (prove! (= expected (reader-sites (at cut) owner :default)))
                  true
                  (catch clojure.lang.ExceptionInfo e
                    ;; Early imports can still reference an absent function.
                    ;; Once the graph resolves, every subsequent cut must resolve.
                    (if (and (not seen) (:missing-owner? (ex-data e))) false (throw e)))))
              false cuts))))


(defn replay-installed
  "Use the installation's own writers and historical list operands. In the
   installed graph the editor still owns its original bindings."
  [{:keys [source root graph target installed original list-paths] :as ctx} plan trusted closure-of resolve-plan]
  (let [issue? #(and (= :fn (:entity %)) (= :rename-projection-required (:code %)) (family (:id %)))]
    (if-not (and (= family (set (map :id (filter issue? (:exceptions plan)))))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))) family))
      plan
      (try
        (let [spec (archived graph)
              claims (default-claims target spec @list-paths :id (partial activation ctx))]
          (check-writers! source plan target spec (partial installed-stamp root) :id)
          (doseq [owner family]
            (let [closure (closure-of owner)]
              (prove! (seq closure))
              (when-let [claim (first (filter #(= owner (:owner %)) claims))]
                (stable-defaults! ctx (set closure) spec claim))))
          (let [candidate (install source plan target spec claims)]
            (prove! candidate)
            (verify! target (:target (resolve-plan candidate)) trusted spec claims)
            (update candidate :exceptions #(filterv (complement issue?) %))))
        (catch clojure.lang.ExceptionInfo error
          (let [type (:type (ex-data error))]
            (if (or (= ::unproved type) (contains? #{"input" "types" "compile"} (some-> type namespace)))
              plan
              (throw error))))))))
