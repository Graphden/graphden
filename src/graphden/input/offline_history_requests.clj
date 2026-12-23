(ns graphden.input.offline-history-requests
  "Recover the shared Ring input and optional restore identifiers from their archived readers."
  (:require
    [clojure.set :as set]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as method]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private editor (partial ids/fn-id "app.editor"))
(def ^:private arguments-guard (editor :_history-restore-args-valid?))
(def ^:private restore-owners (mapv editor [:preview-fn-history-restore :commit-fn-history-restore]))
(def ^:private request-port (ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request))
(def ^:private request-shape (ids/fn-id "web.ring-adapter" :ring-request-shape))
(def ^:private nullable-uuid (ids/fn-id "core.refinements" :nullable-uuid))


(def ^:private native-defaults
  (into {}
        (map (fn [[ns-label name port]]
               (let [base (ids/fn-id ns-label name)]
                 [(ids/slot-id base port) [base port]])))
        [["core.collections" :get :default] ["core.strings" :str-split :limit]]))


(def ^:private history-methods
  (mapv (fn [[handler route]] [(editor handler) (ids/fn-id "app.routes" route)])
        [[:fn-history-diff-handler :api-fn-history-diff]
         [:fn-history-restore-preview-handler :api-fn-history-restore-preview]
         [:fn-history-restore-commit-handler :api-fn-history-restore-commit]]))


(defn- prove!
  [condition]
  (when-not condition (throw (ex-info "Unproved archived history input" {:type ::unproved}))))


(defn- one
  [xs]
  (prove! (= 1 (count xs)))
  (first xs))


(defn- supplied-readers
  [graph owner name]
  (let [marker (Object.)
        entries (surface/surface-entries owner graph)
        trace (fn [args] (routes/forwarding-origin-index graph owner (surface/translate-arguments entries args)))
        [supplied omitted nil-value :as observations] (mapv trace [{name marker} {} {name nil}])
        sites (fn [run token]
                (into #{} (keep (fn [{:keys [reader origin]}]
                                  (when (and (= :supplied (:kind origin)) (identical? token (:value origin)))
                                    [reader (:input-key origin)]))) (:reads run)))
        pointers (sites supplied marker)
        absent (into #{} (keep #(when (= :absent (get-in % [:origin :kind])) (:reader %))) (:reads omitted))]
    (prove! (and (seq pointers) (every? :complete? observations) (= pointers (sites nil-value nil))
                 (every? (comp absent first) pointers)))
    (into #{} (map first) pointers)))


(defn- analysis
  [index owner trusted]
  (:analysis (compile/analyze-stored (view/collect-frozen owner index) owner trusted)))


(defn- copied-input
  [index owner port]
  (let [record (get-in index [:fns owner :input-type-fn-id])
        members (get-in index [:members record])
        name (get-in index [:fields port :name])]
    (prove! (and (string? name) (= record (migration/derived-id :input-type owner))
                 (nil? (get-in index [:fns owner :org-id]))
                 (not-any? #(= name (get-in index [:fields (:slot-id %) :name])) members)))
    {:name name :position (inc (reduce max -1 (keep :position members)))
     :member {:id (ids/fn-slot-id record port) :fn-id record :slot-id port}}))


(defn- projection
  [owner port [[root scope] path]]
  (prove! (and (= owner root) (seq scope) (= 1 (count path))))
  {:id (migration/derived-id :archived-history-input owner scope path)
   :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
   :value-present false :projection-scope-path [] :projection-path [port]})


(defn- original-sites
  [graph list-uses owner readers]
  (set
    (for [{:keys [uses slot-id] :as reader} readers
          port (conj (routes/native-reader-slots graph reader) slot-id)
          :let [[scope path] (scoped/replay-address list-uses [uses [port]])]]
      [[owner scope] path])))


(defn- terminal-reader
  [projections address]
  (loop [at address seen #{}]
    (prove! (not (seen at)))
    (if-let [source (projections at)]
      (recur source (conj seen at))
      at)))


(defn- method-claims
  [index graph list-uses trusted stamps with-original]
  (mapv (fn [[handler _]]
          (let [{:keys [public-input projections]} (analysis index handler trusted)
                proof (with-original #(let [entry (one (filter (fn [entry] (= :request (:ext-name entry)))
                                                               (surface/public-free-entries handler graph)))]
                                        (prove! (false? (:optional? entry)))
                                        (supplied-readers graph handler :request)))
                original (with-original #(original-sites graph list-uses handler proof))
                terminals (into #{} (map (partial terminal-reader (into {} (map (juxt :from :source)) projections))) original)
                exposed (into #{} (keep (fn [[path entry]]
                                          (when (= [:request :input-field true] [(peek path) (:kind entry) (:whole-bindable? entry)])
                                            (:address entry)))) (:routes public-input))]
            (prove! (and (seq exposed) (= exposed (set/intersection exposed terminals))
                         (= request-shape (get-in index [:fields request-port :type-fn-id]))))
            (assoc (copied-input index handler request-port) :stamp (stamps handler)
                   :reads (mapv (partial projection handler request-port) (sort exposed)))))
        history-methods))


(defn- guard-claims
  [index graph list-uses stamp with-original]
  (mapv (fn [name]
          (let [{:keys [slot-id uses]} (one (with-original #(supplied-readers graph arguments-guard name)))
                field (get-in index [:fields slot-id])
                [scope path] (scoped/replay-address list-uses [uses [slot-id]])]
            (prove! (= [(clojure.core/name name) nullable-uuid false nil]
                       ((juxt :name :type-fn-id :required :org-id) field)))
            (-> (copied-input index arguments-guard slot-id)
                (update :member assoc :input-default {:value nil})
                (assoc :stamp stamp :reads [(projection arguments-guard slot-id [[arguments-guard scope] path])]))))
        [:fn-id :branch-id]))


(defn- project-restore-call
  [plan index graph list-uses trusted stamp with-original owner ports]
  (let [{:keys [scopes public-input projections]} (analysis index owner trusted)
        names (into {} (map (juxt :name :origin-field-id)) (get-in public-input [:root :fields]))
        scope (one (keep (fn [[path node]] (when (= arguments-guard (:fn-id node)) path)) scopes))
        relays (into {} (map (juxt :from :source)) projections)
        arguments (cond-> [:fn-id :branch-id :revision] (contains? names :expected-current) (conj :expected-current))]
    (reduce (fn [result name]
              (let [source (names name)
                    port (ports name)
                    evidence (with-original #(supplied-readers graph owner name))
                    original (with-original #(original-sites graph list-uses owner evidence))
                    terminals (into #{} (map (partial terminal-reader relays)) original)
                    guard (when port [[owner scope] [port]])
                    exposed (into #{} (keep (fn [[path entry]]
                                              (let [[[_ child] :as address] (:address entry)]
                                                (when (and (seq child) (= [name :input-field true]
                                                                          [(peek path) (:kind entry) (:whole-bindable? entry)]))
                                                  address)))) (:routes public-input))
                    proved (cond-> terminals guard (conj guard))]
                (prove! (and (uuid? source) (or (nil? guard) (and (= 2 (count evidence)) (some #(= port (:slot-id %)) evidence)))
                             (= exposed (set/intersection exposed proved))))
                (reduce (fn [result address]
                          (let [row (projection owner source address)
                                following (ordinary/append-archived-projection result index stamp row)]
                            (prove! (not (identical? result following)))
                            following)) result (sort (cond-> exposed guard (conj guard)))))) plan arguments)))


(defn- check-methods!
  [index trusted]
  (doseq [[handler route] history-methods]
    (let [{local-analysis :analysis} (compile/compile-stored (view/collect-frozen route index) route trusted)
          [address closure] (one (filter #(= [method/method-port] (second (key %))) (:closures local-analysis)))
          target (get-in local-analysis [:scopes (second (first address)) :bindings address :expression :fn-id])
          exposed (vals (get-in local-analysis [:public-input :routes]))]
      (prove! (= :checked (:status local-analysis)))
      (prove! (= [handler [:request]] [target (:parameters closure)]))
      (prove! (not-any? #(= :input-field (:kind %)) exposed)))))


(defn- native-default-readers?
  [scopes readers address native parameter]
  (loop [pending [address] visited #{}]
    (if-let [[[[_ scope] path :as following] & remaining] (seq pending)]
      (when-not (visited following)
        (let [{:keys [base-fn-id argument-paths root-entry]} (get-in scopes [scope :signature-source])
              downstream (readers following)
              optional? (and (= native base-fn-id (:fn-id root-entry)) (= path (argument-paths parameter))
                             (false? (get-in root-entry [:physical-abi :arguments parameter :required])))]
          (when (or (seq downstream) optional?)
            (recur (into (vec remaining) downstream) (conj visited following)))))
      true)))


(defn- native-default-rows
  [{:keys [scopes public-input projections]} stamp route]
  (let [readers (reduce (fn [paths {:keys [source from]}] (update paths source (fnil conj []) from)) {} projections)]
    (into []
          (keep (fn [{:keys [origin-field-id required-now? whole-bindable? kind address]}]
                  (when-let [[native parameter] (and (= :input-field kind) (native-defaults origin-field-id))]
                    (let [[[owner scope] path] address]
                      (prove! (and (= route owner) whole-bindable? (not required-now?)
                                   (native-default-readers? scopes readers address native parameter)))
                      [stamp {:id (migration/derived-id :archived-history-default route scope path)
                              :fn-id route :scope-path scope :target-path path
                              :expression-kind "value" :value-present true :value nil}]))))
          (vals (:routes public-input)))))


(defn- close-native-defaults
  [index graph with-original trusted stamp route handler]
  (with-original #(let [writer (get-in graph [:binding-by-fn-slot [route method/method-port]])]
                    (prove! (and (= [route handler] ((juxt :fn-id :ref-fn-id) writer))
                                 (= ["request"] (get-in graph [:fn-map handler :lambda-params]))
                                 (empty? (:accepted (surface/surface-names route graph)))))))
  (native-default-rows (analysis index route trusted) stamp route))


(defn- reference-at
  [{:keys [root projected target]} source id]
  (let [step (revisions/single-root-event root (projected id))
        row (get-in target [:by-id id])
        stamp (juxt :change-id :change-revision)]
    (when (and step (= id (:input-binding-id step)) (= "ref" (:expression-kind step) (:expression-kind row))
               (uuid? (:ref-fn-id step)) (= (:ref-fn-id step) (:ref-fn-id row))
               (= (class (:created-at source)) (class (:created-at step)))
               (or (= (stamp source) (stamp step))
                   (and (neg? (compare (:created-at step) (:created-at source)))
                        (or (nil? (:change-revision step)) (< (:change-revision step) (:change-revision source))))))
      step)))


(defn pinned-defaults
  "Close only the optional native reads of a unary route that already
   received nil in the original handler. The caller checks the complete
   result against the pinned contract before installing these rows."
  [{:keys [graph list-paths projected timeline histories root] :as ctx}
   trial trusted {:keys [fn-id ref-fn-id binding-id change-revision] :as source} via rows]
  (when (and (pos-int? change-revision) (seq rows) list-paths timeline
             (= method/method-port (:slot-id source))
             (= ["request"] (get-in graph [:fn-map ref-fn-id :lambda-params]))
             (every? #(and (= "value" (:expression-kind %)) (true? (:value-present %)) (nil? (:value %))
                           (nil? (projected (:id %))) (empty? (get-in histories [:binding (:id %)]))) rows))
    (try
      (let [birth (revisions/single-root-event root (get-in histories [:fn ref-fn-id]))
            prefix (conj via binding-id)
            fields (set (map (comp first :target-path) rows))
            sites (filter (comp fields :slot-id) (:readers (routes/absent-reader-ownership graph ref-fn-id)))
            steps (into {} (map #(vector % (reference-at ctx source %)))
                        (concat (mapcat :scope-path rows) (mapcat :uses sites)))]
        (prove! (and birth (= (:change-id source) (:change-id birth)) (= change-revision (:change-revision birth))
                     (empty? (:accepted (surface/surface-names fn-id graph)))
                     (every? some? (vals steps)) (seq sites)
                     (every? #(and (nil? (:item-id %)) ((:reader-isolated? @timeline) (:fn-id %))) sites)))
        (let [a (analysis trial fn-id trusted)
              generated (map second (native-default-rows a source fn-id))
              links (into {} (map (juxt :from :source)) (:projections a))
              resolve-site (fn [{:keys [uses slot-id] :as site}]
                             (let [[scope] (scoped/replay-address @list-paths [uses [slot-id]])]
                               (aliases/terminal links {} fn-id (assoc site :uses (into prefix scope)))))
              absent (set (map resolve-site sites))
              address (juxt :scope-path :target-path)]
          (when (and (= (count links) (count (:projections a)))
                     (= (count rows) (count generated) (count (set (map address rows))))
                     (= (set (map address rows)) (set (map address generated)))
                     (every? #(absent [[fn-id (:scope-path %)] (:target-path %)]) rows))
            {:routes rows :steps steps :events [source]})))
      (catch clojure.lang.ExceptionInfo error
        (when-not (or (#{::unproved ::paths/unsupported} (:type (ex-data error)))
                      (#{"input" "types" "compile" "graphden.input.source-env-routes"}
                       (some-> error ex-data :type namespace)))
          (throw error))))))


(defn- install
  [source plan {:keys [graph latest cuts births]} with-original trusted]
  (let [[branch & siblings] (:branch source)
        owners (into (conj (set restore-owners) arguments-guard) cat history-methods)
        versions (group-by :fn-id (:fn-version source))
        stamps (into {} (map (fn [owner] [owner (one (versions owner))])) owners)
        _ (prove! (every? pos-int? (map births owners)))
        birth (apply min (map births owners))
        index-at (fn [plan]
                   (let [resolve-target (revisions/structured-target-at source plan)]
                     #(ordinary/index-target (resolve-target %) {})))
        original-index (index-at plan)
        original (graph latest)
        index (original-index latest)
        list-rows (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        uses-for (fn [index] (scoped/list-uses source (:by-id index) list-rows (:id branch)))]
    (prove! (and (empty? siblings) (uuid? (:id branch)) (nil? (:base-branch-id branch))
                 (empty? (:branch-merge source)) (contains? cuts latest)
                 (every? (fn [[id stamp]]
                           (= [(:id branch) (births id) nil]
                              ((juxt :branch-id :change-revision :deleted-at) stamp))) stamps)))
    (let [uses (uses-for index)
          guard (guard-claims index original uses (stamps arguments-guard) with-original)
          ring (method-claims index original uses trusted stamps with-original)
          ports (into {} (map #(vector (keyword (:name %)) (get-in % [:member :slot-id]))) guard)
          declared (ordinary/install-group source plan (into guard ring) some?)
          _ (prove! declared)
          prepared ((index-at declared) latest)
          forwarded (reduce (fn [current owner]
                              (project-restore-call current prepared original uses trusted (stamps owner) with-original owner ports))
                            declared restore-owners)
          forwarded-at (index-at forwarded)
          latest-forwarded (forwarded-at latest)
          defaults-at (fn [cut]
                        (mapcat (fn [[handler route]]
                                  (close-native-defaults (forwarded-at cut) (graph cut) with-original trusted (stamps route) route handler))
                                history-methods))
          defaults (vec (defaults-at latest))
          complete (reduce (fn [current [stamp row]]
                             (let [following (ordinary/append-archived-projection current latest-forwarded stamp row)]
                               (prove! (not (identical? current following)))
                               following)) forwarded defaults)
          after (index-at complete)
          claims (drop (count (get-in plan [:additions :input-binding])) (get-in complete [:additions :input-binding]))
          arguments (fn [archived]
                      (with-original #(mapv (fn [[owner name]] (supplied-readers archived owner name))
                                            (concat (for [owner restore-owners name [:fn-id :branch-id :revision]] [owner name])
                                                    [[(peek restore-owners) :expected-current]]))))
          expected (arguments original)]
      (doseq [cut (subseq cuts >= birth)]
        (let [historical (graph cut)
              before (original-index cut)
              uses (uses-for before)
              current (after cut)
              storage (assoc current :bindings (:by-id current))]
          (prove! (= guard (guard-claims before historical uses (stamps arguments-guard) with-original)))
          (prove! (= ring (method-claims before historical uses trusted stamps with-original)))
          (prove! (= expected (arguments historical)))
          (prove! (= (set defaults) (set (defaults-at cut))))
          (doseq [row claims] (inputs/validate-row! storage row))
          (check-methods! current trusted)))
      complete)))


(defn replay
  "Reconstruct all checked history method inputs before installing the group."
  [source plan history with-original trusted]
  (if (and (:graph history) (get-in history [:births arguments-guard]))
    (try
      (install source plan history with-original trusted)
      (catch clojure.lang.ExceptionInfo error
        (if (or (= ::unproved (:type (ex-data error)))
                (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> error ex-data :type namespace)))
          plan
          (throw error))))
    plan))
