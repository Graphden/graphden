(ns graphden.input.offline-mcp-route
  "Recover the archived MCP tool table and its captured lookup default."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-editor-queries :as queries]
    [graphden.input.offline-reader-paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.input.stored-route-scopes :as scopes]
    [graphden.packages.records.ids :as ids]))


(def ^:private handler (ids/fn-id "app.mcp" :_mcp-dispatch))
(def ^:private route (ids/fn-id "app.mcp" :mcp-route))


(defn- tool-path
  [{:keys [rows original-items item-history branch list-uses]} id]
  (let [row (rows id)
        item (original-items id)
        edge (:binding-id item)]
    (or (:path (list-uses id))
        (when item
          ;; Inserting a tool changes the reference at an existing list position.
          ;; Use the live item and its matching version, never the first version.
          (prove! (and (nil? (:org-id item)) (= id (ids/binding-list-item-id edge (:position item)))
                       (= [(:ref-fn-id (rows edge)) "ref" (:ref-fn-id item)]
                          (mapv row [:fn-id :expression-kind :ref-fn-id]))
                       (some #(and (= branch (:branch-id %)) (nil? (:deleted-at %))
                                   (= edge (:binding-id %)) (= (:ref-fn-id item) (:ref-fn-id %)))
                             (item-history id))))
          [edge id])
        [id])))


(defn- prepare
  [{:keys [rows projected branch] :as context} reads]
  (let [uses (set (mapcat :uses (mapcat (juxt :reader :fallback) reads)))
        expand (fn [id] (conj (get-in rows [id :scope-path] []) id))
        paths (into {} (for [id uses
                             :let [path (vec (mapcat expand (tool-path context id)))]
                             :when (not= [id] path)]
                         [id {:path path}]))
        stamp (last (sort-by :created-at (mapcat projected uses)))]
    (prove! (and (every? #(seq (projected %)) uses) (revisions/single-root-event branch (projected (:input-binding-id stamp)))))
    [(update context :list-uses merge paths) stamp]))


(defn- capture
  [field proposal]
  (let [encoded (get-in proposal [:constraint 2])
        selected (one (filter #(= ["keyword" "default"] (nth % 2)) encoded))]
    (prove! (= [["uuid" (str field)] ["keyword" "default"] nil] (subvec selected 1)))
    (callback/pack proposal (mapv #(if (= selected %) (assoc % 3 [0 (str field)]) %) encoded))))


(defn- direct-labels
  [{:keys [graph target]} trusted {:keys [constraint]}]
  (let [frozen (view/collect-frozen handler target)
        parts (scopes/partitions (assoc-in frozen [:fns handler :constraint] constraint) handler)
        entries (surface/public-free-entries handler graph)]
    (prove! (and (seq parts) (= [[:request false] [:storage-query false] [:branch-row false] [:default true]]
                                (mapv (juxt :ext-name :optional?) entries))))
    (let [a (:analysis (compile/analyze-stored (assoc frozen ::scopes/partitions parts) handler trusted))
          labels (queries/panel-labels handler entries a nil)
          branch (one (filter #(= "branch-row" (:public-name %)) labels))
          others (remove #(contains? #{"branch-row" "default"} (:public-name %)) labels)]
      (prove! (and (= 100 (count labels)) (= 98 (count others))))
      {:labels others :branch branch})))


(defn- mounted
  [{:keys [target member-events origins projected]} writer field {:keys [scope activation branch]}]
  (let [input (get-in target [:fns handler :input-type-fn-id])
        via (conj scope (:id writer))
        member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position 1 :input-default {:value nil}}
        branch-slot (ids/slot-id handler :branch-row)
        [physical] (:target-path branch)
        original (get-in target [:fields physical])
        slot (assoc original :id branch-slot :required true)
        branch-member {:id (ids/fn-slot-id input branch-slot) :fn-id input :slot-id branch-slot :position 2}
        relay (-> branch
                  (dissoc :public-name :public-root)
                  (assoc :id (migration/derived-id :public-reader handler (:scope-path branch) [physical])
                         :expression-kind "projection" :projection-scope-path [] :projection-path [branch-slot]))
        omission {:id (migration/derived-id :mounted-callback-default route (:id writer) branch-slot)
                  :fn-id route :scope-path via :target-path [branch-slot] :expression-kind "value" :value nil :value-present true}
        label {:id (migration/derived-id :public-root route via [field]) :fn-id route :scope-path via
               :target-path [field] :value-present false :public-name "default" :public-root true}]
    (prove! (and (= [0] (mapv :position (get-in target [:members input])))
                 (= "branch-row" (:name original)) (false? (:required original))
                 (not (get-in target [:fields branch-slot]))
                 (not-any? #(member-events (:id %)) [member branch-member])
                 (not-any? #(or (projected (:id %)) (origins [[(:fn-id %) (:scope-path %)] (:target-path %)]))
                           [label relay omission])))
    [{:owner handler :input input :members [member branch-member] :events [activation]
      :slots {branch-slot slot} :routes [relay] :adapter-stamps {(:id relay) activation}}
     {:owner route :routes [label omission] :adapter-stamps {(:id label) activation (:id omission) activation}}]))


(defn- mounted-omissions
  "The route passes its request and query through the callback dictionary.
   Keep the optional direct-call ports absent at this occurrence only."
  [{:keys [origins projected]} writer {:keys [scope activation]} analysis]
  (let [prefix (conj scope (:id writer))
        ports (for [[path port] (get-in analysis [:public-input :routes])
                    :when (and (= :input-field (:kind port)) (not= [:default] path) (not= prefix (second (first (:address port)))))]
                port)
        seals (mapv (fn [{:keys [address required required-now?]}]
                      (let [[[owner via] path] address
                            id (migration/derived-id :omitted-callback-input route via path)]
                        (prove! (and (= route owner) (< (count prefix) (count via))
                                     (= prefix (subvec via 0 (count prefix))) (= 1 (count path))
                                     (false? required) (false? required-now?)
                                     (not (origins address)) (not (projected id))))
                        {:id id :fn-id route :scope-path via :target-path path
                         :required false :terminal true :value-present false}))
                    (sort-by :address ports))]
    (prove! (and (= :checked (:status analysis))
                 (= {:request 49 :storage-query 1} (frequencies (map :name ports)))
                 (= (count seals) (count (set (map :id seals))))))
    {:owner route :routes seals :adapter-stamps (zipmap (map :id seals) (repeat activation))}))


(defn- installed-plan
  [{:keys [graph target] :as ctx} plan {:keys [trusted install resolve-plan]} writer]
  (let [{:keys [slot-id ext-name optional? captured?]} (one (surface/public-free-entries route graph))
        [trial proposal] (callbacks/install-mcp ctx plan trusted writer prepare (partial direct-labels ctx trusted) (partial capture slot-id))]
    (prove! (and proposal (= :default ext-name) optional? captured?))
    (let [result (install target trial (mounted ctx writer slot-id proposal) [])
          frozen (view/collect-frozen route (:target (resolve-plan result)))
          parts (scopes/partitions frozen route)]
      (prove! (seq parts))
      (let [checked (assoc frozen ::scopes/partitions parts)
            prior (:analysis (compile/analyze-stored checked route trusted))
            omissions (mounted-omissions ctx writer proposal prior)
            complete (install target result [omissions] [])
            current (:target (resolve-plan complete))
            after (view/collect-frozen route current)
            direct (view/collect-frozen handler current)
            calls (scopes/partitions direct handler)
            checked-handler (:analysis (compile/compile-stored (assoc direct ::scopes/partitions calls) handler trusted))
            a (:analysis (compile/compile-stored (assoc after ::scopes/partitions parts) route trusted))]
        (prove! (and (= :checked (:status a) (:status checked-handler))
                     (= {:request true :storage-query true :branch-row true :default false}
                        (into {} (map (juxt :name :required-now?)) (get-in checked-handler [:public-input :root :fields])))
                     (= [[:default false]] (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields])))))
        complete))))


(defn installed
  [{:keys [graph original] installed-row :installed :as ctx} plan ops]
  (let [[writer & extra] (filter #(= handler (:ref-fn-id %)) (get-in graph [:bindings-by-fn route]))]
    (if (and writer (empty? extra)
             (some #(= [:cross-reference-input (:id writer)] ((juxt :code :id) %)) (:exceptions plan))
             (every? #(and (installed-row %) (migration/same-edn? (installed-row %) (original %))) [handler route]))
      (try (installed-plan ctx plan ops writer)
           (catch clojure.lang.ExceptionInfo error
             (if (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes" "input" "types" "compile"}
                            (some-> error ex-data :type namespace))
               plan
               (throw error))))
      plan)))
