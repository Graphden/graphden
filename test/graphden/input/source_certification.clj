(ns graphden.input.source-certification
  "Certify supported legacy scope rewrites in the order their proofs require."
  (:require
    [graphden.input.form-query :as form-query]
    [graphden.input.query-lookup-inline :as query-inline]
    [graphden.input.query-lookup-package :as query]
    [graphden.input.response-signature :as response-signature]
    [graphden.input.source :as source]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-legacy-readers :as legacy-readers]
    [graphden.input.source-list :as source-list]
    [graphden.input.source-list-ends :as list-ends]
    [graphden.input.source-origins :as origins]
    [graphden.input.source-reader-writers :as writers]
    [graphden.input.source-rename :as rename]
    [graphden.input.source-snapshot :as snapshot]))


(defn- argument-field
  [{[keyspace field & nested] :source-path}]
  (when (and (= :args keyspace) (simple-keyword? field) (empty? nested))
    field))


(defn- candidate
  [{id :identity :keys [blockers kind source status legacy]}]
  (when (uuid? id)
    (cond
      (and (= :supported status) (= :composed kind) (empty? blockers)
           (< 1 (count (:parents source)))
           (some #{:fix :core.recursion/fix} (:parents source)))
      [id :existing-input-projections]
      (empty? blockers) nil
      (and (every? argument-field blockers)
           (every? #(= :ref-scope-required (:code %)) blockers)) [id nil]
      (and (every? argument-field blockers)
           (every? #(= :field-projection-required (:code %)) blockers))
      [id (mapv argument-field blockers)]
      :else
      (or (when (and (= :blocked status) (map? source) (seq (:records legacy))
                     (some #(and (= :fn (:kind %)) (= id (:id %))) (:records legacy)))
            ;; Capability belongs to the existing independently checked owner
            ;; dispatcher, not this queue's blocker labels. A valid original
            ;; owner may become supported after its dependencies are certified.
            [id :joint])
          (let [paths (into (origins/list-forwarding-paths blockers) (mapcat origins/inline-list-paths) blockers)]
            (when (every? (fn [{:keys [code source-path] :as blocker}]
                            (or (origins/inline-binding-path blocker)
                                (case code
                                  :inherited-projection-required (= [:args] source-path)
                                  (:list-builder-required :list-projection-required) (contains? paths source-path)
                                  (:ref-scope-required :field-projection-required) (argument-field blocker)
                                  false)))
                          blockers)
              [id :joint]))))))


(defn- attempt
  [package roots id field]
  (try
    {:package (or (query/certify package id roots)
                  (query/certify package id roots query-inline/prepare)
                  (query/certify package id roots form-query/prepare)
                  (query/certify package id roots response-signature/prepare)
                  (cond
                    (= :joint field) (snapshot/with-certified-owner package id roots)
                    (= :existing-input-projections field) (snapshot/with-existing-input-projections package id roots)
                    field (snapshot/with-migrated-forwarding package id field roots)
                    :else (snapshot/with-migrated-bindings package [id] roots)))}
    (catch clojure.lang.ExceptionInfo failure
      (let [{:keys [type code fn-id] :as data} (ex-data failure)]
        (when-not (or (#{"input" "types"} (some-> type namespace))
                      (= :compile/ambiguous-lambda-params type))
          (throw failure))
        {:blocked (cond-> (assoc (select-keys data [:fn-id :blockers])
                                 :code (or code type))
                    (keyword? (:reason data)) (assoc :reason (:reason data)))
         :dependencies (cond-> (disj (::snapshot/certificate-owners data #{}) id)
                         (and (= :unverified-source-declaration code) (not= fn-id id))
                         (conj fn-id))}))))


(defn- ready-candidates
  [package candidates owner]
  (into #{owner}
        (keep (fn [[id entry]]
                (when (and (contains? candidates id)
                           (= :authored-source-equivalent (:verification entry)))
                  id)))
        (:closure-baselines package)))


(defn- certify
  "From the ordinary source plan, verify supported scoped binding rewrites
   using trusted native signatures. An owner transaction may also certify
   dependencies; wake all their waiters and never re-prove a completed owner.
   Cycles and unproved owners stay blocked. :blocked contains only sanitized
   diagnostics, not source payloads."
  [package entries roots]
  (let [by-id (into (sorted-map) (keep candidate) entries)]
    (loop [package package
           pending (into clojure.lang.PersistentQueue/EMPTY (keys by-id))
           waiting {}
           certified #{}
           blocked {}]
      (if-let [id (peek pending)]
        (if (contains? certified id)
          (recur package (pop pending) waiting certified blocked)
          (let [{next-package :package diagnostic :blocked dependencies :dependencies}
                (attempt package roots id (get by-id id))]
            (if next-package
              (let [ready (sort (remove certified (ready-candidates next-package by-id id)))]
                (recur next-package (into (pop pending) (sort (set (mapcat waiting ready)))) (apply dissoc waiting ready)
                       (into certified ready) (apply dissoc blocked ready)))
              (recur package (pop pending)
                     (reduce (fn [waiters dependency]
                               (if (and (contains? by-id dependency) (not (contains? certified dependency)))
                                 (update waiters dependency (fnil conj #{}) id)
                                 waiters))
                             waiting dependencies)
                     certified (assoc blocked id diagnostic)))))
        {:package package :certified certified :blocked blocked}))))


(defn- declared-forwarding-entry
  [entry]
  (let [fields (into #{} (mapcat (fn [{:keys [kind source-path rename]}]
                                   (cond
                                     (= :declaration kind) [(peek source-path)]
                                     rename [(:alias rename)]
                                     :else [])))
                     (get-in entry [:legacy :arguments]))
        alias-paths (into #{} (mapcat (fn [{:keys [rename]}]
                                        (when (contains? rename :public-copies)
                                          (map :public-path (into [(:lexical-certificate rename)] (:public-copies rename))))))
                          (get-in entry [:legacy :arguments]))
        projections (into {} (filter (fn [[path {:keys [source-names]}]]
                                       (or (contains? alias-paths path)
                                           (and (= 1 (count source-names)) (fields (first source-names))))))
                          (get-in entry [:v2 :scoped-inputs]))]
    (when (seq projections) (assoc-in entry [:v2 :scoped-inputs] projections))))


(defn- alias-replay-meaning
  [entry]
  {:source (:source entry) :proposed (:proposed entry)
   :original-records (set (get-in entry [:legacy :records]))
   :declarations (set (get-in entry [:v2 :declaration-records]))
   :bindings (set (get-in entry [:v2 :bindings]))})


(defn- restore-public-alias-witness
  [package roots entry]
  (let [owner (:identity entry)
        fields (keep #(when (contains? (:rename %) :public-copies) (second (:source-path %))) (get-in entry [:legacy :arguments]))
        missing (remove #(get-in package [:prepared ::rename/public-aliases owner %]) fields)]
    (if (empty? missing)
      package
      (let [replayed (reduce #(snapshot/with-public-alias-projections %1 owner %2 roots)
                             (update package :closure-baselines dissoc owner) missing)
            restored (get-in replayed [:closure-baselines owner])]
        (when-not (and (= :authored-source-equivalent (:verification restored))
                       (= (alias-replay-meaning entry) (alias-replay-meaning restored)))
          (throw (ex-info "Public alias baseline changed during original-source replay"
                          {:type :input/source-snapshot :code :public-alias-baseline-replay-mismatch :fn-id owner})))
        replayed))))


(defn- shared-forwarding
  [package roots]
  (reduce (fn [package saved]
            (let [package (restore-public-alias-witness package roots saved)
                  entry (get-in package [:closure-baselines (:identity saved)])
                  context (source-context/with-scoped-references (:prepared package) entry)]
              (assoc package :prepared
                     (if-let [forwarding (declared-forwarding-entry entry)]
                       (source/with-forwarded-parent context forwarding)
                       context))))
          (update package :prepared #(reduce source-context/with-scoped-references % (vals (:closure-baselines package))))
          (vals (:closure-baselines package))))


(defn- binding-product
  [find-product package roots [id entry]]
  (try
    (when-let [product (find-product package entry roots)]
      [id product])
    (catch clojure.lang.ExceptionInfo failure
      ;; An unavailable dependency can prevent this optional product from being proved.
      (when-not (= :unverified-source-declaration (:code (ex-data failure)))
        (throw failure)))))


(defn verify-plan
  "Verify local scope rewrites using source proofs from the declaring packages.
   An imported declaration keeps its original name resolution and verified
   rows even when the importing package uses a different reference spelling."
  [prepared originals {:keys [definitions baselines legacy-graph joint-capture-verifiers query-lookups positional-products terminal-products]} roots]
  (let [visible (into originals definitions)
        legacy-graph (when legacy-graph (assoc legacy-graph ::writers/incoming (delay (writers/incoming-uses legacy-graph))))
        prepared (cond-> prepared
                   (seq joint-capture-verifiers) (update ::source/joint-capture-verifiers merge (select-keys joint-capture-verifiers (keys baselines)))
                   legacy-graph (assoc ::source-list/authored-terminals (memoize (partial list-ends/authored-terminals legacy-graph (::writers/incoming legacy-graph)))
                                       ::source-context/parent-writer? (partial writers/closed-parent-writer? legacy-graph roots)
                                       ::source-context/parent-replay? (writers/parent-replay-verifier legacy-graph roots)
                                       ::source-context/parent-alias? (memoize (partial writers/inherited-alias? legacy-graph roots))))
        package (snapshot/package-index prepared visible)
        package (-> package
                    (assoc :closure-baselines baselines :query-lookups query-lookups :positional-products positional-products :terminal-products terminal-products)
                    (cond-> legacy-graph (assoc :legacy-graph legacy-graph
                                                :incoming-legacy-targets (delay (legacy-readers/incoming-targets legacy-graph))))
                    (update :prepared assoc ::source/originals-by-id (:originals package) ::legacy-readers/frozen-roots roots))
        package (shared-forwarding package roots)
        baselines (:closure-baselines package)
        initial-context (:prepared package)
        preliminary (source/plan-module originals initial-context)
        {:keys [package certified blocked]} (certify package (:definitions preliminary) roots)
        context (:prepared package)
        plan (if (= initial-context context)
               preliminary
               (source/plan-module originals context))
        entries (mapv #(get (:closure-baselines package) (:identity %) %) (:definitions plan))
        verified (source/verify-module (assoc plan :definitions entries) context)
        local-proofs (into {} (comp (filter #(= :authored-source-equivalent (:verification %)))
                                    (map (juxt :identity identity)))
                           (:definitions verified))
        package (update package :positional-products (fnil into {})
                        (keep (partial binding-product snapshot/positional-product package roots) local-proofs))
        package (update package :terminal-products (fnil into {})
                        (keep (partial binding-product snapshot/terminal-product package roots) local-proofs))
        inline-ids (for [entry (vals local-proofs)
                         child (rest (tree-seq (comp seq :inline-definitions) (comp vals :inline-definitions) (:v2 entry)))]
                     (:fn-id child))
        exported (merge baselines (select-keys (:closure-baselines package) inline-ids) local-proofs)]
    {:context context :plan verified :certified certified :blocked blocked :package package
     ;; Replaying a certified parent in a dependent package rechecks its
     ;; inline occurrences against their independently certified child rows.
     :source-proof {:definitions visible :query-lookups (:query-lookups package) :positional-products (:positional-products package) :terminal-products (:terminal-products package)
                    :baselines exported :joint-capture-verifiers (select-keys (::source/joint-capture-verifiers context) (keys exported))}}))
