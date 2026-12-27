(ns graphden.input.secret-list-memo
  "Request-local reads in the archived secret handlers."
  (:require
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private branch-queries
  (let [pg (partial ids/fn-id "storage.pg")
        branches (partial ids/fn-id "storage.branches")]
    {[(branches :current-branch-id) (branches :current-branch-id) #{:db}] 1
     [(branches :_branch-chain-fetch) (pg :pg-query) #{:db :raw-sql}] 3
     [(branches :_branch-chain-cur-row) (pg :decode-row) #{:db}] 3}))


(def ^:private leaf-queries
  (let [pg (partial ids/fn-id "storage.pg")
        versions (partial ids/fn-id "storage.versioned")]
    (merge branch-queries
           {[(versions :_resolve-fn-versions-decode) (pg :decode-row) #{:db}] 1
            [(versions :_resolve-fn-versions-raw) (pg :pg-query) #{:db :raw-sql}] 1
            [(ids/fn-id "app.secrets" :_list-secrets-leaf-rows-identities) (pg :storage-query-identities) #{:db}] 1})))


(defn- leaf-read-program?
  [analysis scopes expected local]
  (= expected
     (frequencies
       (for [scope local
             :let [{:keys [target-id base-fn-id root-entry]} (scopes scope)
                   {:keys [args return effects]} root-entry]
             :when (seq effects)]
         (when (list-domain/native? analysis scopes scope base-fn-id args return effects)
           [target-id base-fn-id effects])))))


(def ^:private secret (partial ids/fn-id "app.secrets"))


(def ^:private slot-queries
  (let [pg (partial ids/fn-id "storage.pg")]
    (merge-with + branch-queries leaf-queries
                {[(secret :_list-secrets-leaf-fn-slots-decode) (pg :decode-row) #{:db}] 1
                 [(secret :_list-secrets-leaf-slots-decode-row) (pg :decode-row) #{:db}] 1
                 [(secret :_list-secrets-leaf-fn-slots-raw) (pg :pg-query) #{:db :raw-sql}] 1})))


(defn- slot-input
  [expressions scopes [owner path]]
  (let [parent [owner (pop path)]
        query [parent [(ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query)]]]
    (when (and (= (secret :_list-secrets-shape-row) (get-in scopes [parent :target-id]))
               (= [:supplied [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]] ((juxt :op :type) (expressions query))))
      #{query})))


(defn- list-reads
  "Share the archived GET's identical read programs within its own handler
   frame. Resolving candidate identities starts a separate version lookup
   even though it shares the leaf identities and the current branch chain."
  [{:keys [root-scope expressions scopes] :as plan} analysis]
  (let [handler (secret :list-secrets-handler)
        leaf (secret :_list-secrets-leaf-id)]
    (when (and (#{handler (ids/fn-id "app.routes" :api-secrets-root) (ids/fn-id "app.routes" :secrets-list-data)} (first root-scope))
               (package-identity/known? leaf))
      (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
            creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
            by-target (group-by (comp :target-id val) calls)
            slot (secret :_list-secrets-path-slot-id-sure)
            identities (secret :_list-secrets-leaf-rows-identities)
            expected {leaf [4 leaf-queries]
                      (ids/fn-id "storage.branches" :current-branch-chain) [8 branch-queries]
                      identities [5 (into {} (filter #(= identities (ffirst %))) leaf-queries)]
                      slot [1 slot-queries]}
            [[anchor] & more] (by-target (secret :_list-secrets-data))
            root (when anchor (list-domain/value-scope analysis expressions anchor))
            [candidate & others] (when root (filter #(scoped/inside? root (:scope (val %))) (by-target (secret :_list-secrets-candidates-from-storage))))]
        (when (and root (empty? more) (= handler (get-in scopes [(first anchor) :target-id]))
                   candidate (empty? others))
          (let [boundary (:scope (val candidate))
                checked (fn [[target [n local-reads]]]
                          (let [entries (for [[address {:keys [scope]}] (by-target target)
                                              :when (and (scoped/inside? root scope)
                                                         (not (and (= leaf target) (scoped/inside? boundary scope))))]
                                          (list-domain/value-scope analysis expressions address))
                                program (fn [scope]
                                          (when-let [inputs (if (= target slot) (slot-input expressions scopes scope) #{})]
                                            (scoped/program analysis plan scope inputs creators
                                                            (partial leaf-read-program? analysis scopes local-reads))))]
                            (when (and (= n (count entries)) (every? some? entries))
                              (when-let [first-program (program (first entries))]
                                (when (every? #(= first-program (program %)) (rest entries)) entries)))))]
            (into {} (map #(vector % anchor)) (mapcat checked expected))))))))


(defn- creation-reads
  "The leaf and name checks read the same branch chain before the
   guarded write. Share only that closed program within one parsed request."
  [{:keys [root-scope expressions scopes] :as plan} analysis]
  (let [data (secret :_create-secret-data)
        branch (ids/fn-id "storage.branches" :current-branch-chain)
        parents #{(secret :_create-secret-name-taken-resolved) (secret :_secret-leaf-rows-resolved)}]
    (when (and (#{data (secret :create-secret-handler)} (first root-scope))
               (every? package-identity/known? (conj parents (first root-scope) data branch (secret :_create-secret-parsed))))
      (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
            by-target (group-by (comp :target-id val) calls)
            [[anchor] & more] (by-target (secret :_create-secret-parsed))
            root (first anchor)
            entries (mapv #(list-domain/value-scope analysis expressions (key %)) (by-target branch))
            parent (fn [[owner path]] (get-in scopes [[owner (pop path)] :target-id]))]
        (when (and anchor (empty? more) (= data (get-in scopes [root :target-id]))
                   (list-domain/value-scope analysis expressions anchor)
                   (= 2 (count entries)) (every? #(and % (scoped/inside? root %)) entries)
                   (= parents (set (map parent entries))))
          (let [creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
                program #(scoped/program analysis plan % #{} creators (partial leaf-read-program? analysis scopes branch-queries))]
            (when-let [left (program (first entries))]
              (when (= left (program (second entries)))
                (zipmap entries (repeat anchor))))))))))


(defn- shared-programs
  [{:keys [expressions scopes] :as plan} analysis by-target creators anchor groups]
  (let [checked (fn [[target n expected external]]
                  (let [entries (mapv #(list-domain/value-scope analysis expressions (key %)) (by-target target))
                        program #(scoped/program analysis plan % external creators
                                                 (partial leaf-read-program? analysis scopes expected))]
                    (when (and (= n (count entries)) (every? some? entries))
                      (when-let [first-program (program (first entries))]
                        (when (every? #(= first-program (program %)) (rest entries)) entries)))))]
    (zipmap (mapcat checked groups) (repeat anchor))))


(def ^:private binding-queries
  (let [pg (partial ids/fn-id "storage.pg")
        versions (partial ids/fn-id "storage.versioned")]
    (assoc branch-queries
           [(versions :_resolve-binding-versions-decode) (pg :decode-row) #{:db}] 1
           [(versions :_resolve-binding-versions-raw) (pg :pg-query) #{:db :raw-sql}] 1
           [(secret :_rotate-secret-binding-identities) (pg :storage-query-identities) #{:db}] 1)))


(defn- cleanup-reads
  "Within one cleanup the presence check and deletion use the same
   resolved binding. Never share results across cleanup phases."
  [{:keys [root-scope expressions] :as plan} analysis]
  (let [storage (secret :_delete-secret-apply-do-storage-cleanup)
        vault (secret :_delete-secret-apply-do-vault-cleanup)
        owner (first root-scope)
        branch (ids/fn-id "storage.branches" :current-branch-chain)
        leaf (secret :_list-secrets-leaf-id)
        slot (secret :_list-secrets-leaf-slots)
        resolved (secret :_rotate-secret-binding-resolved)]
    (when (and (#{storage vault} owner) (every? package-identity/known? [owner branch leaf slot resolved]))
      (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
            by-target (group-by (comp :target-id val) calls)
            creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
            [[anchor] & more] (filter #(and (= root-scope (ffirst %)) (= :invoke (:op (val %)))) calls)
            query (get-in analysis [:public-input :routes [:storage-query] :address])]
        (when (and anchor (empty? more) (list-domain/value-scope analysis expressions anchor)
                   (= root-scope (first query))
                   (= [:supplied [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]] ((juxt :op :type) (expressions query))))
          (shared-programs plan analysis by-target creators anchor
                           (if (= storage owner)
                             [[branch 6 branch-queries #{}] [slot 2 slot-queries #{query}] [resolved 2 binding-queries #{}]]
                             [[branch 4 branch-queries #{}] [leaf 2 leaf-queries #{}]])))))))


(defn- rotation-reads
  "The presence check and the write path use the same branch and
   leaf within one command. Only the optional default can be external."
  [{:keys [root-scope expressions] :as plan} analysis]
  (let [data (secret :_rotate-secret-data)
        branch (ids/fn-id "storage.branches" :current-branch-chain)
        leaf (secret :_list-secrets-leaf-id)
        names (secret :_secret-leaf-names)
        parsed (secret :_rotate-secret-parsed)
        handler (secret :rotate-secret-handler)
        method (ids/fn-id "app.routes" :api-secret-rotate-value)
        root (first root-scope)]
    (when (and (#{data handler method} root) (every? package-identity/known? [root data branch leaf names parsed]))
      (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
            by-target (group-by (comp :target-id val) calls)
            creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
            [[anchor] & more] (by-target parsed)
            fallback (get-in analysis [:public-input :routes [:default] :address])]
        (when (and anchor (empty? more) (or (= data (get-in plan [:scopes (first anchor) :target-id]))
                                            (and (= data root) (= root-scope (first anchor))))
                   (list-domain/value-scope analysis expressions anchor)
                   (if (= root method) (nil? fallback)
                       (= [:supplied :any] ((juxt :op :type) (expressions fallback)))))
          (shared-programs plan analysis by-target creators anchor
                           [[branch 5 branch-queries (if fallback #{fallback} #{})]
                            [leaf 2 leaf-queries (if fallback #{fallback} #{})]
                            [names 4 {} #{}]]))))))


(defn- deletion-reads
  "The delete command evaluates its guards, references and cleanup in
   one request. Reuse identical read programs across those phases."
  [{:keys [root-scope expressions] :as plan} analysis]
  (let [data (secret :_delete-secret-data)
        root (first root-scope)
        handler (secret :delete-secret-handler)
        method (ids/fn-id "app.routes" :api-secret-delete)
        parsed (secret :_delete-secret-parsed)
        branch (ids/fn-id "storage.branches" :current-branch-chain)
        leaf (secret :_list-secrets-leaf-id)
        names (secret :_secret-leaf-names)
        slot (secret :_list-secrets-leaf-slots)
        resolved (secret :_rotate-secret-binding-resolved)]
    (when (and (#{data handler method} root)
               (every? package-identity/known? [root data parsed branch leaf names slot resolved]))
      (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
            by-target (group-by (comp :target-id val) calls)
            creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
            [[anchor] & more] (by-target parsed)
            query (get-in analysis [:public-input :routes [:storage-query] :address])]
        (when (and anchor (empty? more)
                   (if (= root data) (= root-scope (first anchor))
                       (= data (get-in plan [:scopes (first anchor) :target-id])))
                   (list-domain/value-scope analysis expressions anchor)
                   (list-domain/direct-query? analysis plan query query))
          (let [aliases (into #{} (keep (fn [[at expr]]
                                          (when (and (= :read (:op expr)) (= query (:source expr))
                                                     (= (secret :_delete-secret-apply-do-vault-cleanup) (get-in plan [:scopes (first at) :target-id]))
                                                     (list-domain/direct-query? analysis
                                                                                (update-in plan [:expressions at] dissoc :public-projection?)
                                                                                query at))
                                            at))) expressions)
                canonical (scoped/canonical-plan plan (conj aliases query) query)
                canonical (update canonical :expressions update-vals
                                  #(if (and (= :read (:op %)) (= query (:source %)) (= (:type %) (:type (expressions query))))
                                     (dissoc % :public-projection?) %))]
            (shared-programs canonical analysis by-target creators anchor
                             [[branch 100 branch-queries #{}] [leaf 8 leaf-queries #{}]
                              [names 4 {} #{}] [resolved 5 binding-queries #{}] [slot 5 slot-queries #{query}]])))))))


(defn reads
  "Identify equivalent read programs scoped to a single secret handler."
  [plan analysis]
  (or (list-reads plan analysis) (creation-reads plan analysis) (rotation-reads plan analysis) (cleanup-reads plan analysis) (deletion-reads plan analysis)))
