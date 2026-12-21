(ns graphden.input.offline-query
  "Recover the named request and local parameter name of stored query lookups."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forward-paths :as paths]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.field-history :as field-history]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]
    [graphden.types.nominal :as nominal]))


(def ^:private query (ids/fn-id "web.crud" :query-param))
(def ^:private request-slot (ids/slot-id query :request))
(def ^:private name-slot (ids/slot-id query :param-name))
(def ^:private request-type (ids/fn-id "web.ring-adapter" :ring-request-shape))


(defn initializer-request-reads
  "Prove the three published query readers across missing, supplied, and nil requests."
  [graph owner binding]
  (when (= #{:request} (:accepted (surface/surface-names owner graph)))
    (let [entries (surface/surface-entries owner graph)
          marker (Object.)
          trace #(routes/reference-initializer-index graph owner binding (surface/translate-arguments entries %))
          [absent supplied explicit-nil :as traces] (mapv trace [{} {:request marker} {:request nil}])
          request (fn [index]
                    (into {} (keep (fn [{:keys [reader origin]}]
                                     (when (= :request (:name reader)) [reader origin])))
                          (:reads index)))
          [prior present nils] (mapv request traces)
          readers (set (keys present))]
      (when (and (every? :complete? traces)
                 (= 3 (count readers)) (= readers (set (keys prior)) (set (keys nils)))
                 (every? #(= :absent (:kind %)) (vals prior))
                 (every? (fn [reader]
                           (let [port (present reader)]
                             (and (= :supplied (:kind port)) (identical? marker (:value port))
                                  (= (:slot-id reader) (:input-key port))
                                  (= (assoc port :value nil) (nils reader))
                                  (empty? (:callbacks reader)) (nil? (:item-id reader)))))
                         readers))
        {:readers readers :frames (into #{} (mapcat :frame-fn-ids) [absent supplied explicit-nil])}))))


(defn- name-reads
  ([graph owner writer] (name-reads graph owner writer 3))
  ([graph owner writer reader-count]
   (let [trace (routes/literal-reader-index graph owner writer)
         readers (into #{} (mapcat (fn [[origin readers]]
                                     (when (= (:id writer) (:binding-id origin)) readers)))
                       (:readers-by-origin trace))]
     (when (and (:complete? trace) (= reader-count (count readers))
                (every? #(and (= :param-name (:name %)) (empty? (:callbacks %))) readers))
       readers))))


(defn- receiver
  [graph owner writer]
  (let [trace (routes/reference-reader-index graph owner writer {})
        readers (into #{} (mapcat (fn [[origin readers]]
                                    (when (= (:id writer) (:binding-id origin)) readers)))
                      (:readers-by-origin trace))
        [reader & others] readers
        native (when reader (routes/native-reader-slots graph reader))]
    (when (and (:complete? trace) (empty? others) (= owner (:fn-id reader))
               (empty? (:uses reader)) (empty? (:callbacks reader)) (nil? (:item-id reader))
               (= #{(:slot-id reader)} native)
               (= (get-in graph [:slot-map (:slot-id writer) :name])
                  (get-in graph [:slot-map (:slot-id reader) :name])))
      (:slot-id reader))))


(defn- stable-version
  [{:keys [root versions]} row]
  (let [[version & others] (versions (:id row))
        shape [:fn-id :slot-id :value-present :value :ref-fn-id :type-override-fn-id
               :required :resolver-fn-id :terminal :list-append :list-closed]]
    (when (and version (empty? others) (= root (:branch-id version))
               (nil? (:deleted-at version)) (pos-int? (:change-revision version))
               (migration/same-edn? (mapv row shape) (mapv version shape)))
      version)))


(defn- stable-frames?
  [{:keys [graph history]} frames cutoff]
  (every? #(<= (history % Long/MAX_VALUE) cutoff)
          (into #{} (mapcat #(lookups/inheritance-chain* % graph)) frames)))


(defn- trail-addresses
  [{:keys [graph addresses] :as context} root prefix readers cutoff native-ports?]
  (let [read-addresses (mapv (fn [{:keys [fn-id slot-id item-id] :as reader}]
                               (when-let [trail (seq (paths/trail context root reader cutoff))]
                                 (let [native (when (and native-ports? (not item-id)) (routes/native-reader-slots graph reader))
                                       projected? (fn [port]
                                                    (some #(= ["projection" [] [slot-id]]
                                                              ((juxt :expression-kind :projection-scope-path :projection-path) %))
                                                          (addresses [fn-id [] [port]])))]
                                   [(into prefix (map :id) trail) (conj (into #{} (remove projected?) native) slot-id)])))
                             readers)]
    (when (every? some? read-addresses)
      (into #{} (mapcat (fn [[scope ports]] (for [item ports] [scope [item]]))) read-addresses))))


(defn- inherited-request
  [{:keys [graph emitted] :as context} child binding readers cutoff]
  (if-let [{:keys [id ref-fn-id] :as writer} (get-in graph [:binding-by-fn-slot [child request-slot]])]
    (let [version (stable-version context writer)
          source (routes/reference-initializer-index graph child binding {})
          initializer (routes/reference-initializer-index graph child writer {})
          observed (filter #(= :request (get-in % [:reader :name])) (:reads source))]
      (when (and version (<= (:change-revision version) cutoff) (nil? (:org-id writer))
                 (uuid? ref-fn-id) (false? (:value-present writer))
                 (= [child [] [request-slot] "ref" ref-fn-id]
                    ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id) (emitted id)))
                 (:complete? source) (:complete? initializer)
                 (= readers (into #{} (map :reader) observed))
                 (every? #(= [:writer id [] []]
                             ((juxt :kind :binding-id :uses :callbacks) (:origin %)))
                         observed)
                 (not-any? #(#{:absent :supplied} (get-in % [:origin :kind])) (:reads initializer))
                 (stable-frames? context (into (:frame-fn-ids source) (:frame-fn-ids initializer)) cutoff))
        {:binding-id id}))
    (when (= readers (:readers (initializer-request-reads graph child binding))) {})))


(defn- owner-proof
  [{:keys [graph] descendant-ids :descendants :as context} {:keys [fn-id ref-fn-id id] :as writer}]
  (let [label (get-in graph [:binding-by-fn-slot [ref-fn-id name-slot]])
        writer-version (stable-version context writer)
        name-version (when label (stable-version context label))]
    (when (and writer-version name-version (false? (:value-present writer))
               (:value-present label) (string? (:value label))
               (nil? (:org-id writer)) (nil? (:org-id label))
               (= [query] (get-in graph [:fn-map ref-fn-id :parent-ids]))
               (not-any? some? (map writer [:resolver-fn-id :list-append :list-closed :terminal :type-override-fn-id])))
      (let [port (receiver graph fn-id writer)
            input (initializer-request-reads graph fn-id writer)
            cutoff (:change-revision writer-version)
            named (name-reads graph ref-fn-id label)
            heirs (disj (descendant-ids fn-id #{}) fn-id)
            inherited (when input (mapv #(inherited-request context % writer (:readers input) cutoff) heirs))]
        (when (and port input named (<= (:change-revision name-version) cutoff)
                   (stable-frames? context (into (conj (:frames input) fn-id ref-fn-id) heirs) cutoff)
                   (every? some? inherited)
                   (every? #(and (nil? (get-in graph [:fn-map % :org-id])) (= port (receiver graph % writer))) heirs))
          (let [requests (trail-addresses context fn-id [] (:readers input) cutoff false)
                labels (trail-addresses context ref-fn-id [id] named cutoff true)]
            (when (and requests labels)
              {:port port :requests (conj requests [[id] [request-slot]]) :labels labels
               :owners (conj heirs fn-id) :bound-requests (into #{} (keep :binding-id) inherited)
               :writer-version writer-version})))))))


(defn- stamped
  [row entity-id version]
  (assoc (merge row (select-keys version [:branch-id :change-id :change-revision :created-at :author-id :author-label]))
         entity-id (:id row) :id (migration/derived-id :query-input-version (:id row) (:id version))))


(defn- projection
  [owner [source-scope source] [scope path]]
  {:id (migration/derived-id :query-projection owner scope path)
   :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
   :projection-scope-path source-scope :projection-path [source] :value-present false})


(defn- template-trace
  [graph owner arguments]
  (routes/origin-cell-index graph owner
                            (surface/translate-arguments (surface/surface-entries owner graph) arguments)))


(defn- marker-readers
  [trace marker]
  (into #{} (keep (fn [{:keys [reader origin]}]
                    (when (and (= :supplied (:kind origin)) (identical? marker (:value origin))) reader)))
        (:reads trace)))


(defn- template-child?
  [{:keys [graph] :as context} child request-readers name-readers cutoff]
  (let [label (some #(get-in graph [:binding-by-fn-slot [% name-slot]]) (lookups/inheritance-chain* child graph))
        version (when label (stable-version context label))
        accepted (:accepted (surface/surface-names child graph))
        forwarded? (and (= #{:request :param-name} accepted)
                        (false? (:value-present label))
                        (not-any? some? (map label [:value :ref-fn-id :type-override-fn-id :resolver-fn-id
                                                    :required :terminal :list-append :list-closed])))
        request-marker (Object.)
        name-marker (Object.)
        args (cond-> {:request request-marker} forwarded? (assoc :param-name name-marker))
        trace (template-trace graph child args)]
    (and version (<= (:change-revision version) cutoff)
         (:complete? trace) (= request-readers (marker-readers trace request-marker))
         (if forwarded?
           (= name-readers (marker-readers trace name-marker))
           (and (= #{:request} accepted) (:value-present label) (string? (:value label))
                (= name-readers (name-reads graph child label (count name-readers)))))
         (stable-frames? context (map first (:original-frames trace)) cutoff))))


(defn- template-rows
  [{:keys [graph function-versions addresses] :as context} children]
  (let [[version & later] (function-versions query)
        cutoff (:change-revision version)
        request (Object.)
        label (Object.)
        trace (template-trace graph query {:request request :param-name label})
        requests (marker-readers trace request)
        labels (marker-readers trace label)]
    (when (and version (empty? later) (= (:root context) (:branch-id version))
               (nil? (:deleted-at version)) (pos-int? cutoff) (:complete? trace)
               (= #{:request :param-name} (:accepted (surface/surface-names query graph)))
               (= 3 (count requests) (count labels))
               (every? #(empty? (:callbacks %)) (concat requests labels))
               (stable-frames? context (map first (:original-frames trace)) cutoff)
               (every? #(template-child? context % requests labels cutoff) children))
      (let [paths (trail-addresses context query [] requests cutoff false)
            names (trail-addresses context query [] labels cutoff true)]
        (when (and paths names)
          (let [rows (into (mapv (partial projection query [[] request-slot]) (sort paths))
                           (map (partial projection query [[] name-slot])) (sort names))]
            (when (every? #(not-any? :expression-kind
                                     (addresses ((juxt :fn-id :scope-path :target-path) %))) rows)
              {:input-binding rows
               :input-binding-version (mapv #(stamped % :input-binding-id version) rows)})))))))


(defn- template-renames
  [graph owners]
  (into #{}
        (filter (fn [id]
                  (every? #{request-slot name-slot}
                          (keep (fn [membership]
                                  (let [field (get-in graph [:slot-map (:slot-id membership)])]
                                    (when (:source-slot-id field) (:id field))))
                                (mapcat #(get-in graph [:fn-slots-by-fn %])
                                        (lookups/inheritance-chain* id graph))))))
        owners))


(defn request-field-id
  [owner]
  (migration/derived-id :query-request-field owner))


(defn- open-query-path
  [{:keys [graph] :as context} owner readers revision]
  (let [paths (mapv (fn [reader]
                      (when-let [trail (paths/trail context owner reader revision)]
                        (let [[prefix [query-step]] (split-with #(not= [query] (get-in graph [:fn-map (:ref-fn-id %) :parent-ids])) trail)]
                          (when query-step (mapv :id (conj (vec prefix) query-step))))))
                    readers)
        [path & others] (distinct paths)]
    (when (and (seq path) (empty? others)) path)))


(defn- same-template-readers?
  [path matching template]
  (let [length (count path)]
    (and (every? #(= path (vec (take length (:uses %)))) matching)
         (= template (into #{} (map #(update % :uses (fn [uses] (subvec uses length)))) matching)))))


(defn- open-wrapper-claim
  [{:keys [graph root function-versions] :as context} owner descendant-ids]
  (let [[stamp & later] (function-versions owner)
        cutoff (:change-revision stamp)
        request (Object.)
        label (Object.)
        arguments {:request request :param-name label}
        trace (template-trace graph owner arguments)
        requests (marker-readers trace request)
        labels (marker-readers trace label)
        template (template-trace graph query arguments)]
    (when (and stamp (empty? later) (= root (:branch-id stamp)) (nil? (:deleted-at stamp))
               (pos-int? cutoff) (:complete? trace) (:complete? template)
               (= #{:request :param-name} (:accepted (surface/surface-names owner graph)))
               (= 3 (count requests) (count labels))
               (stable-frames? context (map first (:original-frames trace)) cutoff)
               (every? #(template-child? context % requests labels cutoff) descendant-ids))
      (when-let [path (open-query-path context owner (concat requests labels) cutoff)]
        (when (and (same-template-readers? path requests (marker-readers template request))
                   (same-template-readers? path labels (marker-readers template label)))
          {:path path :stamp stamp})))))


(defn- form-body-pin
  [{:keys [graph emitted bindings-by-id] :as context} requests]
  (let [parser (ids/fn-id "web.crud" :parse-form-body)
        decoder (ids/fn-id "web.crud" :form-decode)
        reader (ids/fn-id "web.crud" :_request-body)
        selected (ids/slot-id (ids/fn-id "core.logic" :if) :then)
        string-slot (ids/slot-id decoder :string)
        native-slot (ids/slot-id (ids/fn-id "web.crud" :_form-decode-raw) :string)
        edge (get-in graph [:binding-by-fn-slot [parser selected]])
        owner (:ref-fn-id edge)
        writer (get-in graph [:binding-by-fn-slot [owner string-slot]])
        id (:id writer)
        type-id (get-in graph [:slot-map native-slot :type-fn-id])
        row (emitted id)]
    (when (and (uuid? type-id) (= "nullable-text" (get-in graph [:fn-map type-id :name]))
               (= [decoder] (get-in graph [:fn-map owner :parent-ids]))
               (= [edge] (filter #(or (= owner (:ref-fn-id %)) (= owner (:resolver-fn-id %))) (vals bindings-by-id)))
               (empty? (get-in graph [:children-by-fn owner]))
               (not-any? #(= owner (:ref-fn-id %)) (mapcat val (:items-by-binding graph)))
               (= type-id (get-in graph [:slot-map string-slot :type-fn-id]))
               (= id (ids/binding-id owner string-slot)) (= reader (:ref-fn-id writer))
               (not-any? some? (map writer [:org-id :type-override-fn-id :resolver-fn-id :required :terminal :list-append :list-closed]))
               (nil? (:type-override-fn-id row))
               (= [id owner [] [string-slot] "ref" reader false]
                  ((juxt :id :fn-id :scope-path :target-path :expression-kind :ref-fn-id :value-present) row))
               (stable-version context edge) (stable-version context writer)
               (some (fn [{:keys [fn-id uses]}]
                       (and (= reader fn-id) (= [(:id edge) id] (vec (take-last 2 uses)))))
                     requests))
      [id type-id])))


(defn- form-wrapper-claim
  [{:keys [graph root function-versions] :as context} owner descendant-ids]
  (let [[stamp & later] (function-versions owner)
        cutoff (:change-revision stamp)
        request (Object.)
        label (Object.)
        arguments {:request request :param-name label}
        trace (template-trace graph owner arguments)
        template (template-trace graph query arguments)
        requests (marker-readers trace request)
        labels (marker-readers trace label)
        query-requests (marker-readers template request)
        query-labels (marker-readers template label)
        query-readers (into #{} (map (juxt :fn-id :slot-id)) (concat query-requests query-labels))
        query-reader? (comp query-readers (juxt :fn-id :slot-id))
        query-request-reads (filterv query-reader? requests)
        query-label-reads (filterv query-reader? labels)
        form-requests (remove query-reader? requests)
        form-labels (remove query-reader? labels)
        body (ids/fn-id "web.crud" :_request-body)
        headers (ids/fn-id "web.crud" :_request-content-type)
        string->key (ids/fn-id "core.strings" :str-to-keyword)]
    (when (and stamp (empty? later) (= root (:branch-id stamp)) (nil? (:deleted-at stamp)) (pos-int? cutoff)
               (:complete? trace) (:complete? template)
               (= #{:request :param-name} (:accepted (surface/surface-names owner graph)))
               (= 3 (count query-request-reads) (count query-requests) (count query-label-reads) (count query-labels))
               (= {body 2 headers 1} (frequencies (map :fn-id form-requests)))
               (= [[string->key]] (mapv #(get-in graph [:fn-map (:fn-id %) :parent-ids]) form-labels))
               (every? #(empty? (:callbacks %)) (concat requests labels))
               (stable-frames? context (map first (:original-frames trace)) cutoff)
               (every? #(template-child? context % requests labels cutoff) descendant-ids))
      (when-let [path (open-query-path context owner (concat query-request-reads query-label-reads) cutoff)]
        (when (and (same-template-readers? path query-request-reads query-requests)
                   (same-template-readers? path query-label-reads query-labels))
          (let [request-paths (trail-addresses context owner [] form-requests cutoff false)
                name-paths (trail-addresses context owner [] form-labels cutoff false)
                pin (form-body-pin context form-requests)]
            (when (and (= 3 (count request-paths)) (= 1 (count name-paths)) pin)
              {:path path :stamp stamp :request-paths request-paths :name-paths name-paths :pin pin})))))))


(defn request-port
  "Derive the nullable request port and its reader from the local query writer."
  [owner input ports writer]
  (let [field (request-field-id owner)
        type-id (migration/derived-id :query-request-type request-type)]
    {:type {:id type-id :constraint [:union :null [nominal/tag (str request-type)]] :parent-ids []}
     :field {:id field :name "request" :type-fn-id type-id :required false}
     :membership {:id (migration/derived-id :query-request-membership input field)
                  :fn-id input :slot-id field :position (inc (reduce max -1 (keep :position ports)))
                  :input-default {:value nil}}
     :projection (projection owner [[] field] [[writer] [request-slot]])}))


(defn template-ports
  "Derive both exposed ports of an open query lookup and their readers."
  [owner input ports path]
  (let [{:keys [field type membership]} (request-port owner input ports (first path))
        slot (:id field)]
    {:field field :type type
     :members [(assoc membership :id (ids/fn-slot-id input slot))
               {:id (ids/fn-slot-id input name-slot) :fn-id input :slot-id name-slot :position (inc (:position membership))}]
     :readers [(projection owner [[] slot] [path [request-slot]])
               (projection owner [[] name-slot] [path [name-slot]])]}))


(defn- replay-open-query-wrapper
  [plan {:keys [graph] :as context} owner prove]
  (let [input (:id (migration/input-type-record {:id owner}))
        field (request-field-id owner)
        request-record (migration/derived-id :query-request-type request-type)
        additions (:additions plan)
        declared (some #(when (= input (:id %)) %) (:fn additions))
        existing (filterv #(= input (:fn-id %)) (:fn-slot additions))]
    (if (and declared (some #(= request-record (:id %)) (:fn additions))
             (not-any? #(#{name-slot field} (:slot-id %)) existing))
      (let [descendant-ids (filterv #(and (not= owner %) (some #{owner} (lookups/inheritance-chain* % graph)))
                                    (keys (:fn-map graph)))]
        (if-let [{:keys [path stamp request-paths name-paths pin]} (when (seq descendant-ids) (prove context owner descendant-ids))]
          (let [{slot :field :keys [members readers]} (template-ports owner input existing path)
                projections (into readers
                                  (concat (map (partial projection owner [[] field]) (sort request-paths))
                                          (map (partial projection owner [[] name-slot]) (sort name-paths))))
                addressed (set (map (juxt :fn-id :scope-path :target-path) projections))
                writers (mapv #(get-in graph [:binding-by-fn-slot [% name-slot]]) descendant-ids)
                originals (set (map :id writers))
                [pin-id pin-type] pin
                annotate (fn [key rows]
                           (mapv #(cond-> % (= pin-id (key %)) (assoc :type-override-fn-id pin-type)) rows))]
            (if (and (every? #(and (:value-present %) (string? (:value %))) writers)
                     (not-any? #(and (:expression-kind %) (addressed ((juxt :fn-id :scope-path :target-path) %)))
                               (:input-binding additions)))
              (-> plan
                  (update :exceptions #(filterv (fn [{:keys [code id]}]
                                                  (not (and (= :cross-reference-input code) (originals id)))) %))
                  (update :additions #(merge-with into % {:slot [slot] :fn-slot members :input-binding projections
                                                          :fn-slot-version (mapv (fn [row] (stamped row :fn-slot-id stamp)) members)
                                                          :input-binding-version (mapv (fn [row] (stamped row :input-binding-id stamp)) projections)}))
                  (cond-> pin
                    (update-in [:additions :input-binding] (partial annotate :id))
                    pin (update-in [:additions :input-binding-version] (partial annotate :input-binding-id))))
              plan))
          plan))
      plan)))


(defn install-request-type
  "Stamp the shared nullable type once, at the earliest verified request."
  [plan type version]
  (-> plan
      (update-in [:additions :fn] conj (assoc type :parent-ids []))
      (update-in [:additions :fn-version] conj (stamped (dissoc type :parent-ids) :fn-id version))))


(defn- query-rows
  [{:keys [addresses members fields template?]} {:keys [fn-id id]}
   {:keys [port requests labels owners bound-requests writer-version]}]
  (let [port-for (fn [owner]
                   (let [input (:id (migration/input-type-record {:id owner}))]
                     (request-port fn-id input (members input) id)))
        {slot :field :keys [type] :as request} (port-for fn-id)
        field (:id slot)
        memberships (mapv (comp :membership port-for) (sort owners))
        rows (if template?
               [(:projection request)]
               (into (mapv (partial projection fn-id [[] field]) (sort requests))
                     (map (partial projection fn-id [[id] name-slot])) (sort labels)))
        available? (fn [row]
                     (not-any? :expression-kind
                               (addresses ((juxt :fn-id :scope-path :target-path) row))))]
    (when (and (not-any? (fn [membership]
                           (= "request" (:name (fields (:slot-id membership)))))
                         (mapcat #(members (:fn-id %)) memberships))
               (every? available? rows)
               (= (count rows) (count (set (map (juxt :scope-path :target-path) rows)))))
      {:input-type (dissoc type :parent-ids)
       :writer-version writer-version :relocations (assoc (zipmap bound-requests (repeat [field])) id [port])
       :rows {:slot [slot] :fn-slot memberships :input-binding rows
              :fn-slot-version (mapv #(stamped % :fn-slot-id writer-version) memberships)
              :input-binding-version (mapv #(stamped % :input-binding-id writer-version) rows)}})))


(defn- independent-claims
  [claims]
  (let [memberships #(map :fn-id (get-in % [:rows :fn-slot]))
        counts (frequencies (mapcat memberships (vals claims)))]
    (into {} (filter (fn [[_ claim]] (every? #(= 1 (counts %)) (memberships claim)))) claims)))


(defn replay
  "Lower stored literal query lookups after their published request types are restored."
  [source plan with-schema history]
  (let [cross (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        type-id (:id (migration/input-type-record {:id query}))
        declaration (some #(when (= type-id (:id %)) %) (get-in plan [:additions :fn]))
        revised? (some #(= [request-slot request-type [field-history/tag (str request-slot)]]
                           ((juxt :field-id :type-id :type) %))
                       (receipt/entries (:constraint declaration)))]
    (if (and history revised? (some #(= query (:id %)) (:fn source)))
      (let [graph (lookups/build-lookups {:fns (:fn source) :slots (:slot source) :fn-slots (:fn-slot source)
                                          :bindings (:binding source) :list-items (:binding-list-item source)})
            candidates (filter #(and (cross (:id %)) (= [query] (get-in graph [:fn-map (:ref-fn-id %) :parent-ids])))
                               (:binding source))
            owners (into #{query} (map :fn-id) candidates)
            descendant-ids (reduce (fn [result {:keys [id]}]
                                     (reduce #(update %1 %2 (fnil conj #{}) id)
                                             result (filter owners (lookups/inheritance-chain* id graph))))
                                   {} (:fn source))
            rows (get-in plan [:additions :input-binding])
            emitted (into {} (map (juxt :id identity)) rows)
            root (:id (first (:branch source)))
            lists (into #{} (keep #(when (and (:list-append %) (= "ref" (:expression-kind (emitted (:id %))))) (:id %)))
                        (:binding source))
            context {:graph graph :root root :history @history :descendants descendant-ids :emitted emitted
                     :versions (group-by :binding-id (:binding-version source))
                     :function-versions (group-by :fn-id (:fn-version source))
                     :bindings-by-id (into {} (map (juxt :id identity)) (:binding source))
                     :list-uses (scoped/list-uses source emitted lists root) :list-rows emitted
                     :members (group-by :fn-id (get-in plan [:additions :fn-slot]))
                     :fields (into {} (map (juxt :id identity)) (into (:slot source) (get-in plan [:additions :slot])))
                     :addresses (group-by (juxt :fn-id :scope-path :target-path) rows)}
            query-owners (descendant-ids query #{})
            template (with-schema #(template-rows context (disj query-owners query)))
            context (assoc context :template? (boolean template))
            plan (if template
                   (let [renames (template-renames graph query-owners)]
                     (-> plan
                         (update :exceptions #(filterv (fn [{:keys [code id]}]
                                                         (not (and (= :rename-projection-required code) (renames id)))) %))
                         (update :additions #(merge-with into % template))))
                   plan)
            claims (independent-claims
                     (with-schema
                       #(into {}
                              (keep (fn [[_ [writer & others]]]
                                      (when (and (empty? others) (= "ref" (:expression-kind (emitted (:id writer)))))
                                        (when-let [proof (owner-proof context writer)]
                                          (when-let [claim (query-rows context writer proof)]
                                            [(:id writer) claim])))))
                              (group-by :fn-id candidates))))
            finished
            (if (seq claims)
              (let [ordered (map val (sort-by key claims))
                    {:keys [input-type writer-version]} (apply min-key (comp :change-revision :writer-version) ordered)
                    additions (apply merge-with into (map :rows ordered))
                    relocations (into {} (mapcat :relocations) ordered)
                    relocate (fn [id-key row]
                               (if-let [port (relocations (id-key row))]
                                 (assoc row :target-path port) row))]
                (-> plan
                    (update :exceptions #(filterv (fn [{:keys [code id]}]
                                                    (not (and (= :cross-reference-input code) (relocations id)))) %))
                    (update-in [:additions :input-binding] #(mapv (partial relocate :id) %))
                    (update-in [:additions :input-binding-version] #(mapv (partial relocate :input-binding-id) %))
                    (install-request-type input-type writer-version)
                    (update :additions #(merge-with into % additions))
                    (update-in [:mapping :binding-origins]
                               #(into {} (map (fn [[[scope _ :as address] id]]
                                                [(if-let [port (relocations id)] [scope port] address) id])) %))))
              plan)]
        (if template
          (with-schema
            #(-> finished
                 (replay-open-query-wrapper context (ids/fn-id "app.marketplace" :_mkq-param) open-wrapper-claim)
                 (replay-open-query-wrapper context (ids/fn-id "app.marketplace" :_mka-param) form-wrapper-claim)))
          finished))
      plan)))
