(ns graphden.test-infra.input-module
  "Install local test declarations through the structured package reader and writer."
  (:require
    [graphden.executor.composition.core :as composition]
    [graphden.input.module :as module]
    [graphden.input.read-view :as view]
    [graphden.input.rows :as rows]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.registry-module :as registry]
    [graphden.packages.structured-module :as structured]
    [graphden.storage.graph-writer :as writer]
    [graphden.tenancy.context :as tenancy]))


(defn- dependencies
  [storage definitions names]
  (let [roots (into #{} (comp (mapcat #(concat (:parents %) [(:parent %)]
                                               (filter qualified-keyword?
                                                       (tree-seq coll? seq (select-keys % [:input :return-type :configure])))
                                               (keep (fn [form]
                                                       (when (and (vector? form) (= :ref (first form)))
                                                         (second form)))
                                                     (tree-seq coll? seq (:bind %)))))
                              (keep names))
                    definitions)]
    (if (seq roots)
      (update (view/collect-roots storage roots (tenancy/browser-source-policy storage))
              :bindings #(update-vals % rows/normalize))
      {:fns {} :fields {} :members {} :bindings {}})))


(defn- inherited-declarations
  [base names definitions]
  (let [local (into {} (map (juxt :name identity)) definitions)]
    (letfn [(fields
              [label seen]
              (when (seen label)
                (throw (ex-info "Cyclic test declaration" {:name label})))
              (if-let [d (local label)]
                (if-let [parent (or (:parent d) (first (:parents d)))]
                  (merge (fields parent (conj seen label)) (:input d))
                  (:input d))
                (let [[_ contract] (#'structured/parent-input base (names label))]
                  (into {} (map (fn [field] [(:name field) (select-keys field [:type :description :required :default])]))
                        (:fields contract)))))]
      (mapv (fn [d]
              (cond-> d
                (or (:parent d) (:parents d)) (assoc :input (fields (:name d) #{}))))
            definitions))))


(defn module-records
  "Derive checked records for fixtures that supply their own storage writer."
  [storage path ns-id definitions]
  (let [module-ns (or path "")
        entries (mapv #(dissoc % :namespace) definitions)
        names (into {} (filter (comp uuid? val)) (:name->id (#'composition/existing-state storage)))
        base (dependencies storage entries names)
        names (if path
                (into names (map (fn [{label :name}] [(keyword path (name label)) (ids/fn-id path label)])) entries)
                names)
        definitions (inherited-declarations base names entries)
        source {:namespace module-ns :input-format 2 :fns definitions}
        {:keys [contexts graph]} (#'structured/derived-contexts base ns-id names module-ns definitions)
        options (#'structured/scoped-options base source
                                             {:context-for #(contexts (ids/fn-id module-ns (:name %)))})
        parsed (module/parse-module-v2 source options)
        groups (group-by :kind (:records parsed))]
    (#'structured/check-occupancy! graph parsed)
    groups))


(defn- install-module!
  [storage path ns-id definitions]
  (let [groups (module-records storage path ns-id definitions)]
    (#'registry/write! storage groups false)
    (mapv :id (:fn groups))))


(defn install!
  [storage definitions]
  (writer/with-write [storage :graph]
                     (let [paths (distinct (map :namespace definitions))
                           namespaces (loader/sync-namespaces! storage (set (remove nil? paths)))
                           groups (group-by :namespace definitions)]
                       (into [] (mapcat #(install-module! storage % (namespaces %) (groups %))) paths))))
