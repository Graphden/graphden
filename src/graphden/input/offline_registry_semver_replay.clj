(ns graphden.input.offline-registry-semver-replay
  "Restore arguments of the archived Registry selector and its closed callers."
  (:refer-clojure :exclude [selector])
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-lexical-callbacks :as lexical]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private selector (registry :semver-pick))
(def ^:private resolver (registry :resolve-package-version))
(def ^:private aliased (registry :_pkgv-resolved))
(def ^:private marketplace (ids/fn-id "app.marketplace" :_anon-5a72138f06c685cf))
(def ^:private install (registry :_pkg-install-needs-resolved))
(def ^:private publish (registry :_pkg-pub-secrets-resolved))
(def ^:private previous (registry :_pub-prev-version))
(def ^:private apply-route (ids/fn-id "app.marketplace" :api-marketplace-apply))


(def ^:private readers
  {selector {:spec 4 :versions 1}
   resolver {:spec 4 :pkg-name 1}
   aliased {:pkg-name 1 :spec 4 :pkg-version 4}
   (registry :_pkg-panel-latest) {:item 1}
   marketplace {:request 12}
   install {:request 12}
   publish {:request 6}
   previous {:pkg-version 1 :pkg-name 1}})


(defn- prove!
  [condition]
  (when-not condition
    (throw (ex-info "Unproved selector replay" {:type ::unproved}))))


(defn- archived-sites
  [graph owner field n]
  (let [sites (:readers (routes/supplied-reader-ownership graph owner field))
        entries (surface/surface-entries owner graph)
        site #(select-keys (:reader %) [:fn-id :slot-id :name :callbacks :uses])]
    (prove! (= n (count sites)))
    (doseq [args [{} {field nil} {field (Object.)}]
            :let [trace (routes/forwarding-origin-index graph owner (surface/translate-arguments entries args))
                  hits (filter (comp sites site) (:reads trace))]]
      (prove! (and (:complete? trace) (= sites (set (map site hits))) (= n (count hits))
                   (every? (fn [{:keys [origin]}]
                             (if (contains? args field)
                               (and (= :supplied (:kind origin)) (identical? (args field) (:value origin)))
                               (= :absent (:kind origin)))) hits))))
    sites))


(defn- archived-readers
  [graph owner]
  (let [expected (readers owner)]
    (prove! (and (some #{selector} (lookups/inheritance-chain* owner graph))
                 (= (set (keys expected)) (:accepted (surface/surface-names owner graph)))))
    (into {} (for [[field n] expected] [field (archived-sites graph owner field n)]))))


(defn- analysis
  [index trusted root]
  (let [result (:analysis (compile/compile-stored (view/collect-frozen root index) root trusted))]
    (prove! (= :checked (:status result)))
    result))


(defn- destinations
  [index trusted owner]
  (let [public (:public-input (analysis index trusted owner))]
    (for [[path route] (:routes public)
          :let [[[_ scope] target] (:address route)]
          :when (and (= :input-field (:kind route)) (seq scope))]
      [(last path) scope target])))


(defn- covers?
  [[_ scope target] [uses path]]
  (if (= uses scope)
    (= target path)
    (and (< (count scope) (count uses)) (= scope (subvec uses 0 (count scope))))))


(defn- claim
  [index uses archive stamps owner field leaves]
  (let [key (if (= owner previous) :pkg-version :request)
        input (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members input])
        matches (for [{:keys [slot-id] path :uses} (get-in archive [owner key])
                      :let [address (scoped/replay-address uses [path [slot-id]])
                            [one & remaining] (filter #(covers? % address) leaves)]]
                  (do (prove! (and one (empty? remaining))) one))
        [stamp & more] (stamps owner)]
    ;; Multiple archived reads may already be supplied by one nested request
    ;; argument. Every occurrence must land under exactly one such argument.
    (prove! (and (uuid? field) (= (name key) (get-in index [:fields field :name]))
                 (= (set leaves) (set matches)) (every? #(= key (first %)) leaves)
                 (empty? more) stamp (nil? (:deleted-at stamp))
                 (not-any? #(= (name key) (get-in index [:fields (:slot-id %) :name])) members)))
    {:owner owner :name (name key) :stamp stamp
     :position (inc (reduce max -1 (keep :position members)))
     :member (cond-> {:id (ids/fn-slot-id input field) :fn-id input :slot-id field}
               (#{marketplace install} owner) (assoc :input-default {:value nil}))
     :reads (mapv (fn [[_ scope target]]
                    {:id (migration/derived-id :archived-semver-argument owner scope target)
                     :fn-id owner :scope-path scope :target-path target :expression-kind "projection"
                     :value-present false :projection-scope-path [] :projection-path [field]})
                  (sort leaves))}))


(defn- claims
  [source index trusted archive stamps]
  (let [uses (scoped/list-uses source (:by-id index) (into #{} (map :binding-id) (:binding-list-item source))
                               (get-in source [:branch 0 :id]))
        leaves (into {} (for [owner [marketplace install publish previous]]
                          [owner (vec (destinations index trusted owner))]))
        ring (first (last (first (leaves marketplace))))
        nullable (migration/derived-id :query-request-type (ids/fn-id "web.ring-adapter" :ring-request-shape))
        query (ids/slot-id (ids/fn-id "web.crud" :query-param) :request)
        content (ids/slot-id (ids/fn-id "web.crud" :_request-content-type) :request)
        raw (ids/slot-id (ids/fn-id "web.crud" :_request-body) :request)
        version (ids/slot-id (registry :_pub-prev-spec) :pkg-version)]
    ;; Publish accepts the optional raw body reader. The two Ring consumers
    ;; instead share the nullable request with an explicit omission default.
    (prove! (and (= {marketplace {[ring] 2}
                     install {[query] 2 [raw] 4 [content] 2}
                     publish {[raw] 4 [content] 2}
                     previous {[version] 1}}
                    (update-vals leaves #(frequencies (map last %))))
                 (= nullable (get-in index [:fields ring :type-fn-id]))
                 (false? (get-in index [:fields ring :required]))))
    (mapv (fn [[owner field]] (claim index uses archive stamps owner field (leaves owner)))
          [[marketplace ring] [install ring] [publish raw] [previous version]])))


(defn- address
  [{:keys [fn-id scope-path target-path]}]
  [[fn-id scope-path] target-path])


(defn- consumers
  [index writer-claims]
  (let [calls (into {} (map (juxt :owner identity)) writer-claims)]
    (for [{:keys [scope-path target-path] :as row} (vals (:by-id index))
          n (range (count scope-path))
          :let [owner (get-in index [:by-id (nth scope-path n) :ref-fn-id])
                {:keys [member reads]} (calls owner)]
          :when member
          :let [site [(subvec scope-path (inc n)) target-path]]
          :when (some #(= site ((juxt :scope-path :target-path) %)) reads)]
      {:row row :owner owner :site site
       :destination (assoc row :scope-path (subvec scope-path 0 (inc n)) :target-path [(:slot-id member)])})))


(defn- rebase
  [source plan index writer-claims]
  (let [entries (vec (consumers index writer-claims))
        groups (vals (group-by (comp address :destination) entries))
        archived (into #{} (map :id) (concat (:binding source) (:binding-list-item source) (:input-binding source)))
        occupied (set (map address (vals (:by-id index))))
        origins (get-in plan [:mapping :binding-origins])
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        identities (group-by :id (get-in plan [:additions :input-binding]))
        expected (into {} (for [{:keys [owner reads]} writer-claims] [owner (set (map (juxt :scope-path :target-path) reads))]))
        old (map :row entries)
        moves (into {} (map (fn [xs]
                              (let [row (:destination (first (sort-by (comp :id :row) xs)))] [(:id row) row]))) groups)
        removed (into #{} (comp (map :id) (remove moves)) old)
        edit (fn [id-key rows]
               (into [] (comp (remove (comp removed id-key))
                              (map #(merge % (select-keys (moves (id-key %)) [:scope-path :target-path])))) rows))]
    ;; Only complete groups of generated projections can move. Keep one of
    ;; their own IDs and stamps. No physical source writer is coalesced.
    (prove! (= {publish 12 previous 7} (frequencies (map :owner entries))))
    (prove! (= (count entries) (count (set (map :id old)))))
    (doseq [xs groups :let [{:keys [owner destination]} (first xs)
                            rows (map :row xs)]]
      (prove! (and (not (occupied (address destination))) (not (contains? origins (address destination)))
                   (= (expected owner) (set (map :site xs))) (= (count xs) (count (expected owner)))
                   (apply = (map :projection-path rows))
                   (apply = (map (juxt :branch-id :change-id :change-revision)
                                 (mapcat #(versions (:id %)) rows))))))
    (doseq [{:keys [id projection-path] :as row} old
            :let [[v & extra] (versions id)
                  [r & other] (identities id)]]
      (prove! (and (not (archived id)) (= id (origins (address row)))
                   r v (empty? extra) (empty? other) (nil? (:deleted-at v))
                   (= (dissoc r :id) (select-keys v (keys (dissoc r :id))) (select-keys row (keys (dissoc r :id))))
                   (= ["projection" false []] ((juxt :expression-kind :value-present :projection-scope-path) row))
                   (= 1 (count projection-path))
                   (not-any? some? (map row [:ref-fn-id :resolver-fn-id :type-override-fn-id :terminal :required :public-name])))))
    [(-> plan
         (update-in [:additions :input-binding] (partial edit :id))
         (update-in [:additions :input-binding-version] (partial edit :input-binding-id))
         (update-in [:mapping :binding-origins]
                    #(into (apply dissoc % (map address old)) (map (juxt address :id)) (vals moves))))
     (vals moves)]))


(defn- projected-readers
  [root after {:keys [owner member reads]}]
  (into {}
        (for [[scope node] (:scopes after) :when (= owner (:fn-id node))
              :let [source [[root scope] [(:slot-id member)]]]]
          [source (mapv (fn [{:keys [id target-path scope-path]}]
                          (let [path (into scope scope-path)
                                target [[root path] target-path]
                                row (get-in after [:scopes path :bindings target])]
                            (prove! (= [id :projection source]
                                       [(:binding-id row) (get-in row [:reference :mode])
                                        (get-in row [:reference :source])]))
                            target)) reads)])))


(defn- restore-sites
  [groups old new]
  ;; One call to a restored parameter represents a contiguous run of the
  ;; original receivers. Compare the ordered runs first, then expand only
  ;; the complete, bijective blocks using the archived receiver order.
  (let [sources (into {} (for [[source targets] groups target targets] [target source]))
        collapse (fn [site] (if-let [src (sources (:target site))] (assoc site :target src) site))
        runs (partition-by collapse old)]
    (prove! (= (count sources) (count (mapcat val groups))))
    (prove! (= (mapv (comp collapse first) runs) new))
    (vec (mapcat (fn [call run]
                   (if-let [targets (groups (:target call))]
                     (do (prove! (= (frequencies (map #(assoc call :target %) targets)) (frequencies run)))
                         (map #(assoc call :target (:target %)) run))
                     (do (prove! (= 1 (count run))) [call])))
                 new runs))))


(defn- check-mount
  [before after trusted root writer-claim]
  (let [inspect (fn [index]
                  (try (analysis index trusted root)
                       (catch clojure.lang.ExceptionInfo error
                         (let [{:keys [type code scope] :as data} (ex-data error)]
                           ;; An unrelated marketplace binding may already
                           ;; fail before the selector is reached.
                           (if (and (= root apply-route) (= type :input/unresolved-contract)
                                    (= code :unknown-field) (= root (first scope))
                                    (not-any? #(= marketplace (get-in index [:by-id % :ref-fn-id])) (second scope)))
                             {:failure data}
                             (throw error))))))
        old (inspect before)
        new (inspect after)]
    (if (:failure old)
      (prove! (= old new))
      (let [groups (when writer-claim (projected-readers root new writer-claim))
            restore (fn [[key closure]]
                      (let [prior (get-in old [:closures key :call-sites])]
                        [key (if (= prior (:call-sites closure))
                               closure
                               (assoc closure :call-sites (restore-sites groups prior (:call-sites closure))))]))
            restored (assoc new :closures (into {} (map restore) (:closures new)))]
        (when (= root (registry :api-packages-panel-install))
          (let [receivers (mapcat val groups)
                calls (fn [local-analysis targets]
                        (frequencies (filter (set targets)
                                             (map :target (mapcat :call-sites (vals (:closures local-analysis)))))))]
            (prove! (and (= 2 (count groups)) (= 16 (count receivers))
                         (= (frequencies receivers) (calls old receivers))
                         (= (frequencies (keys groups)) (calls new (keys groups)))))))
        (prove! (lexical/preserved-callbacks? old restored #{}))))))


(defn- verify-owner
  [index trusted owner writer-claim]
  (let [{:keys [public-input closures] :as result} (analysis index trusted owner)
        fields (map :name (get-in public-input [:root :fields]))]
    (prove! (and (= (set fields) (set (keys (readers owner))))
                 (= (count fields) (count (readers owner)))
                 (not-any? (comp seq :external-captures) (vals closures))))
    (when writer-claim
      (let [route (get-in public-input [:routes [(keyword (:name writer-claim))]])
            port [[owner []] [(get-in writer-claim [:member :slot-id])]]]
        (prove! (= [:input-field true port] ((juxt :kind :whole-bindable? :address) route)))
        (prove! (= #{port} (set (keys (projected-readers owner result writer-claim)))))))))


(defn- verify-declarations
  [source index stamps]
  (let [provenance {:branch (get-in source [:branch 0 :id]) :functions stamps
                    :writers (group-by :binding-id (:binding-version source))}
        spec (ids/slot-id selector :spec)
        versions (ids/slot-id selector :versions)
        input-alias (ids/slot-id aliased :pkg-version)
        receipt (get-in index [:fns aliased :constraint])
        [tag pairs] (when (vector? receipt) receipt)]
    (prove! (= [spec (ids/slot-id (registry :_anon-8c0e7d364095c6c6) :spec)
                (ids/slot-id (registry :_anon-9247da050c44fc74) :versions)]
               (mapv #(get-in index [:fields % :source-slot-id]) [input-alias spec versions])))
    (prove! (= :graphden.input/alias-reader-precedence-v1 tag))
    (prove! (and (vector? pairs) (= 4 (count pairs))))
    (doseq [id (remove #{selector} (keys readers))]
      (prove! (= [(if (= resolver id) selector resolver)] (get-in index [:fns id :parent-ids]))))
    (doseq [[owner field] [[selector spec] [selector versions] [aliased input-alias]]
            :let [input (get-in index [:fns owner :input-type-fn-id])]]
      (prove! (and (uuid? (get-in index [:fields field :source-slot-id]))
                   (= 1 (count (filter #(= field (:slot-id %)) (get-in index [:members input])))))))
    (doseq [{:keys [id fn-id slot-id ref-fn-id value value-present] :as writer} (:binding source)
            :when (readers fn-id)
            :let [row (get-in index [:by-id id])]]
      (prove! (and (ordinary/archived-writer-stamp provenance writer) row
                   (= [fn-id [] [slot-id] ref-fn-id value (boolean value-present)]
                      ((juxt :fn-id :scope-path :target-path :ref-fn-id :value :value-present) row)))))))


(defn- parent-surface
  [index trusted id restored prior]
  (try
    (mapv :name (get-in (analysis index trusted id) [:public-input :root :fields]))
    (catch clojure.lang.ExceptionInfo error
      ;; The generated list is an operand, never a public root. When
      ;; compiled alone it lacks the surrounding callback argument type.
      ;; Compare all prior obligations in order. Only unconstrained reads
      ;; of the restored pkg-version projections are new in this operand.
      (let [constraint (get-in index [:fns id :constraint])
            [kind owner] (when (vector? constraint) constraint)]
        (if (and (= kind "graphden.input/list-constructor/2")
                 (= owner (str (registry :_pub-err-breaking)))
                 (= :runtime-obligations-required (:code (ex-data error))))
          (let [{local-analysis :analysis} (compile/analyze-stored (view/collect-frozen id index) id trusted)
                version (ids/slot-id (registry :_pub-prev-spec) :pkg-version)
                earlier (set (:obligations prior))
                projected? (fn [{:keys [kind trigger expected-type] input-address :address :as obligation}]
                             (let [row (get-in local-analysis [:scopes (get-in input-address [0 1]) :bindings input-address])]
                               (and (not (earlier obligation)) (contains? restored (:binding-id row))
                                    (= [:projection [version] :value-type :field-read :any]
                                       [(get-in row [:reference :mode]) (last input-address) kind trigger expected-type]))))]
            (prove! (= :checked (:status local-analysis)))
            {:failure (ex-data error) :obligations (filterv (complement projected?) (:obligations local-analysis))
             :public (mapv :name (get-in local-analysis [:public-input :root :fields]))})
          (throw error))))))


(defn- verify-target
  [before after trusted writer-claims moves verified]
  (let [by-owner (into {} (map (juxt :owner identity)) writer-claims)
        restored (into #{} (map :id) (concat moves (mapcat :reads writer-claims)))
        parents (into (set (map :fn-id moves))
                      (keep #(when (by-owner (:ref-fn-id %)) (:fn-id %))) (vals (:by-id before)))]
    (doseq [row (concat moves (mapcat :reads writer-claims))]
      (prove! (= row (select-keys (get-in after [:by-id (:id row)]) (keys row))))
      (inputs/validate-row! (assoc after :bindings (:by-id after)) row))
    (let [mounts {(registry :api-packages-panel-install) (by-owner install)
                  (registry :api-packages-panel-publish) nil
                  apply-route (by-owner marketplace)}
          roots (into parents (concat (keys readers) (keys mounts)))
          ;; Snapshot IDs are freshly allocated on each read. Reuse proof
          ;; only for identical reachable rows and policies on both sides.
          contexts (into {} (for [id roots]
                              [id (mapv #(dissoc (view/collect-frozen id %) :snapshot-id) [before after])]))]
      (when-not (= contexts @verified)
        (doseq [owner (keys readers)]
          (verify-owner after trusted owner (by-owner owner)))
        (doseq [id parents :let [prior (parent-surface before trusted id #{} nil)]]
          (prove! (= prior (parent-surface after trusted id restored prior))))
        (doseq [[root writer-claim] mounts]
          (check-mount before after trusted root writer-claim))
        (vreset! verified contexts)))))


(defn- replay-group
  [source plan {:keys [latest cuts graph births]} with-original trusted]
  (let [birth (births selector)
        _ (prove! (and (pos-int? birth) (= #{birth} (set (map births (keys readers))))))
        active (subseq cuts >= birth)
        original (fn [cut]
                   (let [g (graph cut)]
                     (with-original
                       #(into {} (for [owner (keys readers)] [owner (archived-readers g owner)])))))
        archive (original latest)
        stamps (group-by :fn-id (:fn-version source))
        before-at (revisions/structured-target-at source plan)
        before (ordinary/index-target (before-at latest) {})
        group (claims source before trusted archive stamps)
        [rebased moves] (rebase source plan before group)
        candidate (ordinary/install-group source rebased group some?)]
    (prove! (and candidate (seq active)))
    (let [after-at (revisions/structured-target-at source candidate)
          verified (volatile! nil)]
      (doseq [cut active
              :let [old (if (= cut latest) before (ordinary/index-target (before-at cut) {}))
                    new (ordinary/index-target (after-at cut) {})]]
        (prove! (= archive (original cut)))
        (verify-declarations source new stamps)
        (verify-target old new trusted group moves verified)))
    candidate))


(defn replay
  "Restore the complete archived SemVer group or leave the plan untouched.
   Run inside the target schema after the ordinary selector and relay phases."
  [source plan history with-original trusted]
  (let [issue? (fn [{:keys [code entity id]}]
                 (and (= :rename-projection-required code) (= :fn entity) (contains? readers id)))
        pending (filter issue? (:exceptions plan))]
    (if-not (= (set (keys readers)) (set (map :id pending)))
      plan
      (try
        (update (replay-group source plan history with-original trusted) :exceptions #(filterv (complement issue?) %))
        (catch clojure.lang.ExceptionInfo error
          (let [type (:type (ex-data error))]
            (if (or (= ::unproved type) (contains? #{"input" "types" "compile"} (some-> type namespace)))
              plan
              (throw error))))))))


(defn- same-invalid-callback?
  [original projected]
  (and (= :compile/invalid-lambda-params (:type original))
       (uuid? (:fn-id original)) (= (:fn-id original) (:fn-id projected))
       (seq (:unknown original)) (= (:declared original) (:unknown original))
       (= :input/unresolved-contract (:type projected))
       (= :invalid-lambda-params (:code projected))))


(defn- same-argument?
  [result key {:keys [uses slot-id]}]
  (let [port (get-in result [:public-input :routes [key] :address])
        [link & extra] (filter #(= port (:source %)) (:projections result))
        [[owner path] target] (:from link)
        getter (ids/fn-id "core.collections" :get)]
    (and (= [[previous []] [slot-id]] port)
         (empty? extra) (= previous owner)
         (or (and (= uses path) (= [slot-id] target))
             (and (= :pkg-name key) (seq path) (= uses (pop path))
                  (= getter (get-in result [:scopes path :fn-id]))
                  (= [(ids/slot-id getter :default)] target)
                  (= (peek path) (get-in result [:scopes uses :bindings [[previous uses] [slot-id]] :binding-id])))))))


(defn- previous-cut?
  [graph target trusted]
  (let [sites (try (into {} (for [k (keys (readers previous))]
                              [k (first (archived-sites graph previous k 1))]))
                   (catch clojure.lang.ExceptionInfo e (ex-data e)))
        result (try (analysis target trusted previous)
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (if (:type sites)
      (same-invalid-callback? sites result)
      (and (= :checked (:status result))
           (= (:names (surface/surface-names previous graph))
              (mapv :name (get-in result [:public-input :root :fields])))
           (every? (fn [[k site]] (same-argument? result k site)) sites)))))


(defn verified-previous?
  "Check the inherited package name and local version at each change.
   A broken historical callback must fail at the same function in both graphs."
  [{:keys [source root timeline] :as ctx} plan trusted owner closure start]
  (when (= previous owner)
    (let [cuts (subseq (revisions/closure-cuts ctx closure) >= start)]
      (when-let [at (and (= start (first cuts)) (revisions/structured-root-at source plan root))]
        (every? (fn [cut]
                  (previous-cut? ((:graph @timeline) cut) (ordinary/index-target (at cut) {}) trusted))
                cuts)))))
