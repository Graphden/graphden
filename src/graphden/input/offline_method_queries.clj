(ns graphden.input.offline-method-queries
  "Keep storage-query on a detached, zero-parameter route handler."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as method]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-method-readers :as methods]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-registry-update-inputs :as updates]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private query (ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query))


(defn- query-reads
  [lists a {:keys [fn-id ref-fn-id id scope-path]} graph]
  (let [field (one (surface/public-free-entries ref-fn-id graph))
        capture (one (surface/public-free-entries fn-id graph))
        readers (:readers (routes/supplied-reader-ownership graph ref-fn-id :storage-query))
        forwarded (map #(-> % (update :uses (partial into [id]))
                            (update :callbacks (partial into [[fn-id method/method-port ref-fn-id id]]))) readers)]
    (prove! (and (= [] (get-in graph [:fn-map ref-fn-id :lambda-params]))
                 (= scope-path (methods/method-scope graph lists fn-id id ref-fn-id))
                 (= [:storage-query query] ((juxt :ext-name :slot-id) field) ((juxt :ext-name :slot-id) capture))
                 (:captured? capture) (not (:captured? field)) (not (:optional? field))
                 (= (frequencies forwarded) (frequencies (routes/captured-readers graph fn-id :storage-query)))))
    (second (actions/public-reads graph ref-fn-id a lists {} field))))


(defn- replay-one
  [{:keys [target list-paths] :as ctx} plan {:keys [closure analyze] :as ops} issue handler]
  (let [{:keys [fn-id ref-fn-id scope-path id]} handler
        [stamp graphs] (updates/activation ctx closure fn-id)
        [inner snapshots] (updates/activation ctx closure ref-fn-id)
        literal (methods/mounted-literal ctx fn-id (:id issue) stamp)
        _ (prove! (and literal (= (:created-at stamp) (:created-at inner))))
        a (analyze target ref-fn-id)
        _ (prove! (= :checked (:status a)))
        rows (one (set (map (partial query-reads @list-paths a handler) (into graphs snapshots))))
        adapter (updates/checked-frame ctx target ref-fn-id inner [query] rows)
        path (conj scope-path id)
        label {:id (migration/derived-id :mounted-query fn-id path query) :fn-id fn-id :scope-path path
               :target-path [query] :public-name "storage-query" :public-root true :value-present false}
        route (merge literal (updates/checked-frame ctx target fn-id stamp [] [label]))
        frames (mapv #(assoc % :expected [[:storage-query true]]) [adapter route])]
    (actions/checked-plan target plan ops frames [issue])))


(defn installed
  [{:keys [target] :as ctx} plan ops]
  (or (some (fn [{:keys [code id] :as issue}]
              (let [row (get-in target [:by-id id])]
                (when (and (= code :cross-reference-input) (= "value" (:expression-kind row))
                           (= ["method"] (mapv #(get-in target [:fields % :name]) (:target-path row))))
                  (let [[handler & others] (filter #(= [method/method-port] (:target-path %))
                                                   (get-in target [:bindings (:fn-id row)]))]
                    (when (and (empty? others) (seq (:scope-path handler))
                               (= [] (get-in target [:fns (:ref-fn-id handler) :lambda-params])))
                      (try
                        (replay-one ctx plan ops issue handler)
                        (catch clojure.lang.ExceptionInfo error
                          (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                            (throw error)))))))))
            (:exceptions plan))
      plan))
