(ns graphden.input.offline-usage-targets
  "Restore the two reverse-reference arguments. The guard and parent query
   always use fn-id. Binding and list-item queries prefer target-fn-id."
  (:require
    [clojure.set :as set]
    [graphden.input.callback-map :as callback]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.stored-route-scopes :as partitions]
    [graphden.packages.records.ids :as ids]))


(def ^:private secret (partial ids/fn-id "app.secrets"))
(def ^:private lookup (secret :find-fn-usages))
(def ^:private usages (secret :_delete-secret-usages))
(def ^:private data (secret :_delete-secret-data))
(def ^:private handler (secret :delete-secret-handler))
(def ^:private route (ids/fn-id "app.routes" :api-secret-delete))
(def ^:private nullable (ids/fn-id "core.refinements" :nullable-uuid))


(defn- archived
  [idx graph uses]
  (let [readers #(routes/usage-readers graph %)
        direct (readers [:fn-id :target-fn-id])
        target (readers [:target-fn-id])
        sites (fn [xs]
                (set (map #(paths/alias-source idx (scoped/replay-address uses [(:uses %) [(:slot-id %)]])) xs)))]
    (prove! (and (= 5 (count direct)) (= 240 (count target))
                 (= target (readers [:target-fn-id :fn-id]))
                 (= (set/union direct target) (readers [:fn-id]))))
    [(sites direct) (sites target)]))


(defn- target-readers
  [idx callers target observed]
  (let [selectors (filter #(= "ref" (:expression-kind (first %))) callers)
        addresses (set (for [[row n] selectors]
                         [(subvec (:scope-path row) n) (:target-path row)]))
        stored (get-in idx [:fns handler :constraint 2])
        encoded (into {} (map (fn [[id _ _ fallback]] [id fallback])) stored)
        projections (filter #(= "projection" (:expression-kind (first %))) callers)
        via (set (map (comp :scope-path first) projections))
        fallbacks (for [[row n] selectors
                        :let [[m field] (encoded (str (:id row)))]]
                    (do (prove! (and (= handler (:fn-id row)) (= callback/selector-id (:ref-fn-id row))
                                     (= field (str target)) (< n m (count (:scope-path row)))))
                        (subvec (:scope-path row) 0 m)))]
    (prove! (and (= 192 (count selectors) (count observed)) (= observed addresses)
                 (= 12 (count projections) (count via)) (= via (set fallbacks))))
    projections))


(defn- member
  [idx id field position]
  (let [input (get-in idx [:fns id :input-type-fn-id])]
    {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position position}))


(defn- proposal
  [idx graph uses original _]
  (let [field (paths/slot idx lookup "fn-id")
        writer (paths/local-row idx usages field)
        parsed (paths/slot idx (:ref-fn-id writer) "parsed")
        callers (get (public/callers idx #{usages}) usages)
        [prior n] (one (filter #(= data (:fn-id (first %))) callers))
        remaining (filter #(= handler (:fn-id (first %))) callers)
        local (filter #(= "projection" (:expression-kind %)) (get-in idx [:bindings usages]))
        [direct observed] (original #(archived idx graph uses))
        target (one (set (for [[row _] remaining :when (= "projection" (:expression-kind row))]
                           (one (:target-path row)))))
        projections (target-readers idx remaining target observed)
        moved (for [[row offset] projections]
                (do (prove! (= [(subvec (:scope-path row) 0 offset) [field]]
                               ((juxt :projection-scope-path :projection-path) row)))
                    (paths/project lookup target [(subvec (:scope-path row) offset) [target]])))
        fallback {:fn-id lookup :id (migration/derived-id :usage-target-default lookup target)
                  :scope-path [] :target-path [target] :value-present false
                  :projection-path [field] :projection-scope-path []}]
    (prove! (and (= [lookup] (get-in idx [:fns usages :parent-ids]))
                 (= nullable (:type-override-fn-id writer) (get-in idx [:fields field :type-fn-id]))
                 (= "target-fn-id" (get-in idx [:fields target :name]))
                 (= 205 (count callers)) (= 5 (count local))
                 (= direct (set (map (juxt :scope-path :target-path) local)))
                 (every? #(= [[] [field]] ((juxt :projection-scope-path :projection-path) %)) local)
                 (= ["projection" [(:id writer)] [parsed] [] [(paths/slot idx data "parsed")]]
                    [(:expression-kind prior) (subvec (:scope-path prior) n) (:target-path prior)
                     (:projection-scope-path prior) (:projection-path prior)])))
    [{:changes [{:member (member idx lookup target 4)
                 :rows (into [fallback] (sort-by :id (concat moved (map #(paths/project lookup field %) direct))))}
                {:member (member idx usages target 4)}
                {:member (member idx usages parsed 5)
                 :rows [(paths/project usages parsed [[(:id writer)] [parsed]])]}]
      :drop (vec (sort-by :id (map #(dissoc % :author-id :author-label) (concat local (map first projections)))))
      :moves [{:move [(dissoc prior :author-id :author-label)
                      (assoc (dissoc prior :author-id :author-label) :scope-path (subvec (:scope-path prior) 0 n))]}]
      :claims {handler {}} :callers [data handler route]}]))


(defn replay
  [source plan history original trusted]
  (let [operations {lookup true usages true}
        pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (= 1 (count (:branch source))) (every? pending (keys operations)))
      (try
        (let [idx (ordinary/index-target source plan)
              writer (paths/local-row idx usages (paths/slot idx lookup "fn-id"))
              annotate (fn [row]
                         (prove! (and (= [usages [] "ref" (secret :_anon-9b3f74d237cc87fa)]
                                         ((juxt :fn-id :scope-path :expression-kind :ref-fn-id) row))
                                      (nil? (:type-override-fn-id row))))
                         (assoc row :type-override-fn-id nullable))
              base (-> plan
                       (update-in [:additions :input-binding] changes/revise :id (:id writer) annotate)
                       (update-in [:additions :input-binding-version] changes/revise :input-binding-id (:id writer) annotate))
              candidate (mounted/replay source base history original trusted
                                        {:operations operations :observe-at proposal :version-kind :usage-target
                                         :partitions (fn [id ctx] (partitions/cleanup-partitions ctx id))
                                         :labels {lookup [:fn-id :target-fn-id] usages [:target-fn-id :parsed]}})]
          (if (identical? candidate base) plan candidate))
        (catch clojure.lang.ExceptionInfo error
          (if (= "graphden.input.offline-reader-paths" (some-> error ex-data :type namespace)) plan (throw error))))
      plan)))
