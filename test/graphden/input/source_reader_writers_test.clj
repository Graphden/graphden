(ns graphden.input.source-reader-writers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.input.source-reader-writers :as writers]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- source-graph
  [extra]
  (let [definitions [{:name :pair :args {:left {:type :int} :right {:type :int}} :return-type :int}
                     {:name :value :args {:v {:type :int}} :return-type :int}
                     {:name :left-read :parent :value :args {:v {:as :input}}}
                     {:name :right-read :parent :value :args {:v {:as :input}}}
                     {:name :recipient :parent :pair :args {:left :left-read :right :right-read :input {:type :int}}}
                     {:name :producer :args {:other {:type :int}} :return-type :int}
                     {:name :bound :parent :recipient :args {:input :producer}}
                     {:name :wrapper :parent :bound :args {:other 1}}]
        prepared (parse/prepare-module (mapv #(assoc % :namespace "receipt") (into definitions extra)) {} {})
        rows (group-by :kind (parse/parse-prepared-module prepared))]
    (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                            :bindings (:binding rows) :list-items (:binding-list-item rows)})))


(deftest inherited-producer-requires-an-exclusive-writer-before-every-incoming-call
  (let [id #(ids/fn-id "receipt" %)
        owner (id :recipient)
        graph (source-graph [])
        incoming (writers/incoming-uses graph)
        slot (get-in graph [:slot-map (ids/slot-id owner :input)])
        targets (into #{} (keep #(when (= :input (:ext-name %)) (:slot-id %))) (surface/surface-entries owner graph))
        roots {(id :producer) {:fn-id (id :producer) :namespace "receipt" :name :producer :args {:other :int} :return :int}}
        check #(writers/inherited-writer? %1 (delay %2) roots owner :input slot targets)]
    (is (= 2 (count targets)))
    (is (check graph incoming))
    (doseq [bad [(assoc-in roots [(id :producer) :fn-id] (random-uuid))
                 (assoc-in roots [(id :producer) :args] {:input :int})
                 (assoc-in roots [(id :producer) :args] {:other :text})]]
      (is (not (writers/inherited-writer? graph (delay incoming) bad owner :input slot targets))))
    (is (not (check (assoc-in graph [:fn-map (id :producer) :parent-ids] [(id :value)]) incoming)))
    (is (not (check graph (update incoming owner conj {:kind :ref-fn-id :target owner :owner (id :wrapper)}))))
    (is (not (check graph (update incoming (id :wrapper) conj {:kind :resolver-fn-id :target (id :wrapper) :owner owner}))))
    (is (not (check graph (update incoming (id :bound) conj {:kind :list :target (id :bound) :owner (id :wrapper)}))))
    (let [exposed (source-graph [{:name :unbound :parent :recipient}])]
      (is (not (check exposed (writers/incoming-uses exposed)))))))


(deftest scalar-literals-share-the-same-physical-writer-in-closed-inheritance
  (let [id #(ids/fn-id "receipt" %)
        owner (id :recipient)
        graph (source-graph [{:name :literal :parent :recipient :args {:input 23}}])
        incoming (writers/incoming-uses graph)
        slot (get-in graph [:slot-map (ids/slot-id owner :input)])
        targets (into #{} (keep #(when (= :input (:ext-name %)) (:slot-id %))) (surface/surface-entries owner graph))
        roots {(id :producer) {:fn-id (id :producer) :namespace "receipt" :name :producer :args {:other :int} :return :int}}
        key [(id :literal) (:id slot)]
        check #(writers/inherited-writer? % (delay incoming) roots owner :input slot targets)]
    (is (check graph))
    (doseq [[k v] [[:id (random-uuid)] [:slot-id (random-uuid)] [:resolver-fn-id (random-uuid)] [:type-override-fn-id (ids/primitive-fn-id :text)] [:value "23"]]]
      (is (not (check (assoc-in graph [:binding-by-fn-slot key k] v)))))))


(deftest a-closed-reference-may-keep-its-own-writer-through-inheritance
  (let [id #(ids/fn-id "receipt" %)
        owner (id :bound)
        check (fn [graph]
                (let [graph (assoc graph ::writers/incoming (delay (writers/incoming-uses graph)))
                      writer (first (filter #(= :input (:env-name %)) (bindings/collect-env-bindings owner graph)))
                      targets (into #{(:slot-id writer)}
                                    (keep #(when (= :input (:ext-name %)) (:slot-id %)))
                                    (surface/surface-entries (id :recipient) graph))]
                  (writers/closed-reference? graph owner :input writer targets)))]
    (is (check (source-graph [])))
    (is (not (check (source-graph [{:name :shadow :parent :bound :args {:input :producer}}]))))
    (is (not (check (source-graph [{:name :shadow :parent :bound :args {:input 42}}]))))))


(deftest nullable-text-literal-requires-the-frozen-nullable-type
  (let [type-id (ids/fn-id "core.refinements" :nullable-text)
        owner (ids/fn-id "receipt" :literal)
        slot-id (ids/slot-id (ids/fn-id "receipt" :recipient) :input)
        graph {:fn-map {type-id {:id type-id :constraint [:union :null :text] :parent-ids []}}}
        slot {:id slot-id :type-fn-id type-id}
        check (fn [graph value]
                (#'writers/scalar-literal? graph owner :input slot
                                           {:kind :value :env-name :input :slot-id slot-id :value value}
                                           {:id (ids/binding-id owner slot-id) :fn-id owner :slot-id slot-id :value-present true :value value}))]
    (is (check graph nil))
    (is (check graph "x"))
    (is (not (check graph false)))
    (is (not (check (assoc-in graph [:fn-map type-id :constraint] :text) nil)))))


(deftest a-native-writer-route-can-be-unused-after-a-rename
  (let [id #(ids/fn-id "receipt" %)
        graph (source-graph [])
        direct (source-graph [{:name :direct :parent :pair :args {:left :value :right 0}}])
        native (ids/slot-id (id :value) :v)
        renamed (ids/slot-id (id :left-read) :input)]
    (is (#'readers/unused-writer-routes? graph (id :recipient) #{native}))
    (is (not (#'readers/unused-writer-routes? graph (id :recipient) #{renamed})))
    (is (not (#'readers/unused-writer-routes? direct (id :direct) #{native})))
    (is (not (#'readers/unused-writer-routes? (update graph :fn-map dissoc (id :left-read))
                                              (id :recipient) #{native})))))


(deftest a-child-writer-requires-the-entire-certified-parent-reader-set
  (let [id #(ids/fn-id "receipt" %)
        parent (id :recipient)
        owner (id :bound)
        slot (ids/slot-id parent :input)
        graph (source-graph [])
        src (get-in graph [:slot-map slot :source-slot-id])
        links {slot src}
        targets (into #{} (comp (filter #(= :input (:ext-name %))) (map :slot-id)) (surface/surface-entries parent graph))
        rows [(get-in graph [:fn-map owner]) (get-in graph [:binding-by-fn-slot [owner slot]])]
        check (fn [g readers links authored]
                (writers/closed-parent-writer? (assoc g ::writers/incoming (delay (writers/incoming-uses g)))
                                               {} parent owner :input links readers authored))]
    (is (= 2 (count targets)))
    (is (check graph targets links rows))
    (is (not (check graph #{src} links rows)))
    (is (not (check graph targets {slot (random-uuid)} rows)))
    (is (not (check graph targets links (assoc-in rows [1 :ref-fn-id] (random-uuid)))))
    (is (not (check (source-graph [{:name :shadow :parent :bound :args {:input 42}}]) targets links rows)))))
