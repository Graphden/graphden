(ns graphden.input.offline-action-frames
  "Restore public inputs around a verified local capture."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths :refer [prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- public-reads
  [graph owner analysis uses ports {:keys [captured? ext-name slot-id]}]
  (let [sites (if captured?
                (routes/captured-readers graph owner ext-name)
                (:readers (routes/supplied-reader-ownership graph owner ext-name)))
        links (into {} (map (juxt :from :source)) (:projections analysis))
        terminals (set (map (partial aliases/terminal links uses owner) sites))
        routes (filter #(and (= :input-field (:kind %)) (= ext-name (:name %)))
                       (vals (get-in analysis [:public-input :routes])))
        port (get ports ext-name slot-id)]
    (prove! (and (seq terminals) (= (count routes) (count terminals)) (every? :whole-bindable? routes)
                 (= terminals (set (map :address routes)))))
    [port (mapv (fn [[[_ via] path]] (paths/project owner port [via path])) (sort terminals))]))


(defn frame
  [{:keys [timeline installed original graph target root member-events projected origins list-paths] :as ctx}
   {:keys [closure analyze add-frame]} id capture ports expected]
  (let [owner (get-in target [:by-id id :fn-id])
        nodes (closure owner)
        stamp (last (sort-by (juxt :created-at :id) (revisions/closure-events ctx nodes)))]
    (prove! (and (installed owner) (migration/same-edn? (installed owner) (original owner))
                 (seq nodes) (uuid? (:change-id stamp)) (revisions/single-root-event root [stamp])))
    (let [before ((:graph @timeline) (:created-at stamp))
          {:keys [input] :as base} (capture ctx before id)
          a (analyze (add-frame target base) owner)
          entries (surface/public-free-entries owner before)
          reads (mapv (partial public-reads before owner a @list-paths ports) entries)
          members (into (:members base)
                        (map-indexed (fn [n [port]]
                                       {:id (ids/fn-slot-id input port) :fn-id input :slot-id port :position (+ 1 (:position (first (:members base))) n)}) reads))
          rows (into (:routes base) (mapcat second) reads)
          names (mapv (juxt :ext-name (comp not :optional?)) entries)]
      (prove! (and (= :checked (:status a)) (= entries (surface/public-free-entries owner graph))
                   (= (set (map first names)) expected)
                   (= (count members) (count (set (map :id members))))
                   (= (count rows) (count (set (map :id rows))))
                   (not-any? (comp member-events :id) members)
                   (not-any? #(or (projected (:id %)) (origins [[owner (:scope-path %)] (:target-path %)])) rows)))
      (assoc base :members members :routes rows :events [stamp] :expected names
             :adapter-stamps (zipmap (map :id rows) (repeat stamp))))))


(defn checked-plan
  [target plan {:keys [install analyze resolve-plan]} frames issues]
  (let [result (install target plan frames issues)
        after (:target (resolve-plan result))]
    (when (and after (every? (fn [{:keys [owner expected]}]
                               (let [a (analyze after owner)]
                                 (and (= :checked (:status a))
                                      (= expected (mapv (juxt :name :required-now?) (get-in a [:public-input :root :fields]))))))
                             frames))
      result)))
