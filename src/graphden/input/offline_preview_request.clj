(ns graphden.input.offline-preview-request
  "Forward the Ring request from the archived preview callback to its two URL readers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private handler (ids/fn-id "app.editor" :_pv-handler))
(def ^:private href (ids/fn-id "app.editor" :_pv-confirm-href))
(def ^:private ring (ids/fn-id "web.ring-adapter" :ring-request))
(def ^:private request (ids/slot-id ring :request))
(def ^:private extractors (set (map #(ids/fn-id "web.ring-adapter" %) [:ring-uri :ring-query-string])))


(defn- observations
  [graph by-id owner]
  (let [entries (surface/surface-entries owner graph)
        token (Object.)
        supplied #(surface/translate-arguments entries {:request %})
        both (surface/translate-arguments entries (if (= owner handler) {:request token :storage-query (Object.)}
                                                      {:request token :default (Object.)}))
        absent (set (:readers (routes/absent-reader-ownership graph owner)))
        candidates (filter #(= request (:slot-id %)) (:readers (routes/supplied-reader-ownership graph owner :request)))
        ;; Surface enumeration includes aliases. Retain the actual invocation paths.
        reads (filterv #(every? (fn [id] (= "ref" (:expression-kind (by-id id)))) (:uses %)) candidates)]
    (when (and (= 2 (count reads))
               (every? #(and (= ring (:fn-id %)) (absent %) (empty? (:callbacks %)) (nil? (:item-id %))
                             (routes/archived-supplied-read? graph owner both request token (:uses %) %)
                             (routes/archived-supplied-read? graph owner (supplied token) request token (:uses %) %)
                             (routes/archived-supplied-read? graph owner (supplied nil) request nil (:uses %) %))
                       reads))
      (set (map :uses reads)))))


(defn- request-paths
  [graph by-id]
  (when (= ["storage-query" "request"] (get-in graph [:fn-map handler :lambda-params]))
    (let [paths (observations graph by-id handler)
          local (observations graph by-id href)
          split (fn [path]
                  (when-let [offset (first (keep-indexed #(when (= href (:ref-fn-id (by-id %2))) (inc %1)) path))]
                    [(subvec path 0 offset) (subvec path offset)]))
          parts (mapv split paths)
          prefixes (set (map first parts))]
      (when (and (= 1 (count prefixes)) (first prefixes)
                 (= local (set (map second parts))) (= 2 (count local))
                 (every? #(and (<= 2 (count %)) (= ring (:ref-fn-id (by-id (peek %))))) local))
        (let [leaves (into {} (map #(vector (:ref-fn-id (by-id (peek (pop %)))) [[(peek %)]])) local)]
          (when (= 2 (count leaves))
            (assoc leaves handler [(first prefixes)] href (mapv pop (sort local)))))))))


(defn- claim
  [{:keys [fns fields members by-id]} stamps uses rows [owner paths]]
  (let [record (:input-type-fn-id (fns owner))
        present (members record)
        writer (rows owner)
        stamp (if writer (ordinary/archived-writer-stamp stamps writer)
                  (let [[one & later] (get-in stamps [:functions owner])]
                    (when (and (empty? later) (not (:deleted-at one)) (= (:branch stamps) (:branch-id one))) one)))
        scopes (mapv #(first (scoped/replay-address uses [% []])) paths)]
    (when (and stamp record (not-any? #(= "request" (:name (fields (:slot-id %)))) present)
               (or (#{handler href} owner)
                   (and writer (not-any? some? (map writer [:org-id :ref-fn-id :value :type-override-fn-id :resolver-fn-id
                                                            :required :terminal :list-append :list-closed]))
                        (= [owner [] [request] nil false]
                           ((juxt :fn-id :scope-path :target-path :expression-kind :value-present) (by-id (:id writer))))))
               (every? #(every? (fn [id] (= "ref" (:expression-kind (by-id id)))) %) scopes))
      {:owner owner :writer (:id writer) :stamp stamp :name "request" :public :request
       :position (inc (reduce max -1 (keep :position present)))
       :member {:id (ids/fn-slot-id record request) :fn-id record :slot-id request}
       :reads (mapv (fn [scope]
                      {:id (migration/derived-id :archived-preview-request owner scope request)
                       :fn-id owner :scope-path scope :target-path [request] :expression-kind "projection"
                       :projection-scope-path [] :projection-path [request] :value-present false}) scopes)})))


(defn replay
  [source plan {:keys [graph latest cuts births]} trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        rows (into {} (map (juxt :fn-id identity))
                   (filter #(and (= request (:slot-id %)) (pending (:id %)) (nil? (:type-override-fn-id %))) (:binding source)))
        birth (get births handler)]
    (when (and birth (= 2 (count rows)))
      (let [index (ordinary/index-target source plan)
            branch (get-in source [:branch 0 :id])
            stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                    :functions (group-by :fn-id (:fn-version source))}
            uses (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source)) branch)
            paths (request-paths (graph latest) (:by-id index))]
        (when (and (= (set (keys rows)) (set (keys (dissoc paths handler href))))
                   (= (ids/fn-id "web.ring-adapter" :ring-request-shape) (get-in index [:fields request :type-fn-id]))
                   (= extractors (set (map #(first (get-in index [:fns % :parent-ids])) (keys rows))))
                   (every? #(= paths (request-paths (graph %) (:by-id index))) (subseq cuts >= birth < latest)))
          (let [claims (mapv (partial claim index stamps uses rows) paths)]
            (when (and (every? #(= birth (get-in % [:stamp :change-revision])) claims)
                       (= 1 (count (set (map #(get-in % [:stamp :change-id]) claims)))))
              (ordinary/install-group
                source plan claims
                (fn [target]
                  (let [storage (assoc target :bindings (:by-id target))
                        compiled (compile/compile-stored (view/collect-frozen href target) href trusted)
                        public (get-in compiled [:analysis :public-input :routes [:request]])]
                    (and (= [:input-field true [[href []] [request]]]
                            ((juxt :kind :whole-bindable? :address) public))
                         (every? #(inputs/validate-row! storage %) (mapcat :reads claims)))))))))))))
