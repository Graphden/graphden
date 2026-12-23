(ns graphden.input.offline-header-paths-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-header-paths :as headers]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- id
  [name]
  (ids/fn-id "web.http" name))


(defn- snapshot
  [rows]
  (let [event {:branch-id (random-uuid) :change-id (random-uuid) :change-revision 1 :created-at (java.util.Date. 1)}]
    (reduce (fn [out kind]
              (let [foreign (keyword (str (name kind) "-id"))
                    version (keyword (str (name kind) "-version"))]
                (assoc out version (mapv #(assoc (merge % event) foreign (:id %) :id (random-uuid)) (rows kind)))))
            (assoc rows :branch [{:id (:branch-id event)}]) [:fn :fn-slot :binding])))


(defn- fixture
  []
  (let [native {:lookup [:coll :key] :triple [:left :right :other :test] :choose [:left :right]
                :extract [:response] :lower [:header-name] :inspect [:headers]}
        forms (into (mapv (fn [[name names]]
                            {:name name :args (zipmap names (repeat {:type :text})) :return-type :text}) native)
                    [{:name :key-reader :parent :triple :args {:left :lower :right :lower :other :lower :test :inspect}}
                     {:name :header-get :parent :lookup
                      :args {:coll {:as :headers :type :text} :header-name {:type :text} :key :key-reader}}
                     {:name :_accept-encoding :parent :header-get :args {:header-name "Accept-Encoding"}}
                     {:name :local :parent :header-get :args {:header-name "X-Test" :headers :extract}}
                     {:name :pick-encoding :parent :choose
                      :args {:headers {:type :text} :left :_accept-encoding :right :_accept-encoding}}])
        module (mapv #(assoc % :namespace "web.http") forms)
        source (-> (group-by :kind (parse/parse-prepared-module (parse/prepare-module module {} {})))
                   (update :fn conj {:id (ids/primitive-fn-id :text) :name "text"}) snapshot)
        trusted (into {} (for [[name names] native]
                           [(id name) {:signature {:fn-id (id name) :name name :args (zipmap names (repeat :text))
                                                   :return :text :effects #{}}
                                       :impl (constantly "ok")}]))]
    {:source source :trusted trusted :history (revisions/reader-history source #{})
     :plan (migration/plan source)}))


(deftest lookup-and-choice-preserve-the-original-header-readers
  (let [{:keys [source trusted history plan]} (fixture)
        after (headers/replay source plan history trusted)
        added (fn [kind] (drop (count (get-in plan [:additions kind])) (get-in after [:additions kind])))
        rows (added :input-binding)
        versions (added :input-binding-version)]
    (is (= {(id :header-get) 4 (id :pick-encoding) 2} (frequencies (map :fn-id rows))))
    (is (= 4 (- (count (:exceptions plan)) (count (:exceptions after)))))
    (is (= 6 (count versions)))
    (is (= (frequencies (map :id rows)) (frequencies (map :input-binding-id versions))))
    (is (= #{1} (set (map :change-revision versions))))
    (is (= after (headers/replay source plan history trusted)))
    (is (= after (headers/replay source after history trusted)))
    (testing "The group cannot shadow an explicit reader"
      (let [conflict (update-in plan [:additions :input-binding] conj (assoc (first rows) :id (random-uuid)))]
        (is (= conflict (headers/replay source conflict history trusted)))))
    (testing "An extra membership revision cannot authorize the original readers"
      (let [slot (ids/slot-id (id :header-get) :headers)
            stamp (some #(when (= slot (:slot-id %)) %) (:fn-slot-version source))
            changed (update source :fn-slot-version conj (assoc stamp :id (random-uuid)))]
        (is (= plan (headers/replay changed plan history trusted)))))))


(deftest inherited-probe-requires-the-actual-lookup-and-its-original-source
  (let [owner (random-uuid)
        [edge field input other] (repeatedly 4 random-uuid)
        address [[owner [edge]] [field]]
        expected {field input}
        analysis {:status :checked
                  :scopes {[edge] {:bindings {address {:origin-fn-id (id :header-get)}}}}
                  :projections [{:from address :source [[owner []] [input]]}]}
        verified? #(headers/inherited-readers? % owner expected)]
    (is (verified? analysis))
    (is (not (verified? (assoc-in analysis [:projections 0 :source] [[owner []] [other]]))))
    (is (not (verified? (assoc-in analysis [:scopes [edge] :bindings address :origin-fn-id] other))))
    (is (not (verified? (assoc analysis :status :incomplete))))
    (is (not (verified? (assoc analysis :projections []))))))


(deftest installed-header-projections-follow-the-local-family
  (let [{:keys [history plan source trusted]} (fixture)
        graph ((:graph history) (:latest history))
        pending (set (map id [:header-get :pick-encoding :local :_accept-encoding]))
        groups (headers/installed-groups graph pending)
        after (headers/replay source plan history trusted)
        expected (drop (count (get-in plan [:additions :input-binding])) (get-in after [:additions :input-binding]))]
    (is (= [4 2] (mapv (comp count :rows) groups)))
    (is (= pending (set (mapcat :owners groups))))
    (is (= (set expected) (set (mapcat :rows groups))))
    (doseq [owner pending]
      (is (nil? (headers/installed-groups graph (disj pending owner)))))
    (is (nil? (headers/installed-groups
                (assoc-in graph [:children-by-fn (id :local)] #{(random-uuid)}) pending)))))
