(ns graphden.input.offline-borrowed-types-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-borrowed-types :as borrowed]
    [graphden.input.offline-public-bindings :as public]
    [graphden.input.offline-scoped :as scoped]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(deftest borrowed-domain-retains-the-original-fk-and-stamped-membership
  (let [owner (random-uuid) field (random-uuid) physical (ids/primitive-fn-id :any)
        branch (random-uuid) type [:union :jsonb :uuid]
        member {:id (random-uuid) :fn-id owner :slot-id field :position 2}
        version (assoc member :id (random-uuid) :fn-slot-id (:id member)
                       :branch-id branch :change-id (random-uuid) :change-revision 8)
        source {:branch [{:id branch}] :fn-slot-version [version]}
        domains {field {:row {:source-slot-id (random-uuid)} :membership member
                        :type type :type-id physical :canonical? true}}
        copy (migration/input-membership-record {:id owner} member)
        constraint [receipt/tag [[(str field) (str physical) (str (:id copy)) 2 type]]]
        input {:id (:fn-id copy) :constraint constraint}
        target (random-uuid)
        plan {:additions {:fn [input {:id target}]
                          :fn-version [(assoc input :fn-id (:id input)) {:fn-id target}]
                          :fn-slot [copy]}}
        proof (borrowed/verified source plan domains)
        shadow (assoc copy :id (random-uuid) :fn-id target :position 4)
        after (borrowed/attach plan [shadow] proof)
        expected [{:field-id field :type-id physical :membership-id (:id shadow) :position 4 :type type}]]
    (is (= {field {:type type :birth 8}} proof))
    (doseq [kind [:fn :fn-version]]
      (is (= expected (receipt/entries (:constraint (second (get-in after [:additions kind])))))))
    (is (empty? (borrowed/verified (update-in source [:fn-slot-version 0 :position] inc) plan domains)))
    (is (empty? (borrowed/verified source (assoc-in plan [:additions :fn-version 0 :constraint] nil) domains)))))


(deftest nested-capture-needs-the-complete-unique-uuid-suffix
  (let [outer (random-uuid) edge (random-uuid) inner (random-uuid)
        reader (random-uuid) source reader
        capture {:source source :address [[inner] [reader]]}
        found {inner {:implicit #{source} :public #{capture}}}
        address [[outer edge inner] [reader]]]
    (let [projected (#'scoped/projected-read found (random-uuid) outer source address)]
      (is (= (migration/derived-id :lexical-read outer (first address) (second address)) (:id projected)))
      (is (= [[outer edge] [source]] ((juxt :scope-path :target-path) projected))))
    (is (= [[inner] [reader]] (public/capture-address found [[inner] [reader]])))
    (doseq [invalid [(assoc-in found [inner :public] #{(assoc capture :source (random-uuid))})
                     (assoc-in found [inner :implicit] #{})
                     (update-in found [inner :public] conj (assoc capture :address [[inner] [(random-uuid)]]))
                     (assoc-in found [inner :public] #{(assoc capture :address [[(random-uuid)] [reader]])})]]
      (is (= address (public/capture-address invalid address))))))
