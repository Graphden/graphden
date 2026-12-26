(ns graphden.input.offline-callback-query-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as maps]
    [graphden.input.offline-query :as query]
    [graphden.input.offline-query-key :as query-key]
    [graphden.input.offline-recent-failures :as recent]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-graph-codec :as codec]))


(deftest identical-inherited-projections-require-the-same-address-and-history
  (let [[owner parent incoming retained through leaf source target] (repeatedly 8 random-uuid)
        plain {:target-path [target] :projection-path [source] :expression-kind "projection" :value-present false}
        row (assoc plain :id incoming :fn-id owner :scope-path [through leaf] :projection-scope-path [through])
        inherited (assoc plain :id retained :fn-id parent :scope-path [leaf] :projection-scope-path [])
        stamp {:change-id (random-uuid) :branch-id (random-uuid) :change-revision 1}
        versions {incoming stamp retained stamp}
        checked? (fn [proposed original persisted history]
                   (with-redefs-fn {#'maps/local-writers (constantly [[[] proposed] [[through] original]])}
                     #(#'maps/identical-inherited-projection {} persisted history proposed)))]
    (is (checked? row inherited #{} versions))
    (is (not (checked? row inherited #{retained} versions)))
    (is (not (checked? row inherited #{} (assoc-in versions [retained :change-revision] 2))))
    (is (not (checked? row (assoc inherited :projection-path [(random-uuid)]) #{} versions)))
    (is (not (checked? (assoc row :projection-scope-path []) inherited #{} versions)))
    (is (not (checked? row (assoc inherited :type-override-fn-id (random-uuid)) #{} versions)))))


(deftest an-execution-relay-only-yields-to-its-original-fallback
  (let [[reader enclosing target other] (repeatedly 4 random-uuid)
        owner (ids/fn-id "app.execution" :recent-failures)
        source [(ids/slot-id owner :limit)]
        row {:id (migration/derived-id :archived-execution-input-relay owner [reader] [target])
             :fn-id owner :scope-path [reader] :target-path [target]
             :expression-kind "projection" :value-present false
             :projection-scope-path [] :projection-path source}
        fallback (assoc row :projection-scope-path [enclosing])]
    (is (callback-map/execution-input-reader? row))
    (is (not (callback-map/execution-input-reader? (assoc row :id other))))
    (is (not (callback-map/execution-input-reader? (assoc row :projection-path [other]))))
    (is (callback-map/exact-projection-fallback? [enclosing] source fallback))
    (is (not (callback-map/exact-projection-fallback? [other] source fallback)))
    (is (not (callback-map/exact-projection-fallback? [enclosing] source (assoc fallback :required false))))))


(deftest a-query-template-child-can-forward-its-checked-parameter-name
  (let [[child branch binding] (repeatedly 3 random-uuid)
        name-slot (ids/slot-id (ids/fn-id "web.crud" :query-param) :param-name)
        writer {:id binding :fn-id child :slot-id name-slot :value-present false}
        request-reader {:name :request :slot-id (random-uuid)}
        name-reader {:name :param-name :slot-id (random-uuid)}
        context (fn [row]
                  {:graph {:fn-map {child {:id child :parent-ids []}}
                           :binding-by-fn-slot {[child name-slot] row}}
                   :root branch :history {child 1}
                   :versions {binding [(assoc row :branch-id branch :change-revision 1)]}})
        trace (fn [reader]
                (fn [_ _ {:keys [request param-name]}]
                  {:complete? true :original-frames [[child]]
                   :reads [{:reader request-reader :origin {:kind :supplied :value request}}
                           {:reader reader :origin {:kind :supplied :value param-name}}]}))
        checked? (fn [row reader]
                   (with-redefs-fn {#'surface/surface-names (constantly {:accepted #{:request :param-name}})
                                    #'query/template-trace (trace reader)}
                     #(#'query/template-child? (context row) child #{request-reader} #{name-reader} 1)))]
    (is (checked? writer name-reader))
    (is (not (checked? writer (assoc name-reader :slot-id (random-uuid)))))
    (is (not (checked? (assoc writer :type-override-fn-id (random-uuid)) name-reader)))))


(deftest a-form-query-child-keeps-the-literal-name-at-every-reader
  (let [[child branch binding] (repeatedly 3 random-uuid)
        name-slot (ids/slot-id (ids/fn-id "web.crud" :query-param) :param-name)
        writer {:id binding :fn-id child :slot-id name-slot :value-present true :value "version"}
        request-reader {:name :request :slot-id (random-uuid)}
        readers (set (repeatedly 4 #(hash-map :name :param-name :slot-id (random-uuid) :callbacks [])))
        context {:graph {:fn-map {child {:id child :parent-ids []}}
                         :binding-by-fn-slot {[child name-slot] writer}}
                 :root branch :history {child 1}
                 :versions {binding [(assoc writer :branch-id branch :change-revision 1)]}}
        trace (fn [_ _ {:keys [request]}]
                {:complete? true :original-frames [[child]]
                 :reads [{:reader request-reader :origin {:kind :supplied :value request}}]})
        checked? (fn [observed origin]
                   (with-redefs-fn {#'surface/surface-names (constantly {:accepted #{:request}})
                                    #'query/template-trace trace
                                    #'routes/literal-reader-index (constantly {:complete? true
                                                                               :readers-by-origin {{:binding-id origin} observed}})}
                     #(#'query/template-child? context child #{request-reader} readers 1)))]
    (is (checked? readers binding))
    (is (not (checked? (disj readers (first readers)) binding)))
    (is (not (checked? (conj (disj readers (first readers)) (assoc (first readers) :slot-id (random-uuid))) binding)))
    (is (not (checked? readers (random-uuid))))))


(deftest version-relays-yield-only-to-their-exact-callback-fallback
  (let [[parent edge callback nested usage carrier field branch] (repeatedly 8 random-uuid)
        owner (ids/fn-id "storage.versioned" :resolve-fn-rows)
        relay-id (migration/derived-id :archived-version-query-input owner [usage] [field])
        selector-id (migration/derived-id :callback-envelope-lookup callback [nested usage] [field])
        fallback-id (migration/derived-id :callback-envelope-operand selector-id :fallback)
        relay {:id relay-id :fn-id owner :scope-path [usage] :target-path [field]
               :expression-kind "projection" :value-present false
               :projection-path [branch] :projection-scope-path []}
        selection {:id selector-id :fn-id callback :scope-path [nested usage] :target-path [field]
                   :expression-kind "ref" :ref-fn-id callback-map/selector-id :value-present false}
        fallback {:id fallback-id :fn-id callback :scope-path [nested usage selector-id]
                  :target-path [(ids/slot-id callback-map/selector-id :fallback)]
                  :expression-kind "projection" :value-present false
                  :projection-path [branch] :projection-scope-path [nested]}
        handler {:id edge :fn-id parent :scope-path [] :expression-kind "ref" :ref-fn-id callback
                 :target-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)]}
        constraint (callback-map/declaration edge parent carrier #{selector-id fallback-id} {selector-id relay-id})
        ctx {:bindings {edge handler selector-id selection fallback-id fallback relay-id relay}
             :fns {callback {:constraint constraint}}}
        at-use (fn [row prefix] (assoc row :scope-path [] :origin-fn-id (:fn-id row) :origin-use-path prefix))
        replacement (at-use selection [edge])
        rows [(at-use relay [edge nested]) replacement]
        choose #(callback-map/with-forwarding % [parent [edge nested usage]] rows)]
    (is (= [replacement] (choose ctx)))
    (is (= rows (choose (assoc-in ctx [:bindings fallback-id :projection-path] [(random-uuid)]))))
    (is (= rows (choose (assoc-in ctx [:bindings fallback-id :type-override-fn-id] (random-uuid)))))
    (is (= rows (choose (assoc-in ctx [:bindings fallback-id :projection-scope-path] []))))))


(deftest only-the-generated-nil-branch-default-matches-the-nil-fallback
  (let [owner (ids/fn-id "storage.branches" :branch-chain)
        path [(ids/slot-id (ids/fn-id "core.collections" :get) :default)]
        scope [(random-uuid)]
        fallback {:expression-kind "value" :value-present true :value nil}
        row (merge fallback {:id (migration/derived-id :branch-native-default owner scope path)
                             :fn-id owner :scope-path scope :target-path path})
        matches? #(callback-map/branch-fallback-matches? {} scope %1 %2)]
    (is (matches? row fallback))
    (is (not (matches? row (assoc fallback :value false))))
    (is (not (matches? row (assoc fallback :value-present false))))
    (is (not (matches? (assoc row :id (random-uuid)) fallback)))
    (is (not (matches? (assoc row :value []) fallback)))))


(deftest branch-command-forwarding-retains-the-typed-callback-fallback
  (let [[edge caller usage field operand alternate type] (repeatedly 7 random-uuid)
        command (ids/fn-id "app.branches" :set-branch-policy!)
        generated {:id (migration/derived-id :branch-reader command [usage] [field])
                   :fn-id command :scope-path [usage] :target-path [field]
                   :expression-kind "projection" :value-present false
                   :projection-path [operand] :projection-scope-path []}
        fallback {:expression-kind "projection" :value-present false
                  :projection-path [alternate] :projection-scope-path [caller]}
        reader {:scope-path [caller edge usage]}
        descriptor {:name "write-policy" :type-fn-id type}
        fields {operand descriptor alternate descriptor}
        matches? (fn [fields reader generated fallback]
                   (callback-map/branch-command-fallback? fields reader generated fallback))]
    (is (matches? fields reader generated fallback))
    (is (not (matches? fields reader (assoc generated :id (random-uuid)) fallback)))
    (is (not (matches? fields reader generated (assoc fallback :projection-scope-path [edge]))))
    (is (not (matches? fields reader generated (assoc fallback :resolver-fn-id edge))))
    (is (not (matches? (assoc-in fields [alternate :type-fn-id] edge) reader generated fallback)))))


(deftest mapper-captures-follow-only-their-version-resolver-relay
  (let [[edge caller usage local outward] (repeatedly 5 random-uuid)
        mapper (ids/fn-id "storage.versioned" :_rv-mapped-rows)
        resolver (ids/fn-id "storage.versioned" :resolve-versioned-rows)
        fallback {:expression-kind "projection" :value-present false
                  :projection-path [outward] :projection-scope-path [caller]}
        reader (assoc fallback :id (migration/derived-id :archived-version-resolver-callback-input mapper [usage] [local])
                      :fn-id mapper :scope-path [usage] :target-path [local]
                      :projection-path [local] :projection-scope-path [])
        link-id (migration/derived-id :archived-version-resolver-input resolver [edge] [local])
        link (assoc fallback :id link-id :fn-id resolver :scope-path [edge] :target-path [local] :projection-scope-path [])
        source {:id edge :fn-id resolver :scope-path [] :target-path [(random-uuid)]
                :expression-kind "ref" :ref-fn-id mapper :value-present false}
        bindings {edge source link-id link}
        matches? #(callback-map/branch-fallback-matches? % [caller edge] reader fallback)]
    (is (matches? bindings))
    (is (not (matches? (dissoc bindings link-id))))
    (is (not (matches? (assoc-in bindings [edge :ref-fn-id] (random-uuid)))))
    (is (not (matches? (assoc-in bindings [link-id :projection-path] [(random-uuid)]))))))


(deftest preserve-the-order-of-authenticated-query-keys
  (doseq [named? [false true]]
    (let [[parent edge callback nested usage carrier field] (repeatedly 7 random-uuid)
          query (ids/fn-id "web.crud" :query-param)
          port (ids/slot-id query :param-name)
          previous-id (migration/derived-id :query-projection query [usage] [field])
          previous {:id previous-id :fn-id query :scope-path [usage] :target-path [field]
                    :expression-kind "projection" :value-present false
                    :projection-scope-path [] :projection-path [port]}
          address [[nested usage] [field]]
          ordered (cond-> [field] named? (conj :param-name))
          claim {:physical address :keys ordered :steps [[address previous-id]]
                 :fallback {:expression-kind "value" :value-present true :value nil}}
          fields {field {:id field :name "param-name"}}
          split (fn [original selected]
                  (#'maps/split-forwarded-selection {:rows {previous-id original} :stored-fields fields :query-label field}
                                                    callback carrier #{} [selected]))
          {:keys [rows forwarded]} (split previous claim)
          [selection _ preferred secondary] rows
          handler {:id edge :fn-id parent :scope-path [] :ref-fn-id callback :expression-kind "ref"
                   :target-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)]}
          constraint (callback-map/declaration edge parent carrier #{(:id selection)} forwarded)
          ctx {:bindings {edge handler previous-id previous (:id selection) selection}
               :fields fields :fns {callback {:constraint constraint}}}
          overlay (fn [row prefix]
                    (assoc row :scope-path [] :origin-fn-id (:fn-id row) :origin-use-path prefix))
          replacement (overlay selection [edge])
          both [(overlay previous [edge nested]) replacement]
          select-input #(callback-map/with-forwarding % [parent [edge nested usage]] both)]
      (is (= ordered (into [] (keep :value) [preferred secondary])))
      (is (= {(:id selection) previous-id} forwarded))
      (is (nil? (split (assoc previous :id (random-uuid)) claim)))
      (is (nil? (split (assoc previous :required true) claim)))
      (is (nil? (split previous (assoc claim :keys [(random-uuid) :param-name]))))
      (is (= [replacement] (select-input ctx)))
      (is (= both (select-input (update-in ctx [:fns callback] dissoc :constraint))))
      (is (= both (select-input (assoc-in ctx [:fields field :name] "other")))))))


(deftest late-fallback-accepts-either-authenticated-key-order
  (let [field (random-uuid)
        selection {:id (random-uuid) :target-path [field]}
        fallback {:expression-kind "value" :value-present true :value nil}
        recognize (fn [preferred secondary alternate]
                    (let [rows (into {}
                                     (map (fn [[operand row]]
                                            [(migration/derived-id :callback-envelope-operand (:id selection) operand)
                                             row]))
                                     {:preferred (assoc fallback :value preferred)
                                      :secondary (assoc fallback :value secondary)
                                      :fallback fallback})]
                      (#'maps/late-physical-fallback rows selection alternate)))]
    (is (= fallback (recognize field nil :default)))
    (is (= fallback (recognize field :default :default)))
    (is (= fallback (recognize :default field :default)))
    (is (nil? (recognize :default field :unrelated)))
    (is (nil? (recognize :default (random-uuid) :default)))
    (is (nil? (recognize nil field nil)))))


(deftest close-only-the-unused-nil-request-after-all-three-selectors
  (let [query (ids/fn-id "web.crud" :query-param)
        request (ids/slot-id query :request)
        record (random-uuid) owner (random-uuid) carrier (random-uuid)
        parent (random-uuid) edge (random-uuid) source [[edge] [request]]
        projections (mapv (fn [_]
                            (let [scope [(random-uuid)] target [(random-uuid)]]
                              {:id (migration/derived-id :query-projection query scope target)
                               :fn-id query :scope-path scope :target-path target :expression-kind "projection"
                               :projection-scope-path [] :projection-path [request] :value-present false}))
                          (range 3))
        claims (mapv (fn [{:keys [id scope-path target-path]}]
                       (let [physical [(into [edge] scope-path) target-path]]
                         {:address source :physical physical :steps [[physical id]] :keys [:request (first target-path)]
                          :fallback {:expression-kind "value" :value-present true :value nil}})) projections)
        context {:graph {:fn-map {parent {:id parent} owner {:id owner :parent-ids [query]} query {:id query}}}
                 :functions {owner {:input-type-fn-id record}}
                 :stored-fields (into {request {:name "request" :type-fn-id (ids/fn-id "web.ring-adapter" :ring-request-shape)}}
                                      (map #(vector (first (:target-path %)) {:name "request"})) projections)
                 :members {record [{:slot-id request :input-default {:value nil}}]}
                 :rows (into {edge {:ref-fn-id owner}} (map (juxt :id identity)) projections)
                 :query-label (random-uuid)
                 :query-users {[query [] request] projections}}
        split #(#'maps/split-forwarded-selection %1 parent carrier %2 %3)
        result (split context #{} claims)
        extra (assoc (first projections) :id (random-uuid))]
    (is (= 3 (count (:forwarded result))))
    (is (= {:fn-id parent :scope-path [edge] :target-path [request] :expression-kind "value"
            :value-present true :value nil}
           (dissoc (last (:rows result)) :id)))
    (is (nil? (split context #{source} claims)))
    (is (nil? (split context #{} (pop claims))))
    (is (nil? (split context #{} (assoc-in claims [0 :fallback :value] false))))
    (is (nil? (split (assoc-in context [:members record 0 :input-default] {:value false}) #{} claims)))
    (is (nil? (split (assoc-in context [:query-users [owner [] request]] [extra]) #{} claims)))
    (is (nil? (split (assoc-in context [:query-users [parent [edge] request]] [extra]) #{} claims)))
    (is (nil? (split (update-in context [:query-users [query [] request]] conj extra) #{} claims)))))


(deftest nullable-native-string-keeps-the-archived-key-order
  (let [slot (ids/slot-id (ids/fn-id "core.strings" :str-to-keyword) :string)
        input-alias (random-uuid)]
    (is (query-key/ordered-label? input-alias [slot] [input-alias]))
    (is (query-key/ordered-label? input-alias [slot] [input-alias :param-name]))
    (is (not (query-key/ordered-label? input-alias [slot] [:param-name input-alias])))
    (is (not (query-key/ordered-label? input-alias [slot] [(random-uuid)])))))


(deftest nullable-query-substitution-is-local-to-the-certified-callback
  (let [[parent edge owner caller via-owner input-alias] (repeatedly 6 random-uuid)
        choice (ids/fn-id "core.logic" :coalesce)
        query (ids/fn-id "web.crud" :query-param)
        original (ids/fn-id "web.crud" :_query-param-keyword-key)
        nullable (ids/fn-id "web.crud" :_query-param-nullable-key)
        getter (ids/fn-id "core.collections" :get)
        via (ids/binding-id query (ids/slot-id choice :default))
        old (ids/binding-id via-owner (ids/slot-id choice :value))
        list-id (ids/binding-id original (ids/slot-id (ids/fn-id "core.collections" :get-in) :path))
        request (ids/slot-id original :request)
        label (ids/slot-id input-alias :param-name)
        string (ids/slot-id (ids/fn-id "core.strings" :str-to-keyword) :string)
        projection (fn [scope target source] (#'query-key/projection scope target (ids/slot-id query source)))
        req (projection [via old] request :request)
        key (projection [via old list-id (ids/binding-list-item-id list-id 1)] label :param-name)
        ref (fn [fn-id id scope slot target]
              {:id id :fn-id fn-id :scope-path scope :target-path [slot]
               :expression-kind "ref" :ref-fn-id target :value-present false})
        original-ref (ref via-owner old [] (ids/slot-id choice :value) original)
        prefix [caller via]
        replacement (migration/derived-id :callback-query-key owner prefix)
        redirect (ref owner replacement prefix (ids/slot-id choice :value) nullable)
        selection (fn [arg field]
                    (let [scope (conj prefix replacement (ids/binding-id nullable (ids/slot-id getter arg)))]
                      (ref owner (migration/derived-id :callback-envelope-lookup owner scope [field])
                           scope field callback-map/selector-id)))
        coll (selection :coll request)
        kw (selection :key string)
        claims {replacement old (:id coll) (:id req) (:id kw) (:id key)}
        handler (ref parent edge [] (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler) owner)
        ctx {:bindings (into {} (map (juxt :id identity))
                             [handler original-ref req key redirect coll kw (ref query via [] (ids/slot-id choice :default) via-owner)])
             :fields {request {:name "request"} label {:name "param-name"}}
             :fns {owner {:constraint (callback-map/declaration edge parent (random-uuid) (keys claims) claims)}}}
        at (fn [row path] (assoc row :origin-fn-id (:fn-id row) :origin-use-path path))
        stage (fn [ctx path originals suffix]
                (let [overlay (at (assoc redirect :scope-path suffix) [edge])
                      rows (conj (mapv #(at % path) originals) overlay)]
                  (callback-map/with-query-readers ctx [parent path] rows)))
        single? #(#'codec/single-writer? (assoc % :owner owner :callback {:writer edge :caller parent})
                                         via-owner prefix replacement [(assoc redirect :scope-path []) original-ref])
        read-counts #(vector (count (stage % [edge caller] [req key] [via]))
                             (count (stage % [edge caller via] [original-ref] [])))]
    (is (= [1 1] (read-counts ctx)))
    (is (single? ctx))
    (is (callback-map/local-query-reader? ctx [parent [edge caller via]] (at (assoc redirect :scope-path []) [edge])))
    (doseq [changed [(dissoc ctx :fns) (update ctx :bindings dissoc (:id kw))
                     (assoc-in ctx [:bindings (:id coll) :required] true)
                     (assoc-in ctx [:bindings old :type-override-fn-id] (random-uuid))
                     (assoc-in ctx [:bindings replacement :scope-path] [via])]]
      (is (not (callback-map/local-query-reader? changed [parent [edge caller via]] (at (assoc redirect :scope-path []) [edge]))))
      (is (not (single? changed)))
      (is (= [3 2] (read-counts changed))))))


(deftest inherited-limit-requires-both-reads-to-reach-the-original-literal
  (let [[owner field id other] (repeatedly 4 random-uuid)
        row {:id id :slot-id field :value 12 :value-present true}
        at [[owner []] [field]]
        analysis (assoc-in {} [:scopes [] :bindings at]
                           {:origin-fn-id owner :binding-id id :expression {:kind :value :value 12}})
        matches? (partial #'recent/literal-reader? analysis owner)]
    (is (matches? row [at at]))
    (is (not (matches? row [])))
    (is (not (matches? row [at [[owner []] [other]]])))
    (is (not (matches? (assoc row :id other) [at at])))
    (is (not (matches? (assoc row :value 7) [at at])))))
