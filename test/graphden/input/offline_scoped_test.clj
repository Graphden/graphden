(ns graphden.input.offline-scoped-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-scoped :as scoped]))


(deftest shared-reader-follows-a-single-coinstalled-projection
  (let [[parent child edge writer inner field] (repeatedly 6 random-uuid)
        source [(migration/derived-id :lexical-field writer)]
        project (fn [id owner via from]
                  {:id (migration/derived-id :lexical-read id via [field]) :fn-id owner
                   :scope-path via :target-path [field] :expression-kind "projection"
                   :projection-path from :projection-scope-path [] :value-present false})
        rows [{:id writer :fn-id parent :scope-path [] :target-path source
               :expression-kind "value" :value-present true :value nil}
              {:id edge :fn-id parent :scope-path [] :target-path [(random-uuid)]
               :expression-kind "ref" :ref-fn-id child}
              (project inner child [inner] [field])
              (project writer parent [edge inner] source)]
        stamp {:change-id (random-uuid) :branch-id (random-uuid) :change-revision 1}
        history (mapv #(merge % stamp {:input-binding-id (:id %) :id (random-uuid)}) rows)
        old [[parent [edge inner]] [field]]
        new [[parent [edge]] [field]]
        reader (:id (last rows))
        plan {:mapping {:binding-origins (scoped/index-readers {} (drop 2 rows))}
              :additions {:input-binding rows :input-binding-version history
                          :fn-slot [{:id (migration/derived-id :implicit-input-member child field)}]}}
        moved (scoped/relay-shared-reads plan)]
    (is (= (assoc-in rows [3 :scope-path] [edge]) (get-in moved [:additions :input-binding])))
    (is (= (assoc-in history [3 :scope-path] [edge]) (get-in moved [:additions :input-binding-version])))
    (is (= reader (get-in plan [:mapping :binding-origins old])))
    (is (= reader (get-in moved [:mapping :binding-origins new])))
    (is (not (contains? (get-in moved [:mapping :binding-origins]) old)))
    (is (= {old writer} (scoped/index-readers {old writer} [(last rows)])))
    (is (= moved (scoped/relay-shared-reads moved)))
    (doseq [changed [(assoc-in plan [:mapping :binding-origins new] writer)
                     (assoc-in plan [:mapping :binding-origins old] writer)
                     (assoc-in plan [:additions :input-binding-version 2 :change-revision] 2)
                     (assoc-in plan [:additions :input-binding-version 0 :deleted-at] java.time.Instant/EPOCH)
                     (assoc-in plan [:additions :fn-slot] [])
                     (assoc-in plan [:additions :input-binding 3 :id] (random-uuid))
                     (update-in plan [:additions :input-binding] conj
                                (assoc (last rows) :id (random-uuid) :scope-path [edge]))]]
      (is (= changed (scoped/relay-shared-reads changed))))))


(deftest historical-reader-path-needs-each-edge-at-the-writer-cutoff
  (let [[root owner destination writer edge slot] (repeatedly 6 random-uuid)
        before #inst "2026-01-01T00:00:00"
        cutoff #inst "2026-01-01T00:00:01"
        after #inst "2026-01-01T00:00:02"
        literal {:id writer :fn-id owner :slot-id destination :value-present true :value false}
        reference {:id edge :fn-id owner :slot-id slot :ref-fn-id (random-uuid)}
        stamp (fn [row created] (assoc row :id (random-uuid) :branch-id root :created-at created :binding-id (:id row)))
        history [(stamp literal cutoff) (stamp reference before)]
        ctx {:root-branch root :bindings-by-id {writer literal edge reference}
             :function-versions {owner [{:id (random-uuid) :branch-id root :created-at before}]}
             :versions (group-by :binding-id history)
             :versions-by-field (group-by (juxt :fn-id :slot-id) history)}
        check #(#'scoped/unrevisioned-path? % literal [edge] #{})]
    (is (check ctx))
    (let [item (random-uuid)
          append (assoc (dissoc reference :ref-fn-id) :list-append true)
          birth (stamp append before)
          operand {:id (random-uuid) :branch-id root :binding-id edge :item-id item
                   :ref-fn-id (random-uuid) :created-at cutoff}
          listed (-> ctx
                     (assoc :migrated-lists #{edge} :list-uses {item {:event operand :path [edge item]}})
                     (assoc-in [:bindings-by-id edge] append)
                     (assoc-in [:versions edge] [birth])
                     (assoc-in [:versions-by-field [owner slot]] [birth]))
          valid? #(#'scoped/unrevisioned-path? % literal [item] #{})]
      (is (valid? listed))
      (doseq [changed [(assoc-in listed [:list-uses item :event :created-at] after)
                       (assoc-in listed [:list-uses item :event :branch-id] (random-uuid))
                       (assoc-in listed [:list-uses item :event :change-revision] 4)
                       (assoc-in listed [:list-uses item :path] [item])
                       (assoc-in listed [:versions edge 0 :created-at] after)
                       (assoc listed :migrated-lists #{})]]
        (is (not (valid? changed)))))
    (let [again (assoc (stamp literal after) :change-id (random-uuid) :change-revision 7)
          replay (fn [event]
                   (let [events [event (first history)]]
                     (-> ctx
                         (assoc-in [:versions writer] events)
                         (assoc-in [:versions-by-field [owner destination]] (reverse events)))))]
      (is (check (replay again)))
      (is (check (replay (dissoc again :change-revision))))
      (is (check (replay (stamp literal after))))
      (doseq [changed [(assoc again :created-at cutoff)
                       (assoc again :branch-id (random-uuid))
                       (assoc again :deleted-at after)
                       (assoc again :value nil)
                       (assoc again :type-override-fn-id (random-uuid))
                       (dissoc again :change-id)]]
        (is (not (check (replay changed)))))
      (is (not (check (assoc-in (replay again) [:versions edge 0 :created-at] after)))))
    (is (check (assoc-in ctx [:versions edge 0 :created-at] cutoff)))
    (doseq [changed [(assoc-in ctx [:versions edge 0 :created-at] after)
                     (assoc-in ctx [:function-versions owner 0 :created-at] after)
                     (assoc-in ctx [:versions edge 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:versions writer 0 :value] nil)
                     (assoc-in ctx [:versions writer 0 :change-revision] 4)
                     (assoc-in ctx [:versions edge 0 :deleted-at] cutoff)
                     (update-in ctx [:versions writer] conj (stamp literal after))
                     (update-in ctx [:versions-by-field [owner slot]] conj (stamp reference before))
                     (update ctx :bindings-by-id dissoc edge)]]
      (is (not (check changed))))
    (is (not (#'scoped/unrevisioned-path? ctx literal [edge] #{(random-uuid)})))))


(deftest late-operand-stamps-only-its-own-projection
  (let [[branch owner writer append item other target] (repeatedly 7 random-uuid)
        row {:id writer :fn-id owner :value-present true :value false}
        start {:id (random-uuid) :branch-id branch :created-at #inst "2026-01-01"}
        birth (assoc start :id (random-uuid) :created-at #inst "2026-01-02" :item-id item)
        ctx {:root-branch branch :versions {writer [start]} :list-uses {item {:event birth}}}
        delayed #(#'scoped/later-operands % row [[[item] [target]] [[other] [target]]])
        claim {:paths [[[append item] [target]] [[other] [target]]] :projection-births {[append item] birth}}
        emitted (:additions (scoped/shared-writer {} {} row claim (random-uuid) 0 [start]))
        stamps (into {} (map (juxt :scope-path :created-at)) (:input-binding-version emitted))]
    (is (= {[item] birth} (delayed ctx)))
    (let [change {:change-id (random-uuid) :change-revision 7}
          item-event (merge birth change)
          numbered (assoc ctx :versions {writer [(merge start change)]}
                          :list-uses {item {:revision 7}} :item-history {item [item-event]})]
      (is (= {[item] item-event} (delayed numbered)))
      (is (nil? (delayed (assoc-in numbered [:list-uses item :revision] 8))))
      (is (nil? (delayed (assoc-in numbered [:item-history item 0 :change-id] (random-uuid)))))
      (is (nil? (delayed (update-in numbered [:item-history item] conj item-event)))))
    (is (nil? (delayed (assoc-in ctx [:list-uses item :event :author-label] "other"))))
    (is (nil? (delayed (assoc-in ctx [:list-uses item :event :change-revision] 4))))
    (is (= {[other] (:created-at start) [append item] (:created-at birth)} stamps))
    (is (= [(:created-at start)] (mapv :created-at (:fn-slot-version emitted))))
    (is (= #{writer} (#'scoped/delayed-conflicts {writer row} {writer claim} #{[owner [[append item] [target]]]})))))


(deftest branched-implicit-input-needs-one-root-installation
  (let [[root owner edge change] (repeatedly 4 random-uuid)
        birth {:id (random-uuid) :branch-id root :change-id change :change-revision 7
               :created-at #inst "2026-01-01" :fn-id owner :author-label "installer"}
        event (assoc birth :id (random-uuid) :binding-id edge :created-at #inst "2026-01-02")
        source {:fn-id owner :id edge}
        check (fn [owners events fixed?]
                (#'scoped/installed-input?
                 root {owner owners} {edge events}
                 (delay (fn [id stamp] (and (= owner id) (= event stamp) fixed?)))
                 source))]
    (is (check [birth] [event] true))
    (is (not (check [birth] [event] false)))
    (is (not (check [birth birth] [event] true)))
    (is (not (check [birth] [event event] true)))
    (doseq [delta [{:branch-id (random-uuid)} {:change-id (random-uuid)}
                   {:change-revision 8} {:author-label "another"}
                   {:deleted-at (:created-at event)} {:merge-edge-id (random-uuid)}]]
      (is (not (check [(merge birth delta)] [event] true)))
      (is (not (check [birth] [(merge event delta)] true))))))


(deftest focused-literal-trace-carries-its-own-failure
  (let [owner (random-uuid)
        row {:id (random-uuid) :value-present true :value nil}
        initial {:owner owner :retry-literal-trace? :sparse-callback-presence :complete? false}
        check (fn [reason]
                (let [error (ex-info "trace" {:reason reason})
                      trace {:answers {:graphden.input.source-env-routes/origins {:error error}}}
                      layout {:literal-index (fn [id b] (when (= [owner row] [id b]) trace))}]
                  (#'scoped/reader-index layout initial row)))
        missing (check :owner)]
    (is (:missing-owner? missing))
    (is (false? (:retry-literal-trace? missing)))
    (is (false? (:complete? missing)))
    (is (= missing (#'scoped/reader-index {} missing row)))
    (is (false? (:missing-owner? (check :budget))))
    (is (false? (:missing-owner? (check :reader-id))))
    (is (= initial (#'scoped/reader-index {} initial {:ref-fn-id (random-uuid)})))))


(deftest generated-origins-follow-the-final-reader-only
  (let [[owner field edge id removed writer] (repeatedly 6 random-uuid)
        row {:id id :fn-id owner :scope-path [edge] :target-path [field]}
        address [[owner []] [field]]
        prior (scoped/defer-readers {:mapping {:binding-origins {}}} [row (assoc row :id removed)])
        moved (assoc-in prior [:additions :input-binding] [(assoc row :scope-path [])])
        done (scoped/index-final-readers moved)]
    (is (empty? (get-in prior [:mapping :binding-origins])))
    (is (= {address id} (get-in done [:mapping :binding-origins])))
    (is (= #{:mapping :additions} (set (keys done))))
    (is (= done (scoped/index-final-readers done)))
    (is (= writer (get-in (scoped/index-final-readers (assoc-in moved [:mapping :binding-origins address] writer))
                          [:mapping :binding-origins address])))))
