(ns graphden.input.offline-reader-history-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.input.migration :as migration]
    [graphden.input.offline-reader-history :as history]
    [graphden.input.source-env-routes :as routes]))


(deftest a-reverted-reader-change-still-invalidates-the-proof
  (let [[owner slot id ref-id edge item parent] (repeatedly 7 random-uuid)
        [birth active middle end] [#inst "2026-01-01" #inst "2026-01-02" #inst "2026-01-03" #inst "2026-01-04"]
        source {:fn-id owner :slot-id slot :binding-id id :ref-fn-id ref-id :created-at birth}
        route {:scope-path [edge item] :target-path [slot]}
        use-site {:uses [item] :slot-id slot}
        visible {:fn-map {owner {:id owner :parent-ids [parent]} parent {:id parent :parent-ids []}}
                 :binding-by-fn-slot {[owner slot] {:id id :ref-fn-id ref-id}}
                 :trace {:complete? true :frame-fn-ids #{owner} :readers-by-origin {{:binding-id id} [use-site]}}}
        hidden (assoc-in visible [:trace :readers-by-origin] {})
        timeline {:cuts (sorted-set birth active middle end) :root-only? #{owner parent}
                  :graph {birth hidden active visible middle visible end visible}}
        check #(history/stable? {:timeline (delay %) :list-paths (delay {item {:path [edge item]}})} source route active)]
    (with-redefs [routes/reference-reader-index (fn [g _ _ _] (:trace g))]
      (is (check timeline))
      (doseq [changed [(assoc-in timeline [:graph birth] visible)
                       (assoc-in timeline [:graph middle] hidden)
                       (assoc-in timeline [:graph middle :trace :complete?] false)
                       (assoc-in timeline [:graph middle :binding-by-fn-slot [owner slot] :ref-fn-id] (random-uuid))
                       (assoc-in timeline [:graph middle :trace :readers-by-origin {:binding-id id} 0 :uses] [edge])
                       (update timeline :cuts disj active)
                       (update timeline :root-only? disj parent)]]
        (is (not (check changed)))))))


(deftest only-an-isolated-lexical-write-can-use-a-local-proof
  (let [[owner root id edge ref-id slot] (repeatedly 6 random-uuid)
        field (migration/derived-id :lexical-field id)
        source {:id (random-uuid) :branch-id root :binding-id id :fn-id owner :ref-fn-id ref-id
                :slot-id slot :created-at #inst "2026-01-01"}
        step {:id (random-uuid) :branch-id root :input-binding-id edge :expression-kind "ref" :ref-fn-id ref-id
              :created-at #inst "2026-01-01"}
        ctx {:root root :histories {:binding {id [source]}} :projected {edge [step]}
             :target {:by-id {id {:scope-path []} edge step}} :stock {:by-id {edge step}}}
        frame {:owner owner :members [{:slot-id field}] :slots {field {}} :steps {edge step}
               :routes [{:scope-path [edge] :target-path [slot] :projection-scope-path [] :projection-path [field]}]
               :edits {id {:target-path [field]}}}
        check #(history/single-reference %1 %2 id)]
    (is (= field (:field (check ctx frame))))
    (doseq [changed [(assoc frame :transition {}) (assoc frame :request {}) (assoc frame :defaults {slot {}})
                     (assoc-in frame [:routes 0 :target-path] [field]) (update frame :routes conj {})
                     (assoc-in frame [:edits id :scope-path] [edge])]]
      (is (nil? (check ctx changed))))
    (is (nil? (check (update-in ctx [:projected edge] conj step) frame)))
    (is (nil? (check (assoc-in ctx [:stock :by-id edge :ref-fn-id] (random-uuid)) frame)))))


(deftest an-invocation-can-move-only-when-the-original-list-item-selects-it
  (let [[owner root id edge item ref-id slot] (repeatedly 7 random-uuid)
        source {:id (random-uuid) :branch-id root :binding-id id :fn-id owner :ref-fn-id ref-id
                :slot-id slot :value-present false :created-at #inst "2026-01-01"}
        writer (migration/path-binding {} source true)
        step {:id (random-uuid) :input-binding-id edge :branch-id root :created-at (:created-at source)
              :expression-kind "ref" :ref-fn-id ref-id}
        operand (assoc step :input-binding-id item :id (random-uuid) :created-at #inst "2026-01-02")
        original {:id (random-uuid) :item-id item :binding-id edge :ref-fn-id ref-id
                  :branch-id root :created-at (:created-at operand)}
        row {:id id :fn-id owner :scope-path [] :target-path [slot] :expression-kind "ref" :ref-fn-id ref-id}
        via [edge item]
        edges {edge step item operand}
        ctx {:root root :histories {:binding {id [source]} :item {item [original]}}
             :projected {id [writer] edge [step] item [operand]} :origins {[[owner []] [slot]] id}
             :target {:by-id (assoc edges id row)}
             :stock {:by-id (assoc edges id (assoc row :scope-path via))}}
        check #(history/relocation % id)]
    (is (= {:source source :active operand :later operand :row row :via via} (check ctx)))
    (is (= writer (:active (check (assoc-in ctx [:stock :by-id id :scope-path] [edge])))))
    (doseq [changed [(assoc-in ctx [:histories :item item 0 :binding-id] (random-uuid))
                     (assoc-in ctx [:histories :item item 0 :change-id] (random-uuid))
                     (assoc-in ctx [:projected item 0 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:origins [[owner via] [slot]]] (random-uuid))
                     (update-in ctx [:projected id] conj writer)
                     (assoc-in ctx [:target :by-id id :ref-fn-id] (random-uuid))]]
      (is (nil? (check changed))))))


(deftest inherited-readers-must-coexist-throughout-the-writers-history
  (let [[owner root id edge other ref-id slot] (repeatedly 7 random-uuid)
        [birth middle end] [#inst "2026-01-01" #inst "2026-01-02" #inst "2026-01-03"]
        source {:fn-id owner :slot-id slot :binding-id id :ref-fn-id ref-id :created-at birth}
        leaves (mapv #(hash-map :scope-path [%] :target-path [slot]) [edge other])
        readers (mapv #(hash-map :uses [%] :slot-id slot) [edge other])
        step (fn [via]
               {:id (random-uuid) :branch-id root :created-at birth :input-binding-id via
                :expression-kind "ref" :ref-fn-id (random-uuid)})
        visible {:fn-map {owner {:id owner :parent-ids []}}
                 :binding-by-fn-slot {[owner slot] {:id id :ref-fn-id ref-id}}
                 :trace {:complete? true :frame-fn-ids #{owner} :readers-by-origin {{:binding-id id} readers}}}
        timeline {:cuts (sorted-set birth middle end) :root-only? #{owner}
                  :graph {birth visible middle visible end visible}}
        ctx {:root root :list-paths (delay {}) :projected {edge [(step edge)] other [(step other)]}}
        check #(history/stable-inherited? (assoc %1 :timeline (delay %2)) source %3)]
    (with-redefs [routes/reference-reader-index (fn [g _ _ _] (:trace g))]
      (is (check ctx timeline leaves))
      (is (not (check ctx timeline (conj leaves (first leaves)))))
      (is (not (check ctx timeline (pop leaves))))
      (is (not (check ctx (update-in timeline [:graph middle :trace :readers-by-origin {:binding-id id}] pop) leaves)))
      (is (not (check ctx (update timeline :root-only? disj owner) leaves)))
      (doseq [changed [(assoc-in ctx [:projected edge 0 :created-at] middle)
                       (assoc-in ctx [:projected other 0 :branch-id] (random-uuid))
                       (update-in ctx [:projected other] conj (step other))
                       (update ctx :projected dissoc edge)]]
        (is (not (check changed timeline leaves)))))))


(deftest each-list-reader-starts-with-its-own-operand
  (let [[owner root id edge a b ref-id slot] (repeatedly 8 random-uuid)
        [birth first-cut last-cut] [#inst "2026-01-01" #inst "2026-01-02" #inst "2026-01-03"]
        source {:fn-id owner :slot-id slot :binding-id id :ref-fn-id ref-id :created-at birth}
        step (fn [via at]
               {:id (random-uuid) :branch-id root :created-at at :input-binding-id via
                :expression-kind "ref" :ref-fn-id (random-uuid)})
        steps {edge [(step edge birth)] a [(step a first-cut)] b [(step b last-cut)]}
        item (fn [via]
               [(assoc (select-keys (first (steps via)) [:branch-id :created-at :ref-fn-id])
                       :id (random-uuid) :item-id via :binding-id edge)])
        visible (fn [items]
                  {:fn-map {owner {:id owner :parent-ids []}}
                   :binding-by-fn-slot {[owner slot] {:id id :ref-fn-id ref-id}}
                   :trace {:complete? true :frame-fn-ids #{owner}
                           :readers-by-origin {{:binding-id id} (mapv #(hash-map :uses [%] :slot-id slot) items)}}})
        timeline {:cuts (sorted-set birth first-cut last-cut) :root-only? #{owner}
                  :graph {birth (visible []) first-cut (visible [a]) last-cut (visible [a b])}}
        leaves (mapv #(hash-map :scope-path [edge %] :target-path [slot]) [a b])
        ctx {:root root :timeline (delay timeline) :projected steps :histories {:item {a (item a) b (item b)}}
             :list-paths (delay {a {:path [edge a]} b {:path [edge b]}})}
        check #(history/stable-inherited? % source leaves)]
    (with-redefs [routes/reference-reader-index (fn [g _ _ _] (:trace g))]
      (is (check ctx))
      (doseq [changed [(assoc ctx :timeline (delay (assoc-in timeline [:graph first-cut] (visible [a b]))))
                       (assoc ctx :timeline (delay (assoc-in timeline [:graph first-cut] (visible []))))
                       (assoc-in ctx [:histories :item a 0 :binding-id] (random-uuid))
                       (assoc-in ctx [:histories :item b 0 :ref-fn-id] (random-uuid))
                       (assoc-in ctx [:projected b 0 :created-at] first-cut)
                       (assoc-in ctx [:projected a 0 :author-id] "other")
                       (assoc ctx :list-paths (delay {a {:path [edge b]} b {:path [edge b]}}))
                       (update-in ctx [:histories :item a] into (item a))]]
        (is (not (check changed)))))))


(deftest inherited-callback-reader-keeps-the-checked-edge-and-parameter
  (let [[owner outer caller port target edge inner reader slot] (repeatedly 9 random-uuid)
        via [outer edge inner]
        site [[owner [outer]] [port]]
        graph {:fn-map {target {:lambda-params ["item"]}}}
        read-site {:callbacks [[caller port target edge]] :fn-id reader :slot-id slot}
        analysis {:closures {site {:parameters [:item] :call-sites []}}
                  :scopes {[outer] {:fn-id caller} via {:fn-id reader}}
                  :dependencies [{:from site :binding-id edge :target-fn-id target :to [owner [outer edge]]}]}
        check #(#'history/callback-reader? graph % owner via read-site)]
    (is (check analysis))
    (doseq [changed [(assoc-in analysis [:closures site :parameters] [:other])
                     (assoc-in analysis [:closures site :external-captures] [{}])
                     (assoc-in analysis [:closures site :call-sites] [{:target [[owner via] [slot]]}])
                     (assoc-in analysis [:scopes via :fn-id] (random-uuid))
                     (assoc-in analysis [:dependencies 0 :target-fn-id] (random-uuid))
                     (assoc-in analysis [:dependencies 0 :binding-id] (random-uuid))]]
      (is (not (check changed))))
    (let [original (#'history/callback-site graph read-site)]
      (is (not= original (#'history/callback-site (assoc-in graph [:fn-map target :lambda-params] ["changed"]) read-site)))
      (is (not= original (#'history/callback-site graph (dissoc read-site :callbacks)))))))


(deftest reverted-callback-changes-break-reader-history
  (let [[owner slot id ref-id edge reader caller port target] (repeatedly 9 random-uuid)
        [birth middle end] [#inst "2026-01-01" #inst "2026-01-02" #inst "2026-01-03"]
        site {:fn-id reader :uses [edge] :slot-id slot :callbacks [[caller port target edge]]}
        graph {:fn-map {owner {:id owner :parent-ids []} target {:lambda-params ["item"]}}
               :binding-by-fn-slot {[owner slot] {:id id :ref-fn-id ref-id}}
               :trace {:complete? true :frame-fn-ids #{owner} :readers-by-origin {{:binding-id id} [site]}}}
        source {:fn-id owner :slot-id slot :binding-id id :ref-fn-id ref-id :created-at birth
                :callback-sites {[[edge] [slot]] (#'history/callback-site graph site)}}
        check (fn [snapshot]
                (let [timeline {:cuts (sorted-set birth middle end) :root-only? #{owner}
                                :graph {birth graph middle snapshot end graph}}]
                  (history/stable? {:timeline (delay timeline) :list-paths (delay {})} source
                                   {:scope-path [edge] :target-path [slot]} birth)))]
    (with-redefs [routes/reference-reader-index (fn [g _ _ _] (:trace g))]
      (is (check graph))
      (is (not (check (assoc-in graph [:fn-map target :lambda-params] ["changed"]))))
      (is (not (check (assoc-in graph [:trace :readers-by-origin {:binding-id id} 0 :callbacks] [])))))))


(deftest a-list-alias-becomes-a-reader-at-the-original-operand-event
  (let [[owner root id edge item ref-id slot field] (repeatedly 8 random-uuid)
        [birth active end] [#inst "2026-01-01" #inst "2026-01-02" #inst "2026-01-03"]
        source {:fn-id owner :slot-id slot :binding-id id :ref-fn-id ref-id :created-at birth}
        step {:id (random-uuid) :branch-id root :created-at birth :input-binding-id edge
              :expression-kind "ref" :ref-fn-id (random-uuid)}
        stamp {:id (random-uuid) :branch-id root :created-at active}
        operand (assoc stamp :binding-id edge :item-id item :position 2 :value {:as :result})
        reader {:uses [] :slot-id slot :name :result :fn-id owner :item-id item :item-owner owner :item-position 2}
        row {:id item :fn-id owner :scope-path [edge] :target-path [field] :expression-kind "projection"
             :value-present false :projection-path [slot] :projection-scope-path []}
        event (merge (dissoc row :id) stamp {:input-binding-id item})
        visible {:fn-map {owner {:id owner :parent-ids []}}
                 :binding-by-fn-slot {[owner slot] {:id id :ref-fn-id ref-id}}
                 :trace {:complete? true :frame-fn-ids #{owner} :readers-by-origin {{:binding-id id} [reader]}}}
        hidden (assoc-in visible [:trace :readers-by-origin] {})
        timeline {:cuts (sorted-set birth active end) :root-only? #{owner} :graph {birth hidden active visible end visible}}
        ctx {:graph visible :root root :timeline (delay timeline) :list-paths (delay {})
             :histories {:item {item [operand]}} :projected {edge [step] item [event]}
             :target {:by-id {item row edge {:fn-id owner}}}}
        check #(history/stable-nested? % source {} [{:scope-path [edge] :target-path [field]}])]
    (with-redefs [routes/reference-reader-index (fn [g _ _ _] (:trace g))]
      (is (check ctx))
      (doseq [changed [(assoc ctx :timeline (delay (assoc-in timeline [:graph birth] visible)))
                       (assoc ctx :timeline (delay (assoc-in timeline [:graph active] hidden)))
                       (update-in ctx [:histories :item item] conj operand)
                       (assoc-in ctx [:histories :item item 0 :position] 1)
                       (assoc-in ctx [:histories :item item 0 :value] {:as :another})
                       (assoc-in ctx [:projected item 0 :created-at] birth)
                       (assoc-in ctx [:target :by-id item :projection-path] [(random-uuid)])
                       (assoc-in ctx [:target :by-id item :target-path] [(random-uuid)])]]
        (is (not (check changed)))))))


(deftest historical-empty-list-cannot-consume-a-reference
  (let [id (random-uuid)
        env {:name "example"}
        check (fn [native writers error-id]
                (with-redefs-fn
                  {#'bindings/collect-bindings (constantly native)
                   #'bindings/collect-env-bindings (constantly writers)
                   #'routes/invoke-callback (fn [& _]
                                              (throw (ex-info "incomplete callback"
                                                              {:type :compile/invalid-lambda-params :fn-id error-id})))}
                  #(#'routes/historical-arguments {:fn-map {id {:id id}}} (random-uuid) env {:ref-id id} {})))
        empty-list {:kind :seq :items []}]
    (is (= {:arguments env} (check [empty-list] [] id)))
    (doseq [[native writers target] [[[empty-list] [] (random-uuid)]
                                     [[empty-list] [{}] id]
                                     [[empty-list {:kind :free}] [] id]
                                     [[(assoc empty-list :items [{}])] [] id]
                                     [[{:kind :free}] [] id]]]
      (is (thrown? clojure.lang.ExceptionInfo (check native writers target))))))


(deftest nullary-receiver-starts-at-the-inner-call
  (let [[root owner slot id target edge inner port body receiver] (repeatedly 10 random-uuid)
        event (fn [key f field ref at]
                {:id (random-uuid) :branch-id root :binding-id key :fn-id f :slot-id field
                 :ref-fn-id ref :value-present false :created-at at})
        source (event id owner slot target #inst "2026-01-02")
        call (event edge (random-uuid) port body #inst "2026-01-01")
        before (event inner body (random-uuid) nil #inst "2026-01-01")
        after (event inner body (:slot-id before) receiver #inst "2026-01-03")
        via [edge inner]
        row {:id id :fn-id owner :scope-path [] :target-path [slot] :expression-kind "ref" :ref-fn-id target}
        events {id [source] edge [call] inner [after before]}
        ctx {:root root :histories {:binding events} :origins {[[owner []] [slot]] id}
             :projected (update-vals events #(mapv (fn [r] (migration/path-binding {} r true)) %))
             :target {:by-id {id row}} :stock {:by-id {id (assoc row :scope-path via)}}}
        move (history/delayed-callback ctx id)
        outer [[owner []] [port]]
        dest [[owner via] [slot]]
        analysis {:closures {outer {:parameters []} dest {:parameters []}}
                  :scopes {[edge] {:fn-id body} via {:fn-id receiver}}
                  :dependencies [{:from outer :mode :graph-callable :binding-id edge :target-fn-id body}]}]
    (is (= after (:later move)))
    (is (= {[via [slot]] [receiver [[owner port body edge]] [nil]]} (get-in move [:source :callback-sites])))
    (is (history/nullary-receiver? analysis move))
    (is (not (history/nullary-receiver? (assoc-in analysis [:closures dest :parameters] [:arg]) move)))
    (is (not (history/nullary-receiver? (assoc-in analysis [:dependencies 0 :mode] :value) move)))
    (doseq [changed [(assoc-in ctx [:projected inner 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:origins dest] (random-uuid))
                     (update-in ctx [:histories :binding inner] conj before)
                     (assoc-in ctx [:histories :binding id 0 :change-revision] 4)
                     (assoc-in ctx [:histories :binding inner 0 :created-at] (:created-at source))]]
      (is (nil? (history/delayed-callback changed id))))))


(deftest optional-list-default-begins-with-the-operand
  (let [[root owner port id handler field item-id list-id] (repeatedly 8 random-uuid)
        [birth at end] [#inst "2026-01-01" #inst "2026-01-02" #inst "2026-01-03"]
        writer {:binding-id id :fn-id owner :slot-id port :ref-fn-id handler :created-at birth}
        binding {:id id :ref-fn-id handler}
        row {:scope-path [id] :target-path [field]}
        reader {:slot-id field :fn-id handler :uses [id] :name :timeout :item-id item-id :callbacks []}
        item {:id (random-uuid) :branch-id root :created-at at :item-id item-id :binding-id list-id
              :value {:as :timeout :required false :type [:union :null :int]}}
        step {:id (random-uuid) :branch-id root :created-at at :fn-id handler :input-binding-id item-id
              :expression-kind "projection" :scope-path [list-id] :projection-scope-path [] :projection-path [field] :required false}
        edge {:id (random-uuid) :branch-id root :created-at birth :expression-kind "ref" :input-binding-id id}
        visible {:fn-map {handler {:lambda-params ["request"]}} :binding-by-fn-slot {[owner port] binding}
                 :reads [{:reader reader :origin {:kind :absent}}]}
        graphs {birth (assoc visible :reads []) at visible
                end (assoc-in visible [:reads 0 :reader :callbacks] [[owner port handler id]])}
        ctx {:root root :histories {:item {item-id [item]}} :projected {item-id [step] id [edge]}}
        check (fn [g]
                (let [history {:graph g :cuts (sorted-set birth at end) :reader-isolated? #{owner handler}}]
                  (history/absent-operand-stamp (assoc ctx :timeline (delay history)) writer row :timeout)))]
    (with-redefs [routes/reference-initializer-index
                  (fn [g _ _ _] {:complete? true :frame-fn-ids #{owner handler} :reads (:reads g)})]
      (is (= item (check graphs)))
      (is (nil? (check (assoc graphs birth visible))))
      (is (nil? (check (assoc-in graphs [at :reads 0 :origin :kind] :writer))))
      (is (nil? (check (assoc-in graphs [end :reads 0 :reader :callbacks 0 3] (random-uuid)))))
      (is (nil? (check (assoc-in graphs [end :reads] [])))))))


(deftest historical-free-reader-must-be-absent-by-both-keys
  (let [[owner slot] (repeatedly 2 random-uuid)
        graph {:fn-map {owner {:id owner :parent-ids []}}}
        reader {:kind :free :slot-id slot :is-fn false :base-name :value :ext-name :value}
        error {:declared [:string] :unknown [:string]}
        check (partial #'routes/unbound-historical-reader? graph owner)]
    (is (check {:other "ok"} reader error))
    (doseq [env [{slot nil} {:value false}]]
      (is (not (check env reader error))))
    (doseq [change [{:kind :ref} {:ext-name :alias} {:is-fn true} {:slot-id nil}]]
      (is (not (check {} (merge reader change) error))))
    (is (not (check {} reader (assoc error :declared [:value :string]))))
    (is (not (check {} reader {:declared [:value] :unknown [:value]})))))
