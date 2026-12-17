(ns graphden.input.offline-parsed-captures
  "Prove the source cell of parser reads across the original public call sites."
  (:require
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-callable-entries :as entries]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-reader-writers :as writers]))


(defn- entry-graph
  [{:keys [namespace-paths] :as graph}]
  (let [named (update graph :fn-map update-vals
                      #(update % :namespace-id (fn [id] (get namespace-paths id id))))]
    (assoc named ::writers/incoming (delay (writers/incoming-uses named)))))


(defn list-entry-readers
  "Index a lexical owner's original reads only when all its named callers
   preserve their origins through the same single list-value occurrence."
  [prepared root owner caller latest]
  (let [index (memoize entry-graph)
        coverage #(entries/callable-entry-coverage prepared owner (index %))
        original (coverage latest)
        [site] (:contexts original)]
    (when (and (:complete? original) (= 1 (count (:contexts original)))
               (= [caller :value :native-list] ((juxt :owner :mode :entry-kind) site))
               (uuid? (:list-item-id site)))
      (memoize
        (fn [source]
          (when (= original (coverage source))
            (let [graph (index source)
                  frames (entries/named-value-frames prepared owner graph)
                  trace (routes/forwarding-origin-index graph owner {})
                  origins (group-by (comp :binding-id :origin) (:reads trace))]
              (when (and (:complete? trace)
                         (some (fn [[entry path]] (and (= root entry) (= (:list-item-id site) (peek path)))) frames))
                (let [profiles (mapv #(routes/named-allocation-profiles graph owner [%]) frames)]
                  (when (every? seq profiles)
                    {:origins origins :profiles (into [] cat profiles)}))))))))))


(defn stable-list-writer-readers
  "Check the writer's exact reader identities in the owning frame and every
   archived named caller profile."
  [evidence graph owner binding]
  (when-let [{:keys [origins profiles]} (evidence graph)]
    (let [origin [:writer owner (:id binding) [] []]
          actual #(= origin ((juxt :kind :fn-id :binding-id :uses :callbacks) %))
          readers (into #{} (keep #(when (actual (:origin %)) (:reader %))) (get origins (:id binding)))]
      (when (and (seq readers)
                 (every? #(and (seq (:uses %)) (empty? (:callbacks %))) readers)
                 (every? (fn [{:keys [origins]}]
                           (= readers (into #{} (keep (fn [[reader source]] (when (actual source) reader))) origins)))
                         profiles))
        readers))))


(defn- owned-readers
  [graph owner binding]
  (let [trace (routes/reference-reader-index graph owner binding {})
        origin [:writer owner (:id binding) [] []]]
    (when (:complete? trace)
      (into #{} (keep (fn [{:keys [reader] found :origin}]
                        (when (= origin ((juxt :kind :fn-id :binding-id :uses :callbacks) found))
                          reader))) (:reads trace)))))


(defn- every-entry?
  [prepared graph owner binding readers]
  (let [frames (entries/named-value-frames prepared owner graph)
        expected [:writer owner (:id binding) [] []]
        writer? (fn [origin] (= expected ((juxt :kind :fn-id :binding-id :uses :callbacks) origin)))]
    (and (seq frames)
         (every? (fn [frame]
                   (let [profiles (routes/named-allocation-profiles graph owner [frame])]
                     (and (seq profiles)
                          (every? (fn [{:keys [origins]}]
                                    (= readers (into #{} (keep (fn [[reader origin]] (when (writer? origin) reader))) origins)))
                                  profiles))))
                 frames))))


(defn reader-proof
  "Return a cached predicate for readers whose original writer is re-selected
   at every named entry and every visible revision. Profiles must resolve each
   reachable read, including aliases and callback arguments, from original rows."
  [prepared history]
  (let [indexed (memoize entry-graph)]
    (memoize
      (fn [owner binding readers]
        (and prepared (seq readers) (= owner (:fn-id binding)) (uuid? (:ref-fn-id binding))
             (revisions/same-readers?
               (deref history) owner binding readers
               (fn [original owner binding]
                 (let [graph (indexed original)]
                   (when (and (= "parsed" (get-in graph [:slot-map (:slot-id binding) :name]))
                              (= readers (owned-readers graph owner binding))
                              (every-entry? prepared graph owner binding readers))
                     readers)))))))))
