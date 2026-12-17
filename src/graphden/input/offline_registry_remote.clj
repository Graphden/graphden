(ns graphden.input.offline-registry-remote
  "Share the remote version selector's package, source and version constraint."
  (:refer-clojure :exclude [selector])
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.compile :as compile]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private remote (registry :resolve-remote-version))
(def ^:private install (registry :_inst-remote-version))
(def ^:private pick (registry :_anon-3ca3d6de1abba2be))
(def ^:private selector (registry :semver-pick))


(defn- selection
  [idx graph uses original trusted]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen remote idx) remote trusted))
        links (into {} (map (juxt :from :source)) (:projections a))
        sites (fn [k]
                (set (for [r (original #(:readers (routes/supplied-reader-ownership graph remote k)))
                           :let [[[id via] target] (paths/terminal links uses remote r)]]
                       (do (prove! (= remote id)) [via target]))))
        spec (paths/slot idx remote "spec")
        arg (paths/slot idx pick "spec")
        reads (disj (sites :spec) [[] [spec]])
        [via target :as nested] (one (filter #(= pick (get-in idx [:by-id (second (first %)) :ref-fn-id])) reads))
        inherited (one (filter #(= [arg] (:projection-path %)) (get-in idx [:bindings selector])))
        adapter (get-in idx [:by-id (peek (:scope-path inherited))])
        versions (paths/local-row idx pick (paths/slot idx pick "versions"))]
    (prove! (and (= :checked (:status a)) (= [selector] (get-in idx [:fns pick :parent-ids]))
                 (= (registry :_rrv-remote-versions) (:ref-fn-id versions))
                 (= (ids/fn-id "core.collections" :get) (:ref-fn-id adapter))
                 (= "default" (get-in idx [:fields (one (:target-path inherited)) :name]))
                 (= target (:target-path adapter))
                 (= 4 (count reads)) (= 4 (count via))
                 (= (subvec via 2) (:scope-path adapter))))
    {:spec spec :reads (conj (disj reads nested) [(subvec via 0 2) [arg]]) :sources (sites :source)}))


(defn- copies
  [idx spec reads]
  (let [rows (for [row (vals (:by-id idx))
                   :when (= [spec] (:projection-path row))
                   [n edge] (map-indexed vector (:scope-path row))
                   :when (= install (get-in idx [:by-id edge :ref-fn-id]))
                   :let [via (subvec (:scope-path row) 0 (inc n))]]
               (do (prove! (callback/exact-projection-fallback? via [spec] row))
                   [[(:fn-id row) via] [(subvec (:scope-path row) (inc n)) (:target-path row)]
                    (dissoc row :author-id :author-label)]))
        groups (group-by first rows)]
    (prove! (and (= 4 (count groups)) (= 16 (count rows))
                 (every? #(= reads (set (map second %))) (vals groups))))
    (mapv last rows)))


(defn- proposal
  [idx graph uses original trusted]
  (let [{:keys [spec reads sources]} (selection idx graph uses original trusted)
        outer (copies idx spec reads)
        source (paths/slot idx install "source")
        package (paths/slot idx install "pkg-name")
        local (filter #(#{[source] [package]} (:projection-path %)) (get-in idx [:bindings install]))
        address (juxt :scope-path :target-path)
        name-read (one (filter #(= [package] (:projection-path %)) local))
        input (get-in idx [:fns remote :input-type-fn-id])
        member (fn [id position]
                 {:fn-id input :slot-id id :position position :id (ids/fn-slot-id input id)})]
    (prove! (and (= #{install} (get-in graph [:children-by-fn remote]))
                 (= 6 (count local)) (= 5 (count sources))
                 (= sources (set (map address (remove #{name-read} local))))
                 (= [package] (:target-path name-read))
                 (every? #(callback/exact-projection-fallback? [] (:projection-path %) %) local)))
    [{:drop (sort-by :id (concat outer (map #(dissoc % :author-id :author-label) local)))
      :callers (conj (set (map :fn-id outer)) install)
      :changes [{:member (member source 3) :rows (mapv #(paths/project remote source %) (sort sources))}
                {:member (member package 4) :rows [(paths/project remote package (address name-read))]}
                {:rows (mapv #(paths/project remote spec %) (sort reads))}]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {pick true} :companions {remote true}
                   :labels {pick [:versions :spec] remote [:spec :source :pkg-name]}
                   :observe-at proposal :version-kind :remote-version-input}))
