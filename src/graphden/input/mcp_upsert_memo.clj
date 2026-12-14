(ns graphden.input.mcp-upsert-memo
  "Keep MCP upsert's branch resolution and sync outcome on the original request."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.mcp-upsert-guard :as guard]
    [graphden.input.migration :as migration]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(def ^:private tool (ids/fn-id "app.mcp" :_mcp-tool-upsert))
(def ^:private route (ids/fn-id "app.mcp" :mcp-route))
(def ^:private branch (ids/fn-id "app.mcp" :_mcp-upsert-target-branch))
(def ^:private outcome (ids/fn-id "app.mcp" :_mcp-upsert-outcome))
(def ^:private request (migration/derived-id :json-request-field (ids/fn-id "web.crud" :parse-json-body)))
(def ^:private by-id (ids/fn-id "app.branches" :_branch-by-id))
(def ^:private by-name (ids/fn-id "app.branches" :_branch-by-name))
(def ^:private sync-branch (ids/fn-id "storage.branches" :sync-fn-defs-branch!))
(def ^:private indirect #{(ids/fn-id "core.system" :call) (ids/fn-id "core.system" :invoke)})


(defn- inside?
  [[root prefix] [owner path]]
  (and (= owner root) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- routes-to-request?
  [{:keys [expressions value-obligations container-obligations whole-record-inputs host-input-domains]} analysis start anchor]
  (loop [address start seen #{}]
    (or (= address anchor)
        (when-not (seen address)
          (let [{:keys [op source] :as expr} (expressions address)
                {:keys [expression reference]} (get-in analysis [:scopes (second (first address)) :bindings address])]
            (when (and (= :read op) (= #{:op :source} (set (keys (dissoc expr :binding-id :type))))
                       (every? #{:any} (value-obligations address)) (empty? (container-obligations address))
                       (nil? (whole-record-inputs address)) (nil? (host-input-domains address))
                       (= [:projection source] ((juxt :mode :source) reference))
                       (= {:kind :projection :scope (first source) :path (second source)} expression))
              (recur source (conj seen address))))))))


(defn- approved-effects?
  [analysis {:keys [scopes]} operation local]
  (let [effects (group-by #(get-in scopes [% :root-entry :effects]) local)
        db (group-by #(get-in scopes [% :base-fn-id]) (effects #{:db}))
        row [:union :null {:id :uuid :name :text :base-branch-id [:union :null :uuid]}]]
    (and (every? #{#{} #{:db}} (keys effects))
         (not-any? #(indirect (get-in scopes [% :base-fn-id])) local)
         (= (if (= outcome operation) #{by-id by-name sync-branch} #{by-id by-name}) (set (keys db)))
         (every? #(= 1 (count %)) (vals db))
         (domain/native? analysis scopes (first (db by-id)) by-id {:id :uuid} row #{:db})
         (domain/native? analysis scopes (first (db by-name)) by-name {:ref :text} row #{:db})
         (or (= branch operation)
             (domain/native? analysis scopes (first (db sync-branch)) sync-branch
                             {:branch-id :uuid :fn-defs [:list [:map :keyword :any]]} [:list :text] #{:db})))))


(defn- request-program
  [plan analysis creators anchor approved? scope]
  (let [local (filter (comp (partial inside? scope) first key) (:expressions plan))
        outside? #(and % (not (inside? scope (first %))))
        external (into #{} (comp (map (comp :source val)) (filter outside?)) local)]
    (when (and (seq external) (every? #(routes-to-request? plan analysis % anchor) external)
               (not-any? (comp outside? :default-source val) local))
      ;; Compare the checked programs after rebasing transparent aliases.
      ;; The executable plan keeps its original reads and validators.
      (let [relative (reduce (fn [expressions [address {:keys [source]}]]
                               (if (external source) (assoc-in expressions [address :source] anchor) expressions))
                             (:expressions plan) local)]
        (scoped/program analysis (assoc plan :expressions relative) scope #{anchor} creators approved?)))))


(defn- calls
  [expressions]
  (filter #(#{:invoke :closure} (:op (val %))) expressions))


(defn- creators
  [calls]
  (update-vals (group-by (comp :scope val) calls) #(mapv key %)))


(defn decoded-bundle-mismatch
  "Return the first decoded operand whose vector guard reads a different program."
  [{:keys [scopes expressions] :as plan} analysis]
  (when-let [bindings (seq (::guard/decoded-vectors analysis))]
    (let [creators (creators (calls expressions))
          pure? (fn [local]
                  (every? (fn [scope]
                            (and (= #{} (get-in scopes [scope :root-entry :effects]))
                                 (not (indirect (get-in scopes [scope :base-fn-id])))))
                          local))]
      (some (fn [[address {:keys [anchor parsers]}]]
              (let [[guarded loaded] (mapv (partial request-program plan analysis creators anchor pure?) parsers)]
                (when-not (and guarded (= guarded loaded)) address)))
            bindings))))


(defn- operation-keys
  [plan analysis creators anchor groups [operation expected]]
  (let [region (first anchor)
        uses (into [] (comp (map (comp :scope val)) (filter (partial inside? region))) (groups operation))]
    (when (= expected (count uses))
      (let [programs (mapv (partial request-program plan analysis creators anchor
                                   (partial approved-effects? analysis plan operation)) uses)]
        (when (and (every? some? programs) (apply = programs))
          (let [identity (Object.)]
            (map #(vector % [anchor identity]) uses)))))))


(defn operations-for-request
  "Use one memo per checked operation and original request frame."
  [{:keys [expressions] :as plan} {:keys [fn-id scopes] :as analysis}]
  (when (and (#{tool route} fn-id) (every? owned/owned-fn-id? [fn-id tool branch outcome]))
    (let [calls (calls expressions)
          creators (creators calls)
          groups (group-by (comp :target-id val) (filter #(= :invoke (:op (val %))) calls))]
      (into {}
            (mapcat (fn [[path node]]
                      (let [anchor [[fn-id path] [request]]]
                        (when (and (= tool (:fn-id node)) (= :supplied (:op (expressions anchor))))
                          (let [entries (into [] (mapcat (partial operation-keys plan analysis creators anchor groups))
                                              [[branch 4] [outcome 3]])]
                            (when (= 7 (count entries)) entries))))))
            scopes))))
