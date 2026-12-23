(ns graphden.input.offline-inline-secret-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-inline-secret :as secret]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest list-aliases-are-authenticated-by-the-original-reader
  (let [owner @#'secret/shape
        predicate @#'secret/predicate
        target (ids/fn-id "app.secrets" :_shape-secret-fn-id)
        slot (ids/slot-id target :fn-row)
        [row backend pred] (repeatedly 3 random-uuid)
        site (fn [id] {:slot-id id :uses [(random-uuid)]})
        graph {:binding-by-fn-slot {[predicate @#'secret/leaf] {:id @#'secret/leaf-writer}}}
        run (fn [n reader]
              (with-redefs [routes/reference-reader-index
                            (fn [& _] {:complete? true :readers-by-origin {{:binding-id @#'secret/leaf-writer} [(site row)]}})
                            surface/surface-entries
                            (fn [_ _]
                              (map (fn [[id name]] {:slot-id id :ext-name name})
                                   [[slot :item] [row :fn-row] [backend :storage-query] [pred :item]]))
                            routes/absent-reader-ownership
                            (fn [_ id]
                              {:readers (if (= id owner)
                                          (concat (repeatedly n #(assoc (site slot) :fn-id reader))
                                                  (repeatedly 4 #(site row)) [(site backend)])
                                          [(site pred)])})]
                (#'secret/list-reads graph {})))]
    (is (= 10 (count (run 3 target))))
    (is (= 11 (count (run 4 target))))
    (is (thrown? clojure.lang.ExceptionInfo (run 4 (random-uuid))))
    (is (thrown? clojure.lang.ExceptionInfo (run 5 target)))))


(deftest cleanup-uses-the-same-path-for-delete-and-warning
  (let [owner (ids/fn-id "app.secrets" :_delete-secret-vault-cleanup)
        [slot edge body failure log field binding] (repeatedly 7 random-uuid)
        source [[owner []] [slot]]
        call [[owner []] [body]]
        target [[owner [log]] [field]]
        reads {:body {:slot-id body :id edge} :failure {:slot-id failure}
               :log {:scope-path [log] :target-path [field] :id binding}}
        a {:status :checked :fn-id owner
           :public-input {:routes {[:path] {:kind :input-field :address source}}}
           :closures {call {:parameters [] :captures [{:role :capture :from [[owner [edge]] [slot]] :source source}]}
                      [[owner []] [failure]] {:parameters [:exception]}}
           :scopes {[log] {:bindings {target {:binding-id binding :reference {:source source}}}}}}
        valid? #(#'secret/same-cleanup? % slot reads nil)]
    (is (valid? a))
    (is (not (valid? (assoc-in a [:scopes [log] :bindings target :reference :source] target))))
    (is (not (valid? (assoc-in a [:closures call :captures 0 :source] target))))
    (is (not (valid? (assoc-in a [:public-input :routes [:log :path]] {:kind :input-field :address target}))))
    (is (not (valid? (assoc-in a [:closures [[owner []] [failure]] :parameters] [:path]))))))


(deftest identity-read-follows-the-unique-archived-row-slot
  (let [owner (ids/fn-id "app.secrets" :_delete-secret-data)
        parent @#'secret/parent-check
        [slot other field original input nested via child] (repeatedly 8 random-uuid)
        id (ids/binding-id owner slot)
        source {:id id :scope-path [] :target-path [slot] :ref-fn-id (ids/fn-id "app.secrets" :_parsed-fn-row)}
        index {:fns {owner {:input-type-fn-id input} parent {:input-type-fn-id nested}}
               :members {input [{:slot-id slot}] nested [{:slot-id field}]}
               :fields {slot {:name "fn-row"} other {:name "fn-row"}
                        field {:name "fn-row" :source-slot-id original :required true}}
               :bindings {owner [source] parent [{:scope-path [] :target-path [field]}]}
               :by-id {via {:ref-fn-id parent}}}
        graph {:binding-by-fn-slot {[owner slot] {:id id}}}
        project (fn [target old]
                  (with-redefs [paths/original-reads (fn [_ _] [{:uses [via child] :slot-id original}])]
                    (#'secret/identity-row target old {} owner)))]
    (is (= [[via] [field] [slot]]
           ((juxt :scope-path :target-path :projection-path) (project index graph))))
    (is (thrown? clojure.lang.ExceptionInfo (project index {})))
    (is (thrown? clojure.lang.ExceptionInfo
          (project (update-in index [:members input] conj {:slot-id other}) graph)))))


(deftest keep-the-callback-item-distinct-from-the-optional-function-row
  (let [id @#'secret/shape
        item @#'secret/item
        row @#'secret/row-field
        graph {:fn-slots-by-fn {id [{:slot-id item}]}
               :slot-map {item {:source-slot-id @#'secret/alias-field}}}
        analysis {:public-input {:root {:fields (mapv (fn [k f] {:name k :address [[id []] [f]]})
                                                      [:item :fn-row :storage-query] [item row @#'secret/backend])}}}]
    (is (#'secret/list-shape? graph analysis))
    (is (not (#'secret/list-shape? graph (assoc-in analysis [:public-input :root :fields 1 :address] [[id []] [item]]))))
    (is (not (#'secret/list-shape? (assoc-in graph [:slot-map item :source-slot-id] row) analysis)))))


(deftest receipt-restoration-needs-the-complete-original-call-and-all-steps
  (doseq [{:keys [receipt facts writer readers native domain ports]} [@#'secret/inline @#'secret/named]]
    (let [[root input change] (repeatedly 3 random-uuid)
          raw {:id writer :fn-id receipt :slot-id facts :ref-fn-id native :value-present false}
          birth {:id (random-uuid) :branch-id root :change-id change :change-revision 3 :created-at #inst "2026-01-01"
                 :fn-id receipt}
          stamp (assoc (merge birth raw) :id (random-uuid) :binding-id writer)
          event (assoc birth :input-binding-id writer :expression-kind "ref" :id (random-uuid))
          edges (vec (repeatedly readers random-uuid))
          steps (into {} (map (fn [id]
                                [id [(assoc event :id (random-uuid) :input-binding-id id
                                            :created-at #inst "2026-01-02")]]) edges))
          trace {:complete? true :readers-by-origin {{:binding-id writer} (mapv #(hash-map :slot-id facts :uses [%]) edges)}}
          context {:fixed (delay (constantly true)) :list-paths (delay {}) :root root
                   :origins {[[receipt []] [facts]] writer} :member-events {}
                   :graph {:binding-by-fn-slot {[receipt facts] raw}}
                   :histories {:binding {writer [stamp]} :fn {receipt [birth]}}
                   :target {:fns {receipt {:input-type-fn-id input}}
                            :by-id {writer {:fn-id receipt :target-path [facts] :scope-path [] :expression-kind "ref"
                                            :ref-fn-id native}}}
                   :projected (assoc steps writer [event])}
          run (fn [ctx parsed]
                (with-redefs [routes/reference-reader-index (constantly trace)]
                  (first (secret/installed-receipts ctx {native {:signature {:args {:parsed parsed}}}} #{receipt}))))
          frame (run context domain)]
      (is (= receipt (:owner frame)))
      (is (= (+ 2 (count ports)) (count (:members frame))))
      (is (= (+ 1 readers (* 3 (count ports))) (count (:routes frame))))
      (is (= #inst "2026-01-02" (get-in frame [:steps (first edges) :created-at])))
      (is (nil? (run context :any)))
      (doseq [changed [(assoc context :origins {})
                       (assoc context :fixed (delay (constantly false)))
                       (assoc-in context [:projected (first edges) 0 :change-revision] 4)
                       (assoc-in context [:member-events (:id (first (:members frame)))] [birth])]]
        (is (nil? (run changed domain)))))))
