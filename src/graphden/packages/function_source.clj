(ns graphden.packages.function-source
  "Read V2 declarations for an inspected function in one authorized snapshot."
  (:require
    [graphden.executor.browser-source :as source]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.read-view :as view]
    [graphden.packages.structured-graph-codec :as codec]
    [graphden.storage.protocol.core :as sp]
    [graphden.util.ns-path :as ns-path]))


(defn- header
  [paths {:keys [name namespace-id description]}]
  (cond-> {:name (keyword name)}
    (paths namespace-id) (assoc :namespace (paths namespace-id))
    description (assoc :description description)))


(defn- declaration-view
  "A large application may exceed the execution closure budget. Read its
   own contract and separately authorize the referenced names in that case."
  [storage root authorize!]
  (let [graph (view/collect-source storage root authorize! false)
        endpoints (into #{} (keep :ref-fn-id) (vals (:bindings graph)))
        missing (remove (:fns graph) endpoints)]
    (cond-> graph
      (seq missing) (update :fns merge (view/authorized-functions storage (set missing) authorize!)))))


(defn- read-closure
  [storage root authorize!]
  (try
    [(view/collect-source storage root authorize! true) true]
    (catch clojure.lang.ExceptionInfo error
      (if (= :stored-input-function-limit (:code (ex-data error)))
        [(declaration-view storage root authorize!) false]
        (throw error)))))


(defn- visible-subtree
  [graph root conceal]
  (let [visible (conceal {:fns (vec (vals (:fns graph))) :input-bindings (vec (vals (:bindings graph)))})
        fns (into {} (map (juxt :id identity)) (:fns visible))
        by-owner (group-by :fn-id (:input-bindings visible))]
    (loop [pending [root] seen #{}]
      (if-let [id (peek pending)]
        (if (contains? seen id)
          (recur (pop pending) seen)
          (let [children (concat (:parent-ids (fns id)) (keep :ref-fn-id (by-owner id)))]
            (recur (into (pop pending) (filter fns children)) (conj seen id))))
        (filter :name (keep fns seen))))))


(defn- signature
  [graph paths {:keys [id input-type-fn-id] :as row}]
  (let [summary (header paths row)]
    (if (and input-type-fn-id (get-in graph [:members input-type-fn-id])
             (empty? (get-in graph [:fns id :parent-ids])))
      (let [contract (descriptor/resolve-contract graph id)]
        (assoc summary :input (into {} (map (juxt :name #(select-keys % [:type :description :required]))) (:fields contract))))
      summary)))


(defn- indexed-reader
  "Resolve names against the authorized snapshot, including functions
   created with independent identities. Never accept an index from EDN."
  [graph paths]
  (let [owners (for [[id {:keys [namespace-id name]}] (:fns graph)
                     :let [path (paths namespace-id)]
                     :when (and path name)]
                 [[path (keyword name)] id])
        index (into {} owners)]
    (when-not (= (count owners) (count index))
      (throw (ex-info "Ambiguous function name in source view" {:code :ambiguous-export-owner})))
    (codec/checked-body-reader (assoc graph ::codec/generated-owners index) paths)))


(defn- definitions
  [storage root authorize! conceal]
  (let [row (sp/read-entity storage :fn root)
        visible (when row (first (:fns (conceal {:fns [row]}))))
        paths (ns-path/path-map (sp/query-entities storage :ns {}))]
    (cond
      (not (:name visible)) []
      (and (seq (:parent-ids row)) (empty? (:parent-ids visible))) [(header paths visible)]
      (nil? (:input-type-fn-id row)) [(header paths visible)]
      :else
      (let [[graph complete?] (read-closure storage root authorize!)
            read-body (indexed-reader graph paths)
            rows (visible-subtree graph root conceal)]
        (->> rows
             (sort-by (juxt :name :id))
             (mapv (fn [{:keys [id parent-ids] :as entry}]
                     (if (and (seq parent-ids) (or complete? (= id root)))
                       (read-body id)
                       (signature graph paths entry)))))))))


(defn read-subtree
  [ctx storage root conceal]
  (if root
    (source/with-context-snapshot ctx storage #(definitions %1 root %2 conceal))
    []))
