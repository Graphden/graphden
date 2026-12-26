(ns graphden.input.offline-transport-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-transport :as transport]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- id
  [name]
  (ids/fn-id (if (= :const name) "core.logic" "web.http") name))


(defn- stamp
  [snapshot]
  (let [branch (random-uuid)
        event {:branch-id branch :change-id (random-uuid) :change-revision 1 :created-at (java.util.Date. 1)}]
    (reduce (fn [out kind]
              (let [foreign (keyword (str (name kind) "-id"))
                    version (keyword (str (name kind) "-version"))]
                (assoc out version (mapv #(assoc (merge % event) foreign (:id %) :id (random-uuid)) (snapshot kind)))))
            (assoc snapshot :branch [{:id branch}]) [:fn :fn-slot :binding])))


(defn- writer
  [owner receiver field expression]
  (let [slot (ids/slot-id (id receiver) field)]
    (merge {:id (ids/binding-id (id owner) slot) :fn-id (id owner) :slot-id slot :value-present false}
           expression)))


(defn- fixture
  "Exercise the encoder's fan-out with ordinary stored text functions."
  [& [extra]]
  (let [ports (mapv #(keyword (str "branch-" %)) (range 18))
        natives {:const [:value] :legacy [:value] :combine ports
                 :options [:unencoded-response :request :brotli-quality :compressible-pattern :min-encode-size]
                 :headers [:unencoded-response :request] :body [:unencoded-response]
                 :_resp-connection-closed [:response] :_call-base-handler [:base-handler :request]}
        natives (merge natives (:natives extra))
        targets (concat (repeat 2 :options) (repeat 3 :headers) (repeat 13 :body))
        forms (into (mapv (fn [[name names]]
                            {:name name :args (zipmap names (repeat {:type :text})) :return-type :text}) natives)
                    [{:name :_enc-final :parent :combine :args (zipmap ports targets)}
                     {:name :encode-response :parent :const}
                     {:name :process-response :parent :encode-response}
                     {:name :encode-stringify-wrap :parent :process-response}
                     {:name :_fresh-response :parent :encode-stringify-wrap}])
        module (mapv #(assoc % :namespace (if (= :const (:name %)) "core.logic" "web.http")) (into forms (:forms extra)))
        grouped (group-by :kind (parse/parse-prepared-module (parse/prepare-module module {} {})))
        writes (into [(writer :encode-response :legacy :value {:ref-fn-id (id :_enc-final)})
                      (writer :process-response :options :unencoded-response {:ref-fn-id (id :_resp-connection-closed)})
                      (writer :encode-stringify-wrap :_resp-connection-closed :response {:ref-fn-id (id :_call-base-handler)})
                      (writer :encode-stringify-wrap :options :request {:type-override-fn-id (ids/primitive-fn-id :text)})]
                     (map #(writer :encode-response :options % {:value-present true :value "setting"}))
                     [:brotli-quality :min-encode-size :compressible-pattern])
        source (-> grouped (update :binding into (into writes (:writes extra)))
                   (update :slot into (:slots extra))
                   (update :fn-slot into (:members extra))
                   (update :fn conj {:id (ids/primitive-fn-id :text) :name "text"}) stamp)
        trusted (into {} (for [[name names] natives]
                           [(id name) {:signature {:fn-id (id name) :name name :args (zipmap names (repeat :text))
                                                   :return :text :effects #{}}
                                       :impl (constantly "ok")}]))]
    {:source source :trusted trusted :writes writes :history (revisions/reader-history source #{})
     :plan (migration/plan source)}))


(deftest transport-writers-are-an-atomic-versioned-group
  (let [{:keys [source plan history trusted writes]} (fixture)
        after (transport/replay source plan history trusted)
        added (fn [kind] (drop (count (get-in plan [:additions kind])) (get-in after [:additions kind])))
        origins (get-in after [:mapping :binding-origins])
        owner (id :encode-response)]
    (is (= 7 (count (:exceptions plan))))
    (is (empty? (:exceptions after)) (pr-str (:exceptions after)))
    (is (= 32 (count (added :input-binding))))
    (is (= 7 (count (added :fn-slot))))
    (testing "The same public handler feeds the private response on the wrapper and its child"
      (let [target (migration/target-snapshot source after)
            index #(into {} (map (juxt :id identity)) (target %))
            view {:fns (index :fn) :fields (index :slot)
                  :members (group-by :fn-id (:fn-slot target))
                  :bindings (group-by :fn-id (:input-binding target))}
            response (:id (first (filter #(= (id :_call-base-handler) (:ref-fn-id %)) writes)))
            handler [(ids/slot-id (id :_call-base-handler) :base-handler)]]
        (doseq [owner (map id [:encode-stringify-wrap :_fresh-response])]
          (let [analysis (:analysis (compile/analyze-stored (view/collect-frozen owner view) owner trusted))
                routes (get-in analysis [:public-input :routes])]
            (is (= [[owner []] handler] (:address (routes [:base-handler]))))
            (is (not (contains? routes [:response])))
            (is (some #(and (= [[owner [response]] handler] (:from %))
                            (= [[owner []] handler] (:source %))) (:projections analysis)))))))
    (testing "The original reference keeps its identity on the native argument"
      (is (= (:id (first writes)) (origins [[owner []] [(ids/slot-id (id :const) :value)]])))
      (is (not (contains? origins [[owner []] [(:slot-id (first writes))]]))))
    (doseq [[kind version foreign] [[:fn-slot :fn-slot-version :fn-slot-id]
                                    [:input-binding :input-binding-version :input-binding-id]]]
      (is (= (frequencies (map :id (added kind))) (frequencies (map foreign (added version)))))
      (is (= #{1} (set (map :change-revision (added version))))))
    (is (= after (transport/replay source after history trusted)))
    (is (= after (transport/replay source plan history trusted)))))


(deftest historical-drift-and-destination-conflicts-reject-the-whole-encoder
  (let [{:keys [source plan history trusted writes]} (fixture)
        candidate (transport/replay source plan history trusted)
        [row] (filter #(= "projection" (:expression-kind %)) (get-in candidate [:additions :input-binding]))
        occupied (assoc-in plan [:mapping :binding-origins [[(:fn-id row) (:scope-path row)] (:target-path row)]]
                           (random-uuid))
        collided (update-in plan [:additions :input-binding-version] conj
                            (last (get-in candidate [:additions :input-binding-version])))
        edge (first (filter #(= (id :_enc-final) (:fn-id %)) (:binding source)))
        previous (update source :binding-version
                         (fn [versions]
                           (mapv #(cond-> % (= (:id edge) (:binding-id %))
                                          (assoc :ref-fn-id (id :_call-base-handler))) versions)))
        old ((:graph (revisions/reader-history previous #{})) 1)
        changed (assoc history :cuts (sorted-set 1 2) :latest 2 :graph {1 old 2 ((:graph history) 1)})]
    (is (uuid? (:id row)))
    (is (= occupied (transport/replay source occupied history trusted)))
    (is (= collided (transport/replay source collided history trusted)))
    (is (= plan (transport/replay source plan changed trusted)))
    (is (= plan (transport/replay (update source :binding-version conj
                                          (assoc (first (:binding-version source))
                                                 :id (random-uuid) :binding-id (:id (first writes))))
                                  plan history trusted)))))


(defn- cache-fixture
  []
  (let [shape {:status :int :headers :jsonb :body :any}
        forms [{:name :ring-response-shape :namespace "core.system" :type shape}
               {:name :_fresh-response :args {:control {:type :text}} :return-type :ring-response-shape}
               {:name :_response-headers :args {:response {:type :ring-response-shape}} :return-type :text}
               {:name :response-immutable? :args {:value {:type :text}} :return-type :bool}
               {:name :_fresh-immutable? :parent :response-immutable? :args {:value :_response-headers}}]
        module (mapv #(merge {:namespace "web.http"} %) forms)
        grouped (group-by :kind (parse/parse-prepared-module (parse/prepare-module module {} {})))
        response (writer :_fresh-immutable? :_response-headers :response {:ref-fn-id (id :_fresh-response)})
        native (fn [name args result]
                 [(id name) {:signature {:fn-id (id name) :name name :args args :return result :effects #{}}
                             :impl (constantly nil)}])
        trusted (into {} [(native :_fresh-response {:control :text} shape)
                          (native :_response-headers {:response shape} :text)
                          (native :response-immutable? {:value :text} :bool)])
        source (-> grouped (update :binding conj response)
                   (update :fn into (for [item ids/primitive-names] {:id (ids/primitive-fn-id item), :name (name item)}))
                   stamp)]
    {:source source :trusted trusted :response response :history (revisions/reader-history source #{})
     :plan (migration/plan source)}))


(deftest cache-predicate-retains-the-typed-fresh-response
  (let [{:keys [source trusted history response plan]} (cache-fixture)
        after (transport/replay source plan history trusted)
        [input-read] (filter #(= "projection" (:expression-kind %)) (get-in after [:additions :input-binding]))
        [edge] (filter #(= (id :_response-headers) (:ref-fn-id %)) (:binding source))
        field [(:slot-id response)]]
    (is (= [(:id response)] (mapv :id (:exceptions plan))))
    (is (empty? (:exceptions after)))
    (is (= [(:fn-id response) [(:id edge)] field [] field]
           ((juxt :fn-id :scope-path :target-path :projection-scope-path :projection-path) input-read)))
    (is (= [1] (mapv :change-revision (filter #(= (:id input-read) (:input-binding-id %))
                                              (get-in after [:additions :input-binding-version])))))
    (is (= after (transport/replay source after history trusted)))
    (testing "Only the fresh response input remains public"
      (let [owner (:fn-id response)
            target (migration/target-snapshot source after)
            index #(into {} (map (juxt :id identity)) (target %))
            frozen (view/collect-frozen owner {:fns (index :fn) :fields (index :slot)
                                               :members (group-by :fn-id (:fn-slot target))
                                               :bindings (group-by :fn-id (:input-binding target))})
            {:keys [analysis]} (compile/analyze-stored frozen owner trusted)
            binding (get-in analysis [:scopes [] :bindings [[owner []] field]])]
        (is (= {[] :input-record [:response] :reference-inputs [:response :control] :input-field}
               (update-vals (get-in analysis [:public-input :routes]) :kind)))
        (is (= {:status :int :headers :jsonb :body :any}
               (:expected-type binding) (get-in binding [:reference :actual-type])))))
    (testing "A missing contract on either side keeps the original exception"
      (let [erase-type #(cond-> % (= (:id %) (:slot-id response)) (assoc :type-fn-id (ids/primitive-fn-id :any)))
            broken (update source :slot (partial mapv erase-type))
            opaque (assoc-in trusted [(id :_fresh-response) :signature :return] :any)]
        (is (= plan (transport/replay broken plan (revisions/reader-history broken #{}) trusted)))
        (is (= plan (transport/replay source plan history opaque)))))))


(defn- store-fixture
  [& [extra]]
  (let [ports [:uri :method :encoding :query]
        owner (id :_fresh-with-maybe-store)
        when-row (writer :_fresh-with-maybe-store :_response-cache-maybe-store :when? {:ref-fn-id (id :_fresh-immutable?)})
        extras {:natives {:store [:key :value :steps] :_response-cache-maybe-store [:when?]
                          :check [:response] :key ports :extract [:request]}
                :forms [{:name :_response-cache-key :parent :key :args (zipmap ports (repeat :extract))}
                        {:name :_fresh-immutable? :parent :check :args {:response :_fresh-response}}
                        {:name :_fresh-with-maybe-store :parent :store
                         :args {:key :_response-cache-key :value :_fresh-response :steps :_response-cache-maybe-store}}]
                :writes [when-row]}
        {:keys [source history trusted plan]} (fixture (merge-with into extras extra))
        baseline (transport/replay source plan history trusted)
        key-row (some #(when (= (id :_response-cache-key) (:ref-fn-id %)) %) (:binding source))
        revision-stamp (some #(when (= (:id key-row) (:binding-id %)) %) (:binding-version source))
        graph ((:graph history) 1)
        marker (Object.)
        args (surface/translate-arguments (surface/surface-entries owner graph) {:request marker})
        trace (routes/forwarding-origin-index graph owner args)
        request (ids/slot-id (id :_call-base-handler) :request)
        public (for [{:keys [origin reader]} (:reads trace) :when (identical? marker (:value origin))]
                 {:source request :address [(:uses reader) [(:slot-id reader)]]})
        generated (:additions (scoped/shared-writer {} (constantly nil) key-row {:public public} nil 0 [revision-stamp]))
        input (migration/derived-id :input-type owner)
        member {:id (migration/derived-id :implicit-input-member owner request) :fn-id input :slot-id request :position 4}
        before (-> baseline
                   (update-in [:additions :fn-slot] conj member)
                   (update :additions #(merge-with into % (select-keys generated [:input-binding :input-binding-version]))))]
    {:source source :history history :trusted trusted :owner owner :request request :when-row when-row :plan before}))


(deftest store-relays-both-encoder-invocations-and-retains-key-readers
  (let [{:keys [source history trusted owner request when-row plan]} (store-fixture)
        after (transport/replay source plan history trusted)
        projections (fn [p]
                      (filter #(and (= owner (:fn-id %)) (= [request] (:projection-path %)))
                              (get-in p [:additions :input-binding])))
        old (projections plan)
        kept (filter (set old) (projections after))
        changed (remove (set old) (projections after))]
    (is (= [(:id when-row)] (mapv :id (:exceptions plan))))
    (is (= 16 (count old)))
    (is (empty? (:exceptions after)))
    (is (= 4 (count kept)))
    (is (= [1 2] (sort (map (comp count :scope-path) changed))))
    (is (= after (transport/replay source after history trusted)))
    (testing "A changed historical projection cannot be folded into the encoder"
      (let [conflict (update-in plan [:additions :input-binding-version] conj
                                (last (get-in plan [:additions :input-binding-version])))]
        (is (= conflict (transport/replay source conflict history trusted)))))))


(deftest cache-wrapper-preserves-one-request-and-the-two-handler-calls
  (let [outer (id :response-cache-wrap)
        handler (ids/slot-id outer :base-handler)
        call (ids/slot-id (id :_call-base-handler) :base-handler)
        request (writer :response-cache-wrap :extract :request {:type-override-fn-id (ids/primitive-fn-id :text)})
        {:keys [source history trusted plan]}
        (store-fixture {:natives {:choose [:test :then :else]}
                        :forms [{:name :response-cache-wrap :parent :choose
                                 :args {:test :_response-cache-key :then :_response-cache-key
                                        :else :_fresh-with-maybe-store}}]
                        :slots [{:id handler :name "base-handler" :source-slot-id call
                                 :required true :type-fn-id (ids/primitive-fn-id :text)}]
                        :members [{:id (ids/fn-slot-id outer handler) :fn-id outer :slot-id handler :position 0}]
                        :writes [request]})
        after (transport/replay source plan history trusted)
        added (filter #(and (= outer (:fn-id %)) (= "projection" (:expression-kind %)))
                      (get-in after [:additions :input-binding]))
        paths (group-by :projection-path added)
        hooks (paths [handler])]
    (is (empty? (:exceptions after)))
    (is (= 9 (count (paths [(:slot-id request)]))))
    (is (= 2 (count hooks)))
    (is (= #{[call]} (set (map :target-path hooks))))
    (is (= [2 3] (sort (map (comp count :scope-path) hooks))))
    (is (= after (transport/replay source after history trusted)))
    (let [rejected (fn [candidate]
                     (let [result (transport/replay source candidate history trusted)]
                       (is (= #{[:rename-projection-required outer] [:cross-reference-input (:id request)]}
                              (set (map (juxt :code :id) (:exceptions result)))))
                       (is (= (filter #(= outer (:fn-id %)) (get-in candidate [:additions :input-binding]))
                              (filter #(= outer (:fn-id %)) (get-in result [:additions :input-binding]))))))]
      (testing "A conflicting handler projection preserves both wrapper diagnostics"
        (rejected (update-in plan [:additions :input-binding] conj (assoc (first hooks) :id (random-uuid)))))
      (testing "A stale membership cannot authorize the handler alias"
        (rejected (update-in plan [:additions :fn-slot-version]
                             #(filterv (fn [row] (not= handler (:slot-id row))) %)))))))


(deftest shared-lookup-requires-an-original-reader-under-each-port
  (let [slot (random-uuid)
        [a b c] (repeatedly 3 random-uuid)
        port (fn [via]
               {:address [[(id :encode-stringify-wrap) via] [slot]]
                :kind :input-field :whole-bindable? true})
        ports {[:a] (port [a]) [:b] (port [b c])}
        check #(#'transport/fallback-ports {:public-input {:routes %1}} slot %2)
        paths [[a c] [b c]]]
    (is (= #{[a] [b c]} (set (map :scope-path (check ports paths)))))
    (is (nil? (check ports [[a c] [b]])))
    (is (nil? (check (assoc-in ports [[:a] :whole-bindable?] false) paths)))
    (is (nil? (check (assoc ports [:duplicate] (port [a])) paths)))
    (is (nil? (check {} paths)))))


(deftest cache-lookups-keep-their-own-fallback
  (let [[slot value condition nested key reader other] (repeatedly 7 random-uuid)
        target {:by-id {value {:ref-fn-id (id :_fresh-response)} nested {:ref-fn-id (id :_fresh-response)}}}
        read-at (fn [via]
                  {:scope-path via :target-path [slot] :expression-kind "projection"
                   :projection-path [slot] :projection-scope-path []})
        direct (read-at [key reader])
        routes [direct (read-at [value reader]) (read-at [value other]) (read-at [condition nested reader])]
        collapse #(#'transport/response-defaults target slot {:routes %})
        result (:routes (collapse routes))]
    (is (= #{[key reader] [value] [condition nested]} (set (map :scope-path result))))
    (is (some #{direct} result))
    (is (nil? (collapse (pop routes))))
    (is (nil? (collapse (assoc-in routes [2 :target-path] [other]))))
    (is (nil? (collapse (assoc-in routes [2 :public-root] true))))))
