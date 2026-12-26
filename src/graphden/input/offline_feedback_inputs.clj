(ns graphden.input.offline-feedback-inputs
  "Follow the feedback request and the optional split limit through the
   original handler, independently of the address clipping limit."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private feedback (partial ids/fn-id "app.feedback"))
(def ^:private ip (feedback :_fb-ip))
(def ^:private recent (feedback :_fb-recent-by-ip))
(def ^:private handler (feedback :feedback-handler))
(def ^:private api (ids/fn-id "app.routes" :api-feedback))
(def ^:private request (ids/slot-id ip :request))
(def ^:private limit (ids/slot-id (ids/fn-id "core.strings" :str-split) :limit))
(def ^:private rows (ids/slot-id (feedback :_fb-count-row) :rows))


(defn- count-frame
  [{:keys [histories root projected origins]} graph input id]
  (let [source (revisions/single-root-event root (get-in histories [:binding id]))
        birth (revisions/single-root-event root (projected id))
        writer (get-in graph [:binding-by-fn-slot [recent rows]])
        trace (routes/reference-reader-index graph recent writer {})
        [origin sites] (one (:readers-by-origin trace))
        site (one sites)]
    (prove! (and source birth (= id (:binding-id origin) (:id writer) (origins [[recent []] [rows]]))
                 (migration/same-edn? (migration/path-binding {} source true) birth)
                 (:complete? trace) (empty? (:callbacks site)) (= :rows (:name site))
                 (= rows (:slot-id site)) (seq (:uses site)) (nil? (:item-id site))))
    {:members [{:id (ids/fn-slot-id input rows) :fn-id input :slot-id rows :position 2}]
     :births {rows birth} :routes [(paths/project recent rows [(:uses site) [rows]])]}))


(defn- reader-path
  "An inherited body projection and its writer describe the same call.
   Require both physical observations before collapsing the inherited edge."
  [target owner sites {:keys [uses] :as site}]
  (let [mounted? (= api owner)
        index (if mounted? 1 0)
        edge (first uses)
        via (if (and (or mounted? (= owner handler)) (< index (count uses)))
              (let [row (get-in target [:by-id (nth uses index)])]
                (if (= "projection" (:expression-kind row))
                  (let [writer (one (filter #(and (= [] (:scope-path %)) (= (:projection-path row) (:target-path %)))
                                            (get-in target [:bindings handler])))
                        path (assoc uses index (:id writer))]
                    (prove! (and (= [] (:projection-scope-path row)) (= "ref" (:expression-kind writer))
                                 (sites (assoc site :uses path))))
                    path)
                  uses))
              uses)]
    (if mounted?
      (let [row (get-in target [:by-id edge])]
        (prove! (= [owner handler "ref"] (mapv row [:fn-id :ref-fn-id :expression-kind])))
        (into (:scope-path row) via))
      via)))


(defn- observations
  [{:keys [list-paths target]} graph owner analysis label]
  (let [sites (set (routes/ambient-readers graph owner label))
        links (into {} (map (juxt :from :source)) (:projections analysis))
        prefix (when (= api owner) (get-in target [:by-id (first (:uses (first sites))) :scope-path]))
        terminal (partial aliases/terminal links (apply dissoc @list-paths prefix) owner)]
    (prove! (and (seq sites) (every? #(= label (:name %)) sites)))
    (set (map #(terminal (assoc % :uses (reader-path target owner sites %))) sites))))


(defn- public-rows
  [ctx graph owner analysis label field]
  (let [readers (observations ctx graph owner analysis label)
        visible (filter #(and (= :input-field (:kind %)) (= label (:name %)))
                        (vals (get-in analysis [:public-input :routes])))]
    (prove! (and (= readers (set (map :address visible))) (every? :whole-bindable? visible)))
    (mapv (fn [[[_ via] path]]
            (if (and (#{ip api} owner) (= limit field))
              (do
                (prove! (= [limit] path))
                {:id (migration/derived-id :public-root owner via path) :fn-id owner :scope-path via
                 :target-path path :public-root true :public-name "limit" :value-present false})
              (paths/project owner field [via path])))
          (sort readers))))


(defn- frame
  [{:keys [target root timeline member-events projected origins installed original] :as ctx}
   {:keys [closure analyze add-frame]} id owner]
  (let [nodes (closure owner)
        stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
        input (get-in target [:fns owner :input-type-fn-id])]
    (prove! (and (seq nodes) (uuid? (:change-id stamp)) (revisions/single-root-event root [stamp])
                 (installed owner) (migration/same-edn? (installed owner) (original owner))))
    (let [g ((:graph @timeline) (:created-at stamp))
          base (merge {:owner owner :input input :members [] :routes []}
                      (when (= recent owner) (count-frame ctx g input id)))
          trial (add-frame target base)
          analysis (analyze trial owner)
          next-position (inc (apply max (map :position (get-in trial [:members input]))))
          ports (cond-> [] (not= api owner) (conj request) (not (#{ip api} owner)) (conj limit))
          members (into (:members base)
                        (map-indexed (fn [n field]
                                       {:id (ids/fn-slot-id input field) :fn-id input :slot-id field
                                        :position (+ next-position n)}) ports))
          bindings (cond-> (:routes base)
                     (not= api owner) (into (public-rows ctx g owner analysis :request request))
                     true (into (public-rows ctx g owner analysis :limit limit)))]
      (prove! (and (= :checked (:status analysis))
                   (not-any? (comp member-events :id) members)
                   (= (count bindings) (count (set (map :id bindings))))
                   (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) bindings)))
      (cond-> (assoc base :members members :routes bindings :events [stamp]
                     :adapter-stamps (zipmap (map :id bindings) (repeat stamp)))
        (= ip owner) (assoc :slots {request {:id request :name "request" :required true
                                             :type-fn-id (ids/fn-id "core.refinements" :keyword-map)}})))))


(defn replay
  [{:keys [target] :as ctx} plan {:keys [install analyze resolve-plan add-frame] :as ops}]
  (let [id (ids/binding-id recent rows)
        issue {:code :cross-reference-input :entity :binding :id id}]
    (or
      (when (and (some #{issue} (:exceptions plan)) (not (get-in target [:fields request])))
        (try
          (let [owners [ip recent (feedback :_fb-result) handler api]
                [_ frames] (reduce (fn [[t frames] owner]
                                     (let [f (frame (assoc ctx :target t) ops id owner)]
                                       [(add-frame t f) (conj frames f)])) [target []] owners)
                result (install target plan frames [issue])
                after (:target (resolve-plan result))]
            (when (and after (every? (fn [owner]
                                       (let [a (analyze after owner)]
                                         (and (= :checked (:status a))
                                              (= (if (= api owner) [[:limit false]] [[:request true] [:limit false]])
                                                 (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields]))))))
                                     owners))
              result))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan)))
