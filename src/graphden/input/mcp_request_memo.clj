(ns graphden.input.mcp-request-memo
  "Keep checked MCP operations on the original request."
  (:require
    [graphden.input.callback-map :as callback-map]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.mcp-upsert-guard :as guard]
    [graphden.input.migration :as migration]
    [graphden.input.package-identity :as package]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private tool (ids/fn-id "app.mcp" :_mcp-tool-upsert))
(def ^:private route (ids/fn-id "app.mcp" :mcp-route))
(def ^:private dispatch (ids/fn-id "app.mcp" :_mcp-dispatch))
(def ^:private branch (ids/fn-id "app.mcp" :_mcp-upsert-target-branch))
(def ^:private outcome (ids/fn-id "app.mcp" :_mcp-upsert-outcome))
(def ^:private execute-tool (ids/fn-id "app.mcp" :_mcp-tool-execute))
(def ^:private execute-run (ids/fn-id "app.mcp" :_mcp-exec-run))
(def ^:private validation (ids/fn-id "app.mcp" :_mcp-exec-validation))
(def ^:private execute-apply (ids/fn-id "app.execution" :_execute-apply))
(def ^:private service-conflicts (ids/fn-id "app.execution" :_execute-svc-conflicts-raw))
(def ^:private call-id (ids/fn-id "core.system" :call))
(def ^:private request (migration/derived-id :json-request-field (ids/fn-id "web.crud" :parse-json-body)))
(def ^:private by-id (ids/fn-id "app.branches" :_branch-by-id))
(def ^:private by-name (ids/fn-id "app.branches" :_branch-by-name))
(def ^:private sync-branch (ids/fn-id "storage.branches" :sync-fn-defs-branch!))
(def ^:private indirect #{(ids/fn-id "core.system" :call) (ids/fn-id "core.system" :invoke)})


(def ^:private execution-natives
  #{execute-apply (ids/fn-id "app.execution" :resolve-fn)
    (ids/fn-id "web.crud" :free-arg-slot-map) (ids/fn-id "storage.pg" :decode-row)})


(defn- inside?
  [[root prefix] [owner path]]
  (and (= owner root) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- request-route?
  [{:keys [expressions value-obligations container-obligations whole-record-inputs host-input-domains]} analysis start anchor]
  (loop [address start seen #{}]
    (or (= address anchor)
        (when-not (seen address)
          (let [{:keys [op source enclosing-projection] :as expr} (expressions address)
                {:keys [expression reference]} (get-in analysis [:scopes (second (first address)) :bindings address])]
            (when (and (= :read op)
                       (= #{:op :source} (set (keys (dissoc expr :binding-id :type :enclosing-projection))))
                       (or (nil? enclosing-projection) (= enclosing-projection (first source)))
                       (every? #{:any} (value-obligations address)) (empty? (container-obligations address))
                       (nil? (whole-record-inputs address)) (nil? (host-input-domains address))
                       (= [:projection source] ((juxt :mode :source) reference))
                       (= {:kind :projection :scope (first source) :path (second source)} expression))
              (recur source (conj seen address))))))))


(defn- request-carrier
  [{:keys [expressions closures]} {:keys [fn-id scopes]}]
  (when (and (= route fn-id) (package/known? dispatch))
    (let [[carrier & others] (raw-ring/dictionary-carriers expressions closures)]
      (when (and carrier (empty? others) (= dispatch (get-in scopes [(second (first carrier)) :fn-id]))
                 (= [:map :any :any] (:type (expressions carrier))))
        carrier))))


(defn- carrier-selector?
  [analysis {:keys [expressions scopes]} carrier key {:keys [op target-id scope]}]
  (when (and carrier (= op :invoke) (= callback-map/selector-id target-id)
             (domain/native? analysis scopes scope target-id
                             {:envelope :any :preferred :any :secondary :any :fallback :any} :any #{}))
    (let [argument #(get expressions [scope (get-in scopes [scope :argument-paths %])])
          literal #(select-keys (argument %) [:op :value])]
      (and (= {:op :read :source carrier} (select-keys (argument :envelope) [:op :source]))
           (= {:op :literal :value key} (literal :preferred))
           (= :literal (:op (literal :secondary))) (uuid? (:value (literal :secondary)))
           (= {:op :literal :value nil} (literal :fallback))))))


(defn- approved-effects?
  [analysis {:keys [scopes]} operation _ local]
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
  [plan analysis creators anchor carrier approved? scope]
  (let [local (filter (comp (partial inside? scope) first key) (:expressions plan))
        outside? #(and % (not (inside? scope (first %))))
        external (into #{} (comp (map (comp :source val)) (filter outside?)) local)
        anchors (into {} (keep (fn [source]
                                 (cond (= source carrier) [source carrier]
                                       (request-route? plan analysis source anchor) [source anchor])))
                      external)]
    (when (and (seq anchors) (= external (set (keys anchors))) (some #{anchor} (vals anchors))
               (not-any? (comp outside? :default-source val) local))
      ;; Compare the checked programs after rebasing transparent aliases.
      ;; The executable plan keeps its original reads and validators.
      (let [relative (reduce (fn [expressions [address {:keys [source] :as expression}]]
                               (cond
                                 (anchors source)
                                 (assoc expressions address (-> expression (assoc :source (anchors source))
                                                                (dissoc :enclosing-projection)))

                                 (and carrier (= (first carrier) (:lexical-value-owner expression))
                                      (carrier-selector? analysis plan carrier :request expression))
                                 (update expressions address dissoc :lexical-value-owner)

                                 :else expressions))
                             (:expressions plan) local)]
        (scoped/program analysis (assoc plan :expressions relative) scope (set (vals anchors)) creators approved?)))))


(defn- direct-query?
  "The standalone tool receives the storage callable as a named input.
   Follow only checked, identically typed projections to that exact cell."
  [analysis {:keys [expressions container-obligations value-obligations]} anchor start]
  (let [domain [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]]
    (loop [at start seen #{}]
      (when (and at (not (seen at)) (empty? (container-obligations at))
                 (every? #{domain} (value-obligations at)))
        (let [{:keys [op type source] :as node} (expressions at)
              {:keys [expression reference]} (get-in analysis [:scopes (second (first at)) :bindings at])]
          (when (= type domain)
            (if (= at anchor)
              (= :supplied op)
              (when (and (= :read op)
                         (every? #{:op :type :source :binding-id :enclosing-projection} (keys node))
                         (= [:projection source] ((juxt :mode :source) reference))
                         (= {:kind :projection :scope (first source) :path (second source)} expression))
                (recur source (conj seen at))))))))))


(defn- service-conflicts-read?
  [analysis {:keys [expressions scopes] :as plan} carrier scope]
  (let [field [(ids/slot-id call-id :func)]
        address [scope field]
        {:keys [op source]} (expressions address)
        {:keys [expression reference]} (get-in analysis [:scopes (second scope) :bindings address])]
    (and (= service-conflicts (get-in analysis [:scopes (second scope) :fn-id]))
         (package/known? service-conflicts)
         (domain/native? analysis scopes scope call-id '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b #{})
         (= :read op) (= [:projection source] ((juxt :mode :source) reference))
         (= {:kind :projection :scope (first source) :path (second source)} expression)
         (if (= execute-tool (:fn-id analysis))
           (direct-query? analysis plan carrier address)
           (carrier-selector? analysis plan carrier :storage-query (expressions source))))))


(defn- approved-execution-effects?
  [analysis {:keys [scopes] :as plan} operation carrier local]
  (let [effects (group-by #(get-in scopes [% :root-entry :effects]) local)
        database (effects #{:db})
        validate? (= operation validation)
        allowed (if validate? (disj execution-natives execute-apply) execution-natives)]
    (and (every? #{#{} #{:db}} (keys effects))
         (every? #(service-conflicts-read? analysis plan carrier %)
                 (filter #(indirect (get-in scopes [% :base-fn-id])) local))
         (= allowed (into #{} (map #(get-in scopes [% :base-fn-id])) database))
         (= (if validate? 0 1) (count (filter #(= execute-apply (get-in scopes [% :base-fn-id])) database)))
         (every? (fn [scope]
                   (let [{:keys [fn-id args return]} (get-in scopes [scope :root-entry])]
                     (and (execution-natives fn-id) (package/known? fn-id)
                          (domain/native? analysis scopes scope fn-id args return #{:db}))))
                 database))))


(defn- calls
  [expressions]
  (filter #(#{:invoke :closure} (:op (val %))) expressions))


(defn- creators
  [local-calls]
  (update-vals (group-by (comp :scope val) local-calls) #(mapv key %)))


(defn decoded-bundle-mismatch
  "Return the first decoded operand whose vector guard reads a different program."
  [{:keys [scopes expressions] :as plan} analysis]
  (when-let [bindings (seq (::guard/decoded-vectors analysis))]
    (let [local-creators (creators (calls expressions))
          carrier (request-carrier plan analysis)
          pure? (fn [local]
                  (every? (fn [scope]
                            (and (= #{} (get-in scopes [scope :root-entry :effects]))
                                 (not (indirect (get-in scopes [scope :base-fn-id])))))
                          local))]
      (some (fn [[address {:keys [anchor parsers]}]]
              (let [[guarded loaded] (mapv (partial request-program plan analysis local-creators anchor carrier pure?) parsers)]
                (when-not (and guarded (= guarded loaded)) address)))
            bindings))))


(defn- operation-keys
  [plan analysis local-creators anchor carrier groups [operation expected approved?]]
  (let [region (first anchor)
        uses (into [] (comp (map (comp :scope val)) (filter (partial inside? region))) (groups operation))]
    (when (= expected (count uses))
      (let [programs (mapv (partial request-program plan analysis local-creators anchor carrier
                                    (partial approved? analysis plan operation carrier)) uses)]
        (when (and (every? some? programs) (apply = programs))
          (let [entity-id (Object.)]
            (for [item uses] [item (cond-> [anchor entity-id] carrier (conj carrier))])))))))


(def ^:private configure-tool (ids/fn-id "app.mcp" :_mcp-tool-configure-input))
(def ^:private configure (ids/fn-id "app.mcp" :_mcp-configure-input))
(def ^:private command (ids/fn-id "app.structured-input" :_structured-input-mcp-command))


(defn- configure-effects?
  [analysis {:keys [scopes]} _ _ local]
  (let [effects (group-by #(get-in scopes [% :root-entry :effects]) local)
        [writer & more] (effects #{:db})]
    (and writer (empty? more) (every? #{#{} #{:db}} (keys effects))
         (not-any? #(indirect (get-in scopes [% :base-fn-id])) local)
         (= configure (get-in analysis [:scopes (second writer) :fn-id]))
         (domain/native? analysis scopes writer command
                         {:request (types/resolve-alias :ring-request-shape) :command [:map :keyword :any]}
                         [:map :keyword :any] #{:db}))))


(defn- configure-keys
  "The condition, success body and refusal must observe one command. Each
   parsed body also exposes an optional request port. Compare the programs
   with those ports absent and enforce that premise before the first write."
  [{:keys [expressions] :as plan} analysis local-creators carrier groups region]
  (let [uses (mapv (comp :scope val) (groups configure))
        ports (into {} (filter (fn [[_ {:keys [kind address]}]]
                                 (and (= :input-field kind) (some #(inside? % (first address)) uses))))
                    (get-in analysis [:public-input :routes]))
        addresses (mapv :address (vals ports))
        entries (when (and carrier (= :supplied (:op (expressions carrier)))
                           (inside? (first carrier) region)
                           (every? package/known? [configure-tool configure command])
                           (= 3 (count uses) (count ports))
                           (every? #(inside? region %) uses)
                           (every? (fn [scope] (= 1 (count (filter #(inside? scope (first %)) addresses)))) uses)
                           (every? (fn [{:keys [name required address]}]
                                     (and (= :request name) (false? required)
                                          (= {:op :supplied :type :any} (expressions address))))
                                   (vals ports)))
                  (operation-keys plan (update-in analysis [:public-input :routes] #(apply dissoc % (keys ports)))
                                  local-creators carrier carrier groups [configure 3 configure-effects?]))]
    (when-not (seq entries)
      (throw (ex-info "Cannot prove a single MCP input command"
                      {:type :input/compile-rejected :code :configure-input-sharing-required :address region})))
    (map (fn [[scope [anchor token]]] [scope [anchor token nil addresses]]) entries)))


(defn- direct-execution
  [plan analysis local-creators groups]
  (let [inputs (get-in analysis [:public-input :root :fields])
        ports (into {} (map (juxt :name :address)) inputs)
        anchor (:request ports)
        query (:storage-query ports)
        operations [[execute-run 3 approved-execution-effects?] [validation 6 approved-execution-effects?]]]
    (when (and (= 2 (count inputs)) anchor query (= [execute-tool []] (first anchor))
               (= :supplied (get-in plan [:expressions anchor :op]))
               (direct-query? analysis plan query query)
               (every? package/known? [execute-run validation]))
      (let [entries (into {} (mapcat (partial operation-keys plan analysis local-creators anchor query groups)) operations)]
        (when (= 9 (count entries)) entries)))))


(defn operations-for-request
  "Use one memo per checked operation and original request frame."
  [{:keys [expressions] :as plan} {:keys [fn-id scopes] :as analysis}]
  (when (and (#{tool route execute-tool} fn-id) (package/known? fn-id))
    (let [local-calls (calls expressions)
          local-creators (creators local-calls)
          groups (group-by (comp :target-id val) (filter #(= :invoke (:op (val %))) local-calls))
          carrier (request-carrier plan analysis)]
      (if (= execute-tool fn-id)
        (when (next (groups execute-run))
          (or (direct-execution plan analysis local-creators groups)
              (throw (ex-info "Cannot share the standalone MCP execution"
                              {:type :input/compile-rejected :code :trace-execution-sharing-required
                               :address [fn-id []]}))))
        (into {}
              (mapcat (fn [[path node]]
                        (let [anchor [[fn-id path] [request]]
                              owner (:fn-id node)
                              operations (cond
                                           (and (= tool owner) (every? package/known? [tool branch outcome]))
                                           [[branch 4 approved-effects?] [outcome 3 approved-effects?]]

                                           (and (= execute-tool owner) (every? package/known? [execute-tool execute-run])
                                                (< 1 (count (filter (comp (partial inside? (first anchor)) :scope val)
                                                                    (groups execute-run)))))
                                           [[execute-run 3 approved-execution-effects?]])]
                          (if (and (= route fn-id) (= configure-tool owner) (seq (groups configure)))
                            (configure-keys plan analysis local-creators carrier groups (first anchor))
                            (when (seq operations)
                              (let [entries (when (and (= :supplied (:op (expressions anchor)))
                                                       (or (nil? carrier) (inside? (first carrier) (first anchor))))
                                              (into [] (mapcat (partial operation-keys plan analysis local-creators anchor carrier groups))
                                                    operations))]
                                (if (= (reduce + (map second operations)) (count entries))
                                  entries
                                  (when (= execute-tool owner)
                                    (throw (ex-info "Cannot share the stored MCP execution"
                                                    {:type :input/compile-rejected :code :trace-execution-sharing-required
                                                     :address anchor}))))))))))
              scopes)))))
