(ns graphden.input.stored-route-scopes-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.package-identity :as package]
    [graphden.input.stored-marketplace :as marketplace]
    [graphden.input.stored-route-scopes :as scopes]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(deftest secret-deletion-has-a-fixed-number-of-lookup-and-cleanup-partitions
  (let [secret (partial ids/fn-id "app.secrets")
        data (secret :_delete-secret-data)
        lookup (secret :_find-fn-usages-li-bindings)
        apply-id (secret :_delete-secret-apply)
        storage (secret :_delete-secret-apply-do-storage-cleanup)
        edge (fn [from to] {:id (random-uuid) :fn-id from :expression-kind "ref" :scope-path [] :ref-fn-id to})
        calls (repeatedly 4 #(edge data lookup))
        apply-edge (edge data apply-id)
        cleanup (edge apply-id storage)
        rows (concat calls [apply-edge cleanup])
        ids #{data lookup apply-id storage}
        ctx {:fns (zipmap ids (repeat {})) :bindings (into {} (map (juxt :id identity)) rows)}
        extra (edge data lookup)]
    (with-redefs [owned/owned-fn-id? ids]
      (is (= (into #{[(:id apply-edge)] [(:id apply-edge) (:id cleanup)]} (map (comp vector :id) calls))
             (scopes/partitions ctx data)))
      (is (nil? (scopes/partitions (update ctx :bindings dissoc (:id cleanup)) data)))
      (is (nil? (scopes/partitions (assoc-in ctx [:bindings (:id extra)] extra) data)))
      (is (nil? (scopes/partitions (assoc-in ctx [:fns data :parent-ids] [data]) data)))
      (is (nil? (scopes/partitions ctx (random-uuid)))))
    (with-redefs [owned/owned-fn-id? (disj ids lookup)]
      (is (nil? (scopes/partitions ctx data))))))


(deftest optional-filters-must-converge-on-the-same-prior-stage
  (let [[search tag-filter category-filter] (repeatedly 3 random-uuid)
        [tag category mine] (map #(ids/fn-id "app.marketplace" %) [:_mkf-by-tag :_mkf-by-category :_mkf-by-mine])
        choice (ids/fn-id "core.logic" :if)
        filter-id (ids/fn-id "core.hof" :filter)
        local-bases {search filter-id tag choice tag-filter filter-id category choice category-filter filter-id}
        edge (fn [from field to]
               (let [slot (ids/slot-id (local-bases from) field)]
                 {:id (ids/binding-id from slot) :fn-id from :expression-kind "ref" :scope-path []
                  :target-path [slot] :ref-fn-id to}))
        rows [(edge search :coll tag)
              (edge tag :then category) (edge tag :else tag-filter) (edge tag-filter :coll category)
              (edge category :then mine) (edge category :else category-filter) (edge category-filter :coll mine)]
        ctx {:fns (update-vals local-bases #(hash-map :parent-ids [%]))
             :bindings (into {} (map (juxt :id identity)) rows)}
        last-id (:id (peek rows))
        owned-ids (conj (set (keys local-bases)) mine)]
    (with-redefs [owned/owned-fn-id? owned-ids]
      (is (= 4 (count (scopes/partitions ctx search))))
      (is (nil? (scopes/partitions (update ctx :bindings dissoc last-id) search)))
      (is (nil? (scopes/partitions (assoc-in ctx [:bindings last-id :ref-fn-id] tag) search)))
      (is (nil? (scopes/partitions (assoc-in ctx [:bindings last-id :scope-path] [last-id]) search))))
    (with-redefs [owned/owned-fn-id? (disj owned-ids mine)]
      (is (nil? (scopes/partitions ctx search))))))


(deftest persisted-handler-prefix-matches-the-analyzed-occurrence
  (let [prefix (vec (repeatedly 4 random-uuid))
        handler (random-uuid)
        expected (conj prefix handler)]
    (doseq [path [prefix (mapv str prefix)]]
      (is (= expected (#'scopes/handler-path {:scope-path path :id handler}))))))


(deftest mcp-run-path-needs-the-selected-source-identity
  (let [[owner target other field] (repeatedly 4 random-uuid)
        row {:id (ids/binding-id owner field) :fn-id owner :target-path [field]
             :ref-fn-id target :expression-kind "ref" :value-present false}
        ctx {:fields {field {:name "value"}}}
        path #(#'scopes/call-path ctx {owner [%1]} %2 owner [["value" {:target target}]])]
    (is (= [(:id row)] (path row #{target})))
    (is (= [(:id row)] (path (assoc row :target-path [(str field)]) #{target})))
    (is (nil? (path row #{other})))
    (is (nil? (path (assoc row :ref-fn-id other) #{other target})))
    (is (nil? (path (assoc row :id (random-uuid)) #{target})))))


(deftest standalone-secret-usage-search-accepts-only-the-four-owned-lookups
  (let [lookup (ids/fn-id "app.secrets" :_find-fn-usages-li-bindings)
        owner (ids/fn-id "app.secrets" :find-fn-usages)
        child (ids/fn-id "app.secrets" :_delete-secret-usages)
        ids #{owner child lookup}
        calls (vec (repeatedly 5 random-uuid))
        frozen (fn [n]
                 {:fns {owner {} child {:parent-ids [owner]} lookup {}}
                  :bindings (into {} (for [id (take n calls)]
                                       [id {:id id :fn-id owner :expression-kind "ref" :scope-path [] :ref-fn-id lookup}]))})]
    (doseq [id [owner child]]
      (with-redefs [owned/owned-fn-id? ids]
        (is (= (set (map vector (take 4 calls))) (scopes/partitions (frozen 4) id)))
        (is (nil? (scopes/partitions (frozen 3) id)))
        (is (nil? (scopes/partitions (frozen 5) id))))
      (with-redefs [owned/owned-fn-id? (disj ids lookup)]
        (is (nil? (scopes/partitions (frozen 4) id)))))))


(deftest marketplace-partitions-require-authorized-complete-paths
  (let [market (partial ids/fn-id "app.marketplace")
        route (market :api-marketplace-index)
        query (market :_mkf-by-q)
        edges (repeatedly 4 #(hash-map :id (random-uuid) :fn-id route :expression-kind "ref"
                                       :scope-path [] :ref-fn-id query))
        ctx {:bindings (into {} (map (juxt :id identity)) edges)}]
    (with-redefs [owned/owned-fn-id? #{route}]
      (is (nil? (scopes/partitions ctx route))))
    (with-redefs [owned/owned-fn-id? #{route query}]
      (is (= (set (map (comp vector :id) edges)) (scopes/partitions ctx route)))
      (is (nil? (scopes/partitions (update ctx :bindings dissoc (:id (first edges))) route)))
      (is (nil? (scopes/partitions (assoc-in ctx [:fns query :parent-ids] [route]) route))))))


(deftest standalone-marketplace-views-retain-their-route-bounds
  (let [market (partial ids/fn-id "app.marketplace")]
    (doseq [[view target occurrences] [[:marketplace-listing :_mkf-by-q 4]
                                       [:marketplace-root :_mkf-by-q 8]
                                       [:marketplace-item-root :_mki-rows 29]
                                       [:storefront-listing :_sf-by-q 4]
                                       [:storefront-body :_sf-by-q 8]]]
      (let [root (market view)
            query (market target)
            make-edge #(hash-map :id (random-uuid) :fn-id root :expression-kind "ref"
                                 :scope-path [] :ref-fn-id query)
            edges (repeatedly occurrences make-edge)
            extra (make-edge)
            ctx {:bindings (into {} (map (juxt :id identity)) edges)}]
        (with-redefs [owned/owned-fn-id? #{root query}]
          (is (= (set (map (comp vector :id) edges)) (scopes/partitions ctx root)))
          (is (nil? (scopes/partitions (assoc-in ctx [:bindings (:id extra)] extra) root)))
          (is (nil? (scopes/partitions (update ctx :bindings dissoc (:id (first edges))) root))))))))


(deftest standalone-listings-compile-the-catalog-once-and-read-it-per-invocation
  (let [market (partial ids/fn-id "app.marketplace")]
    (doseq [[view catalog uses] [[:storefront-listing :storefront-cards 1]
                                 [:marketplace-listing :marketplace-cards 2]]]
      (let [owner (market view)
            cards (market catalog)
            edges (repeatedly uses #(hash-map :id (random-uuid) :fn-id owner :expression-kind "ref"
                                              :scope-path [] :ref-fn-id cards))
            frozen {:fns {owner {:id owner} cards {:id cards :name (name catalog)}}
                    :members {} :fields {} :bindings (into {} (map (juxt :id identity)) edges)}
            calls (atom [])
            compile! (fn [_ id _]
                       (swap! calls conj id)
                       {:analysis {:status :checked :required-addresses #{}
                                   :public-input {:root {:fields []}}
                                   :scopes {[] {:signature {:return [:list :text] :effects #{:db}
                                                            :call-time-effects #{} :execution #{:jvm-server}}}}}
                        :invoke (fn [_ ctx] [(:item ctx)])})]
        (with-redefs [owned/owned-fn-id? #{owner cards}]
          (let [program (marketplace/prepare frozen owner {} compile!)
                read! (get-in program [:trusted cards :impl])]
            (is (= catalog (get-in program [:trusted cards :signature :name])))
            (is (= ["first"] (read! {} {:item "first"})))
            (is (= ["second"] (read! {} {:item "second"}))))
          (is (nil? (marketplace/prepare (assoc-in frozen [:bindings (random-uuid)]
                                                   {:scope-path [(:id (first edges))]})
                                         owner {} compile!)))
          (is (= [cards] @calls)))))))


(deftest standalone-fragments-must-retain-the-installed-route-edges
  (let [root (ids/fn-id "app.marketplace" :marketplace-listing)
        target (ids/fn-id "app.marketplace" :_mkf-by-q)
        fragment (random-uuid)
        edge (fn [from to] {:id (random-uuid) :fn-id from :expression-kind "ref" :scope-path [] :ref-fn-id to})
        entry (edge root fragment)
        calls (repeatedly 4 #(edge fragment target))
        snapshot {:fns (zipmap [root fragment target] (repeat {:parent-ids []}))
                  :bindings (into {} (map (juxt :id identity)) (cons entry calls))}
        paths (set (map (comp vector :id) calls))
        installed (scopes/installed-fragments snapshot)
        ctx (update snapshot :bindings dissoc (:id entry))
        changed (update ctx :bindings dissoc (:id (first calls)))
        extra (edge fragment target)]
    (with-redefs [owned/owned-fn-id? #{root fragment target}]
      (is (= paths (scopes/fragment-partitions ctx fragment installed)))
      (is (nil? (scopes/fragment-partitions ctx fragment {})))
      (is (nil? (scopes/fragment-partitions changed fragment installed)))
      (is (nil? (scopes/fragment-partitions (assoc-in changed [:bindings (:id extra)] extra) fragment installed)))
      (is (nil? (scopes/fragment-partitions (assoc-in ctx [:bindings (:id extra)] extra) fragment installed)))
      (is (empty? (scopes/installed-fragments (update snapshot :bindings dissoc (:id (first calls)))))))
    (with-redefs [owned/owned-fn-id? #{root fragment}]
      (is (nil? (scopes/fragment-partitions ctx fragment installed))))))


(deftest standalone-command-and-cleanup-subtrees-require-complete-callers
  (doseq [[root leaf occurrences params]
          [[(ids/fn-id "app.inheritance" :parse-inheritance-command)
            (ids/fn-id "app.inheritance" :_inheritance-wire-single) 7 ["body"]]
           [(ids/fn-id "app.secrets" :find-fn-usages)
            (ids/fn-id "app.secrets" :_find-fn-usages-li-bindings) 4 nil]]]
    (let [fragment (random-uuid)
          edge (fn [from to] {:id (random-uuid) :fn-id from :expression-kind "ref" :scope-path [] :ref-fn-id to})
          calls (repeatedly (dec occurrences) #(edge fragment leaf))
          direct (edge root leaf)
          rows (into [direct (edge root fragment)] calls)
          graph {:fns {root {} fragment {} leaf {:lambda-params params}}
                 :bindings (into {} (map (juxt :id identity)) rows)}
          installed (scopes/installed-fragments graph)]
      (with-redefs [owned/owned-fn-id? #{root fragment leaf}]
        (is (= (set (map (comp vector :id) calls)) (scopes/fragment-partitions graph fragment installed)))
        (is (empty? (scopes/installed-fragments (update graph :bindings dissoc (:id direct)))))
        (is (nil? (scopes/fragment-partitions (update graph :bindings dissoc (:id (first calls))) fragment installed)))
        (when params
          (is (empty? (scopes/installed-fragments (assoc-in graph [:fns leaf :lambda-params] ["changed"])))))))))


(deftest standalone-tag-filter-requires-both-category-paths
  (let [owner (random-uuid)
        nested (random-uuid)
        filter-id (ids/fn-id "core.hof" :filter)
        choice (ids/fn-id "core.logic" :if)
        market (partial ids/fn-id "app.marketplace")
        category (market :_mkf-by-category)
        mine (market :_mkf-by-mine)
        edge (fn [from parent key to]
               (let [slot (ids/slot-id parent key)]
                 {:id (ids/binding-id from slot) :fn-id from :scope-path [] :target-path [slot]
                  :expression-kind "ref" :ref-fn-id to}))
        start (edge owner filter-id :coll category)
        predicate (edge owner filter-id :pred (market :_mkf-tag?))
        direct (edge category choice :then mine)
        arm (edge category choice :else nested)
        indirect (edge nested filter-id :coll mine)
        ctx {:fns {owner {:parent-ids [filter-id]} category {:parent-ids [choice]} nested {:parent-ids [filter-id]}}
             :bindings (into {} (map (juxt :id identity)) [start predicate direct arm indirect])}
        split #(scopes/verified-filter-partitions % owner)]
    (with-redefs [owned/owned-fn-id? (constantly true)]
      (is (= #{[(:id start) (:id direct)] [(:id start) (:id arm) (:id indirect)]} (split ctx)))
      (doseq [changed [(assoc-in ctx [:bindings (:id predicate) :ref-fn-id] (random-uuid))
                       (assoc-in ctx [:bindings (:id indirect) :ref-fn-id] (random-uuid))
                       (assoc-in ctx [:bindings (:id arm) :scope-path] [(random-uuid)])
                       (update ctx :bindings dissoc (:id direct))]]
        (is (nil? (split changed)))))
    (with-redefs [owned/owned-fn-id? (complement #{owner})]
      (is (nil? (split ctx))))))


(deftest standalone-usage-rows-use-the-same-four-lookup-paths
  (let [rows (ids/fn-id "app.secrets" :_find-fn-usages-rows)
        lookup (ids/fn-id "app.secrets" :_find-fn-usages-li-bindings)
        calls (vec (repeatedly 4 random-uuid))
        binding (fn [id] {:id id :fn-id rows :expression-kind "ref" :scope-path [] :ref-fn-id lookup})
        ctx {:fns {rows {} lookup {}} :bindings (zipmap calls (map binding calls))}]
    (is (= (set (map vector calls)) (scopes/cleanup-partitions ctx rows)))
    (is (nil? (scopes/cleanup-partitions (update ctx :bindings dissoc (first calls)) rows)))
    (is (nil? (scopes/cleanup-partitions (assoc-in ctx [:bindings (first calls) :ref-fn-id] rows) rows)))))


(deftest only-the-direct-package-validation-starts-an-independent-walk
  (let [owner (ids/fn-id "web.crud" :process-create-entity)
        target (ids/fn-id "web.crud" :_create-validation)
        field (random-uuid)
        edge (ids/binding-id owner field)
        call {:id edge :fn-id owner :scope-path [] :target-path [field]
              :expression-kind "ref" :ref-fn-id target :value-present false}
        ctx {:fields {field {:name "validation"}} :bindings {edge call}}
        paths #(scopes/validation-partitions % owner)]
    (with-redefs [package/known? #{owner target}]
      (is (= #{[edge]} (paths ctx)))
      (is (nil? (paths (assoc-in ctx [:bindings edge :scope-path] [(random-uuid)]))))
      (is (nil? (paths (assoc-in ctx [:bindings edge :id] (random-uuid)))))
      (is (nil? (paths (assoc-in ctx [:bindings edge :ref-fn-id] owner))))
      (is (nil? (paths (assoc-in ctx [:bindings (random-uuid)] call)))))
    (with-redefs [package/known? #{owner}]
      (is (nil? (paths ctx))))))


(deftest handler-validation-partition-requires-both-edges
  (let [handler (ids/fn-id "web.crud" :update-entity-handler)
        process (ids/fn-id "web.crud" :process-update-entity)
        validation (ids/fn-id "web.crud" :_update-validation)
        result (random-uuid)
        field (random-uuid)
        edge (fn [from slot to]
               {:id (ids/binding-id from slot) :fn-id from :scope-path [] :target-path [slot]
                :expression-kind "ref" :ref-fn-id to :value-present false})
        call (edge handler result process)
        check (edge process field validation)
        ctx {:fields {result {:name "result"} field {:name "validation"}}
             :bindings {(:id call) call (:id check) check}}
        paths #(scopes/validation-partitions % handler)]
    (with-redefs [package/known? #{handler process validation}]
      (is (= #{[(:id call) (:id check)]} (paths ctx)))
      (is (nil? (paths (update ctx :bindings dissoc (:id call)))))
      (is (nil? (paths (assoc-in ctx [:bindings (:id check) :ref-fn-id] process))))
      (is (nil? (paths (assoc-in ctx [:bindings (:id call) :terminal] true)))))))


(deftest direct-deletion-bounds-only-the-five-known-counts
  (let [owner (ids/fn-id "web.crud" :process-delete-entity)
        total (ids/fn-id "web.crud" :_delete-fn-refs-total)
        edge (fn [] {:id (random-uuid) :fn-id owner :ref-fn-id total :scope-path [] :expression-kind "ref"})
        calls (repeatedly 5 edge)
        extra (edge)
        ctx {:fns {owner {} total {}} :bindings (into {} (map (juxt :id identity)) calls)}]
    (with-redefs [package/known? #{owner total}]
      (is (= (set (map (comp vector :id) calls)) (scopes/partitions ctx owner)))
      (is (nil? (scopes/partitions (update ctx :bindings dissoc (:id (first calls))) owner)))
      (is (nil? (scopes/partitions (assoc-in ctx [:bindings (:id extra)] extra) owner)))
      (is (nil? (scopes/partitions ctx (random-uuid)))))
    (with-redefs [package/known? #{owner}]
      (is (nil? (scopes/partitions ctx owner))))))


(deftest view-save-bounds-one-verified-namespace-check
  (let [view (partial ids/fn-id "app.views")
        owner (view :_view-save-command)
        parser (view :parse-view-command)
        check (view :_vc-command-namespace-id)
        edge {:id (random-uuid) :fn-id parser :expression-kind "ref" :scope-path [] :ref-fn-id check}
        extra (assoc edge :id (random-uuid))
        ctx {:fns {owner {:parent-ids [parser]} parser {} check {}} :bindings {(:id edge) edge}}]
    (with-redefs [package/known? #{owner parser check}]
      (is (= #{[(:id edge)]} (scopes/partitions ctx owner)))
      (is (nil? (scopes/partitions (assoc-in ctx [:bindings (:id extra)] extra) owner)))
      (is (nil? (scopes/partitions (assoc-in ctx [:bindings (:id edge) :expression-kind] "value") owner))))
    (with-redefs [package/known? #{owner}]
      (is (nil? (scopes/partitions ctx owner))))))


(deftest direct-delete-handler-requires-five-known-reference-counts
  (let [handler (ids/fn-id "web.crud" :delete-entity-handler)
        process (ids/fn-id "web.crud" :process-delete-entity)
        total (ids/fn-id "web.crud" :_delete-fn-refs-total)
        edge (fn [from to] {:id (random-uuid) :fn-id from :expression-kind "ref" :scope-path [] :ref-fn-id to})
        entry (edge handler process)
        calls (repeatedly 5 #(edge process total))
        ctx {:fns (zipmap [handler process total] (repeat {}))
             :bindings (into {} (map (juxt :id identity)) (cons entry calls))}]
    (with-redefs [package/known? #{handler process total}]
      (is (= (set (map #(vector (:id entry) (:id %)) calls)) (scopes/deletion-partitions ctx handler)))
      (is (nil? (scopes/deletion-partitions (update ctx :bindings dissoc (:id (first calls))) handler))))
    (with-redefs [package/known? #{handler process}]
      (is (nil? (scopes/deletion-partitions ctx handler))))))
