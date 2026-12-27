(ns graphden.input.archived-alias-reads
  "Replay explicit, versioned alias precedence at an inherited reader."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]))


(def ^:private tag :graphden.input/alias-reader-precedence-v1)


(defn declaration
  "Store the exact reader pairs proved by a package migration."
  [replacements]
  [tag (mapv (fn [[replacement original]] [(str replacement) (str original)])
             (sort-by key replacements))])


(defn precedence?
  "Identify a declaration whose original readers have individual priorities."
  [receipt]
  (and (vector? receipt) (= 2 (count receipt)) (= tag (first receipt))))


(defn- recorded?
  [fns owner replacement original]
  (let [receipt (get-in fns [owner :constraint])]
    (when (precedence? receipt)
      (let [pairs (second receipt)]
        (and (vector? pairs) (<= 1 (count pairs) 32)
             (= [[(str replacement) (str original)]]
                (filterv #(and (vector? %) (= (str replacement) (first %))) pairs)))))))


(defn- archived-projection?
  [{:keys [bindings]} path {:keys [id origin-fn-id origin-use-path target-path] :as actual}]
  (let [{:keys [scope-path projection-path] :as original} (some-> (bindings id) rows/normalize)]
    (and (uuid? id) (uuid? origin-fn-id) (vector? origin-use-path) (vector? scope-path)
         (= path (into origin-use-path scope-path))
         (= [id origin-fn-id "projection" false target-path]
            ((juxt :id :fn-id :expression-kind :value-present :target-path) original))
         (= "projection" (:expression-kind actual)) (= 1 (count target-path) (count projection-path))
         (= [] (:projection-scope-path original))
         (not-any? some? (map original [:resolver-fn-id :ref-fn-id :required :terminal :public-name :type-override-fn-id])))))


(defn- replaced
  [ctx path [replacement original & additional]]
  (let [candidate-scope (:origin-use-path replacement)
        original-scope (:origin-use-path original)]
    (when (and replacement original (empty? additional)
               (archived-projection? ctx path replacement) (archived-projection? ctx path original)
               (< (count candidate-scope) (count original-scope))
               (= candidate-scope (subvec original-scope 0 (count candidate-scope)))
               (recorded? (:fns ctx) (:origin-fn-id replacement) (:id replacement) (:id original)))
      (:id original))))


(defn- forwarded-omission
  [{:keys [bindings]} [owner path] local]
  (when (and (seq path) (some #(and (:public-root %) (= "projection" (:expression-kind %))) local))
    (let [id (migration/derived-id :archived-child-code-attrs (peek path))
          original (some-> (bindings id) rows/normalize)
          field (:target-path original)
          [omission] (filter #(= id (:id %)) local)
          [forward & more] (filter #(and (= field (:target-path %)) (not= id (:id %))
                                         (rows/occupied? %)) local)
          source (:projection-scope-path forward)
          label (when (and (vector? source) (seq source))
                  (bindings (migration/derived-id :method-option owner source field)))]
      (when (and original omission forward (empty? more) label
                 (= [id "value" true nil] (mapv original [:id :expression-kind :value-present :value]))
                 (= (:fn-id original) (:origin-fn-id omission))
                 (= path (into (:origin-use-path omission) (:scope-path original)))
                 (= 2 (count (:scope-path original)))
                 (not-any? some? (map original [:resolver-fn-id :required :terminal :type-override-fn-id :public-name]))
                 (= [owner source field true "attrs"] (mapv label [:fn-id :scope-path :target-path :public-root :public-name]))
                 (< (count source) (count path)) (= source (subvec path 0 (count source)))
                 (= [owner [] true "projection" field] (mapv forward [:origin-fn-id :origin-use-path :public-root
                                                                      :expression-kind :projection-path]))
                 (= (:id forward) (migration/derived-id :method-capture owner path field id)))
        id))))


(defn- namespace-omission
  [{:keys [bindings]} [owner path] local]
  (when (and (seq path) (next local) (some #(and (= "value" (:expression-kind %)) (:value-present %) (nil? (:value %))) local))
    (some (fn [{:keys [id origin-fn-id origin-use-path target-path] :as row}]
            (when (and (= "value" (:expression-kind row)) (:value-present row) (nil? (:value row)))
              (let [raw (some-> (bindings id) rows/normalize)
                    slot (first target-path)
                    replacement (migration/derived-id :exposed-lookup-default owner path slot id)
                    peers (filter #(= target-path (:target-path %)) local)
                    forward (some #(when (not= id (:id %)) %) peers)
                    origin (:origin-fn-id forward)
                    prefix (:origin-use-path forward)
                    stored (some-> (bindings (:id forward)) rows/normalize)]
                (when (and raw forward (= 2 (count peers)) (= [slot] target-path)
                           (= origin-fn-id (:fn-id raw)) (= path (into origin-use-path (:scope-path raw)))
                           (= id (migration/derived-id :archived-ns-path-default origin-fn-id (:scope-path raw) slot))
                           (not-any? some? (map raw [:required :terminal :resolver-fn-id :type-override-fn-id :public-name]))
                           (or (and (= replacement (:id forward))
                                    (= [owner [] true] (mapv forward [:origin-fn-id :origin-use-path :public-root]))
                                    (or (= "default" (:public-name forward))
                                        (and (= "projection" (:expression-kind forward))
                                             (= target-path (:projection-path forward)))))
                               (and stored (not (:public-root forward)) (vector? prefix)
                                    (= "projection" (:expression-kind forward))
                                    (= [origin [] target-path target-path]
                                       (mapv stored [:fn-id :projection-scope-path :projection-path :target-path]))
                                    (= path (into prefix (:scope-path stored)))
                                    (= (:id forward) (migration/derived-id :forwarded-lookup-default origin (:scope-path stored) slot id)))))
                  id)))) local)))


(defn with-precedence
  "Replace the single inherited projection identified by the owning declaration."
  [ctx [_ path :as scope] local]
  (if-let [omission (or (forwarded-omission ctx scope local) (namespace-omission ctx scope local))]
    (filterv #(not= omission (:id %)) local)
    (if (some (fn [{:keys [origin-fn-id]}]
                (let [receipt (get-in ctx [:fns origin-fn-id :constraint])]
                  (and (vector? receipt) (= tag (first receipt))))) local)
      (let [occupied (group-by :target-path (filter rows/occupied? local))
            removed (into #{} (keep (fn [[_ [first-row second-row :as alternatives]]]
                                      (when (= 2 (count alternatives))
                                        (or (replaced ctx path alternatives)
                                            (replaced ctx path [second-row first-row]))))) occupied)]
        (if (seq removed) (filterv #(not (removed (:id %))) local) local))
      local)))


(defn effective-stored-rows
  "Apply the same generated namespace omission rule before rebasing
   inherited rows. An authored nil still occupies its address."
  [ctx owner bindings]
  (if (and (some #(and (= owner (:fn-id %)) (= "projection" (:expression-kind %))) bindings)
           (some #(and (not= owner (:fn-id %)) (:value-present %) (nil? (:value %))) bindings))
    (mapcat (fn [[[scope _] peers]]
              (if (and (= 2 (count peers)) (some #(= owner (:fn-id %)) peers)
                       (some #(not= owner (:fn-id %)) peers))
                (let [local (mapv #(assoc % :origin-fn-id (:fn-id %) :origin-use-path []) peers)
                      omitted (namespace-omission ctx [owner scope] local)]
                  (remove #(= omitted (:id %)) peers))
                peers))
            (group-by (juxt :scope-path :target-path) bindings))
    bindings))
