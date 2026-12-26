(ns graphden.input.offline-method-captures
  "Restore optional lexical arguments of a mounted dictionary callback."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- source-address
  [links address]
  (loop [at address seen #{}]
    (when-not (seen at)
      (if-let [source (links at)]
        (recur source (conj seen at))
        at))))


(defn- capture-selector
  [fields analysis links lists {:keys [fn-id ref-fn-id id scope-path]} site]
  (let [[local path] (scoped/replay-address lists [(:uses site) [(:slot-id site)]])
        via (into scope-path local)
        at [[fn-id via] path]
        [[owner source] target :as address] (source-address links at)
        binding (get-in analysis [:scopes source :bindings address])
        local-owner (get-in analysis [:scopes source :fn-id])
        field (fields (first target))
        native (fields (first path))]
    (when (and (= id (first local)) (= fn-id owner) (nil? (:item-id site))
               (= (:fn-id site) (get-in analysis [:scopes via :fn-id]))
               (= ref-fn-id (:origin-fn-id binding))
               (or (and (= target path) (:host-selector? binding))
                   (and (uuid? local-owner) (= target [(ids/slot-id local-owner (:name site))])
                        (= (name (:name site)) (:name field) (:name native))
                        (= false (:required field) (:required native))
                        (= (:type-fn-id field) (:type-fn-id native))))
               (= callback/selector-id (get-in binding [:expression :fn-id])))
      [(str (:binding-id binding)) (first target)])))


(defn capture-selectors
  "Keep the callback keys and the direct-call anchors unchanged. Only a
   physical-key-first selector with a nil fallback can inherit the field."
  [row selected slot label source]
  (let [encoded (get-in row [:constraint 2])
        matches (filter #(selected (first %)) encoded)
        expected [["uuid" (str slot)] ["keyword" (name label)] nil]]
    (when (and (callback/packed? row) (seq selected) (not (contains? selected nil))
               (= (count selected) (count matches)) (= selected (set (map first matches)))
               (every? #(and (= 5 (count %)) (= expected (subvec % 1 4)) (string? (peek %))) matches))
      (:constraint (callback/pack row (mapv #(if (selected (first %)) (assoc % 3 [0 (str source)]) %) encoded))))))


(defn- restored-input
  [{:keys [graph target list-paths member-events]} caller handler writer analysis entry stamp]
  (let [{slot :slot-id label :ext-name} entry
        sites (routes/captured-readers graph caller label)
        links (into {} (map (juxt :from :source)) (:projections analysis))
        claims (mapv (partial capture-selector (:fields target) analysis links @list-paths writer) sites)
        selected (set (map first claims))
        [source & others] (distinct (map second claims))
        row (get-in target [:fns handler])
        input (:input-type-fn-id row)
        members (get-in target [:members input])
        member (when (uuid? source) (ids/fn-slot-id input source))]
    (when (and (seq sites) member (empty? others) (every? some? selected)
               (every? #(and (= slot (:slot-id %)) (= label (:name %))
                             (= [[caller (first (:target-path writer)) handler (:id writer)]] (:callbacks %))) sites)
               (= (name label) (get-in target [:fields slot :name]))
               (false? (get-in target [:fields slot :required]))
               (not-any? #(= source (:slot-id %)) members) (not (member-events member)))
      (when (callback/packed? row)
        {:selected selected :slot slot :label label :source source
         :frame {:input input :owner handler :events [stamp]
                 :members [{:id member :fn-id input :slot-id source :input-default {:value nil}
                            :position (inc (reduce max -1 (map :position members)))}]}}))))


(defn- inherited-versions
  [versions {:keys [selected slot label source]}]
  (let [changes (mapv #(capture-selectors % selected slot label source) versions)]
    (when (every? some? changes)
      (zipmap (map :id versions) changes))))


(defn- proposal
  [{:keys [graph target projected] :as ctx} {:keys [analyze add-frame]} versions]
  (let [[stamp :as history] (sort-by :created-at versions)
        handler (:fn-id stamp)
        [[id caller] & others] (callback/entries stamp)
        writer (get-in target [:by-id id])
        [entry & extra] (when (and caller (empty? others) (get-in graph [:fn-map caller]))
                          (surface/public-free-entries caller graph))
        event (last (sort-by :created-at (projected id)))
        change (juxt :branch-id :change-id :change-revision :created-at :author-id :author-label)]
    (when (and entry (empty? extra) (:captured? entry) (:optional? entry) (= handler (:via entry))
               (= caller (:fn-id writer)) (= handler (:ref-fn-id writer)) (seq (:scope-path writer))
               (= (:constraint (last history)) (get-in target [:fns handler :constraint]))
               (= (:scope-path writer) (:scope-path event)) (= (change event) (change stamp)))
      (when-let [analysis (analyze target caller)]
        (when-let [proof (restored-input ctx caller handler writer analysis entry stamp)]
          (when-let [updates (inherited-versions history proof)]
            (let [member (:frame proof)
                  trial (-> (add-frame target member)
                            (assoc-in [:fns handler :constraint] (updates (:id (last history)))))
                  labels (public/labels caller {(:source proof) (:ext-name entry)} (analyze trial caller))]
              (when (and (= 1 (count labels))
                         (= (conj (:scope-path writer) id) (:scope-path (first labels)))
                         (not (projected (:id (first labels)))))
                (let [label {:owner caller :adapter-stamps {(:id (first labels)) stamp} :routes labels}
                      final (add-frame trial label)
                      fields (get-in (analyze final caller) [:public-input :root :fields])]
                  (when (and (= [[(:ext-name entry) false]] (mapv (juxt :name :required) fields))
                             (= (mapv :ext-name (surface/public-free-entries handler graph))
                                (mapv :name (get-in (analyze final handler) [:public-input :root :fields]))))
                    {:owner handler :constraint (updates (:id (last history))) :updates updates
                     :frames [member label]}))))))))))


(defn replay
  "Restore the outer input at the method's own activation. A later
   callback revision must prove the same anchored reads independently."
  [{:keys [target] :as ctx} plan {:keys [install] :as operations}]
  (let [groups (group-by :fn-id (get-in plan [:additions :fn-version]))
        proposals (keep (partial proposal ctx operations)
                        (filter #(every? callback/packed? %) (map groups (sort (keys groups)))))
        revise (fn [rows changes]
                 (mapv (fn [{:keys [id] :as row}]
                         (if-let [constraint (changes id)] (assoc row :constraint constraint) row)) rows))]
    (if (seq proposals)
      (-> (install target plan (mapcat :frames proposals) [])
          (update-in [:changes :fn] revise (into {} (map (juxt :owner :constraint)) proposals))
          (update-in [:additions :fn-version] revise (into {} (mapcat :updates) proposals)))
      plan)))
