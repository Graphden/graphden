(ns graphden.input.offline-transport-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-transport :as transport]
    [graphden.input.read-view :as view]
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
  []
  (let [ports (mapv #(keyword (str "branch-" %)) (range 18))
        natives {:const [:value] :legacy [:value] :combine ports
                 :options [:unencoded-response :request :brotli-quality :compressible-pattern :min-encode-size]
                 :headers [:unencoded-response :request] :body [:unencoded-response]
                 :_resp-connection-closed [:response] :_call-base-handler [:base-handler :request]}
        targets (concat (repeat 2 :options) (repeat 3 :headers) (repeat 13 :body))
        forms (into (mapv (fn [[name names]]
                            {:name name :args (zipmap names (repeat {:type :text})) :return-type :text}) natives)
                    [{:name :_enc-final :parent :combine :args (zipmap ports targets)}
                     {:name :encode-response :parent :const}
                     {:name :process-response :parent :encode-response}
                     {:name :encode-stringify-wrap :parent :process-response}
                     {:name :_fresh-response :parent :encode-stringify-wrap}])
        module (mapv #(assoc % :namespace (if (= :const (:name %)) "core.logic" "web.http")) forms)
        grouped (group-by :kind (parse/parse-prepared-module (parse/prepare-module module {} {})))
        writes (into [(writer :encode-response :legacy :value {:ref-fn-id (id :_enc-final)})
                      (writer :process-response :options :unencoded-response {:ref-fn-id (id :_resp-connection-closed)})
                      (writer :encode-stringify-wrap :_resp-connection-closed :response {:ref-fn-id (id :_call-base-handler)})
                      (writer :encode-stringify-wrap :options :request {:type-override-fn-id (ids/primitive-fn-id :text)})]
                     (map #(writer :encode-response :options % {:value-present true :value "setting"}))
                     [:brotli-quality :min-encode-size :compressible-pattern])
        source (-> grouped (update :binding into writes)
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
    (is (= 31 (count (added :input-binding))))
    (is (= 6 (count (added :fn-slot))))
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
                         (fn [versions] (mapv #(cond-> % (= (:id edge) (:binding-id %))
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
                   (update :fn into (map #(hash-map :id (ids/primitive-fn-id %) :name (name %)) ids/primitive-names))
                   stamp)]
    {:source source :trusted trusted :response response :history (revisions/reader-history source #{})
     :plan (migration/plan source)}))


(deftest cache-predicate-retains-the-typed-fresh-response
  (let [{:keys [source trusted history response plan]} (cache-fixture)
        after (transport/replay source plan history trusted)
        [read] (filter #(= "projection" (:expression-kind %)) (get-in after [:additions :input-binding]))
        [edge] (filter #(= (id :_response-headers) (:ref-fn-id %)) (:binding source))
        field [(:slot-id response)]]
    (is (= [(:id response)] (mapv :id (:exceptions plan))))
    (is (empty? (:exceptions after)))
    (is (= [(:fn-id response) [(:id edge)] field [] field]
           ((juxt :fn-id :scope-path :target-path :projection-scope-path :projection-path) read)))
    (is (= [1] (mapv :change-revision (filter #(= (:id read) (:input-binding-id %))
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
