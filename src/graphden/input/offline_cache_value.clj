(ns graphden.input.offline-cache-value
  "Reconnect the cache's two writes to the response that the store returns."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as projections]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private store (ids/fn-id "web.http" :_fresh-with-maybe-store))
(def ^:private put (ids/fn-id "web.http" :response-cache-put-if!))
(def ^:private response (ids/fn-id "web.http" :_fresh-response))
(def ^:private value-field (ids/slot-id put :value))
(def ^:private assoc-field (ids/slot-id (ids/fn-id "core.collections" :assoc) :value))
(def ^:private stores (set (map (partial ids/fn-id "web.http") [:_cache-store-into-current :_cache-store-fresh])))


(defn- readers
  [graph owner writer]
  (let [entries (surface/surface-entries owner graph)
        names (sort (:accepted (surface/surface-names owner graph)))
        capture (fn [arguments]
                  (let [supplied (surface/translate-arguments entries arguments)
                        trace (routes/reference-reader-index graph owner writer supplied)]
                    (when (:complete? trace)
                      (into #{} (map :reader) (:reads trace)))))
        omitted (capture {})]
    (when (and (= 3 (count omitted))
               (every? (comp empty? :callbacks) omitted)
               (= omitted (capture (zipmap names (repeat nil)))
                  (capture (zipmap names (repeatedly #(Object.))))))
      omitted)))


(defn- destinations
  [source emitted branch selected]
  (let [[returned & others] (filter :item-id selected)
        operand (emitted (:item-id returned))
        writes (remove :item-id selected)
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        list-paths (scoped/list-uses source emitted lists branch)]
    (when (and returned (empty? others) (= [store put value-field [] 1]
                                           (mapv returned [:fn-id :item-owner :slot-id :uses :item-position]))
               (= [put "projection" [] [value-field]]
                  (mapv operand [:fn-id :expression-kind :projection-scope-path :projection-path]))
               (= stores (set (map :fn-id writes)))
               (every? #(= assoc-field (:slot-id %)) writes))
      (into {} (map (fn [{:keys [fn-id uses]}]
                      [fn-id (scoped/replay-address list-paths [uses [assoc-field]])])) writes))))


(defn- checked?
  [source plan trusted targets]
  (let [index (ordinary/index-target source plan)
        analysis (:analysis (compile/compile-stored (view/collect-frozen store index) store trusted))
        projected (into {} (map (juxt :from :source)) (:projections analysis))
        value [[store []] [value-field]]]
    (and (= :checked (:status analysis))
         (every? (fn [[reader [scope path]]]
                   (let [node (get-in analysis [:scopes scope])
                         field (some #(when (= assoc-field (:id %)) %) (get-in node [:configured-contract :fields]))]
                     (and (= reader (:fn-id node))
                          (types/record-type? (:type field))
                          (= #{:status :headers :body} (set (keys (:type field))))
                          (= value (projected [[store scope] path])))))
                 targets))))


(defn- recover
  [source plan history trusted graph writer]
  (let [id (:id writer)
        branch (get-in source [:branch 0 :id])
        stamps {:branch branch :writers {id (filterv #(= id (:binding-id %)) (:binding-version source))}
                :functions {store (filterv #(= store (:fn-id %)) (:fn-version source))}}
        stamp (ordinary/archived-writer-stamp stamps writer)
        target (migration/target-snapshot (select-keys source [:input-binding :input-binding-version])
                                          (update-vals (select-keys plan [:changes :additions])
                                                       #(select-keys % [:input-binding :input-binding-version])))
        emitted (into {} (map (juxt :id identity)) (:input-binding target))
        value (emitted id)]
    (when (and stamp (= [store [] [value-field] "ref" response]
                        (mapv value [:fn-id :scope-path :target-path :expression-kind :ref-fn-id])))
      (when-let [selected (readers graph store writer)]
        (when-let [targets (destinations source emitted branch selected)]
          (when (revisions/same-readers? history store writer selected readers)
            (let [rows (mapv (fn [[scope path]]
                               {:id (migration/derived-id :archived-cache-value id scope path)
                                :fn-id store :scope-path scope :target-path path :expression-kind "projection"
                                :projection-scope-path [] :projection-path [value-field] :value-present false})
                             (sort (vals targets)))
                  candidate (projections/install-projections plan target rows [stamp])]
              (when (and (not (identical? plan candidate)) (checked? source candidate trusted targets))
                candidate))))))))


(defn replay
  "Use the same archived response for a cache write and the returned value."
  [source plan history trusted]
  (if-let [original (:graph history)]
    (let [graph (original (:latest history))
          writer (get-in graph [:binding-by-fn-slot [store value-field]])]
      (if (= response (:ref-fn-id writer))
        (try (or (recover source plan history trusted graph writer) plan)
             (catch clojure.lang.ExceptionInfo error
               (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                 plan
                 (throw error))))
        plan))
    plan))
