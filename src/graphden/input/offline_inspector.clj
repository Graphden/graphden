(ns graphden.input.offline-inspector
  "Restore captured lint suppression lists shared by inspector routes."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as captures]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn replay
  [source plan history trusted]
  (let [editor (partial ids/fn-id "app.editor")
        suppressed (ids/slot-id (editor :_lint-suppression-keys) :suppressed)
        producers (into #{} (map editor) [:_plint-suppressed :_plint-supp-appended :_plint-supp-removed])
        pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (= suppressed (:slot-id %)) (producers (:ref-fn-id %)) (pending (:id %)))
                         (:binding source))]
    (if (and (= (count producers) (count writers))
             (= producers (set (map :ref-fn-id writers))))
      (let [target (ordinary/index-target source plan)
            claims (captures/unary-reference-claims source target history writers)]
        (or (ordinary/install-group source plan claims
                                    #(ordinary/verifies-inherited-values? target claims trusted %))
            plan))
      plan)))


(def ^:private warnings (ids/fn-id "app.editor" :branch-lint-warnings))
(def ^:private keys-fn (ids/fn-id "app.editor" :_lint-suppression-keys))
(def ^:private field (ids/slot-id keys-fn :suppressed))


(defn- suppression-site
  [graph owner writer]
  (let [site (if (:ref-fn-id writer)
               (let [trace (routes/reference-reader-index graph owner writer {})
                     [origin readers] (one (:readers-by-origin trace))]
                 (prove! (and (:complete? trace) (= (:id writer) (:binding-id origin))))
                 (one readers))
               (one (:readers (routes/supplied-reader-ownership graph owner :suppressed))))]
    (prove! (and (= keys-fn (:fn-id site)) (= field (:slot-id site)) (= :suppressed (:name site))
                 (empty? (:callbacks site)) (nil? (:item-id site)) (seq (:uses site))))
    site))


(defn- warning-frame
  [{:keys [installed original histories root timeline target projected origins member-events graph] :as ctx} closure id]
  (let [owner (get-in target [:by-id id :fn-id])
        input (get-in target [:fns owner :input-type-fn-id])
        member (ids/fn-slot-id input field)
        source (revisions/single-root-event root (get-in histories [:binding id]))
        birth (revisions/single-root-event root (projected id))
        nodes (closure owner)
        activation (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))
        revision (juxt :branch-id :change-id :change-revision)
        stored? (= owner (ids/fn-id "app.editor" :_api-lint-data))
        callee (when stored? (ids/fn-id "app.editor" :_plint-suppressed))]
    (prove! (and source birth activation (nodes keys-fn) (uuid? (:change-id birth))
                 (= (revision birth) (revision activation)) (revisions/single-root-event root [activation])
                 (installed owner) (migration/same-edn? (installed owner) (original owner))
                 (= id (ids/binding-id owner field) (origins [[owner []] [field]]))
                 (= [owner field callee] (mapv source [:fn-id :slot-id :ref-fn-id]))
                 (= (when stored? "ref") (:expression-kind birth))
                 (migration/same-edn? (migration/path-binding {} source true) birth)
                 (nil? (member-events member))
                 (= #{0 1} (set (map :position (get-in target [:members input]))))))
    (let [before ((:graph @timeline) (:created-at activation))
          uses (fn [g]
                 (let [writer (get-in g [:binding-by-fn-slot [owner field]])]
                   (prove! (and (= [warnings] (get-in g [:fn-map owner :parent-ids]))
                                (= id (:id writer)) (= callee (:ref-fn-id writer))))
                   (:uses (suppression-site g owner writer))))
          path (uses before)
          route (paths/project owner field [path [field]])]
      (prove! (and (= path (uses graph))
                   (every? (fn [edge]
                             (let [event (revisions/single-root-event root (projected edge))]
                               (and (= "ref" (:expression-kind event))
                                    (not (pos? (compare (:created-at event) (:created-at activation))))))) path)
                   (not (projected (:id route))) (not (origins [[owner path] [field]]))))
      {:owner owner :input input :events [birth] :adapter-stamps {(:id route) activation}
       :members [{:id member :fn-id input :slot-id field :position 2}] :routes [route]})))


(defn installed
  "Restore both inherited readers, one supplied by the inspector and one
   bound to the current stored suppressions. Check their public inputs together."
  [{:keys [target] :as ctx} plan {:keys [install analyze resolve-plan closure]}]
  (let [issues (filterv (fn [{:keys [code id]}]
                          (when (= :cross-reference-input code)
                            (let [{:keys [fn-id target-path]} (get-in target [:by-id id])]
                              (and (= [field] target-path) (= [warnings] (get-in target [:fns fn-id :parent-ids]))))))
                        (:exceptions plan))]
    (or
      (when (= 2 (count issues))
        (try
          (let [frames (mapv #(warning-frame ctx closure (:id %)) issues)
                api (ids/fn-id "app.editor" :_api-lint-data)]
            (prove! (= 1 (count (filter #(= api (:owner %)) frames))))
            (let [result (install target plan frames issues)
                  after (:target (resolve-plan result))]
              (when (and after (every? (fn [{:keys [owner]}]
                                         (let [a (analyze after owner)]
                                           (and (= :checked (:status a))
                                                (= (if (= owner api) [] [[:suppressed true]])
                                                   (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields]))))))
                                       frames))
                result)))
          (catch clojure.lang.ExceptionInfo error
            (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
              (throw error)))))
      plan)))
