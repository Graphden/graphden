(ns graphden.input.archived-alias-reads
  "Replay explicit, versioned alias precedence at an inherited reader."
  (:require
    [graphden.input.rows :as rows]))


(def ^:private tag :graphden.input/alias-reader-precedence-v1)


(defn declaration
  "Store the exact reader pairs declared by the input contract."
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


(defn with-precedence
  "Replace the single inherited projection identified by the owning declaration."
  [ctx [_ path :as scope] local]
  (if (some (fn [{:keys [origin-fn-id]}]
              (let [receipt (get-in ctx [:fns origin-fn-id :constraint])]
                (and (vector? receipt) (= tag (first receipt))))) local)
    (let [occupied (group-by :target-path (filter rows/occupied? local))
          removed (into #{} (keep (fn [[_ [first-row second-row :as alternatives]]]
                                    (when (= 2 (count alternatives))
                                      (or (replaced ctx path alternatives)
                                          (replaced ctx path [second-row first-row]))))) occupied)]
      (if (seq removed) (filterv #(not (removed (:id %))) local) local))
    local))
