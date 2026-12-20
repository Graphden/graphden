(ns ^:serial graphden.input.source-origin-cells-test
  (:require
    [clojure.set :as set]
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.env-writer-fanout-test :as fanout]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-literal-transfer :as transfer]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn original
  []
  (let [forms [{:name :produce :args {} :return-type :any}
               {:name :read :args {:value :any} :return-type :any}
               {:name :pair :args {:left :any :right :any :third :any :extra :any :free {:type :any :required false}} :return-type :any}
               {:name :a :parent :read :args {:value {:as :state} :state {:value nil}}}
               {:name :b :parent :read :args {:value {:as :state} :state {:value false}}}
               {:name :external :parent :read :args {:value {:as :external-state}}}
               {:name :root :parent :pair :args {:left :a :right :b :third :a :extra :external :external-state :produce}}
               {:name :inherited :parent :root}
               {:name :shadowed :parent :root :args {:external-state :produce}}]
        prepared (parse/prepare-module (mapv #(assoc % :namespace "origin-cells") forms) {} {})
        rows (group-by :kind (parse/parse-prepared-module prepared))]
    {:prepared prepared :root (ids/fn-id "origin-cells" :root)
     :graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                    :bindings (:binding rows) :list-items (:binding-list-item rows)})}))


(deftest same-name-literal-origins-and-repeated-call-paths-remain-distinct
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [{:keys [graph root]} (original)
          index (routes/origin-cell-index graph root)
          a (ids/fn-id "origin-cells" :a)
          b (ids/fn-id "origin-cells" :b)
          writers (filter #(= :writer (:kind %)) (:origins index))
          a-origins (filter #(= a (:fn-id %)) writers)
          b-origins (filter #(= b (:fn-id %)) writers)]
      (is (:complete? index))
      (is (= #{::routes/origins} (set (keys (:answers index)))))
      (is (every? #(= #{::routes/origins} (:queries %)) (:reads index)))
      (is (= 2 (count a-origins)))
      (is (= 1 (count b-origins)))
      (is (= 2 (count (set (map :uses a-origins)))))
      (is (= 1 (count (set (map :binding-id a-origins)))))
      (is (not= (set a-origins) (set b-origins)))
      (doseq [origin (concat a-origins b-origins)]
        (is (uuid? (:binding-id origin)))
        (is (= :value (:writer-kind origin))))
      (let [absent (routes/absent-reader-ownership graph root index)
            writer-readers (into #{} (mapcat #(get-in index [:readers-by-origin %])) writers)]
        (is (seq (:readers absent)))
        (is (empty? (set/intersection writer-readers (:readers absent))))))))


(deftest variation-binding-uuids-identify-ref-uses-and-local-writers
  (let [{:keys [prepared root]} (original)
        rows (group-by :kind (parse/parse-prepared-module prepared))
        variation (random-uuid)
        copied-id (fn [kind id] (ids/uuid-v5 variation (str kind "/" id)))
        copy-rows (fn [kind all]
                    (into all (comp (filter #(= root (:fn-id %)))
                                    (map #(assoc % :fn-id variation :id (copied-id kind (:id %))))) all))
        root-row (first (filter #(= root (:id %)) (:fn rows)))
        graph (lookups/build-lookups {:fns (conj (:fn rows) (assoc root-row :id variation))
                                      :slots (:slot rows)
                                      :fn-slots (copy-rows "fn-slot" (:fn-slot rows))
                                      :bindings (copy-rows "binding" (:binding rows))})
        index (routes/origin-cell-index graph variation)
        a (ids/fn-id "origin-cells" :a)
        pair (ids/fn-id "origin-cells" :pair)
        a-paths (set (map :uses (filter #(= a (:fn-id %)) (:origins index))))
        [writer] (bindings/collect-env-bindings root graph)
        writer-id (copied-id "binding" (ids/binding-id root (:slot-id writer)))
        cell (first (filter #(= writer-id (:binding-id %)) (:origins index)))]
    (is (:complete? index))
    (is (= (set (for [item [:left :third]]
                  [(copied-id "binding" (ids/binding-id root (ids/slot-id pair item)))]))
           a-paths))
    (is (= [variation []] ((juxt :fn-id :uses) cell)))
    (is (= #{[writer-id]} (set (map #(get-in % [:frame :uses]) (get-in index [:invocations cell])))))))


(deftest environment-list-references-use-the-original-caller-scope
  (let [module "origin-environment-list"
        fid (partial ids/fn-id module)
        root (fid :root)
        forms [{:name :pass :args {:value :any} :return-type :any}
               {:name :bag :args {:items {:type [:list :text]}} :return-type [:list :text]}
               {:name :read :args {:payload :text} :return-type :text}
               {:name :root :parent :pass
                :args {:value :bag :items {:append [:read :read]} :payload {:value "fixed"}}}]
        prepared (parse/prepare-module (mapv #(assoc % :namespace module) forms) {} {})
        rows (group-by :kind (parse/parse-prepared-module prepared))
        graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                      :bindings (:binding rows) :list-items (:binding-list-item rows)})
        writers (bindings/collect-env-bindings root graph)
        list-writer (some #(when (= :items (:env-name %)) %) writers)
        value-writer (some #(when (= :payload (:env-name %)) %) writers)
        value-row (::bindings/origin (meta value-writer))
        value-id (:id value-row)
        index (routes/origin-cell-index graph root)
        selected-reads #(into #{} (mapcat (fn [[origin readers]]
                                            (when (= value-id (:binding-id origin)) readers)))
                              (:readers-by-origin %))
        reads (selected-reads index)
        replayed (routes/literal-reader-index graph root value-row)]
    (is (:complete? index))
    (is (= :seq (:kind list-writer)))
    (is (= 2 (count reads)))
    (is (= (set (map (comp vector :id) (:items list-writer))) (set (map :uses reads))))
    (is (every? #(= (fid :read) (:fn-id %)) reads))
    (is (:complete? replayed))
    (is (= reads (selected-reads replayed)))
    (is (false? (:complete? (routes/literal-reader-index (update graph :fn-map dissoc (fid :read)) root value-row))))))


(deftest cyclic-transfers-only-block-reachable-readers
  (let [reader {:reader {:slot-id (random-uuid)}}
        graph {:root :root
               :edges {:root #{[:read :leaf] [:other :cycle]} :cycle #{[:next :cycle]}}
               :readers {:leaf #{reader}}}]
    (is (= {:reads #{(assoc-in reader [:reader :uses] [:read])}} (transfer/replay graph)))
    (is (= {:reads #{(assoc-in reader [:reader :uses] [])}}
           (transfer/replay {:root :leaf :readers {:leaf #{reader}}})))
    (is (= {:error :transfer-replay-cycle}
           (transfer/replay (assoc-in graph [:edges :cycle] #{[:next :cycle] [:read :leaf]}))))))


(deftest one-index-serves-every-root-writer-without-another-resolver-walk
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [{:keys [graph root]} (original)
          index (routes/origin-cell-index graph root)
          writers (bindings/collect-env-bindings root graph)
          expected (mapv #(routes/reader-ownership graph root % index) writers)]
      (is (seq writers))
      (with-redefs [bindings/collect-bindings (fn [& _] (throw (ex-info "Unexpected graph rescan" {})))]
        (is (= expected (mapv #(routes/reader-ownership graph root % index) writers))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unproved" (routes/indexed-reader-ownership index (random-uuid) (first writers)))))))


(deftest missing-and-supplied-nil-or-false-are-separate-origins
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [{:keys [graph root]} (original)
          field (ids/slot-id (ids/fn-id "origin-cells" :pair) :free)
          missing (routes/origin-cell-index graph root)
          nil-input (routes/origin-cell-index graph root {field nil})
          false-input (routes/origin-cell-index graph root {field false})
          origins-for (fn [index] (into #{} (keep #(when (= field (get-in % [:reader :slot-id])) (:origin %))) (:reads index)))]
      (is (= #{{:kind :absent}} (origins-for missing)))
      (is (= #{{:kind :supplied :input-key field :value nil}} (origins-for nil-input)))
      (is (= #{{:kind :supplied :input-key field :value false}} (origins-for false-input)))
      (is (not= (origins-for nil-input) (origins-for false-input))))))


(deftest nested-callbacks-keep-separate-positional-cells-at-the-same-physical-reader
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [forms [{:name :map :args {:func [:fn {:item :any} :any] :coll [:list :any]} :return-type [:list :any]}
                 {:name :pair :args {:left :any :right :any} :return-type :any}
                 {:name :read :args {:value :any} :return-type :any}
                 {:name :item :parent :read :args {:value {:as :item}} :lambda-params [:item]}
                 {:name :inner :parent :map :args {:func :item :coll {:value []}}}
                 {:name :outer :parent :pair :args {:left :item :right :inner} :lambda-params [:item]}
                 {:name :root :parent :map :args {:func :outer :coll {:value []}}}]
          prepared (parse/prepare-module (mapv #(assoc % :namespace "origin-nested") forms) {} {})
          rows (group-by :kind (parse/parse-prepared-module prepared))
          graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                        :bindings (:binding rows) :list-items (:binding-list-item rows)})
          index (routes/origin-cell-index graph (ids/fn-id "origin-nested" :root))
          cells (into {} (filter (fn [[origin _]] (= :positional (:kind origin)))) (:readers-by-origin index))]
      (is (= 2 (count cells)))
      (is (= 1 (count (set (mapcat #(map :slot-id %) (vals cells))))))
      (is (= #{:item} (set (map :parameter (keys cells)))))
      (is (= 2 (count (set (map :edge (keys cells))))))
      (is (= #{0 1} (set (map (comp count :callbacks) (keys cells))))))))


(deftest a-selected-initializer-is-excluded-before-errors-and-budget
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [{:keys [graph root]} (original)
          produce (ids/fn-id "origin-cells" :produce)
          writer (first (filter #(= produce (:ref-id %)) (bindings/collect-env-bindings root graph)))
          expected (routes/reader-ownership graph root writer)
          missing (update graph :fn-map dissoc produce)
          index (routes/origin-cell-index missing root)]
      (is (some? writer))
      (is (false? (:complete? index)))
      (is (= expected (routes/reader-ownership missing root writer index)))
      (is (= :owner (some-> index :answers (get ::routes/origins) :error ex-data :reason)))
      (is (thrown? clojure.lang.ExceptionInfo (routes/absent-reader-ownership missing root index)))
      (let [collect bindings/collect-bindings
            slot (random-uuid)
            row {:id (ids/binding-id produce slot) :fn-id produce :slot-id slot :ref-fn-id produce}
            recursive-graph (assoc-in graph [:binding-by-fn-slot [produce slot]] row)]
        (with-redefs [bindings/collect-bindings (fn [id g] (if (= id produce) [(with-meta {:kind :ref :slot-id slot :ref-id produce} {::bindings/origin row})] (collect id g)))]
          (let [cyclic (routes/origin-cell-index recursive-graph root)]
            (is (= expected (routes/reader-ownership graph root writer cyclic)))
            (is (= :budget (some-> cyclic :answers (get ::routes/origins) :error ex-data :reason)))
            (is (= 8192 (get-in cyclic [:answers ::routes/origins :states])))
            (is (= #{::routes/origins} (set (keys (:answers cyclic)))))))))))


(deftest focused-reference-demand-distinguishes-a-writer-from-its-reader
  (let [{:keys [graph root]} (original)
        [writer] (bindings/collect-env-bindings root graph)
        extra (ids/slot-id (ids/fn-id "origin-cells" :pair) :extra)
        original-bindings bindings/collect-bindings]
    (is (not (#'routes/unused-root-reference? graph root writer)))
    (with-redefs [bindings/collect-bindings
                  (fn [id g]
                    (cond->> (original-bindings id g)
                      (= root id) (remove #(= extra (:slot-id %)))))]
      (is (#'routes/unused-root-reference? graph root writer)))))


(deftest forwarding-ignores-only-unread-deferred-callbacks
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [module "origin-forwarding"
          fid (partial ids/fn-id module)
          forms [{:name :pass :args {:value :any} :return-type :any}
                 {:name :lookup :args {:org :any :name :any} :return-type :any}
                 {:name :callback :parent :lookup :lambda-params [:org :name]}
                 {:name :lookup-reader :parent :pass :args {:value {:as :selector}}}
                 {:name :frame :parent :pass
                  :args {:selector {:type [:fn {:org :any :name :any} :any]}}}
                 {:name :unread :parent :frame :args {:value {:value true} :selector :callback}}
                 {:name :read :parent :frame :args {:value :lookup-reader :selector :callback}}
                 {:name :outer-unread :parent :pass :args {:value :unread}}
                 {:name :outer-read :parent :pass :args {:value :read}}]
          prepared (parse/prepare-module (mapv #(assoc % :namespace module) forms) {} {})
          rows (group-by :kind (parse/parse-prepared-module prepared))
          graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                        :bindings (:binding rows) :list-items (:binding-list-item rows)})
          trace #(routes/forwarding-origin-index graph (fid %) {})
          sparse-reason #(some-> % :answers (get ::routes/origins) :error ex-data :reason)]
      (is (= :sparse-callback-presence (sparse-reason (routes/origin-cell-index graph (fid :outer-unread)))))
      (is (:complete? (trace :outer-unread)))
      (is (= :sparse-callback-presence (sparse-reason (trace :outer-read)))))))


(deftest sparse-callback-must-not-be-able-to-read-the-selected-origin
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [module "origin-forwarding-sparse"
          fid (partial ids/fn-id module)
          forms [{:name :produce :args {} :return-type :any}
                 {:name :pass :args {:value :any} :return-type :any}
                 {:name :lookup :args {:org :any :name :any :payload :any} :return-type :any}
                 {:name :host :args {:value :any :func [:fn {:org :any :name :any} :any]} :return-type :any}
                 {:name :read :parent :pass :args {:value {:as :state}}}
                 {:name :other :parent :lookup :lambda-params [:org :name] :args {:payload {:value true}}}
                 {:name :capture :parent :lookup :lambda-params [:org :name] :args {:payload {:as :state}}}
                 {:name :no-capture :parent :host :args {:value :read :func :other :state :produce}}
                 {:name :with-capture :parent :host :args {:value :read :func :capture :state :produce}}
                 {:name :no-literal-capture :parent :host :args {:value :read :func :other :state {:value false}}}
                 {:name :with-literal-capture :parent :host :args {:value :read :func :capture :state {:value false}}}]
          prepared (parse/prepare-module (mapv #(assoc % :namespace module) forms) {} {})
          rows (group-by :kind (parse/parse-prepared-module prepared))
          graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                        :bindings (:binding rows) :list-items (:binding-list-item rows)})
          focused (fn [name]
                    (let [owner (fid name)
                          state (some #(when (= :state (:env-name %)) (::bindings/origin (meta %)))
                                      (bindings/collect-env-bindings owner graph))]
                      (if (:value-present state)
                        (routes/literal-reader-index graph owner state)
                        (routes/reference-reader-index graph owner state {}))))
          no-capture (focused :no-capture)
          capture (focused :with-capture)
          no-literal-capture (focused :no-literal-capture)
          literal-capture (focused :with-literal-capture)]
      (is (:complete? no-capture))
      (is (= #{(fid :read)} (into #{} (map #(get-in % [:reader :fn-id])) (:reads no-capture))))
      (is (:complete? no-literal-capture))
      (is (= #{(fid :read)} (into #{} (map :fn-id) (mapcat val (:readers-by-origin no-literal-capture)))))
      (is (false? (:complete? literal-capture)))
      (is (false? (:complete? capture)))
      (is (= :sparse-callback-presence (some-> capture :answers (get ::routes/origins) :error ex-data :reason))))))


(deftest deferred-reference-capture-retains-the-original-shadow-without-forcing
  (let [{:keys [raw root signatures calls legacy]} (fanout/fixture true)]
    (binding [registry/*rich-types-override* (atom {:by-id signatures :by-name {}})
              registry/*per-org-rich-override* (atom {})]
      (let [writer (first (filter #(= :state (:env-name %)) (bindings/collect-env-bindings root raw)))
            index (routes/origin-cell-index raw root)
            observed (routes/reader-ownership raw root writer index)]
        (is (:complete? index))
        (is (= 2 (count (:readers observed))))
        (is (= 1 (count (set (map :slot-id (:readers observed))))))
        (is (zero? @calls))
        (is (= [["computed" "local" "computed"] ["computed" "local" "computed"]] (legacy {})))
        (is (= 1 @calls))))))


(deftest repeated-sequence-projection-keeps-both-original-operand-identities
  (let [owner (random-uuid)
        slot (random-uuid)
        list-slot (random-uuid)
        items [{:id (random-uuid) :projection-slot-id slot} {:id (random-uuid) :projection-slot-id slot}]
        graph {:fn-map {owner {:id owner}} :slot-map {slot {:id slot :name "item"}}}]
    (with-redefs [bindings/collect-env-bindings (fn [& _] [])
                  bindings/collect-bindings (fn [& _] [{:kind :seq :slot-id list-slot :items items}])]
      (let [index (routes/origin-cell-index graph owner)
            observed (get-in index [:readers-by-origin {:kind :absent}])]
        (is (:complete? index))
        (is (= 2 (count observed)))
        (is (= (set (map :id items)) (set (map :item-id observed))))
        (is (= #{0 1} (set (map :item-position observed))))
        (is (= #{list-slot} (set (map :list-slot-id observed))))))))


(defn- throw-old!
  [reason]
  (throw (ex-info "Unproved original reader routing" {:reason reason})))


;; Frozen pre-index interpreter: its selected writer is always a thunk,
;; including literal writers. Keep this compatibility oracle independent
;; from the all-origin engine and its query cache.
(defn- frozen-old-reader-ownership
  "Prove every read that receives this original writer cell. Follow value
   producers even when their result is callable; actual graph callbacks get
   their own positional cells. Local initializers restore their caller keys.
   The bounded walk retains environment state because sibling frames may
   shadow the same physical alias with different writers."
  [graph owner selected value supplied]
  (let [other (runtime/thunk (constantly ::other))
        seen (volatile! #{})
        reads (volatile! #{})
        all (volatile! #{})
        remaining (volatile! 8192)]
    (letfn [(read!
              [fid env callbacks uses id name]
              (when-not (uuid? id) (throw-old! :reader-id))
              (vswap! all conj id)
              (when (identical? value (if (contains? env id) (get env id) (get env name)))
                (vswap! reads conj {:fn-id fid :slot-id id :name name :callbacks callbacks :uses uses})))
            (walk
              [fid caller callbacks uses]
              (let [state [fid caller callbacks uses]]
                (when-not (contains? @seen state)
                  (when (neg? (vswap! remaining dec)) (throw-old! :budget))
                  (vswap! seen conj state)
                  (when-not (get-in graph [:fn-map fid]) (throw-old! :owner))
                  (let [caller (renames/apply-rename-aliases caller (renames/compute-rename-aliases fid graph))
                        native (bindings/collect-bindings fid graph)
                        writers (bindings/collect-env-bindings fid graph)
                        routes (mapv (partial #'routes/writer-routes graph fid native) writers)
                        env (reduce (fn [result [writer route-ids]]
                                      (let [cell (cond (= [owner (:slot-id selected)] [fid (:slot-id writer)]) value
                                                       (= :value (:kind writer)) ::literal
                                                       (= :ref (:kind writer)) other
                                                       :else (throw-old! :writer))]
                                        (reduce #(assoc %1 %2 cell) (assoc result (:env-name writer) cell) route-ids)))
                                    caller (map vector writers routes))]
                    (doseq [[writer route-ids] (map vector writers routes)
                            :when (not= [owner (:slot-id selected)] [fid (:slot-id writer)])]
                      (case (:kind writer)
                        :ref (walk (:ref-id writer) (#'routes/reference-environment graph fid
                                                                                    (#'eager/binding-scope env caller (:env-name writer) route-ids) writer)
                                   (cond-> callbacks (#'routes/callback-edge graph fid writer) (conj (#'routes/callback-edge graph fid writer)))
                                   (conj uses (:id (lookups/closest-binding-for-slot fid (:slot-id writer) graph))))
                        :value nil))
                    (doseq [{:keys [kind slot-id ext-name ref-id binder-fn-id items] :as binding} native]
                      (case kind
                        :free (read! fid env callbacks uses (lookups/effective-reader-slot-id fid slot-id graph) ext-name)
                        :ref (let [writer (some #(when (= [ext-name ref-id] [(:env-name %) (:ref-id %)]) %) writers)
                                   local (if writer (#'eager/binding-scope env caller ext-name
                                                                           (#'routes/writer-routes graph fid native writer)) env)]
                               (walk ref-id (#'routes/reference-environment graph fid local binding)
                                     (cond-> callbacks (#'routes/callback-edge graph fid binding) (conj (#'routes/callback-edge graph fid binding)))
                                     (conj uses (:id (lookups/closest-binding-for-slot fid slot-id graph)))))
                        :seq (doseq [item items]
                               (cond
                                 (:ref-fn-id item) (walk (:ref-fn-id item) env callbacks (conj uses (:id item)))
                                 (:projection-slot-id item)
                                 (read! fid env callbacks uses (:projection-slot-id item)
                                        (keyword (get-in graph [:slot-map (:projection-slot-id item) :name])))
                                 (and (map? (:value item)) (:as (:value item)) (not (:literal item)))
                                 (let [name (keyword (get-in item [:value :as]))
                                       id (get-in graph [:slot-by-fn-name [(or binder-fn-id fid) name] :id])]
                                   (read! fid env callbacks uses id name))))
                        (:value :fn-ref) nil
                        (throw-old! kind)))))))]
      (walk owner supplied [] [])
      {:readers @reads :all-reader-ids @all})))


(deftest legacy-two-parameter-queries-retain-their-frozen-answers
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [forms [{:name :host :args {:func [:fn {:x :any :y :any} :any]} :return-type :any}
                 {:name :read :args {:value :any :x :any :y :any} :return-type :any}
                 {:name :callback :parent :read :args {:value {:as :state}} :lambda-params [:x :y]}
                 {:name :root :parent :host :args {:func :callback :state {:value false}}}]
          prepared (parse/prepare-module (mapv #(assoc % :namespace "origin-sparse") forms) {} {})
          rows (group-by :kind (parse/parse-prepared-module prepared))
          graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                        :bindings (:binding rows) :list-items (:binding-list-item rows)})
          root (ids/fn-id "origin-sparse" :root)
          writer (first (bindings/collect-env-bindings root graph))
          expected (frozen-old-reader-ownership graph root writer (runtime/thunk (constantly ::selected)) {})
          index (routes/origin-cell-index graph root)]
      (is (some? writer))
      (is (seq (:readers expected)))
      (is (= expected (routes/reader-ownership graph root writer index)))
      (is (= expected (routes/reader-ownership graph root writer)))
      (is (= (frozen-old-reader-ownership graph root nil nil {}) (routes/absent-reader-ownership graph root index)))
      (is (false? (:complete? index)))
      (is (= :sparse-callback-presence (some-> index :answers (get ::routes/origins) :error ex-data :reason))))))


(deftest native-reader-query-is-not-limited-to-environment-writer-roster
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [{:keys [graph root]} (original)
          selected {:slot-id (ids/slot-id (ids/fn-id "origin-cells" :pair) :free)}
          index (routes/origin-cell-index graph root)
          expected (frozen-old-reader-ownership graph root selected (runtime/thunk (constantly ::selected)) {})]
      (is (not (contains? (:legacy-answers index) [root (:slot-id selected)])))
      (is (= #{} (:readers expected)))
      (is (= expected (routes/reader-ownership graph root selected index)))
      (is (= expected (routes/reader-ownership graph root selected)))
      (let [query [root (:slot-id selected)]
            cached ((:legacy-query index) query)]
        (is (identical? cached ((:legacy-query index) query)))))))


(deftest raw-native-callback-retains-the-effective-renamed-reference-origin
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [module "origin-inherited-override"
          id #(ids/fn-id module %)
          forms [{:name :host :args {:cb [:fn {:x :any} :any]} :return-type :any}
                 {:name :read :args {:x :any} :return-type :any}
                 {:name :body :parent :read :lambda-params [:x]}
                 {:name :renamed :parent :host :args {:cb {:as :selected}}}
                 {:name :child :parent :renamed :args {:selected :body}}]
          rows (group-by :kind (parse/parse-prepared-module (parse/prepare-module (mapv #(assoc % :namespace module) forms) {} {})))
          graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                        :bindings (:binding rows) :list-items (:binding-list-item rows)})
          root (id :child)
          native-slot (ids/slot-id (id :host) :cb)
          selected (ids/slot-id (id :renamed) :selected)
          actual (ids/binding-id root selected)
          inherited (ids/binding-id (id :renamed) native-slot)
          resolve-parameters renames/hof-lambda-params
          resolver-entries (atom [])
          recording (fn [target slot entry caller g]
                      (swap! resolver-entries conj [target slot entry caller])
                      (resolve-parameters target slot entry caller g))
          index (with-redefs [renames/hof-lambda-params recording] (routes/origin-cell-index graph root))
          raw-entries @resolver-entries
          pairs (filter #(= :positional (get-in % [:origin :kind])) (:reads index))
          observed (set (map (fn [{:keys [origin reader]}] [(:edge origin) (:uses reader) (:parameter origin)]) pairs))
          bad-row (assoc-in graph [:binding-by-fn-slot [root selected] :id] inherited)]
      (is (= inherited (:id (lookups/closest-binding-for-slot root native-slot graph))))
      (is (= (id :body) (:ref-id (first (bindings/collect-bindings root graph)))))
      (let [sample (atom nil)
            natives {:host {:name :host :impl (fn [args _] ((runtime/resolve-arg args :cb) @sample))}
                     :read {:name :read :impl (fn [args _] (runtime/resolve-arg args :x))}}
            exec-graph (assoc graph :base-fns (registry/compute-base-fns-map natives))
            child (eager/compile-fn (id :body) exec-graph)
            _ (reset! resolver-entries [])
            run (with-redefs [renames/hof-lambda-params recording] (eager/compile-fn root exec-graph {(id :body) child}))]
        (is (= [[(id :body) native-slot (first (bindings/collect-bindings root graph)) root]] raw-entries))
        (is (= raw-entries @resolver-entries))
        (is (= [false nil "sample"] (mapv #(do (reset! sample %) (run {} {})) [false nil "sample"]))))
      (is (:complete? index))
      (is (= #{[[root native-slot (id :body) actual] [actual] :x]} observed))
      (is (= :effective-entry-origin (some-> (routes/origin-cell-index bad-row root) :answers
                                             (get ::routes/origins) :error ex-data :reason))))))


(deftest unary-native-callbacks-retain-physical-captures
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [module "origin-unary-capture"
          id (partial ids/fn-id module)
          forms [{:name :host :args {:cb [:fn {:item :any} :any]} :return-type :any}
                 {:name :read :args {:item :any :label :any} :return-type :any}
                 {:name :body :parent :read :lambda-params [:item]}
                 {:name :root :parent :host :args {:cb :body :label {:value false}}}]
          rows (group-by :kind (parse/parse-prepared-module (parse/prepare-module (mapv #(assoc % :namespace module) forms) {} {})))
          graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows) :bindings (:binding rows)})
          root (id :root)
          index (assoc (routes/origin-cell-index graph root) :allow-lexical-callbacks? true)
          label (ids/slot-id (id :read) :label)
          item (ids/slot-id (id :read) :item)
          [[{:keys [binding-id]} readers]] (filter (fn [[origin _]] (= :value (:writer-kind origin)))
                                                   (:readers-by-origin index))
          reader (first readers)
          prove #(routes/writer-at-native-read? index binding-id %)]
      (is (:complete? index))
      (is (= 1 (count readers)))
      (is (= [label 1] [(:slot-id reader) (count (:callbacks reader))]))
      (is (prove reader))
      (is (not (prove (assoc reader :slot-id item))))
      (is (not (prove (update reader :callbacks pop)))))))


(deftest native-reference-and-environment-cell-require-one-value-scope
  (let [target (random-uuid)
        native {:ref-id target :base-name :coll :ext-name :tree}
        writer {:ref-id target :env-name :tree}
        shared? #'routes/shared-reference?]
    (is (shared? native [writer]))
    (is (not (shared? native [writer writer])))
    (is (not (shared? native [(assoc writer :ref-id (random-uuid))])))
    (is (not (shared? native [(assoc writer :env-name :other)])))
    (is (not (shared? native [native])))
    (is (not (shared? writer [writer])))
    (doseq [flag [:is-fn :produces-callable?]]
      (is (not (shared? (assoc native flag true) [writer])))
      (is (not (shared? native [(assoc writer flag true)]))))))


(deftest historical-rename-enters-one-native-value-scope
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [module "historical-native-rename"
          id (partial ids/fn-id module)
          forms [{:name :host :args {:coll :any} :return-type :any}
                 {:name :read :args {:label :any} :return-type :any}
                 {:name :renamed :parent :host :args {:coll {:as :tree}}}
                 {:name :root :parent :renamed :args {:tree :read :label {:value false}}}]
          rows (group-by :kind (parse/parse-prepared-module (parse/prepare-module (mapv #(assoc % :namespace module) forms) {} {})))
          graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows) :bindings (:binding rows)})
          root (id :root)
          index (routes/origin-cell-index graph root)
          [[{:keys [binding-id]} readers]] (filter (fn [[origin _]] (= :value (:writer-kind origin)))
                                                   (:readers-by-origin index))]
      (is (:complete? index))
      (is (seq readers))
      (doseq [reader readers]
        (is (not (routes/writer-at-native-read? index binding-id reader)))
        (is (routes/writer-at-native-read? (assoc index :historical-writer? true) binding-id reader))))))
