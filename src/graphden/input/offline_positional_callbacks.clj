(ns graphden.input.offline-positional-callbacks
  "Replay all residual ports of a proved archived unary callback argument."
  (:require
    [clojure.set :as set]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as projections]
    [graphden.input.offline-lexical-callbacks :as lexical]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]))


(defn- index-rows
  [rows]
  (into {} (map (juxt :id identity)) rows))


(defn- frozen-index
  [snapshot]
  {:fns (index-rows (:fn snapshot)) :fields (index-rows (:slot snapshot))
   :members (group-by :fn-id (:fn-slot snapshot))
   :bindings (group-by :fn-id (:input-binding snapshot))})


(defn- original-ports
  [graph owner writer]
  (let [[edge & others] (filter #(= writer (::bindings/origin (meta %))) (bindings/collect-bindings owner graph))]
    (when (and edge (empty? others) (= :ref (:kind edge)) (:is-fn edge) (not (:produces-callable? edge)))
      (when-let [{:keys [parameter readers positional]} (routes/callback-parameter-readers graph owner edge)]
        (when (and (every? #(or (= parameter (:name %)) (= parameter (positional (:slot-id %)))) readers)
                   (every? #(and (nil? (:item-id %)) (vector? (:uses %)) (vector? (:callbacks %))) readers))
          {:parameter parameter
           :readers (into #{} (map (fn [{:keys [slot-id] :as reader}]
                                     (let [source (get-in graph [:slot-map slot-id :source-slot-id])
                                           native (routes/native-reader-slots graph reader)]
                                       {:reader reader :primary? (= parameter (positional slot-id))
                                        :ports (cond-> #{slot-id} (native source) (conj source))})))
                          readers)})))))


(defn- scoped-reader
  [analysis edges list-uses [root prefix] {:keys [reader ports]} fields]
  (let [{:keys [fn-id uses callbacks]} reader
        [relative] (scoped/replay-address list-uses [uses []])
        path (into prefix relative)]
    (when (and (= fn-id (get-in analysis [:scopes path :fn-id]))
               (every? (fn [[_ _ target bid]]
                         (some #(edges [bid target [root (subvec path 0 %)]])
                               (range (inc (count prefix)) (inc (count path)))))
                       callbacks))
      (into #{}
            (mapcat (fn [port]
                      (let [address [[root path] [port]]
                            node (get-in analysis [:scopes path :bindings address])
                            [[source-root source-scope] source-path :as source] (get-in node [:reference :source])]
                        (if (and (= :projection (get-in node [:expression :kind]))
                                 (= root source-root) (= 1 (count source-path))
                                 (or (= [port] source-path)
                                     (= port (get-in fields [(first source-path) :source-slot-id])))
                                 (<= (count prefix) (count source-scope) (dec (count path)))
                                 (= source-scope (subvec path 0 (count source-scope))))
                          [address source]
                          [address]))))
            ports))))


(defn- projection
  [{:keys [id fn-id]} [_ prefix] [scope fields] [[_ path] target]]
  (let [local-path (subvec path (count prefix))]
    {:id (migration/derived-id :archived-unary-parameter id local-path target)
     :fn-id fn-id :scope-path local-path :target-path target :expression-kind "projection"
     :projection-scope-path (subvec (second scope) (count prefix)) :projection-path fields
     :value-present false}))


(defn- record-port
  "Recover a whole record address only when the callback routes cover exactly
   its declared direct leaves and keep their original names."
  [analysis sites]
  (when (and (seq sites) (every? #(= 2 (count (second (:target %)))) sites)
             (every? #(seq (:value-path %)) sites))
    (let [[[owner scope :as frame] [field]] (:target (first sites))
          port [frame [field]]
          value-parent (pop (:value-path (first sites)))
          record (descriptor/find-node (get-in analysis [:scopes scope :configured-contract]) [field])
          children (:fields record)
          routes (set (map (juxt :target :value-path) sites))
          expected (into #{} (map (fn [{:keys [id name]}] [[frame [field id]] (conj value-parent name)])) children)]
      (when (and (= owner (:fn-id analysis)) (uuid? field)
                 (seq children) (not-any? :fields children)
                 (= routes expected) (= (count routes) (count sites) (count children)))
        {:address port :type (:type record) :type-id (:type-id record)}))))


(defn- parameter-layout
  [analysis {:keys [parameters call-sites external-captures]}]
  (when (and (= 1 (count parameters)) (seq call-sites) (seq external-captures)
             (every? #(= parameters [(:parameter %)]) call-sites))
    (let [[site & sites] call-sites
          external-targets (set (map :target external-captures))]
      (if (and (empty? sites) (= [] (:value-path site)))
        {:primary (:target site) :ports external-targets :removed external-targets}
        (when-let [{:keys [address type type-id]} (record-port analysis call-sites)]
          (when (and (uuid? type-id) (= (count external-targets) (count external-captures)))
            (let [groups (group-by (fn [{[scope path] :target}] [scope (vec (butlast path))]) external-captures)
                  records (mapv #(record-port analysis %) (vals groups))]
              (when (every? #(= [type type-id] ((juxt :type :type-id) %)) records)
                {:primary address :ports (set (map :address records)) :removed external-targets}))))))))


(defn- proved-projections
  [{:keys [raw rows fields history original stamps list-uses occupied]} analysis edges
   {:keys [from to mode binding-id target-fn-id]}]
  (let [{:keys [fn-id slot-id] :as writer} (raw binding-id)
        stored (rows binding-id)
        closure (get-in analysis [:closures from])
        {:keys [primary ports removed]} (parameter-layout analysis closure)]
    (when (and writer (= :graph-callable mode) primary (seq ports)
               (nil? (:org-id writer)) (= target-fn-id (:ref-fn-id writer))
               (= [binding-id fn-id [] [slot-id] target-fn-id "ref"]
                  (mapv stored [:id :fn-id :scope-path :target-path :ref-fn-id :expression-kind])))
      (let [effective (get-in original [:binding-by-fn-slot [fn-id slot-id]])
            {:keys [parameter readers] :as evidence} (original-ports original fn-id effective)
            transport #(scoped-reader analysis edges list-uses to % fields)
            witnessed (mapv transport readers)
            primary-readers (filter (fn [[{:keys [primary?]} addresses]]
                                      (and primary? (contains? addresses primary)))
                                    (map vector readers witnessed))
            target (conj ports primary)
            stamp (ordinary/archived-writer-stamp stamps writer)]
        (when (and stamp (= (:parameters closure) [parameter]) (seq readers) (every? seq witnessed)
                   (= 1 (count primary-readers))
                   (= target (set/intersection target (into #{} cat witnessed)))
                   (every? #(some target %) witnessed)
                   (revisions/same-readers? history fn-id writer evidence original-ports))
          (let [rows (mapv (partial projection writer (first from) primary) (sort ports))]
            (when (not-any? (comp occupied (juxt :fn-id :scope-path :target-path)) rows)
              {:rows rows :from from :stamp stamp :primary primary :targets ports :removed removed})))))))


(defn- callback-abis
  ([analysis] (callback-abis analysis #{}))
  ([analysis restored-readers]
   (update-vals (:closures analysis)
                #(cond-> (select-keys % [:parameters :call-sites :callable-type])
                   (and (seq restored-readers) (seq (:call-sites %)))
                   (update :call-sites (fn [sites] (filterv (complement (comp restored-readers :target)) sites)))))))


(defn- no-captured-reader-left?
  [analysis addresses]
  (not-any? addresses (mapcat (comp (partial map :target) :external-captures) (vals (:closures analysis)))))


(defn- same-public-inputs?
  [graph root analysis]
  (let [names (into #{} (map :name) (get-in analysis [:public-input :root :fields]))]
    (or (= names (:accepted (surface/surface-names root graph)))
        (= (into #{} (map (juxt :ext-name :slot-id)) (surface/surface-entries root graph))
           (into #{} (keep (fn [[path {:keys [kind address]}]]
                             (when (= :input-field kind)
                               [(peek path) (peek (second address))])))
                 (get-in analysis [:public-input :routes]))))))


(defn- verify
  [graph root before after claims]
  (let [targets (into #{} (mapcat :removed) claims)]
    (and (= :checked (:status before) (:status after))
         (= (:dependencies before) (:dependencies after))
         ;; A proved positional read may also have been exposed to an outer
         ;; callback. It now receives the argument from its checked projection.
         (= (callback-abis before targets) (callback-abis after))
         (lexical/surviving-leaves-match? before after targets)
         (same-public-inputs? graph root after)
         (no-captured-reader-left? after targets)
         (every? (fn [{:keys [from primary targets]}]
                   (and (= [] (get-in after [:closures from :external-captures]))
                        (every? (fn [[[_ path] :as address]]
                                  (= {:kind :projection :scope (first primary) :path (second primary)}
                                     (get-in after [:scopes path :bindings address :expression])))
                                targets)))
                 claims))))


(defn- distinct-projections
  [claims]
  ;; Many mounted occurrences can prove the same physical writer and stamp.
  ;; Retain every occurrence for verification and write that projection once.
  (let [writes (into [] (distinct) (for [{:keys [rows stamp]} claims row rows] [stamp row]))
        rows (mapv second writes)]
    (when (and (seq rows) (= (count rows)
                            (count (set (map :id rows)))
                            (count (set (map (juxt :fn-id :scope-path :target-path) rows)))))
      writes)))


(defn- replay-root
  [source plan history trusted root]
  (let [original ((:graph history) (:latest history))
        target (migration/target-snapshot source plan)
        rows (index-rows (:input-binding target))
        branch (get-in source [:branch 0 :id])
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        environment {:raw (index-rows (:binding source)) :rows rows :fields (index-rows (:slot target))
                     :history history :original original
                     :stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                              :functions (group-by :fn-id (:fn-version source))}
                     :occupied (into #{} (map (juxt :fn-id :scope-path :target-path)) (vals rows))
                     :list-uses (scoped/list-uses source rows lists branch)}
        analyze #(:analysis (compile/analyze-stored (view/collect-frozen root (frozen-index %)) root trusted))
        before (analyze target)
        edges (set (map (juxt :binding-id :target-fn-id :to) (:dependencies before)))
        claims (keep (partial proved-projections environment before edges) (:dependencies before))]
    (if-let [writes (distinct-projections claims)]
      (let [candidate (reduce (fn [p [stamp group]]
                                (projections/install-projections p target (mapv second group) [stamp]))
                              plan (sort-by (comp :id key) (group-by first writes)))
            after (analyze (migration/target-snapshot source candidate))]
        (if (verify original root before after claims)
          (assoc-in candidate [:mapping :positional-callback-captures root] (set (map :from claims)))
          plan))
      plan)))


(defn replay
  "Replay only complete physical reader cohorts of mounted positional callbacks."
  [source plan history trusted roots]
  (if (and (:graph history) (seq roots))
    (reduce (fn [current root]
              (try (replay-root source current history trusted root)
                   (catch clojure.lang.ExceptionInfo error
                     (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                       current
                       (throw error)))))
            plan (sort roots))
    plan))
