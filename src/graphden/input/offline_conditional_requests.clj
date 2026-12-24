(ns graphden.input.offline-conditional-requests
  "Restore request arguments and local writers of installed conditional handlers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-public-readers :as public]
    [graphden.input.offline-query-parser :as query-parser]
    [graphden.input.offline-reader-paths :as paths :refer [prove! one]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private conditional (ids/fn-id "core.logic" :cond))
(def ^:private params [:request :default :limit])
(def ^:private timestamp (juxt :branch-id :created-at :change-revision :change-id))


(defn- step
  "Use the event that selected this callee. Earlier versions at the same
   UUID may have pointed to a different function."
  [{:keys [projected root target]} id]
  (let [events (sort-by :created-at (projected id))
        row (get-in target [:by-id id])
        event (last events)]
    (prove! (and (seq events) (every? #(revisions/single-root-event root [%]) events)
                 (= (count events) (count (set (map :created-at events))))
                 (= "ref" (:expression-kind row)) (uuid? (:ref-fn-id row))
                 (= (:ref-fn-id event) (:ref-fn-id row))
                 (= id (:input-binding-id event))))
    event))


(defn- item-paths
  [{:keys [histories target list-paths]} sites]
  (let [extra (for [id (set (mapcat :uses sites))
                    :let [versions (get-in histories [:item id])]
                    :when (and (seq versions) (not (get @list-paths id)))
                    :let [item (last (sort-by :created-at versions))
                          edge (:binding-id item)
                          builder (get-in target [:by-id edge])
                          row (get-in target [:by-id id])]]
                (do
                  (prove! (and (uuid? edge) (empty? (:scope-path row))
                               (or (empty? (:scope-path builder))
                                   (and (= 1 (count (:scope-path builder)))
                                        (every? #(= [edge (:position item)] ((juxt :binding-id :position) %)) versions)
                                        (= (get-in target [:fns (:fn-id builder) :parent-ids])
                                           [(get-in target [:by-id (first (:scope-path builder)) :fn-id])])))
                               (nil? (:deleted-at item)) (uuid? (:ref-fn-id item))
                               (= (:ref-fn-id item) (:ref-fn-id row))
                               (= (:ref-fn-id builder) (:fn-id row))))
                  [id {:path (conj (:scope-path builder) edge id)}]))]
    (into @list-paths extra)))


(defn- writer
  [{:keys [target graph origins root histories projected]} owner field]
  (let [binding (get-in graph [:binding-by-fn-slot [owner field]])
        id (:id binding)
        row (get-in target [:by-id id])
        versions (sort-by :created-at (get-in histories [:binding id]))
        events (sort-by :created-at (projected id))
        trace (routes/reference-reader-index graph owner binding {})]
    (prove! (and (uuid? id) (= id (origins [[owner []] [field]]))
                 (= [owner [] [field] (:ref-fn-id binding)]
                    ((juxt :fn-id :scope-path :target-path :ref-fn-id) row))
                 (seq versions) (every? #(revisions/single-root-event root [%]) versions)
                 (= (mapv (juxt timestamp :ref-fn-id) versions) (mapv (juxt timestamp :ref-fn-id) events))
                 (:complete? trace)))
    [field {:birth (first versions) :sites (mapcat val (:readers-by-origin trace))}]))


(defn- reader-destinations
  [ctx owner analysis readers overrides]
  (let [uses (item-paths ctx (mapcat :sites (vals readers)))
        links (into {} (map (juxt :from :source)) (:projections analysis))
        resolve-site (partial paths/terminal links uses owner)
        terminal (fn [site]
                   (let [[[_ via] path :as at] (resolve-site site)]
                     (if (or (empty? overrides) (get-in analysis [:scopes via]))
                       at
                       (let [[scope field :as port] (query-parser/rebased-request ctx [via path])]
                         (prove! port)
                         (or (links [[owner scope] field]) [[owner scope] field])))))
        rows (for [[source {:keys [sites]}] (sort-by key readers)
                   [[[_ via] path] group] (sort-by key (group-by terminal sites))
                   :let [shadowed (filter overrides group)]]
               (do
                 (prove! (and (seq via) (get-in analysis [:scopes via]) (= 1 (count path))
                              (or (empty? shadowed) (and (get-in readers [source :birth])
                                                         (= (count shadowed) (count group))))))
                 (cond-> (paths/project owner source [via path])
                   (get-in readers [source :birth])
                   (assoc :id (migration/derived-id :forwarded-field owner via (first path)))
                   (seq shadowed) (assoc ::override true))))
        exposed (for [route (vals (get-in analysis [:public-input :routes]))
                      :when (and (= :input-field (:kind route)) (= 1 (count (second (:address route)))))]
                  (:address route))
        destinations (set (map (juxt (juxt :fn-id :scope-path) :target-path) rows))]
    ;; An optional read inside a list can be absent from the exposed fields.
    ;; Keep all the traced reads, including those hidden by the constructor.
    (prove! (and (every? destinations exposed) (= (count rows) (count destinations))
                 (every? #(nil? (get-in ctx [:projected (:id %)])) rows)))
    (vec rows)))


(defn- arguments
  [ctx owner input start names readers]
  (prove! (= (set names) (set (keys readers))))
  (mapv (fn [k position]
          (let [sites (readers k)
                field (ids/slot-id owner k)
                sources (map #(get-in ctx [:target :fields (:slot-id %)]) sites)
                ring (ids/fn-id "web.ring-adapter" :ring-request-shape)
                slot (first (sort-by :id (if (= k :request) (filter #(= ring (:type-fn-id %)) sources) sources)))]
            (prove! (and (seq sites) (nil? (get-in ctx [:target :fields field]))
                         (every? #(= (name k) (:name %)) sources)
                         (every? #(false? (:required %)) sources)
                         slot (every? #(or (= (:type-fn-id slot) (:type-fn-id %))
                                           (and (= k :request) (= (ids/primitive-fn-id :any) (:type-fn-id %)))) sources)))
            {:member {:fn-id input :slot-id field :position position :id (ids/fn-slot-id input field)}
             :slot (assoc slot :id field :source-slot-id nil)
             :sites sites}))
        names (iterate inc start)))


(defn- destination-event
  "An inner declaration can be newer than the stored call leading to it."
  [{:keys [root target member-events]} {:keys [scope-path target-path]}]
  (let [callee (get-in target [:by-id (peek scope-path) :ref-fn-id])
        input (get-in target [:fns callee :input-type-fn-id])
        field (one target-path)
        member (one (filter #(= field (:slot-id %)) (get-in target [:members input])))
        event (revisions/single-root-event root (member-events (:id member)))]
    (prove! (and event (= [input field (:id member)] ((juxt :fn-id :slot-id :fn-slot-id) event))))
    event))


(defn- assemble
  [ctx analyze {:keys [owner members] :as frame} local writers args overrides]
  (let [analysis (analyze local owner)
        readers (into writers (map (fn [arg] [(get-in arg [:slot :id]) arg])) args)
        rows (reader-destinations ctx owner analysis readers overrides)
        steps (into {} (for [id (set (mapcat :scope-path rows))] [id (step ctx id)]))
        latest (fn [r]
                 (last (sort-by (juxt :created-at :id)
                                (cond-> (cons (destination-event ctx r) (map steps (:scope-path r)))
                                  (get-in writers [(first (:projection-path r)) :birth])
                                  (conj (get-in writers [(first (:projection-path r)) :birth]))))))
        stamps (into {} (map (juxt :id latest)) rows)
        births (into {} (for [[source {:keys [birth]}] readers]
                          [source (or birth (first (sort-by (juxt :created-at :id)
                                                            (keep #(when (= [source] (:projection-path %))
                                                                     (stamps (:id %))) rows))))]))]
    (prove! (and (= :checked (:status analysis)) (every? some? (vals births))))
    (assoc frame :members (into members (map :member args))
           :slots (into {} (map (juxt :id identity)) (map :slot args))
           :routes rows :births births :adapter-stamps stamps)))


(defn- complete-frame
  [ctx analyze {:keys [owner input] :as frame} local writers names]
  (let [start (inc (apply max (map :position (get-in local [:members input]))))
        args (arguments ctx owner input start names (public/ownership (:graph ctx) owner))]
    (assemble ctx analyze frame local writers args #{})))


(defn- verified-writers
  [{:keys [stock target graph] :as ctx} {:keys [contract add-frame]} owner issues names]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        prior (one (get-in target [:members input]))
        members (filterv #(not= (:id prior) (:id %)) (get-in stock [:members input]))
        frame {:owner owner :input input :members members}
        local (add-frame target frame)
        writers (into {} (map #(writer ctx owner (:slot-id %))) members)
        actual (set (map #(get-in ctx [:origins [[owner []] [%]]]) (keys writers)))]
    (prove! (and (= (:slot-id prior) (ids/slot-id conditional :clauses))
                 (migration/same-edn? (contract stock owner) (contract local owner))
                 (= actual (set (map :id issues))) (= (count actual) (count issues))
                 (= {:names names :accepted (set names)} (surface/surface-names owner graph))))
    [frame local writers prior]))


(defn overridden-frame
  "A supplied branch row shadows two independent local writers. A shared
   destination must be wholly shadowed or wholly independent of that name."
  [{:keys [graph] :as ctx} {:keys [analyze] :as ops} owner issues]
  (let [names (into [:branch-row] params)
        [{:keys [input members] :as frame} local writers prior] (verified-writers ctx ops owner issues names)
        sites (into {} (for [k names] [k (:readers (routes/supplied-reader-ownership graph owner k))]))
        overrides (set (:branch-row sites))
        covered (filter overrides (mapcat :sites (vals writers)))
        [override & args] (arguments ctx owner input 1 names sites)]
    (prove! (and (zero? (:position prior)) (= 3 (count members)) (= #{1 2 3} (set (map :position members)))
                 (= overrides (set covered)) (= (count covered) (count overrides))))
    ;; These writer members are new. Reserve the original argument positions
    ;; before adding them so a local computation cannot reorder the inputs.
    [(assemble ctx analyze (update frame :members #(mapv (fn [m] (update m :position + (count names))) %))
               local writers args overrides)
     override]))


(defn- proposal
  [ctx {:keys [analyze] :as ops} owner issues]
  (let [[frame local writers] (verified-writers ctx ops owner issues params)]
    (complete-frame ctx analyze frame local writers params)))


(defn- public-arguments
  [owner id child names]
  (mapv (fn [k]
          (let [path [(ids/slot-id child k)]]
            {:fn-id owner :scope-path [id] :target-path path :value-present false
             :id (migration/derived-id :public-root owner [id] path)
             :public-root true :public-name (name k)}))
        names))


(defn installed-arguments
  "Reuse the labels already published by the direct wrapper. Each must
   predate the mounted selector and address the same single call."
  [{:keys [target projected root]} owner activation]
  (let [{[call & more] false labels true} (group-by (comp boolean :public-root) (get-in target [:bindings owner]))
        child (:ref-fn-id call)]
    (when (and child (empty? more) (empty? (:scope-path call))
               (= [conditional] (get-in target [:fns child :parent-ids]))
               (= (count labels) (count params)))
      (let [expected (public-arguments owner (:id call) child params)]
        (when (every? (fn [r]
                        (let [event (revisions/single-root-event root (projected (:id r)))]
                          (and event (= r (select-keys (get-in target [:by-id (:id r)]) (keys r)))
                               (or (nil? activation) (not (pos? (compare (:created-at event) (:created-at activation))))))))
                      expected)
          expected)))))


(defn- handler
  "A single call in a response wrapper must expose the same arguments,
   including the optional limit accepted outside the lambda parameters."
  [{:keys [graph target installed original origins] :as ctx} closure children names ownership row]
  (let [{owner :fn-id child :ref-fn-id id :id} row
        input (get-in target [:fns owner :input-type-fn-id])
        prior (get-in target [:members input])]
    (when (and (children child) (= [row] (get-in target [:bindings owner]))
               (= [] (:scope-path row)) (= id (origins [[owner []] (:target-path row)]))
               (installed owner) (migration/same-edn? (installed owner) (original owner))
               (= (mapv name (pop names)) (get-in graph [:fn-map owner :lambda-params]))
               (= {:names names :accepted (set names)} (surface/surface-names owner graph))
               (closure owner))
      (let [readers (ownership graph owner)
            prefix #(update % :uses (partial into [id]))
            expected (update-vals (ownership graph child) #(into #{} (map prefix) %))
            fields (mapv #(ids/slot-id child %) names)
            call (step ctx id)
            births (into {} (for [field fields]
                              [field (last (sort-by (juxt :created-at :id)
                                                    [call (get-in children [child :births field])]))]))
            routes (public-arguments owner id child names)]
        (prove! (and (every? seq (vals readers)) (= readers expected) (= (set names) (set (keys readers)))
                     (not-any? (set fields) (map :slot-id prior))
                     (not-any? (comp (:projected ctx) :id) routes)))
        {:owner owner :input input :births births
         :members [] :routes routes
         :adapter-stamps (into {} (map (fn [r] [(:id r) (births (first (:target-path r)))]) routes))}))))


(defn with-wrappers
  "Publish each restored input on its one-call HTTP wrapper. Stamp the
   label only once both the call and the argument are available."
  [{:keys [target] :as ctx} closure frames names ownership]
  (let [children (into {} (map (juxt :owner identity)) frames)
        calls (filter #(children (:ref-fn-id %)) (vals (:by-id target)))]
    (into frames (keep (partial handler ctx closure children names ownership)) (sort-by :id calls))))


(defn verified?
  [after analyze names frames]
  (and after
       (every? (fn [{:keys [owner routes]}]
                 (let [a (analyze after owner)]
                   (and (= :checked (:status a))
                        (= names (mapv :name (get-in a [:public-input :root :fields])))
                        (every? #(= % (select-keys (get-in after [:by-id (:id %)]) (keys %))) routes))))
               frames)))


(defn- restore
  [{:keys [target graph original installed] :as ctx} plan {:keys [closure analyze install resolve-plan] :as ops}]
  (let [pending (group-by #(get-in target [:by-id (:id %) :fn-id])
                          (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        pairs (for [[owner issues] (sort-by (comp str key) pending)
                    :when (and (= [conditional] (get-in target [:fns owner :parent-ids]))
                               (installed owner) (migration/same-edn? (installed owner) (original owner))
                               (empty? (get-in graph [:children-by-fn owner]))
                               (= params (:names (surface/surface-names owner graph))) (closure owner))
                    :let [frame (try (proposal ctx ops owner issues)
                                     (catch clojure.lang.ExceptionInfo e
                                       (when-not (= ::paths/unsupported (:type (ex-data e))) (throw e))))]
                    :when (and frame (= :checked (:status (analyze ((:add-frame ops) target frame) owner))))]
                [frame issues])]
    (if (seq pairs)
      (let [frames (with-wrappers ctx closure (mapv first pairs) params public/ownership)
            trial (install target plan frames (mapcat second pairs))
            after (:target (resolve-plan trial))]
        (if (verified? after analyze params frames) trial plan))
      plan)))


(defn replay
  "Keep each conditional handler together with its one-call HTTP wrapper."
  [ctx plan ops]
  (try
    (restore ctx plan ops)
    (catch clojure.lang.ExceptionInfo e
      (if (= ::paths/unsupported (:type (ex-data e))) plan (throw e)))))


(defn- request-frame
  [{:keys [graph target] :as ctx} {:keys [analyze add-frame]} owner issues approved]
  (let [names (:names (surface/surface-names owner graph))
        {:keys [members routes]} approved
        frame (select-keys approved [:owner :input :members])
        local (add-frame target frame)
        writers (reduce-kv (fn [m field birth]
                             (prove! (and (m field) (not (neg? (compare (:created-at birth) (get-in m [field :birth :created-at]))))))
                             (assoc-in m [field :birth] birth))
                           (into {} (map #(writer ctx owner (:slot-id %))) members) (:births approved))
        actual (set (map #(get-in ctx [:origins [[owner []] [%]]]) (keys writers)))]
    (prove! (and (seq members) (seq routes) (= (count issues) (count actual)) (= actual (set (map :id issues)))
                 (every? empty? ((juxt :slots :edits :defaults) approved))
                 (not-any? approved [:constraint :retirement :request])
                 (every? #(and (= "projection" (:expression-kind %)) (= [] (:projection-scope-path %))) routes)))
    (let [result (complete-frame ctx analyze frame local writers names)
          generated (group-by :projection-path (:routes result))
          prior (group-by :projection-path routes)]
      ;; A nested reader already served by a restored inner argument
      ;; moves to that boundary, once per original route.
      (doseq [[source original] prior]
        (let [delivered (set (map #(dissoc % :id) (generated source)))
              normalize (fn [{:keys [scope-path target-path] :as r}]
                          (let [row (dissoc r :id)]
                            (if (delivered row)
                              row
                              (let [[via path] (paths/alias-source target [scope-path target-path])]
                                (assoc row :scope-path via :target-path path)))))]
          (prove! (and (writers (one source)) (= (count original) (count delivered))
                       (= delivered (set (map normalize original)))))))
      (prove! (= (set (keys writers)) (set (map one (keys prior)))))
      (assoc result :names names))))


(defn- request-pass
  [{:keys [graph target installed original] :as ctx} plan {:keys [closure install resolve-plan analyze candidate] :as ops} changed]
  (let [pending (group-by #(get-in target [:by-id (:id %) :fn-id])
                          (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
        pairs (for [[owner issues] (sort-by (comp str key) pending)
                    :when (and owner (installed owner) (migration/same-edn? (installed owner) (original owner))
                               (empty? (get-in graph [:children-by-fn owner]))
                               (#{[:request] [:request :pin-row]} (:names (surface/surface-names owner graph))))
                    :let [approved (candidate owner)
                          family (when approved (closure owner))]
                    :when (and family (or (nil? changed) (some changed family)))
                    :let [frame (try (request-frame ctx ops owner issues approved)
                                     (catch clojure.lang.ExceptionInfo e
                                       (when-not (= ::paths/unsupported (:type (ex-data e))) (throw e))))]
                    :when frame]
                [frame issues])]
    (if (seq pairs)
      (let [trial (install target plan (map first pairs) (mapcat second pairs))
            updated (resolve-plan trial)
            after (:target updated)]
        (when (and after (every? (fn [[{:keys [owner names]}]]
                                   (let [a (analyze after owner)]
                                     (and (= :checked (:status a))
                                          (= names (mapv :name (get-in a [:public-input :root :fields])))))) pairs))
          [updated trial (into #{} (map (comp :owner first)) pairs)]))
      nil)))


(defn replay-requests
  "A caller may depend on the input restored in the preceding pass.
   A successful pass consumes at least one pending writer."
  [ctx plan ops]
  (loop [current ctx previous plan changed nil]
    (if-let [[updated next-plan owners] (request-pass current previous (ops current) changed)]
      (if (< (count (:exceptions next-plan)) (count (:exceptions previous)))
        (recur updated next-plan owners)
        previous)
      previous)))
