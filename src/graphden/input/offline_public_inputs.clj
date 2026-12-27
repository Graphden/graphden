(ns graphden.input.offline-public-inputs
  "Recover public input names and shared reads at the package revision.
   Storage, binding and execution use
   the complete reference path and field identity."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as ambient]
    [graphden.input.compile :as compile]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.input.source-env-routes :as env]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- fields
  [analysis]
  (for [[path route] (get-in analysis [:public-input :routes])
        :when (and (= :input-field (:kind route)) (= 1 (count (second (:address route)))))]
    (assoc (select-keys route [:address :type :required :required-now? :whole-bindable?]) :path path)))


(defn- index-ports
  [entries]
  (let [ports (into {} (map (juxt :slot-id :ext-name)) entries)]
    (when (and (seq entries) (= (count entries) (count ports) (count (set (vals ports))))
               (every? uuid? (keys ports)) (every? simple-keyword? (vals ports))
               (not-any? :captured? entries))
      ports)))


(defn labels
  "Never collapse multiple uses of one physical field. A local field must
   already have its public name and a record must retain its entire subtree."
  [owner ports analysis]
  (let [routes (fields analysis)
        by-slot (into {} (map (fn [{[_ [id]] :address :as route}] [id route])) routes)]
    (when (and (uuid? owner) (= :checked (:status analysis))
               (= (count ports) (count (set (vals ports))))
               (every? simple-keyword? (vals ports))
               (= (count ports) (count routes) (count by-slot))
               (= (set (keys ports)) (set (keys by-slot)))
               (every? (fn [[id {[[root via] target] :address :keys [path whole-bindable?]}]]
                         (and (= owner root) whole-bindable? (= target [id])
                              (if (seq via)
                                (and (= (inc (count via)) (count path)) (rows/public-name? (name (ports id))))
                                (= path [(ports id)]))))
                       by-slot))
      (into []
            (keep (fn [[id {[[_ via] target] :address}]]
                    (when (seq via)
                      {:id (migration/derived-id :public-root owner via target)
                       :fn-id owner :scope-path via :target-path target
                       :public-root true :public-name (name (ports id)) :value-present false})))
            (sort-by key by-slot)))))


(defn- presence-test?
  "A polymorphic presence test observes the same nullable argument as assert-some.
   Verify the native slots and the projections from both renamed ports."
  [analysis links leader reader]
  (let [matches? (fn [{[scope :as address] :address} op arg result]
                   (let [id (ids/fn-id "core.logic" op)
                         input [(ids/slot-id id :value)]
                         signature (get-in analysis [:scopes (second scope) :signature-source])]
                     (and (domain/native-source? signature id {:value arg} result #{})
                          (= address (links [scope input])))))]
    (and (:required leader) (:required reader) (:required-now? leader) (:required-now? reader)
         (types/type-var? (:type reader)) (types/union-type? (:type leader))
         (some #{:null} (types/union-members (:type leader)))
         (matches? leader :assert-some '[:union :null a] 'a)
         (or (matches? reader :some? 'a :bool) (matches? reader :nil? 'a :bool)))))


(defn- supplies-all?
  "Prefer a concrete record over a generic map reader only when its
   entire domain is accepted at every other occurrence."
  [routes {:keys [type]}]
  (and (types/record-type? type)
       (every? #(or (= type (:type %)) (types/subtype? type (:type %))) routes)))


(defn- captured-edge?
  [analysis owner path [caller port target edge]]
  (let [prefix (vec (take-while #(not= edge %) path))
        call [[owner prefix] [port]]
        binding (get-in analysis [:scopes prefix :bindings call])]
    (and (every? uuid? [caller port target edge]) (< (count prefix) (count path))
         (or (= caller (get-in analysis [:scopes prefix :fn-id]))
             (and (empty? prefix) (= caller (:origin-fn-id binding))))
         (= target (get-in analysis [:scopes (conj prefix edge) :fn-id]))
         (= edge (:binding-id binding)) (= {:kind :ref :fn-id target} (:expression binding))
         (= :graph-callable (get-in binding [:reference :mode]))
         (true? (get-in binding [:reference :capture-resolved?])))))


(defn- supplied-sites?
  "A callback can share an outer argument only through a resolved capture.
   Require a direct reader and verify every callback on its original path."
  [analysis owner sites list-paths]
  (and (some #(empty? (:callbacks %)) sites)
       (every? (fn [{:keys [uses callbacks]}]
                 (or (empty? callbacks)
                     (let [[path] (scoped/replay-address list-paths [uses []])]
                       (and (seq path) (every? #(and (vector? %) (= 4 (count %))) callbacks)
                            (every? (partial captured-edge? analysis owner path) callbacks)))))
               sites)))


(defn captured-writer?
  "Trace direct and captured uses of one archived writer through the
   checked projections. Several uses may now read one declared port."
  [analysis owner sites uses expected]
  (when (and (= :checked (:status analysis)) (some (comp seq :callbacks) sites)
             (supplied-sites? analysis owner sites uses))
    (let [links (into {} (map (juxt :from :source)) (:projections analysis))
          addresses (into #{} (map (fn [[via target]] [[owner via] target])) expected)]
      (and (= (count links) (count (:projections analysis)))
           (try
             (= addresses (into #{} (map (partial paths/terminal links uses owner)) sites))
             (catch clojure.lang.ExceptionInfo error
               (when-not (= ::paths/unsupported (:type (ex-data error)))
                 (throw error))))))))


(defn- alias-peer
  "An inherited native alias and its local writer can both reach the same
   leaf in the original trace. Collapse the alias only when the exact
   writer occurrence is also present and selected by the stored projection."
  [owner original uses analysis sites {:keys [fn-id callbacks slot-id] path :uses :as site}]
  (when (and (vector? path) (seq path) (empty? callbacks))
    (let [[via] (scoped/replay-address uses [path [slot-id]])
          prefix (when (seq via) (pop via))
          scope [owner prefix]
          bindings (get-in analysis [:scopes prefix :bindings])
          edge (peek via)
          [row & more] (filter #(= edge (:binding-id %)) (vals bindings))
          source (get-in row [:expression :path])
          local (get bindings [scope source])
          input (get-in original [:slot-map (first source) :source-slot-id])
          alias-row (get-in original [:binding-by-fn-slot [(:origin-fn-id row) input]])
          writer (get-in original [:binding-by-fn-slot [(:origin-fn-id local) (first source)]])
          peer (assoc site :uses (conj (pop path) (:binding-id local)))]
      (when (and (uuid? input) (empty? more) (= edge (peek path) (:id alias-row))
                 (= {:kind :projection :scope scope :path source} (:expression row))
                 (= 1 (count source)) (= :ref (get-in local [:expression :kind]))
                 (= :value (get-in local [:reference :mode])) (= (:id writer) (:binding-id local))
                 (= fn-id (:ref-fn-id writer) (get-in analysis [:scopes (conj prefix (:binding-id local)) :fn-id]))
                 (not= site peer) (sites peer))
        peer))))


(defn- inherited-default
  "A nested get can inherit nil from the outer get. If the original
   caller supplied the inner default, route that value to its actual read."
  [owner uses analysis site]
  (let [[via path] (scoped/replay-address uses [(:uses site) [(:slot-id site)]])
        address [[owner via] path]
        [route & more] (filter #(= address (:from %)) (:input-routes analysis))
        base (ids/fn-id "core.collections" :get)
        parent (when (seq via) (pop via))
        source [[owner parent] path]]
    (paths/prove!
      (and (seq via) (empty? more) (= :default (:name site)) (empty? (:callbacks site))
           (= path [(ids/slot-id base :default)]) (= source (:source route))
           (= :dependency-input (:role route)) (false? (:required? route)) (= :null (:actual-type route))
           (= (:via route) (peek via)) (contains? (:hidden-input-addresses analysis) address)
           (= (:fn-id site) (get-in analysis [:scopes via :fn-id]))
           (= base (get-in analysis [:scopes via :signature-source :base-fn-id])
              (get-in analysis [:scopes parent :signature-source :base-fn-id]))
           (= {:kind :value :value nil} (get-in analysis [:scopes parent :bindings source :expression]))))
    {:address address}))


(defn- distinct-reads
  [owner original uses links analysis sites exposed]
  (let [terminal (partial aliases/terminal links uses owner)
        all (set sites)
        peers (into {} (keep (fn [s]
                               (when-let [peer (and (not (exposed (terminal s)))
                                                    (alias-peer owner original uses analysis all s))]
                                 [s peer]))) sites)
        direct (remove peers sites)
        omitted (remove (comp exposed terminal) direct)]
    (paths/prove! (and (seq peers) (every? (set (vals peers)) omitted)))
    [(set (map terminal (remove (set omitted) direct)))
     (mapv (partial inherited-default owner uses analysis) omitted)]))


(defn hidden-dependency?
  "Only a hidden whole-field read of the same ancestor slot forwards its value."
  [owner hidden {:keys [role from via] [[root child] field] :from [[parent path] target] :source}]
  (and (= :dependency-input role) (contains? hidden from)
       (= owner root parent) (= 1 (count field)) (= field target) (uuid? (first field))
       (vector? child) (vector? path) (uuid? via) (= via (peek child))
       (< (count path) (count child)) (= path (subvec child 0 (count path)))))


(defn- nested-get-defaults
  "A reader inside a lookup can inherit the outer lookup's literal
   fallback. Only redirect the inner read when it was supplied by the
   original caller. Leave the outer fallback intact."
  [owner uses links analysis sites exposed]
  (let [base (ids/fn-id "core.collections" :get)
        path [(ids/slot-id base :default)]
        physical (set (map (fn [{:keys [slot-id] :as site}]
                             (let [[via target] (scoped/replay-address uses [(:uses site) [slot-id]])]
                               [[owner via] target])) sites))
        hidden (into {} (keep (fn [{:keys [from source] :as route}]
                                (when (and (physical from) (not (exposed source))
                                           (= source (links from))
                                           (hidden-dependency? owner (:hidden-input-addresses analysis) route)
                                           (= :value (get-in analysis [:scopes (second (first source)) :bindings source :expression :kind])))
                                  [from route]))) (:input-routes analysis))
        before (apply dissoc links (keys hidden))
        reached (set (map (partial aliases/terminal before uses owner) sites))]
    (paths/prove!
      (and (seq hidden) (every? #(and (= :default (:name %)) (empty? (:callbacks %))) sites)
           (= reached (into exposed (keys hidden)))
           (every? (fn [[[[root via] target] {:keys [source required? actual-type]}]]
                     (let [parent (second (first source))
                           expr (get-in analysis [:scopes parent :bindings source :expression])]
                       (and (= owner root) (= path target) (false? required?)
                            (= 2 (- (count via) (count parent)))
                            (= base (get-in analysis [:scopes via :signature-source :base-fn-id])
                               (get-in analysis [:scopes parent :signature-source :base-fn-id]))
                            (or (and (= :null actual-type) (= {:kind :value :value nil} expr))
                                (and (= [:list :never] actual-type) (= {:kind :value :value []} expr)))))) hidden)))
    [exposed (mapv (fn [address] {:address address}) (sort (keys hidden)))]))


(defn- rebuilt-readers
  "The inner record already carries these reads. Check its compiled
   source before sharing the public argument across the outer getters."
  [owner uses links analysis sites exposed {:keys [via fn-id] forwarded :sites}]
  (let [terminal (partial aliases/terminal links uses owner)
        [source & more] (distinct (map terminal forwarded))
        expression (get-in analysis [:scopes via :bindings source :expression])]
    (paths/prove!
      (and (seq forwarded) (every? (set sites) forwarded)
           (empty? more) (= [owner via] (first source)) (not (exposed source))
           (= :ref (:kind expression)) (uuid? fn-id) (= fn-id (:fn-id expression))))
    [(set (map terminal (remove forwarded sites))) nil]))


(defn- supplied-group
  [owner original uses links analysis routes {:keys [ext-name slot-id]}]
  (let [sites (or (get-in analysis [::filter-sites ext-name])
                  (:readers (env/supplied-reader-ownership original owner ext-name)))
        exposed (set (map :address routes))
        found (set (map (partial aliases/terminal links uses owner) sites))
        [targets hidden] (cond
                           (= found exposed) [found nil]
                           (get-in analysis [::rebuilt ext-name])
                           (rebuilt-readers owner uses links analysis sites exposed (get-in analysis [::rebuilt ext-name]))
                           (and (::nested-get-defaults analysis) (= :default ext-name))
                           (nested-get-defaults owner uses links analysis sites exposed)
                           (::alias-peers analysis) (distinct-reads owner original uses links analysis sites exposed)
                           :else [found nil])
        preferred (get-in analysis [::preferred-reader ext-name])
        [leader & others] (sort-by (fn [{:keys [address type path required] :as route}]
                                     [(and preferred (not= preferred address)) (= type :any)
                                      (and (types/type-var? type) (boolean (some #(presence-test? analysis links % route) routes)))
                                      (not required) (not (supplies-all? routes route))
                                      (not= [slot-id] (second address))
                                      ;; Prefer a proven source for a polymorphic presence test
                                      ;; over an equally typed reader in a different branch.
                                      (not (and (types/union-type? type)
                                                (some #(presence-test? analysis links route %) routes)))
                                      path]) routes)
        [[_ source] path] (:address leader)]
    (paths/prove!
      (and (supplied-sites? analysis owner sites uses)
           (= targets exposed) (= (count routes) (count targets))
           (or (empty? hidden) (and (= :any (:type leader)) (false? (:required leader))))
           (every? (fn [{[[root via] _] :address :as route}]
                     (and (= owner root) (:whole-bindable? route)
                          (= (inc (count via)) (count (:path route))))) routes)
           (or (empty? others) (seq source))
           (every? (fn [{[[_ via] _] :address :as route}]
                     (and (seq via) (not= source via)
                          (or (presence-test? analysis links leader route)
                              (and (= :request ext-name) (= preferred (:address leader))
                                   (types/record-type? (:type leader)) (= ambient/request-keys (set (keys (:type leader))))
                                   (= [:union :null (:type leader)] (:type route)))
                              (= (dissoc leader :address :path) (dissoc route :address :path))
                              (and (false? (:required route)) (false? (:required-now? route))
                                   (or (= :any (:type route))
                                       (and (not= :any (:type leader))
                                            (types/subtype? (:type leader) (:type route)))))))) others)))
    {:leader leader
     :readers (for [{[[_ via] target] :address} (concat others hidden)]
                {:id (migration/derived-id :public-reader owner via target)
                 :fn-id owner :scope-path via :target-path target
                 :public-root true :value-present false :expression-kind "projection"
                 :projection-scope-path source :projection-path path})}))


(defn- supplied-links
  "A hidden optional dependency may read the same slot from an ancestor
   without an explicit projection. Trace only unambiguous whole-field reads."
  [owner analysis]
  (let [explicit (map (juxt :from :source) (:projections analysis))
        forwarded (for [{:keys [required? from source] :as route} (:input-routes analysis)
                        :when (and (false? required?) (hidden-dependency? owner (:hidden-input-addresses analysis) route))]
                    [from source])
        links (into (into {} explicit) forwarded)]
    (paths/prove! (= (count links) (+ (count explicit) (count forwarded))))
    links))


(defn- supplied-field-links
  [owner analysis routes]
  (let [links (supplied-links owner analysis)
        exposed (into {} (map (juxt :address identity)) routes)]
    (reduce (fn [out {:keys [required? from source actual-type] :as route}]
              (let [field (exposed source)]
                (if (and required? (:required field) (:whole-bindable? field)
                         (= actual-type (:type field))
                         (hidden-dependency? owner (:hidden-input-addresses analysis) route))
                  (do (paths/prove! (not (contains? out from))) (assoc out from source))
                  out)))
            links (:input-routes analysis))))


(defn- writer-reads
  [graph owner writer]
  (let [binding (get-in graph [:binding-by-fn-slot [owner (:slot-id writer)]])
        trace (env/reference-reader-index graph owner binding {})
        [[origin readers] & more] (seq (:readers-by-origin trace))]
    (when (and (:complete? trace) (empty? more) (= (:id writer) (:id binding) (:binding-id origin))
               (= (:ref-fn-id writer) (:ref-fn-id binding)) (empty? (:uses origin))
               (seq readers) (every? #(empty? (:callbacks %)) readers))
      (set readers))))


(defn observed-reads
  "Collect the exact public and lexical reads of an installed function."
  [graph owner writers]
  (let [entries (surface/public-free-entries owner graph)]
    {:names (mapv (juxt :slot-id :ext-name :optional?) entries)
     :supplied (into {} (map (fn [{:keys [ext-name]}]
                               [ext-name (set (:readers (env/supplied-reader-ownership graph owner ext-name)))]) entries))
     :references (into {} (map (fn [[name writer]] [name (writer-reads graph owner writer)]) writers))}))


(defn reader-stamp
  "Only the last uninterrupted run of matching reader sets may share
   the current projections and public names."
  [{:keys [timeline] :as ctx} closure owner writers expected]
  (let [events (revisions/closure-events ctx closure)
        cuts (sort #(compare %2 %1) (distinct (map :created-at events)))
        original (:graph @timeline)
        start (last (take-while #(= expected (observed-reads (original %) owner writers)) cuts))
        batch (filter #(= start (:created-at %)) events)]
    (when (and start (apply = (map (juxt :change-id :change-revision :author-id :author-label) batch)))
      (first (sort-by :id batch)))))


(defn- project-record
  "A reference can already feed some reads through inherited slots.
   Route only the remaining, exposed fields, after accounting for every read."
  [analysis uses owner slot label sites accepts?]
  (when (and (seq sites) (every? #(and (= label (:name %)) (nil? (:item-id %))) sites))
    (try
      (let [routes (fields analysis)
            matching (filter #(= label (peek (:path %))) routes)
            links (supplied-field-links owner analysis routes)
            addresses (set (map (partial aliases/terminal links uses owner) sites))
            visible (set (map :address matching))
            writer [[owner []] [slot]]]
        (when (and (seq visible) (= (count matching) (count visible))
                   (= addresses (conj visible writer))
                   (every? #(and (:whole-bindable? %) (accepts? %)) matching))
          (mapv (fn [[[root via] path]]
                  (paths/prove! (and (= owner root) (seq via) (= 1 (count path))))
                  {:id (migration/derived-id :archived-reference-reader owner via path)
                   :fn-id owner :scope-path via :target-path path :expression-kind "projection"
                   :projection-scope-path [] :projection-path [slot] :value-present false})
                (sort visible))))
      (catch clojure.lang.ExceptionInfo error
        (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error))))))


(defn- optional-any?
  [{:keys [type required]}]
  (and (= :any type) (false? required)))


(defn record-projections
  [analysis uses owner slot label sites]
  (when (every? #(empty? (:callbacks %)) sites)
    (project-record analysis uses owner slot label sites optional-any?)))


(defn captured-record-projections
  "Only a resolved lexical capture may reuse the outer record inside a
   callback. The final compilation checks the writer against every field."
  [analysis uses owner slot label sites]
  (when (and (= :checked (:status analysis)) (some (comp seq :callbacks) sites)
             (supplied-sites? analysis owner sites uses))
    (project-record analysis uses owner slot label sites
                    #(or (optional-any? %) (and (map? (:type %)) (true? (:required %)))))))


(defn unary-request
  "An optional Ring argument may feed both required nullable readers
   and optional ones. Keep one public input and prove all its uses."
  [target original uses owner analysis]
  (let [[entry & others] (surface/public-free-entries owner original)
        field (get-in original [:slot-map (:slot-id entry)])
        ring (ids/fn-id "web.ring-adapter" :ring-request-shape)
        routes (fields analysis)
        input (get-in target [:fns owner :input-type-fn-id])
        ports (get-in target [:members input])
        slot (ids/slot-id owner :request)
        member (ids/fn-slot-id input slot)
        port #(get-in target [:fields (first (second (:address %)))])
        optional (filter #(false? (:required (port %))) routes)
        nullable (:type-fn-id (port (first optional)))]
    (when (and input (uuid? nullable) (= :checked (:status analysis))
               (= :request (:ext-name entry)) (empty? others) (not (:captured? entry))
               field (= ["request" false ring] (mapv field [:name :required :type-fn-id]))
               (= ["request"] (get-in target [:fns owner :lambda-params]))
               (= [:union :null [:graphden.input/nominal (str ring)]] (get-in target [:fns nullable :constraint]))
               (not (get-in target [:fields slot])) (not-any? #(= member (:id %)) ports)
               (not-any? #(= "request" (get-in target [:fields (:slot-id %) :name])) ports)
               (seq optional) (some (comp :required port) routes) (apply = (map :type routes))
               (every? (fn [{:keys [whole-bindable? path] [[root via] target-path] :address :as route}]
                         (and (= owner root) (seq via) (= 1 (count target-path)) whole-bindable? (= :request (peek path))
                              (= "request" (:name (port route)))
                              (let [{:keys [required type-fn-id]} (port route)]
                                (and (boolean? required) (= type-fn-id (if required ring nullable)))))) routes))
      (try
        (let [readers (:readers (env/supplied-reader-ownership original owner :request))
              links (supplied-field-links owner analysis routes)
              expected (set (map :address routes))]
          (when (and (= (count routes) (count expected))
                     (not-any? #(or (:item-id %) (seq (:callbacks %))) readers)
                     (= expected (into #{} (map (partial paths/terminal links uses owner)) readers)))
            {:owner owner :input input
             :slots {slot {:id slot :name "request" :type-fn-id nullable :required false}}
             :members [{:fn-id input :slot-id slot :id member :input-default {:value nil}
                        :position (inc (reduce max -1 (keep :position ports)))}]
             :routes (mapv (fn [[[_ via] path]] (paths/project owner slot [via path])) (sort expected))}))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error)))))))


(defn- optional-readers
  [owner original uses analysis {:keys [ext-name slot-id optional? captured?]}]
  (when (and optional? (not captured?) (uuid? slot-id))
    (let [visible (sort-by :path (filter #(= ext-name (peek (:path %))) (fields analysis)))
          addresses (mapv :address visible)
          [[_ via] path] (first addresses)
          shadowed (into #{}
                         (keep (fn [{:keys [from source actual-type required?] :as route}]
                                 (when (and (= path (second from)) (= :null actual-type) (false? required?)
                                            (hidden-dependency? owner (:hidden-input-addresses analysis) route)
                                            (= {:kind :value :value nil}
                                               (get-in analysis [:scopes (second (first source)) :bindings source :expression])))
                                   from)))
                         (:input-routes analysis))]
      (when (and (seq shadowed) (seq visible) (= (count visible) (count (set addresses)))
                 (every? (fn [{[[root steps] target] :address :as field}]
                           (and (= owner root) (seq steps) (= [slot-id] target)
                                (= :any (:type field)) (:whole-bindable? field)
                                (false? (:required field)) (false? (:required-now? field)))) visible))
        (let [sites (:readers (env/supplied-reader-ownership original owner ext-name))
              links (apply dissoc (supplied-links owner analysis) shadowed)
              ends (into #{} (map (partial aliases/terminal links uses owner)) sites)
              missing (apply disj ends addresses)]
          (when (and (every? ends addresses) (seq missing) (every? shadowed missing)
                     (not-any? (comp seq :callbacks) sites))
            (for [[[_ scope] target] (sort missing)]
              {:id (migration/derived-id :public-reader owner scope target) :fn-id owner
               :scope-path scope :target-path target :public-root true :value-present false
               :expression-kind "projection" :projection-scope-path via :projection-path path})))))))


(def ^:private hiccup-id (ids/fn-id "web.html" :hiccup))
(def ^:private children-id (ids/slot-id hiccup-id :children))
(def ^:private attributes-id (ids/slot-id hiccup-id :attrs))


(defn- absent-html-reads?
  [graph owner analysis uses addresses sample]
  (let [args (surface/translate-arguments (surface/surface-entries owner graph) sample)
        trace (env/forwarding-origin-index graph owner args)
        reads (group-by (fn [{:keys [reader]}]
                          (scoped/replay-address uses [(:uses reader) [(:slot-id reader)]]))
                        (filter #(#{children-id attributes-id} (get-in % [:reader :slot-id])) (:reads trace)))]
    (and (:complete? trace)
         (every? (fn [[[_ via] [slot :as path]]]
                   (let [[{:keys [reader origin]} & more] (reads [via path])]
                     (and reader (empty? more) (= :absent (:kind origin))
                          (= (:fn-id reader) (get-in analysis [:scopes via :fn-id]))
                          (= #{slot} (env/native-reader-slots graph reader))
                          (every? (partial captured-edge? analysis owner via) (:callbacks reader)))))
                 addresses))))


(defn omitted-html-inputs
  "An empty child list is the identity for Hiccup construction. Also
   prevent an absent attribute map from inheriting the surrounding tag's
   attributes, including inside callbacks."
  [graph owner analysis uses]
  (let [children (keep (fn [{:keys [address required required-now? whole-bindable?]}]
                         (when (and (= [children-id] (second address)) whole-bindable?
                                    (false? required) (false? required-now?))
                           address)) (fields analysis))]
    (when (and (seq children) (= :checked (:status analysis)))
      (let [attributes (keep (fn [{:keys [from] :as route}]
                               (when (and (= [attributes-id] (second from))
                                          (hidden-dependency? owner (:hidden-input-addresses analysis) route))
                                 from)) (:input-routes analysis))
            addresses (concat children attributes)
            element [:union :bool :float :hiccup-raw-string :int :null :text [:list :any]]
            args {:tag :text :attrs [:union :null [:map [:union :keyword :text] :any]] :children [:list element]}
            names (:names (surface/surface-names owner graph))]
        (when (and (not-any? #{:children :attrs} names)
                   (= (count addresses) (count (set addresses)))
                   (every? (fn [[[root via] _]]
                             (and (= owner root) (seq via)
                                  (domain/native-source? (get-in analysis [:scopes via :signature-source])
                                                         hiccup-id args element #{}))) addresses)
                   (every? (partial absent-html-reads? graph owner analysis uses addresses)
                           (cons {} (map #(zipmap names (repeat %)) [nil false (Object.)]))))
          (mapv (fn [[[_ via] target]]
                  {:id (migration/derived-id :archived-omitted-input owner via target)
                   :fn-id owner :scope-path via :target-path target :expression-kind "value"
                   :value-present true :value (when (= [children-id] target) [])}) addresses))))))


(defn optional-input-readers
  "An ancestor's explicit nil can hide a distinct optional input on a
   descendant. Redirect only the actual supplied reads of that input,
   leaving the ancestor literal itself untouched."
  [owner entries analysis original uses]
  (when (and (= :checked (:status analysis)) (index-ports entries))
    (try
      (into [] (mapcat (partial optional-readers owner original uses analysis)) entries)
      (catch clojure.lang.ExceptionInfo error
        (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                      (= "graphden.input.source-env-routes" (some-> error ex-data :type namespace)))
          (throw error))))))


(defn- same-supplied-field?
  "One named argument may feed several physical slots. Its original
   slot must still be read and all reads must resolve to one address."
  [original {:keys [slot-id ext-name captured?]} reader]
  (or (= slot-id reader)
      (when-not captured?
        (let [field (get-in original [:slot-map slot-id])
              other (get-in original [:slot-map reader])]
          (and (uuid? reader) (uuid? (:type-fn-id field)) (boolean? (:required field))
               (= (name ext-name) (:name field) (:name other))
               (= (:type-fn-id field) (:type-fn-id other))
               (= (:required field) (:required other)))))))


(defn- checked-site?
  [original analysis owner uses entry {:keys [fn-id callbacks slot-id item-id] :as site}]
  (let [[via] (scoped/replay-address uses [(:uses site) [slot-id]])
        [[caller port target edge] & others] callbacks
        prefix (vec (take-while #(not= edge %) via))
        call [[owner prefix] [port]]
        binding (get-in analysis [:scopes prefix :bindings call])]
    (and (nil? item-id) (same-supplied-field? original entry slot-id) (= fn-id (get-in analysis [:scopes via :fn-id]))
         (if (:captured? entry)
           (and (empty? others) (every? uuid? [caller port target edge])
                (= target (:via entry)) (< (count prefix) (count via))
                (= caller (get-in analysis [:scopes prefix :fn-id]))
                (= target (get-in analysis [:scopes (conj prefix edge) :fn-id]))
                (= edge (:binding-id binding))
                (= {:kind :ref :fn-id target} (:expression binding))
                (= :graph-callable (get-in binding [:reference :mode]))
                (true? (get-in binding [:reference :capture-resolved?])))
           (empty? callbacks)))))


(defn- captured-lookup?
  "A lone optional lookup may be read inside a callback. Keep the same
   physical collection argument even when the callback also takes an item."
  [original [entry & more] [field & extra]]
  (let [{:keys [slot-id captured?]} entry
        slot (get-in original [:slot-map slot-id])]
    (and captured? (empty? more) (empty? extra) (uuid? slot-id)
         (= [slot-id] (second (:address field))) (false? (:required slot))
         (= (ids/slot-id (ids/fn-id "core.collections" :get) :coll) (:source-slot-id slot))
         (= :any (:type field)) (false? (:required field)) (false? (:required-now? field)))))


(defn nested-callback-labels
  "Prove named calls with ordinary and captured fields or one captured lookup. Resolve
   every original read to its one public address through the checked
   callback and projection chain. This does not certify display order."
  [owner entries analysis original uses]
  (let [ordinary (remove :captured? entries)
        names (mapv :ext-name entries)
        routes (fields analysis)
        by-name (into {} (map (juxt (comp peek :path) identity)) routes)]
    (when (and (= :checked (:status analysis)) (some :captured? entries)
               (or (seq ordinary) (captured-lookup? original entries routes))
               (nil? (get-in original [:fn-map owner :lambda-params]))
               (= (mapv :ext-name ordinary) (:names (surface/surface-names owner original)))
               (= (count routes) (count by-name) (count names) (count (set names)))
               (= (set names) (set (keys by-name))))
      (try
        (let [links (supplied-links owner analysis)
              matches? (fn [{:keys [ext-name captured?] :as entry}]
                         (let [sites (if captured?
                                       (env/captured-readers original owner ext-name)
                                       (:readers (env/supplied-reader-ownership original owner ext-name)))
                               address (:address (by-name ext-name))]
                           (and (some #(= (:slot-id entry) (:slot-id %)) sites)
                                (every? (partial checked-site? original analysis owner uses entry) sites)
                                (every? #(= address (aliases/terminal links uses owner %)) sites))))]
          (when (every? matches? entries)
            (if (every? #(and (:whole-bindable? %) (= 1 (count (:path %)))) routes)
              []
              (labels owner (into {} (map (fn [[n {[_ [id]] :address}]] [id n])) by-name) analysis))))
        (catch clojure.lang.ExceptionInfo error
          (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                        (= "graphden.input.source-env-routes" (some-> error ex-data :type namespace)))
            (throw error)))))))


(defn- original-capture-path
  "Remove a generated list constructor only for its actual operand in
   this snapshot. No historical writer or timestamp is changed here."
  [graph analysis path]
  (loop [[edge operand :as remaining] path out []]
    (if edge
      (if-let [items (seq (get-in graph [:items-by-binding edge]))]
        (let [[item & others] (filter #(= operand (:id %)) items)
              prefix (subvec path 0 (- (count path) (count remaining)))]
          (when (and item (empty? others) (= edge (:binding-id item)) (uuid? (:ref-fn-id item))
                     (= (:ref-fn-id item) (get-in analysis [:scopes (conj prefix edge operand) :fn-id])))
            (recur (nnext remaining) (conj out operand))))
        (recur (next remaining) (conj out edge)))
      out)))


(defn inherited-callable?
  "Check a child supplying a callable directly to a parent's captured
   port. Match the actual V1 consumption site and every callback edge."
  [original analysis parent slot [leaf & more]]
  (let [owner (:fn-id analysis)
        [entry & others] (filter #(= slot (:slot-id %)) (surface/public-free-entries parent original))
        path (:scope-path leaf)]
    (when (and entry (:captured? entry) (empty? others) (seq path) (empty? more)
               (= [slot] (:target-path leaf)) (= (count path) (count (set path))))
      (try
        (let [[site & extra] (env/captured-readers original parent (:ext-name entry))
              callbacks (:callbacks site)]
          (and site (empty? extra) (nil? (:item-id site)) (= slot (:slot-id site))
               (= (:fn-id site) (get-in analysis [:scopes path :fn-id]))
               (= (:uses site) (original-capture-path original analysis path))
               (= parent (ffirst callbacks))
               (some #(= (:via entry) (get % 2)) callbacks)
               (every? (partial captured-edge? analysis owner path) callbacks)))
        (catch clojure.lang.ExceptionInfo error
          (when-not (= "graphden.input.source-env-routes" (some-> error ex-data :type namespace))
            (throw error)))))))


(defn collection-readers?
  "Check every archived call site, including repeated uses of one predicate
   under different branches, against its stored public field."
  [analysis uses owner entries]
  (let [inputs (get-in analysis [:public-input :root :fields])
        links (into {} (map (juxt :from :source)) (:projections analysis))]
    (and (= :checked (:status analysis))
         (= (count links) (count (:projections analysis)))
         (= (mapv (comp :ext-name first) entries) (mapv :name inputs))
         (every? true?
                 (map (fn [[{:keys [ext-name slot-id via captured? optional?]} sites] field]
                        (let [address [[owner []] [slot-id]]]
                          (and (= address (:address field) (get-in analysis [:public-input :routes [ext-name] :address]))
                               (= :input-field (:kind field)) (:whole-bindable? field)
                               (or (not captured?) (and (uuid? via) (= (not optional?) (:required field))))
                               (seq sites)
                               (every? (fn [{:keys [fn-id callbacks item-id] :as site}]
                                         (let [[path] (scoped/replay-address uses [(:uses site) []])]
                                           (and (nil? item-id) (= fn-id (get-in analysis [:scopes path :fn-id]))
                                                (or (not captured?)
                                                    (and (= slot-id (:slot-id site)) (some #(= via (get % 2)) callbacks)))
                                                (every? (partial captured-edge? analysis owner path) callbacks)
                                                (= address (aliases/terminal links uses owner site)))))
                                       sites))))
                      entries inputs)))))


(defn relayed-capture?
  "Trace a captured argument through nested callbacks to the same whole
   public field, including projections inherited from a parent function."
  [owner original analysis {:keys [ext-name slot-id via captured? optional?]} field]
  (when (and captured? (uuid? via) (uuid? slot-id) (boolean? optional?)
             (= :checked (:status analysis)) (= :input-field (:kind field))
             (= ext-name (:name field)) (= slot-id (:origin-field-id field))
             (= owner (ffirst (:address field))) (= [slot-id] (second (:address field)))
             (= (:address field) (get-in analysis [:public-input :routes [ext-name] :address]))
             (:whole-bindable? field) (= (not optional?) (:required field)))
    (try
      (let [[site & more] (env/captured-readers original owner ext-name)
            paths (for [[path node] (:scopes analysis) :when (= (:fn-id node) (:fn-id site))] path)
            [path & others] paths
            links (into {} (map (juxt :from :source)) (:projections analysis))]
        (and site (empty? more) (nil? (:item-id site)) (= slot-id (:slot-id site))
             (seq path) (empty? others) (= (count path) (count (set path)))
             (= (:uses site) (original-capture-path original analysis path))
             (some #(= via (get % 2)) (:callbacks site))
             (every? (partial captured-edge? analysis owner path) (:callbacks site))
             (= (count links) (count (:projections analysis)))
             (= (:address field) (aliases/terminal links {} owner (assoc site :uses path)))))
      (catch clojure.lang.ExceptionInfo error
        (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                      (= "graphden.input.source-env-routes" (some-> error ex-data :type namespace)))
          (throw error))))))


(defn local-record-readers
  "Restore an ordinary required record that also feeds optional nested
   lookups. Each extra physical use must come from this same V1 input."
  [owner original analysis uses]
  (let [entries (surface/public-free-entries owner original)
        ports (index-ports entries)
        routes (fields analysis)
        groups (group-by (comp peek :path) routes)
        [label-key & more] (keep (fn [[k rs]] (when (next rs) k)) groups)
        entry (some #(when (= label-key (:ext-name %)) %) entries)
        source [[owner []] [(:slot-id entry)]]
        nested (remove #(= source (:address %)) (groups label-key))]
    (when (and (= :checked (:status analysis)) label-key (empty? more) (seq ports)
               (= (set (keys groups)) (set (vals ports)))
               (false? (:optional? entry))
               (every? (fn [[id label]]
                         (let [r (get-in analysis [:public-input :routes [label]])]
                           (and (= [[owner []] [id]] (:address r)) (:whole-bindable? r)
                                (or (not= label-key label) (and (:required r) (types/record-type? (:type r))))))) ports)
               (every? (fn [{[[root via] _] :address :as r}]
                         (and (= root owner) (= 1 (count via)) (:whole-bindable? r)
                              (false? (:required r)) (false? (:required-now? r)) (= :any (:type r)))) nested))
      (try
        (let [sites (:readers (env/supplied-reader-ownership original owner label-key))
              links (supplied-links owner analysis)
              targets (set (map (partial aliases/terminal links uses owner) sites))]
          (when (and (= targets (set (map :address (groups label-key)))) (= (count targets) (count (groups label-key)))
                     (every? #(empty? (:callbacks %)) sites))
            (mapv (fn [{[[_ via] target] :address}]
                    {:id (migration/derived-id :public-reader owner via target)
                     :fn-id owner :scope-path via :target-path target :expression-kind "projection"
                     :value-present false :projection-scope-path [] :projection-path (second source)}) nested)))
        (catch clojure.lang.ExceptionInfo error
          (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                        (= "graphden.input.source-env-routes" (some-> error ex-data :type namespace)))
            (throw error)))))))


(defn shared-optional-capture?
  "Every archived read must reach the same optional field after list
   expansion. No projection may enter or leave this group of readers."
  [owner original uses analysis {:keys [ext-name slot-id via captured? optional?]} field]
  (when (and captured? (true? optional?) (uuid? via) (uuid? slot-id)
             (= :checked (:status analysis)) (= :input-field (:kind field))
             (= ext-name (:name field)) (= slot-id (:origin-field-id field))
             (:whole-bindable? field) (false? (:required field)) (false? (:required-now? field)))
    (try
      (let [sites (env/captured-readers original owner ext-name)
            links (supplied-links owner analysis)
            readers (into #{} (map (fn [site]
                                     (let [[route path] (scoped/replay-address uses [(:uses site) [(:slot-id site)]])]
                                       [[owner route] path]))) sites)
            source (:address field)]
        (and (next sites) (= (count readers) (count sites)) (contains? readers source)
             (= 1 (count (set (map :callbacks sites))))
             (every? (fn [site]
                       (and (= ext-name (:name site)) (= slot-id (:slot-id site))
                            (= via (get-in site [:callbacks 0 2]))
                            (= source (aliases/terminal links uses owner site))))
                     sites)
             (every? (fn [[from to]] (= (contains? readers from) (contains? readers to))) links)))
      (catch clojure.lang.ExceptionInfo error
        (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                      (= "graphden.input.source-env-routes" (some-> error ex-data :type namespace)))
          (throw error))))))


(defn response-paths
  "The inherited ring-response projection and the handler's body writer
   describe the same reads. Require a matching suffix for every use."
  [{:keys [graph target projected root list-paths]} handler key]
  (let [groups (group-by (comp first :uses) (:readers (env/supplied-reader-ownership graph handler key)))
        [body & other] (get-in target [:bindings handler])
        relay (get-in target [:by-id (first (remove #{(:id body)} (keys groups)))])
        suffixes #(frequencies (map (fn [site] [(next (:uses site)) (:slot-id site)]) %))]
    (when (and body relay (empty? other) (= 2 (count groups))
               (seq (groups (:id body))) (apply = (map suffixes (vals groups)))
               (= "ref" (:expression-kind body)) (= "projection" (:expression-kind relay))
               (= [] (:scope-path body) (:scope-path relay) (:projection-scope-path relay))
               (= (:target-path body) (:projection-path relay))
               (every? #(revisions/single-root-event root (projected (:id %))) [body relay]))
      (assoc @list-paths (:id relay) {:path [(:id body)]}))))


(defn supplied-addresses
  "Return physical readers, including hidden defaults, only after every
   captured call on the original paths has been resolved."
  [owner original uses analysis key]
  (let [ports (fields analysis)
        sites (:readers (env/supplied-reader-ownership original owner key))
        links (supplied-field-links owner analysis ports)]
    (when (supplied-sites? analysis owner sites uses)
      (let [visible (set (map :address (filter #(= key (peek (:path %))) ports)))
            found (set (map (partial aliases/terminal links uses owner) sites))]
        (when (and (seq visible) (every? found visible) (not (contains? found nil)))
          {:visible visible :found found})))))


(defn supplied-labels
  "Recover a single public argument read by several distinct nested fields.
   Require exact addresses from the archived call. A typed reader can supply
   optional consumers whose domains include the supplied type."
  [owner entries analysis original uses]
  (let [routes (fields analysis)
        groups (group-by (comp peek :path) routes)
        ports (index-ports entries)]
    (when (and ports (= :checked (:status analysis)) (< (count ports) (count routes))
               (= (set (vals ports)) (set (keys groups))))
      (try
        (let [links (supplied-field-links owner analysis routes)
              shared (mapv #(supplied-group owner original uses links analysis (groups (:ext-name %)) %) entries)
              leaders (map :leader shared)
              exposed (into {} (map (fn [{[_ [id]] :address :keys [path]}] [id (peek path)])) leaders)
              selected (select-keys (get-in analysis [:public-input :routes]) (map :path leaders))]
          (when-let [markers (labels owner exposed (assoc-in analysis [:public-input :routes] selected))]
            (into markers (mapcat :readers) shared)))
        (catch clojure.lang.ExceptionInfo error
          (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                        (= "graphden.input.source-env-routes" (some-> error ex-data :type namespace)))
            (throw error)))))))


(defn- projected-port
  [links ports {:keys [address path]}]
  (loop [todo [address] visited #{} matches #{}]
    (if-let [[_ [id] :as at] (peek todo)]
      (if (visited at)
        (recur (pop todo) visited matches)
        (recur (into (pop todo) (links at)) (conj visited at)
               (cond-> matches (ports id) (conj id))))
      (when (and (= 1 (count matches)) (= (ports (first matches)) (peek path)))
        [(first (second address)) (peek path)]))))


(defn projected-labels
  "Follow the compiled reads of each exported input to its original
   field identity. Multiple uses must agree on one original port."
  [owner entries analysis]
  (when-let [ports (index-ports entries)]
    (let [whole? (fn [[[root _] path]] (and (= owner root) (= 1 (count path))))
          links (reduce (fn [m {:keys [from source]}]
                          (if (and (whole? from) (whole? source))
                            (update m source (fnil conj []) from)
                            m)) {} (:projections analysis))
          exposed (into {} (keep (partial projected-port links ports)) (fields analysis))]
      (when (= (set (vals ports)) (set (vals exposed)))
        (labels owner exposed analysis)))))


(defn- captured-targets
  "Resolve optional reads inside one checked callback. A dependency
   input can forward to another occurrence of the same optional field.
   Every original read must end at one exposed address in that callback."
  [owner analysis uses links {:keys [via slot-id sites]} routes]
  (let [scope (paths/one (for [[path node] (:scopes analysis) :when (= via (:fn-id node))] path))
        _ (paths/prove! (seq scope))
        binding (paths/one (filter #(= (peek scope) (:binding-id %))
                                   (vals (get-in analysis [:scopes (pop scope) :bindings]))))
        caller (get-in analysis [:scopes (pop scope) :fn-id])
        port (paths/one (second (:address binding)))
        under? (fn [[[root path] field]]
                 (and (= owner root) (= [slot-id] field) (= scope (take (count scope) path))))
        forwarded (for [{:keys [from source role required?]} (:input-routes analysis)
                        :when (and (= :dependency-input role) (false? required?) (under? from))]
                    (do (paths/prove! (and (under? source) (not (links from)))) [from source]))
        redirects (into links forwarded)]
    (paths/prove! (and (= {:kind :ref :fn-id via} (:expression binding))
                       (= :graph-callable (get-in binding [:reference :mode]))
                       (true? (get-in binding [:reference :capture-resolved?]))
                       (= (count redirects) (+ (count links) (count forwarded)))
                       (seq sites) (uuid? caller) (uuid? port)
                       (every? #(and (= slot-id (:slot-id %))
                                     (= [[caller port via (peek scope)]] (:callbacks %))) sites)
                       (every? #(and (under? (:address %)) (= :any (:type %))
                                     (false? (:required %)) (false? (:required-now? %))) routes)))
    (set (map (partial aliases/terminal redirects uses owner) sites))))


(defn- same-public-domain?
  [routes mandatory?]
  (or (apply = (map #(dissoc % :path :address) routes))
      ;; One mandatory use makes a shared argument mandatory. Never
      ;; promote an optional input or a deferred requirement.
      (and mandatory? (some :required routes)
           (every? #(= (:required %) (:required-now? %)) routes)
           (apply = (map #(dissoc % :path :address :required :required-now?) routes)))))


(defn- shared-readers
  "Only the original compiler can establish whether distinct occurrences
   were supplied by one argument. Lower that evidence to explicit projections
   whose scope is the public call, leaving nested callers independent."
  [owner ports analysis {:keys [original uses capture supplied mandatory]}]
  (let [groups (group-by (comp first second :address) (fields analysis))
        links (into {} (map (juxt :from :source)) (:projections analysis))]
    (when (and original (= :checked (:status analysis))
               (= (set (keys groups)) (set (keys ports))) (or capture (some next (vals groups))))
      (into []
            (mapcat
              (fn [[slot routes]]
                (let [[leader & readers] (sort-by :path routes)
                      [[_ source] path] (:address leader)
                      targets (if (= slot (:slot-id capture))
                                (captured-targets owner analysis uses links capture routes)
                                (let [sites (or supplied (:readers (env/supplied-reader-ownership original owner (ports slot))))]
                                  (set (map (partial aliases/terminal links uses owner) sites))))]
                  (paths/prove! (and (= targets (set (map :address routes)))
                                     (= (count routes) (count targets))
                                     (every? :whole-bindable? routes)
                                     (same-public-domain? routes (contains? mandatory slot))
                                     (every? (fn [{[[root via] target] :address :keys [path]}]
                                               (and (= owner root) (= [slot] target) (seq via)
                                                    (= (inc (count via)) (count path)))) routes)))
                  (for [{[[_ via] target] :address} readers]
                    {:id (migration/derived-id :public-reader owner via target)
                     :fn-id owner :scope-path via :target-path target
                     :public-root true :value-present false :expression-kind "projection"
                     :projection-scope-path source :projection-path path}))))
            (sort-by key (if capture groups (filter (comp next val) groups)))))))


(defn- list-frame?
  "All non-local reads must be direct operands of one certified list.
   Never redirect across a callback, deeper call or sibling constructor."
  [uses routes]
  (let [paths (seq (keep (comp seq second first :address) routes))]
    (and paths (apply = (map first paths))
         (every? (fn [[_ item :as via]]
                   (and (= 2 (count via)) (= via (get-in uses [item :path]))))
                 paths))))


(defn- enclosing-writers
  "An enclosing call may already supply a field on an item. Index the
   constructor and operand identities at the end of the occurrence path.
   A projection there would occupy the same field in every caller."
  [bindings]
  (into #{}
        (keep (fn [{:keys [scope-path target-path]}]
                (let [n (count scope-path)]
                  (when (<= 2 n)
                    [(subvec scope-path (- n 2)) (first target-path)]))))
        bindings))


(defn- named-readers
  "Distinct fields reached through list items can read one supplied name.
   Keep the local field if present. Otherwise use the unique typed reader
   when all other occurrences accept any value. Require the exact archived
   reader set before introducing a projection."
  [owner ports analysis {:keys [original uses writers]}]
  (let [routes (fields analysis)
        [slot label] (first ports)
        by-id (group-by (comp first second :address) routes)]
    (when (and (= 1 (count ports)) (next routes) (by-id slot)
               (= (count routes) (count by-id)) (list-frame? uses routes)
               (every? #(and (:whole-bindable? %) (= label (peek (:path %)))) routes))
      (let [links (into {} (map (juxt :from :source)) (:projections analysis))
            sites (:readers (env/supplied-reader-ownership original owner label))
            targets (set (map (partial aliases/terminal links uses owner) sites))
            locals (filter #(empty? (second (first (:address %)))) routes)
            primary (if (seq locals) (paths/one locals) (paths/one (remove #(= :any (:type %)) routes)))
            [[_ source] [field]] (:address primary)
            others (remove #{primary} routes)]
        (paths/prove! (and (= targets (set (map :address routes)))
                           (not-any? (fn [[[_ via] [id]]] (contains? writers [via id])) targets)
                           (every? (fn [{[[root via] path] :address :as route}]
                                     (and (= root owner) (= 1 (count path)) (seq via)
                                          (= (inc (count via)) (count (:path route)))
                                          (if (seq source)
                                            (and (= :any (:type route)) (= (:required primary) (:required route)))
                                            (or (= (:type primary) (:type route)) (symbol? (:type route))))))
                                   others)))
        {:ports {field label}
         :readers (mapv (fn [{[[_ via] path] :address}]
                          (assoc (paths/project owner field [via path]) :projection-scope-path source))
                        (sort-by :path others))}))))


(defn- standalone-readers
  "A unary entry can use its required parameter several times and also
   interpolate it into an optional untyped field. A registry renderer can
   also expose one sequence through several required and optional readers.
   Only join a standalone entry with exact archived reader coverage."
  [owner ports analysis {:keys [original uses called]}]
  (let [[slot label] (first ports)
        routes (sort-by :path (fields analysis))
        primary? #(= [slot] (second (:address %)))
        typed (filter primary? routes)
        [leader & others] typed
        params (get-in original [:fn-map owner :lambda-params])
        sequence? (and (= :value label) (nil? params) (= :sequence (:type leader))
                       (= owner (ids/fn-id "app.reprs" :_repr-asset-tag))
                       (every? #(= :sequence (:type %)) routes))]
    (when (and (= 1 (count ports)) (= :checked (:status analysis))
               (or sequence? (= [(name label)] params))
               (not (contains? called owner)) (seq others) (some (complement primary?) routes)
               (:required leader) (not= :any (:type leader)))
      (let [sites (:readers (env/supplied-reader-ownership original owner label))
            links (into {} (map (juxt :from :source)) (:projections analysis))
            targets (set (map (partial aliases/terminal links uses owner) sites))
            [[_ source] path] (:address leader)]
        (paths/prove!
          (and (= (count routes) (count sites) (count targets))
               (= targets (set (map :address routes)))
               (every? #(empty? (:callbacks %)) sites)
               (every? (fn [{[[root via] _] :address :as route}]
                         (and (= root owner) (seq via) (:whole-bindable? route)
                              (= label (peek (:path route))) (= (inc (count via)) (count (:path route)))
                              (or sequence?
                                  (if (primary? route)
                                    (= (dissoc leader :address :path) (dissoc route :address :path))
                                    (and (= :any (:type route)) (false? (:required route)))))))
                       routes)))
        {:ports ports
         :readers (mapv (fn [{[[_ via] target] :address}]
                          (assoc (paths/project owner (first path) [via target]) :projection-scope-path source))
                        (remove #{leader} routes))}))))


(defn- capture-evidence
  "Before compiling a callback graph, prove that its required input
   and optional capture reach separate sets of original readers."
  [owner ports {:keys [capture original] :as evidence}]
  (if capture
    (let [{:keys [slot-id via ext-name]} capture
          [_ label] (paths/one (dissoc ports slot-id))
          captured (env/captured-readers original owner ext-name)
          supplied (:readers (env/supplied-reader-ownership original owner label))]
      (paths/prove! (and (seq captured) (seq supplied)
                         (every? #(and (= slot-id (:slot-id %)) (= 1 (count (:callbacks %)))
                                       (= via (get-in % [:callbacks 0 2]))) captured)
                         (every? #(and (empty? (:callbacks %)) (nil? (:item-id %)) (seq (:uses %))) supplied)))
      (assoc evidence :capture (assoc capture :sites captured) :supplied supplied))
    evidence))


(defn- propose
  [target owner trusted ports evidence]
  (try
    (let [evidence (capture-evidence owner ports evidence)
          frozen (view/collect-frozen owner target)
          analyze #(:analysis (compile/analyze-stored % owner trusted))
          before (when (every? (:fields frozen) (keys ports)) (analyze frozen))
          inherited? (empty? (get-in target [:bindings owner]))
          _ (when inherited?
              (paths/prove! (and (= 1 (count ports) (count (fields before)))
                                 (list-frame? (:uses evidence) (fields before)))))
          shared (or (named-readers owner ports before evidence)
                     (standalone-readers owner ports before evidence))
          readers (or (:readers shared) (shared-readers owner ports before evidence))
          ports (:ports shared ports)
          _ (when (:capture evidence) (paths/prove! (some? readers)))
          frame (if (seq readers) (update frozen :bindings into (map (juxt :id identity)) readers) frozen)
          projected (if (seq readers) (analyze frame) before)
          markers (labels owner ports projected)
          additions (when (and markers (or (seq markers) shared)) (into markers readers))
          existing (set (map (juxt :scope-path :target-path) (get-in target [:bindings owner])))]
      (when (and (seq additions)
                 (not-any? #(or (get-in target [:by-id (:id %)])
                                (existing [(:scope-path %) (:target-path %)])) additions))
        (let [result (update frozen :bindings into (map (juxt :id identity)) additions)
              after (if (:capture evidence) (:analysis (compile/compile-stored result owner trusted)) (analyze result))
              expected (set (map (fn [{[_ [id]] :address :as route}]
                                   (assoc route :path [(ports id)])) (fields projected)))]
          (when (and (= :checked (:status after)) (= expected (set (fields after)))
                     (= (set (vals ports)) (set (map :name (get-in after [:public-input :root :fields])))))
            additions))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (or (= ::paths/unsupported (:type (ex-data error)))
                    (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"} (some-> error ex-data :type namespace)))
        (throw error)))))


(defn- inherited-bindings?
  [target definition bindings]
  (and (nil? (:lambda-params definition))
       (some (comp seq :scope-path) bindings)
       (every? #(#{"value" "projection"} (:expression-kind %)) bindings)
       (some #(some :ref-fn-id (get-in target [:bindings %])) (:parent-ids definition))))


(defn- candidate
  [target original latest stamp]
  (let [owner (:fn-id stamp)
        definition (get-in target [:fns owner])
        members (get-in target [:members (:input-type-fn-id definition)])
        bindings (get-in target [:bindings owner])]
    (when (and (= latest (:change-revision stamp)) (nil? (:deleted-at stamp))
               (:name definition) (:namespace-id definition) (nil? (:org-id definition))
               (seq (:parent-ids definition)) (seq members)
               (or (some :ref-fn-id bindings)
                   (inherited-bindings? target definition bindings)
                   (and (empty? bindings) (= 1 (count (:parent-ids definition)))
                        (some #(some :ref-fn-id (get-in target [:bindings %])) (:parent-ids definition))))
               (not-any? :public-name bindings))
      (let [entries (surface/public-free-entries owner original)
            [capture & others] (filter :captured? entries)
            ports (index-ports (remove :captured? entries))
            local (set (map :slot-id members))]
        (when (and (seq ports) (not-every? local (keys ports))
                   (= (set (vals ports)) (:accepted (surface/surface-names owner original))))
          (if capture
            (when (and (empty? others) (= 2 (count entries)) (false? (:optional? (first (remove :captured? entries))))
                       (true? (:optional? capture)) (uuid? (:via capture))
                       (some :ref-fn-id bindings) (nil? (:lambda-params definition)))
              (when-let [all (index-ports (map #(dissoc % :captured?) entries))]
                {:ports all :capture capture}))
            {:ports ports}))))))


(defn- request-scopes
  "Match each captured request read to exactly one exposed occurrence.
   Never combine an unrelated, bound, or unused optional input."
  [owner routes reads]
  (let [scopes (set (map (comp second first :address) routes))
        matches (for [{:keys [uses name]} reads]
                  (when (= :request name)
                    (let [[scope & more] (filter #(= % (vec (take (count %) uses))) scopes)]
                      (when-not (seq more) scope))))]
    (when (and (seq scopes) (= (count routes) (count scopes))
               (every? seq scopes) (= scopes (set matches))
               (every? (fn [{:keys [path address type required whole-bindable?]}]
                         (and (= owner (ffirst address)) (= :request (peek path))
                              (false? required) whole-bindable?
                              (vector? type) (= :union (first type)) (= 3 (count type))
                              (= :null (second type)) (map? (last type))
                              (= ambient/request-keys (set (keys (last type))))))
                       routes))
      (sort-by :path routes))))


(defn- captured-request
  [graph owner]
  (when (= [{:ext-name :request :captured? true}]
           (mapv #(select-keys % [:ext-name :captured?]) (surface/public-free-entries owner graph)))
    (let [token (Object.)
          trace (env/origin-cell-index graph owner {:request token})]
      (when (:complete? trace)
        (into #{} (keep #(when (identical? token (get-in % [:origin :value])) (:reader %))) (:reads trace))))))


(defn- recover-request
  [source target {:keys [graph latest cuts births]} trusted plan owner]
  (let [birth (births owner)
        reads (when birth (captured-request (graph latest) owner))]
    (or
      (when (and (seq reads)
                 (every? #(= reads (captured-request (graph %) owner)) (subseq cuts >= birth < latest)))
        (let [definition (get-in target [:fns owner])
              input (:input-type-fn-id definition)
              members (get-in target [:members input])
              port (ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request)
              [stamp & older] (filter #(= owner (:fn-id %)) (:fn-version source))
              analysis (:analysis (compile/analyze-stored (view/collect-frozen owner target) owner trusted))
              routes (request-scopes owner (fields analysis) reads)
              attach (fn [key rows] (mapv #(cond-> % (= owner (key %)) (assoc :lambda-params ["request"])) rows))]
          (when (and routes (= :checked (:status analysis)) (= [] (:lambda-params definition))
                     (= birth (:change-revision stamp)) (empty? older)
                     (= (ids/fn-id "web.ring-adapter" :ring-request-shape) (get-in target [:fields port :type-fn-id]))
                     (not-any? #(= "request" (get-in target [:fields (:slot-id %) :name])) members))
            (let [claim {:owner owner :name "request" :public :request :stamp stamp
                         :position (inc (reduce max -1 (keep :position members)))
                         :member {:id (ids/fn-slot-id input port) :fn-id input :slot-id port}
                         :reads (mapv (fn [{[[_ via] path] :address}] (paths/project owner port [via path])) routes)}]
              (ordinary/install-group
                source
                (-> plan
                    (update-in [:changes :fn] (partial attach :id))
                    (update-in [:changes :fn-version] (partial attach :fn-id))
                    (update-in [:mapping :inferred-nullary-handlers] disj owner)
                    (update-in [:mapping :inferred-request-handlers] (fnil conj #{}) owner))
                [claim]
                (fn [index]
                  (let [compiled (compile/compile-stored (view/collect-frozen owner index) owner trusted)]
                    (= [:request] (mapv :name (get-in compiled [:analysis :public-input :root :fields]))))))))))
      plan)))


(defn replay
  [source plan history trusted]
  (let [target (ordinary/index-target source plan)
        plan (reduce (partial recover-request source target history trusted) plan
                     (sort (get-in plan [:mapping :inferred-nullary-handlers])))
        latest (:latest history)
        original ((:graph history) latest)
        evidence {:original original
                  :called (into (into #{} (mapcat :parent-ids) (vals (:fns target)))
                                (mapcat (juxt :ref-fn-id :resolver-fn-id)) (vals (:by-id target)))
                  :writers (enclosing-writers (vals (:by-id target)))
                  :uses (scoped/list-uses source (:by-id target)
                                          (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                          (get-in source [:branch 0 :id]))}]
    (reduce
      (fn [plan [owner [stamp & older]]]
        (if-let [{:keys [ports capture]} (when-not older (candidate target original latest stamp))]
          (let [additions (propose target owner trusted ports (assoc evidence :capture capture))
                inherited? (inherited-bindings? target (get-in target [:fns owner]) (get-in target [:bindings owner]))]
            ;; A scoped binding can leave a sibling input exposed by the parent.
            ;; Restore labels only, without introducing new readers or expressions.
            (if (and (seq additions) (or (not inherited?) (every? :public-name additions)))
              (-> plan
                  (update-in [:additions :input-binding] into additions)
                  (update-in [:additions :input-binding-version] into (map (partial ordinary/projection-version stamp) additions)))
              plan))
          plan))
      plan (sort-by key (group-by :fn-id (:fn-version source))))))


(defn replay-literal-labels
  "Publish original names for inputs exposed by a fixed graph after a
   repeated literal has moved into its unique nested reader."
  [source plan trusted]
  (let [root (:id (first (remove :base-branch-id (:branch source))))
        births (scoped/reasserted-writers source root)
        moved (keep #(when (and (seq (:scope-path %)) (= "value" (:expression-kind %)))
                       (births (:id %))) (get-in plan [:additions :input-binding]))]
    (if-let [live (and (seq moved) (revisions/live-root source))]
      (let [fixed? (scoped/immutable-literal-readers source root births)
            original (lookups/build-lookups {:fns (:fn live) :slots (:slot live) :fn-slots (:fn-slot live)
                                             :bindings (:binding live) :list-items (:binding-list-item live)})
            target (ordinary/index-target source plan)]
        (reduce (fn [current [owner [event & more]]]
                  (if (or more (not (fixed? owner (:created-at event))))
                    current
                    (let [surface (surface/surface-names owner original)
                          ports (index-ports (surface/public-free-entries owner original))
                          rows (when (and (seq ports) (= (:accepted surface) (set (vals ports))))
                                 (propose target owner trusted ports {:original original}))]
                      (if (and (seq rows) (every? :public-name rows))
                        (-> current
                            (update-in [:additions :input-binding] into rows)
                            (update-in [:additions :input-binding-version] into
                                       (map (partial ordinary/projection-version event) rows)))
                        current))))
                plan (sort-by key (group-by :fn-id moved))))
      plan)))


(defn captured-list-labels
  "One argument can reach distinct optional ports through sibling list
   operands of the same callback. Require all physical reads, both before
   naming the input and after the projections have been installed."
  [owner original uses analysis]
  (let [[{:keys [ext-name slot-id via captured?]} & more] (surface/public-free-entries owner original)]
    (when (and captured? (empty? more) (uuid? via) (uuid? slot-id)
               (= :checked (:status analysis))
               (= {:names [] :accepted #{}} (surface/surface-names owner original)))
      (let [sites (env/captured-readers original owner ext-name)
            address (fn [site]
                      (let [[path field] (scoped/replay-address uses [(:uses site) [(:slot-id site)]])]
                        [[owner path] field]))
            [leader & extra] (filter #(= slot-id (:slot-id %)) sites)
            ports (set (map address sites))
            visible (fields analysis)
            exposed (set (map :address visible))
            matches? (fn [{:keys [fn-id callbacks slot-id name] :as site}]
                       (let [field (get-in original [:slot-map slot-id])
                             [[_ path]] (address site)]
                         (and (= name ext-name) (= (:name field) (clojure.core/name name))
                              (false? (:required field)) (= (ids/primitive-fn-id :any) (:type-fn-id field))
                              (= 1 (count callbacks)) (= via (get-in callbacks [0 2]))
                              (= fn-id (get-in analysis [:scopes path :fn-id]))
                              (captured-edge? analysis owner path (first callbacks)))))]
        (when (and leader (empty? extra) (next sites) (= (count sites) (count ports))
                   (= 1 (count (set (map :callbacks sites)))) (every? matches? sites)
                   (= (count exposed) (count visible))
                   (every? #(and (= :any (:type %)) (:whole-bindable? %)
                                 (false? (:required %)) (false? (:required-now? %))) visible))
          (let [[[_ prefix] path :as source] (address leader)
                others (disj ports source)
                links (filter #(ports (:from %)) (:projections analysis))]
            (cond
              (and (= exposed ports) (empty? links))
              (when-let [markers (labels owner {slot-id ext-name}
                                         (update-in analysis [:public-input :routes]
                                                    #(into {} (filter (fn [[_ r]] (= source (:address r)))) %)))]
                (into markers
                      (for [[[_ via] target] (sort others)]
                        {:id (migration/derived-id :public-reader owner via target) :fn-id owner
                         :scope-path via :target-path target :public-root true :value-present false
                         :expression-kind "projection" :projection-scope-path prefix :projection-path path})))

              (and (= #{source} exposed) (= (count links) (count others))
                   (= others (set (map :from links)))
                   (every? #(and (= source (:source %)) (= :any (:actual-type %)) (false? (:required? %))) links))
              [])))))))


(defn historical-collection-readers?
  "Match original reader paths through generated constructors and verify
   the complete callback chain, including aliases with different slot IDs."
  [graph analysis owner entries]
  (let [inputs (get-in analysis [:public-input :root :fields])
        links (into {} (map (juxt :from :source)) (:projections analysis))
        paths (group-by (fn [[path node]] [(:fn-id node) (original-capture-path graph analysis path)])
                        (:scopes analysis))]
    (and (= :checked (:status analysis))
         (= (count links) (count (:projections analysis)))
         (= (mapv (comp :ext-name first) entries) (mapv :name inputs))
         (every? true?
                 (map (fn [[{:keys [slot-id captured?]} readers] field]
                        (let [address [[owner []] [slot-id]]]
                          (and (= address (:address field)) (= :input-field (:kind field))
                               (:whole-bindable? field) (= (boolean captured?) (:required field))
                               (seq readers)
                               (every? (fn [{:keys [fn-id uses callbacks] :as reader}]
                                         (let [[[path] & more] (paths [fn-id uses])]
                                           (and (seq path) (empty? more)
                                                (every? (partial captured-edge? analysis owner path) callbacks)
                                                (= address (aliases/terminal links {} owner (assoc reader :uses path))))))
                                       readers))))
                      entries inputs)))))


(defn installed-readers
  "Derive root-only labels and projections from the installed graph. Require
   every supplied name to account for all occurrences of its physical field."
  [target original owner trusted uses]
  (let [entries (surface/public-free-entries owner original)
        ports (index-ports entries)
        mandatory (into #{} (keep #(when (false? (:optional? %)) (:slot-id %))) entries)]
    (when ports
      (propose target owner trusted ports {:original original :uses uses :mandatory mandatory}))))


(defn- wrapper-sites
  [graph owner]
  (into {} (map (fn [{:keys [ext-name]}]
                  [ext-name (set (:readers (env/supplied-reader-ownership graph owner ext-name)))])
                (surface/public-free-entries owner graph))))


(defn- wrapper-ports
  [owner edge sites analysis lists]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        exposed (fields analysis)
        ports (into {} (map (fn [{[_ [slot]] :address path :path}] [slot (peek path)])) exposed)]
    (when (and (= (count ports) (count exposed) (count sites))
               (every? (fn [{:keys [address path]}]
                         (let [readers (sites (peek path))]
                           (and (= [owner [edge]] (first address)) (seq readers)
                                (every? #(and (empty? (:callbacks %)) (= edge (first (:uses %)))
                                              (= address (paths/terminal links lists owner %))) readers))))
                       exposed))
      (labels owner ports analysis))))


(defn- wrapper-frame
  [{:keys [target graph timeline root projected member-events origins list-paths] :as ctx}
   {:keys [analyze add-frame]} owner {:keys [id ref-fn-id]}]
  (let [a (analyze target owner)
        entries (surface/public-free-entries owner graph)
        sites (wrapper-sites graph owner)
        markers (wrapper-ports owner id sites a @list-paths)
        input (get-in target [:fns ref-fn-id :input-type-fn-id])
        members (get-in target [:members input])
        events (concat (mapcat #(member-events (:id %)) members)
                       (mapcat #(projected (:id %)) (get-in target [:bindings ref-fn-id]))
                       (revisions/closure-events ctx #{owner ref-fn-id}))
        stamp (last (sort-by (juxt :created-at :id) events))
        {:keys [cuts] at :graph} @timeline]
    (when (and (seq markers) (index-ports entries) stamp (= root (:branch-id stamp))
               (contains? cuts (:created-at stamp))
               (not-any? #(or (projected (:id %)) (origins [[owner [id]] (:target-path %)])) markers)
               (every? #(= sites (wrapper-sites (at %) owner)) (subseq cuts >= (:created-at stamp))))
      (let [frame {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
                   :routes markers :events [stamp] :adapter-stamps (zipmap (map :id markers) (repeat stamp))}
            checked (analyze (add-frame target frame) owner)
            exposed (get-in checked [:public-input :root :fields])]
        (when (and (= :checked (:status checked))
                   (= (mapv :ext-name entries) (mapv :name exposed))
                   (every? (fn [[entry field]] (or (not (:optional? entry)) (false? (:required field))))
                           (map vector entries exposed))
                   (= (:projections a) (:projections checked))
                   (every? (fn [{:keys [public-name target-path]}]
                             (= [[owner [id]] target-path]
                                (get-in checked [:public-input :routes [(keyword public-name)] :address])))
                           markers))
          frame)))))


(defn installed-wrappers
  "Expose one nested record's fields directly when all original reads
   agree on their new physical addresses after installation."
  [{:keys [target installed original timeline] :as ctx} plan {:keys [install] :as ops}]
  (reduce
    (fn [current {:keys [id code] :as issue}]
      (let [[row & more] (get-in target [:bindings id])]
        (if (and (= :rename-projection-required code) (empty? more)
                 (= ["ref" []] ((juxt :expression-kind :scope-path) row))
                 (= [(:id row)] (mapv :id (get-in ctx [:stock :bindings id])))
                 (every? #(and (installed %) (migration/same-edn? (installed %) (original %))
                               ((:reader-isolated? @timeline) %)) [id (:ref-fn-id row)]))
          (if-let [frame (wrapper-frame ctx ops id row)]
            (install target current [frame] [issue])
            current)
          current)))
    plan (:exceptions plan)))


(defn- changed-item
  [{:keys [target projected root]} [id events]]
  (when (= 2 (count events))
    (let [[start end] (sort-by :created-at events)
          edge (:binding-id end)
          row (get-in target [:by-id id])
          owner (:fn-id row)
          reader (:ref-fn-id end)
          [old current & more] (sort-by :created-at (projected id))]
      (when (and (= {:as :item} (:value start)) (uuid? reader)
                 (= root (:branch-id start) (:branch-id end))
                 (= [edge 0] ((juxt :binding-id :position) start) ((juxt :binding-id :position) end))
                 (empty? more) (= [(:id start) "projection"] ((juxt :id :expression-kind) old))
                 (= [(:id end) "ref" reader] ((juxt :id :expression-kind :ref-fn-id) current))
                 (= [owner [edge] reader] ((juxt :fn-id :scope-path :ref-fn-id) row))
                 (some #(= ["item" [edge id] [(ids/slot-id reader :item)]]
                           (mapv % [:public-name :scope-path :target-path])) (get-in target [:bindings owner])))
        [owner {:id id :stamp end :path [edge id]}]))))


(defn- shared-item-frame
  [{:keys [target graph timeline list-paths installed original]} {:keys [analyze add-frame]}
   owner {:keys [id stamp path]}]
  (let [lists (assoc @list-paths id {:path path})
        entries (surface/public-free-entries owner graph)
        sites (:item (wrapper-sites graph owner))
        {:keys [cuts] at :graph} @timeline]
    (when (and (installed owner) (migration/same-edn? (installed owner) (original owner))
               (= [:item] (mapv :ext-name entries)) (some #(some #{id} (:uses %)) sites)
               (every? #(= {:item sites} (wrapper-sites (at %) owner)) (subseq cuts >= (:created-at stamp))))
      (let [rows (supplied-labels owner entries (analyze target owner) graph lists)]
        (when (and (seq rows) (not-any? #(get-in target [:by-id (:id %)]) rows))
          (let [frame {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
                       :routes rows :events [stamp] :adapter-stamps (zipmap (map :id rows) (repeat stamp))}
                checked (analyze (add-frame target frame) owner)
                source (get-in checked [:public-input :routes [:item] :address])
                links (into {} (map (juxt :from :source)) (:projections checked))]
            (when (and (= :checked (:status checked)) source
                       (= [:item] (mapv :name (get-in checked [:public-input :root :fields])))
                       (every? #(= source (paths/terminal links lists owner %)) sites))
              frame)))))))


(defn installed-item-readers
  "Keep a list caller's item public when one child replaces its raw
   item with a lookup. Earlier calls retain the original list layout."
  [{:keys [target graph histories] :as ctx} plan {:keys [install] :as ops}]
  (let [changed (into {} (keep (partial changed-item ctx)) (:item histories))
        frames (when (seq changed)
                 (keep (fn [[edge items]]
                         (let [[reader & others] (keep #(changed (:ref-fn-id %)) items)
                               owner (get-in target [:by-id edge :fn-id])]
                           (when (and reader (empty? others) owner)
                             (shared-item-frame ctx ops owner reader))))
                       (sort-by key (:items-by-binding graph))))]
    (if (seq frames) (install target plan frames []) plan)))


(defn- filter-activation
  [{:keys [timeline] :as ctx} family owner start reader size]
  (let [events (group-by :created-at (revisions/closure-events ctx family))
        at (:graph @timeline)
        cuts (sort (filter #(not (neg? (compare % start))) (keys events)))
        accepts? #(contains? (:accepted (surface/surface-names owner (at %))) :request)
        active (drop-while (complement accepts?) cuts)
        stamps (events (first active))
        sites (fn [g] (env/filter-readers g owner size))
        reads (when (seq active) (sites (at (first active))))]
    (when (and (seq reads)
               (= 1 (count (set (map (juxt :change-id :change-revision :author-id :author-label) stamps))))
               (every? (fn [cut]
                         (some #(= [:q (:slot-id reader)] ((juxt :ext-name :slot-id) %))
                               (surface/public-free-entries (:fn-id reader) (at cut)))) cuts)
               (every? (fn [cut]
                         (let [g (at cut)]
                           (and (= #{:request} (:accepted (surface/surface-names owner g)))
                                (= reads (sites g))))) active))
      [(first (sort-by :id stamps)) reads])))


(defn- filter-frame
  [{:keys [target stock graph projected list-paths] :as ctx} {:keys [analyze add-frame]} family row]
  (let [owner (:fn-id row)
        slot (first (:target-path row))
        input (get-in target [:fns owner :input-type-fn-id])
        member (paths/one (filter #(= slot (:slot-id %)) (get-in stock [:members input])))
        reader (paths/one (paths/original-reads graph row))
        edge (paths/one (:uses reader))
        stamp (paths/one (projected (:id row)))
        predicate (paths/one (projected edge))
        route (paths/project owner slot [[edge] [slot]])
        frame {:owner owner :input input :members [(select-keys member [:id :fn-id :slot-id :position])]
               :events [stamp] :routes [route]}]
    (when (and (= slot (:slot-id reader)) (= :q (:name reader))
               (= (ids/fn-id "app.marketplace" :_mkf-q?) (:fn-id reader) (:ref-fn-id predicate))
               (= [[owner (ids/slot-id (ids/fn-id "core.hof" :filter) :pred) (:fn-id reader) edge]] (:callbacks reader))
               (= (:created-at stamp) (:created-at predicate))
               (= (:position member) (count (get-in target [:members input])))
               (not-any? #(= slot (:slot-id %)) (get-in target [:members input])))
      (let [a (analyze (add-frame target frame) owner)
            size (count (:scopes a))]
        (when-let [[activation reads] (and (= :checked (:status a))
                                           (filter-activation ctx family owner (:created-at stamp) reader size))]
          (let [entries (surface/public-free-entries owner graph)
                markers (supplied-labels owner entries (assoc a ::filter-sites {:request reads}) graph @list-paths)
                complete (assoc frame :routes (into [route] markers)
                                :adapter-stamps (assoc (zipmap (map :id markers) (repeat activation)) (:id route) stamp))]
            (when (and (seq markers) (not-any? #(get-in target [:by-id (:id %)]) (conj markers route))
                       (= [[:request false]]
                          (mapv (juxt :name :required)
                                (get-in (analyze (add-frame target complete) owner) [:public-input :root :fields]))))
              complete)))))))


(defn installed-filter-request
  "Keep the predicate capture from the filter's birth. Publish its shared
   request only once the archived call accepts that argument."
  [{:keys [target installed original] :as ctx} plan {:keys [closure install] :as ops}]
  (reduce
    (fn [current {:keys [code id] :as issue}]
      (let [row (get-in target [:by-id id])
            owner (:fn-id row)]
        (if (and (= :cross-reference-input code)
                 (= (ids/fn-id "app.marketplace" :_mkq-q) (:ref-fn-id row))
                 (= ["ref" []] ((juxt :expression-kind :scope-path) row))
                 (= [(ids/fn-id "core.hof" :filter)] (get-in target [:fns owner :parent-ids]))
                 (installed owner) (migration/same-edn? (installed owner) (original owner)))
          (try
            (if-let [frame (when-let [family (closure owner)] (filter-frame ctx ops family row))]
              (install target current [frame] [issue])
              current)
            (catch clojure.lang.ExceptionInfo e
              (if (#{::paths/unsupported ::env/unsupported} (:type (ex-data e))) current (throw e))))
          current)))
    plan (:exceptions plan)))


(defn- local-source
  [{:keys [target projected member-events root]} parent {:keys [fn-id target-path id]}]
  (let [slot (first target-path)
        input (get-in target [:fns fn-id :input-type-fn-id])
        members (get-in target [:members input])
        inherited (get-in target [:fns parent :input-type-fn-id])
        [source & more] (filter #(= slot (:slot-id %)) (get-in target [:members inherited]))
        local (ids/fn-slot-id input slot)
        birth (revisions/single-root-event root (projected id))
        stamp (when source (revisions/single-root-event root (member-events (:id source))))]
    (when (and birth stamp (empty? more) (uuid? input)
               (= ["source" false] ((juxt :name :required) (get-in target [:fields slot])))
               (neg? (compare (:created-at birth) (:created-at stamp)))
               (empty? (member-events local)) (not-any? #(= slot (:slot-id %)) members))
      {:member {:id local :fn-id input :slot-id slot :position (inc (reduce max -1 (map :position members)))}
       :birth birth :stamp stamp})))


(defn- local-install-frame
  [{:keys [target graph list-paths] :as ctx} {:keys [analyze add-frame closure]} parent row]
  (let [owner (:fn-id row)
        retirement (local-source ctx parent row)
        family (when retirement (closure owner))
        stamp (:stamp retirement)
        entries (surface/public-free-entries owner graph)]
    (when (and family (= (:created-at stamp) (last (revisions/closure-cuts ctx family)))
               (= #{[:request nil] [:default true]} (set (map (juxt :ext-name :captured?) entries)))
               (= 2 (count entries)))
      (let [a (analyze target owner)
            fallback (get-in a [:public-input :routes [:default]])
            names (supplied-labels owner (filter #(= :request (:ext-name %)) entries)
                                   (update-in a [:public-input :routes] dissoc [:default]) graph @list-paths)
            frame {:owner owner :retirement retirement :routes names
                   :adapter-stamps (zipmap (map :id names) (repeat stamp))}]
        (when (and (= [:input-field :any false] ((juxt :kind :type :required) fallback))
                   (= 2 (count names)) (not-any? #(get-in target [:by-id (:id %)]) names)
                   (= [[:request false] [:default false]]
                      (mapv (juxt :name :required)
                            (get-in (analyze (add-frame target frame) owner) [:public-input :root :fields]))))
          ;; The member needs a base identity to resolve its history, but
          ;; is already retired in the checked current frame.
          (assoc frame :members [(:member retirement)] :events [(:birth retirement)]))))))


(defn installed-local-install
  "An explicit nil selects local installation. Its slot belongs to the
   specialization until the parent acquires it. Both package parameters
   then use the same request, leaving the inherited default untouched."
  [{:keys [installed original target] :as ctx} plan {:keys [install] :as ops}]
  (let [parent (ids/fn-id "app.registry" :install-package)]
    (reduce
      (fn [current {:keys [code id] :as issue}]
        (let [row (get-in target [:by-id id])
              owner (:fn-id row)]
          (if (and (= :cross-reference-input code)
                   (= ["value" true nil []] ((juxt :expression-kind :value-present :value :scope-path) row))
                   (= [parent] (get-in target [:fns owner :parent-ids]))
                   (= 1 (count (:target-path row)))
                   (installed owner) (migration/same-edn? (installed owner) (original owner)))
            (if-let [frame (local-install-frame ctx ops parent row)]
              (install target current [frame] [issue])
              current)
            current)))
      plan (:exceptions plan))))


(defn command-fields
  "Return the public fields together with the validated projection
   chains used to compare them to the original physical readers."
  [owner analysis]
  (let [ports (fields analysis)]
    {:fields ports :links (supplied-field-links owner analysis ports)}))
