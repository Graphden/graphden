(ns graphden.input.offline-mcp-diff
  "Recover both sides of the branch comparison and their shared optional override."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private tool (ids/fn-id "app.mcp" :_mcp-tool-diff-branch))
(def ^:private parsed (ids/fn-id "app.mcp" :_mcp-diff-parsed))
(def ^:private branch (partial ids/fn-id "app.branches"))


(defn- snapshot
  [owner writers graph]
  (let [arguments (surface/public-free-entries owner graph)
        sites (fn [k] (set (:readers (routes/supplied-reader-ownership graph owner k))))]
    {:entries (mapv #(select-keys % [:slot-id :ext-name :captured? :optional?])
                    (filter #(#{:branch-row :request} (:ext-name %)) arguments))
     :branch-row (sites :branch-row) :request (sites :request)
     :reads (mapv #(set (paths/original-reads graph %)) writers)}))


(defn- stable-reads
  [{:keys [graph timeline installed original] :as ctx} closure owner active writers]
  (let [family (closure owner)
        model (partial snapshot owner writers)
        current (model graph)
        cuts (when family (subseq (revisions/closure-cuts ctx family) >= (:created-at active)))]
    (paths/prove!
      (and (installed owner) (migration/same-edn? (installed owner) (original owner))
           (= [:branch-row :request] (mapv :ext-name (surface/public-free-entries owner graph)))
           (= 32 (count (:branch-row current))) (seq (:request current))
           (= (:created-at active) (first cuts))
           (every? #(= current (model ((:graph @timeline) %))) cuts)))
    current))


(defn- input-frame
  [{:keys [target root projected member-events origins]} owner writers fields]
  (let [input (get-in target [:fns owner :input-type-fn-id])
        existing (get-in target [:members input])
        events (sort-by :created-at (mapcat #(projected (:id %)) writers))
        members (mapv (fn [id position]
                        {:id (ids/fn-slot-id input id) :fn-id input :slot-id id :position position})
                      fields (iterate inc (count existing)))]
    (paths/prove!
      (and input (every? uuid? fields) (not-any? (set fields) (map :slot-id existing))
           (not-any? #(member-events (:id %)) members)
           (every? #(and (= [] (:scope-path %)) (= "ref" (:expression-kind %))
                         (= (:id %) (origins [[owner []] (:target-path %)]))) writers)
           (every? #(revisions/single-root-event root [%]) events)
           (if (= owner tool)
             (and (= 2 (count events)) (apply = (map :target-path events))
                  (= (:ref-fn-id (first writers)) (:ref-fn-id (last events))))
             (and (= 3 (count events)) (apply = (map :created-at events))
                  (every? #(revisions/single-root-event root (projected (:id %))) writers)))))
    {:owner owner :input input :members members :events events}))


(defn- attach
  [{:keys [origins projected]} {:keys [owner events] :as frame} rows]
  (let [addresses (map #(vector [owner (:scope-path %)] (:target-path %)) rows)]
    (paths/prove! (and (seq rows) (= (count rows) (count (set addresses)))
                       (not-any? origins addresses) (not-any? #(projected (:id %)) rows)))
    (assoc frame :routes (vec rows) :adapter-stamps (zipmap (map :id rows) (repeat (last events))))))


(defn- reader-lists
  [{:keys [histories list-paths root target]} reads stamp]
  (reduce (fn [lists id]
            (let [events (get-in histories [:item id])]
              (if (or (lists id) (empty? events))
                lists
                (let [{:keys [binding-id ref-fn-id created-at]} (last (sort-by :created-at events))
                      operand (get-in target [:by-id id])]
                  (paths/prove!
                    (and (= ref-fn-id (branch :_diff-apply) (:ref-fn-id operand))
                         (= (:fn-id operand) (get-in target [:by-id binding-id :ref-fn-id]))
                         (not (pos? (compare created-at (:created-at stamp))))
                         (every? #(and (revisions/historical-event root [%])
                                       (= binding-id (:binding-id %))) events)))
                  (assoc lists id {:path [binding-id id]})))))
          @list-paths (set (mapcat :uses (mapcat seq reads)))))


(defn- writer-routes
  [target owner lists analysis writers reads]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        ;; Each list operand can itself be stored under a scoped writer.
        expand #(vec (mapcat (fn [id] (conj (get-in target [:by-id id :scope-path] []) id)) %))]
    (distinct
      (for [[writer sites] (map vector writers reads) site sites
            :let [[[_ path] [slot]] (paths/terminal links lists owner site)
                  [[_ via] fields] (paths/terminal links {} owner {:slot-id slot :uses (expand path)})]]
        (do (paths/prove! (contains? (:scopes analysis) via))
            (paths/project owner (first (:target-path writer)) [via fields]))))))


(defn- comparison
  [{:keys [target] :as ctx} {:keys [analyze add-frame closure]} owner]
  (let [writers (get-in target [:bindings owner])
        base (input-frame ctx owner writers (mapv (comp first :target-path) writers))
        stamp (last (:events base))
        {:keys [entries reads]} (stable-reads ctx closure owner stamp writers)
        lists (reader-lists ctx reads stamp)
        analysis (analyze (add-frame target base) owner)
        routes (vec (writer-routes target owner lists analysis writers reads))
        linked (analyze (add-frame target (assoc base :routes routes)) owner)
        [request] (filter #(= :input-field (:kind %)) (vals (get-in linked [:public-input :routes])))
        labels (public/labels owner {(first (second (:address request))) :request} linked)
        field (:slot-id (first entries))
        complete (input-frame ctx owner writers (conj (mapv :slot-id (:members base)) field))
        renderers #{(branch :_diff-apply-source-shaped) (branch :_diff-apply-target-shaped)}
        aliases (for [{:keys [scope-path target-path]} routes
                      :let [renderer (get-in target [:by-id (peek scope-path) :ref-fn-id])]
                      :when (renderers renderer)
                      :let [declared (paths/one (get-in target [:bindings renderer]))]]
                  (do (paths/prove! (and (= target-path (:projection-path declared)) (nil? (:expression-kind declared))
                                         (= [(ids/slot-id (branch :as-json-branch) :branch-row)] (:target-path declared))))
                      (paths/project owner field [scope-path (:target-path declared)])))]
    (paths/prove! (and (= #{parsed (branch :_target-branch) (branch :_diff-source-branch)}
                          (set (map :ref-fn-id writers)))
                       (= 13 (count routes)) (= 2 (count aliases)) (= 1 (count labels))
                       (= "branch-row" (get-in target [:fields field :name]))))
    (attach ctx complete (concat routes labels aliases))))


(defn- tool-rows
  [analysis]
  (let [ports (get-in analysis [:public-input :routes])
        routes (filter #(= :input-field (:kind (val %))) ports)
        by-name (group-by (comp peek key) routes)
        [primary relay & others] (sort-by (comp count key) (by-name :request))
        row (paths/one (by-name :branch-row))
        [[_ source] path] (:address (second primary))
        [[_ via] target] (:address (second relay))]
    (paths/prove! (and (= 3 (count routes)) primary relay (empty? others) (seq source) (seq via)
                       (= path target) (< (count source) (count via))
                       (= (dissoc (val primary) :address) (dissoc (val relay) :address))))
    (let [leaders (into {} [row primary])
          names (into {} (map (fn [[path route]] [(first (second (:address route))) (peek path)])) leaders)
          labels (public/labels tool names (assoc-in analysis [:public-input :routes] leaders))]
      (paths/prove! (= 2 (count labels)))
      (conj labels {:fn-id tool :id (migration/derived-id :public-reader tool via target)
                    :scope-path via :target-path target :public-root true :value-present false
                    :expression-kind "projection" :projection-scope-path source :projection-path path}))))


(defn- tool-frame
  [{:keys [target list-paths] :as ctx} {:keys [analyze add-frame closure]} child]
  (let [writer (paths/one (get-in target [:bindings tool]))
        base (input-frame ctx tool [writer] (:target-path writer))
        model (stable-reads ctx closure tool (last (:events base)) [])
        analysis (analyze (reduce add-frame target [child base]) tool)
        rows (tool-rows analysis)
        ports (map (juxt :scope-path :target-path) rows)
        layout (zipmap ports (map #(if (= "branch-row" (:public-name %)) :branch-row :request) rows))
        [via] (paths/one (keep #(when (= :branch-row (val %)) (key %)) layout))
        reads (for [k [:request :branch-row] site (model k)]
                (paths/reader-port @list-paths layout k site))]
    (paths/prove! (and (= (set ports) (set reads))
                       (= (:owner child) (get-in target [:by-id (peek via) :ref-fn-id]))))
    (attach ctx base rows)))


(defn installed
  "Install the response and tool together only when their original reads
   agree at every cut where the corresponding writer is active."
  [{:keys [target] :as ctx} plan {:keys [install analyze resolve-plan] :as ops}]
  (or
    (try
      (let [pending (group-by #(get-in target [:by-id (:id %) :fn-id])
                              (filter #(= :cross-reference-input (:code %)) (:exceptions plan)))
            _ (paths/prove! (= 1 (count (pending tool))))
            owner (paths/one (for [[id issues] pending
                                   :when (and (= 3 (count issues))
                                              (some #(= parsed (:ref-fn-id %)) (get-in target [:bindings id])))] id))
            child (comparison ctx ops owner)
            parent (tool-frame ctx ops child)
            result (install target plan [child parent] (concat (pending tool) (pending owner)))
            after (:target (resolve-plan result))]
        (when (and after (every? (fn [id]
                                   (let [a (analyze after id)]
                                     (and (= :checked (:status a))
                                          (= [[:branch-row false] [:request false]]
                                             (mapv (juxt :name :required) (get-in a [:public-input :root :fields]))))))
                                 [owner tool]))
          result))
      (catch clojure.lang.ExceptionInfo error
        (when-not (= ::paths/unsupported (:type (ex-data error))) (throw error))))
    plan))
