(ns graphden.input.offline-registry-mirror
  "Restore the local mirror arguments and its remote fetch specialization."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private store (ids/fn-id "app.registry" :mirror-store-package-version!))
(def ^:private remote (ids/fn-id "app.registry" :_mrp-store))
(def ^:private labels {store [:pkg-name :version :row :origin-url :origin]
                       remote [:pkg-name :version :origin :source]})


(defn- sites
  [idx graph uses original trusted id]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))
        links (into {} (map (juxt :from :source)) (:projections a))
        names (labels id)
        reads (original #(into {} (for [k names]
                                    [k (set (map (partial paths/terminal links uses id)
                                                 (:readers (routes/supplied-reader-ownership graph id k))))])))
        points (for [[k addresses] reads [[owner via] path] addresses]
                 (do (prove! (= owner id)) [[via path] k]))]
    (prove! (and (= :checked (:status a))
                 (= {:names names :accepted (set names)} (original #(surface/surface-names id graph)))
                 (= (count points) (count (into {} points)))
                 (= (if (= id store) [8 8 5 5 5] [9 9 5 2]) (mapv #(count (reads %)) names))))
    (into {} points)))


(defn- copies
  [idx ports]
  (for [row (vals (:by-id idx))
        [n edge] (map-indexed vector (:scope-path row))
        :let [id (get-in idx [:by-id edge :ref-fn-id])]
        :when (labels id)
        :let [via (:scope-path row)
              prefix (subvec via 0 (inc n))
              suffix (subvec via (inc n))
              target (:target-path row)
              field (if (seq suffix) (ports [suffix target]) (one target))]]
    (do (prove! (and (= remote id) (uuid? field)
                 (= ["projection" false] (mapv row [:expression-kind :value-present]))))
        [[(:fn-id row) prefix field] (dissoc row :author-id :author-label)])))


(defn- collapse
  [idx fields [[_ via field] rows]]
  (let [[row & others] (sort-by :id rows)
        source (one (:projection-path row))
        path (:projection-scope-path row)]
    (prove! (and (= [] path) (= (get-in idx [:fields field :name]) (get-in idx [:fields source :name]))
                 (apply = (map #(dissoc % :scope-path :target-path :id) rows))
                 (some #{field} (map fields (labels remote)))))
    {:move [row (assoc row :scope-path via :target-path [field])] :drop others}))


(defn- redundant?
  "A panel copy can disappear only when it reads the bound local value or the
   very same ancestor field already forwarded by the shared installation step."
  [idx fields moves [[_ via field] row]]
  (let [path (:projection-scope-path row)]
    (if (= via path)
      (and (some #{field} (map fields [:row :origin-url])) (= [field] (:projection-path row))
           (= "ref" (:expression-kind (paths/local-row idx remote field))))
      (and (= via (:scope-path row)) (seq path) (< (count path) (count via))
           (= path (subvec via 0 (count path)))
           (contains? moves [(get-in idx [:by-id (peek path) :ref-fn-id])
                             (subvec via (count path)) [field] (:projection-path row)])))))


(defn- proposal
  [idx graph uses original trusted]
  (let [base (sites idx graph uses original trusted store)
        child (sites idx graph uses original trusted remote)
        extra (apply dissoc child (keys base))
        source (one (set (for [[[_ target] k] extra :when (= :source k)] (one target))))
        fields (into {:source source} (for [k (labels store)] [k (paths/slot idx store (name k))]))
        ports (update-vals (merge base extra) fields)
        {local true outer false} (group-by #(empty? (:projection-scope-path (second %))) (copies idx ports))
        groups (reduce (fn [m [key row]] (update m key (fnil conj []) row)) {} local)
        moves (mapv (partial collapse idx fields) (sort-by key groups))
        moved (set (map #(mapv (second (:move %)) [:fn-id :scope-path :target-path :projection-path]) moves))
        input (get-in idx [:fns remote :input-type-fn-id])
        project (fn [id points]
                  (mapv (fn [[address k]] (paths/project id (fields k) address)) (sort-by key points)))]
    (prove! (and (= #{remote} (get-in graph [:children-by-fn store])) (empty? (get-in graph [:children-by-fn remote]))
                 (= [store] (get-in idx [:fns remote :parent-ids]))
                 (= (dissoc fields :source) (into {} (for [k (labels store)] [k (paths/slot idx remote (name k))])))
                 (= (select-keys base (keys child)) (apply dissoc child (keys extra)))
                 (= {:source 2 :pkg-name 1 :version 1} (frequencies (vals extra)))
                 (= "source" (get-in idx [:fields source :name]))
                 (= 100 (count local)) (= 96 (count outer))
                 (every? (partial redundant? idx fields moved) outer)))
    [{:changes [{:rows (project store base)}
                {:rows (project remote extra)
                 :member {:fn-id input :slot-id source :position 5 :id (ids/fn-slot-id input source)}}]
      :drop (sort-by :id (map second outer))
      :moves moves
      :callers (set (map ffirst (concat local outer)))}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations labels :labels labels :observe-at proposal :version-kind :mirror-source-version}))
