(ns ^:serial graphden.input.storage-schema-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.crud.request :as request]
    [graphden.input.access :as access]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.schema.graph.schema :as graph]
    [graphden.schema.malli.core :as malli]
    [graphden.schema.protocol.protocol :as schema]
    [graphden.schema.versioned.schema :as versioned]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.input :as input-storage]))


(deftest mirrors-and-identity-fields-test
  (let [s (-> (malli/create-builder) graph/extend-builder versioned/extend-builder schema/build)
        base (schema/entity-fields s :input-binding)
        mirror (schema/entity-fields s :input-binding-version)]
    (is (= :ref (get-in base [:fn-id :type])))
    (is (= :uuid (get-in mirror [:fn-id :type])))
    (is (= :text (get-in base [:public-name :type]) (get-in mirror [:public-name :type])))
    (is (not (contains? mirror :org-id)))
    (is (= (disj (set (keys base)) :org-id)
           (versioned/version-data-fields :input-binding)))
    (is (contains? (versioned/version-data-fields :fn) :input-type-fn-id))
    (is (true? (get-in mirror [:fn-id :indexed?])))))


(deftest public-writers-stay-v1-test
  (doseq [entity [:input-binding :input-binding-version]]
    (is (= {:type :input/offline-only :entity entity}
           (try
             (sp/standard-crud-normalize-data entity {})
             (catch clojure.lang.ExceptionInfo error (ex-data error)))))
    (is (nil? (request/entity-type-from-string (name entity) #{entity}))))
  (is (thrown? clojure.lang.ExceptionInfo
        (sp/standard-crud-normalize-data :fn {:input-type-fn-id (random-uuid)})))
  (is (= {:input-type-fn-id nil :name "v1"}
         (sp/standard-crud-normalize-data :fn-version {:input-type-fn-id nil :name "v1"})))
  (binding [access/*offline?* true]
    (is (= {} (sp/standard-crud-normalize-data :input-binding {})))))


(deftest persisted-paths-and-occupancy-test
  (let [owner (random-uuid) field (random-uuid) child (random-uuid)
        row {:id (random-uuid) :fn-id owner :scope-path []
             :target-path [field] :expression-kind "value" :value-present true :value nil}]
    (is (= [field] (rows/uuid-path [(str field)])))
    (is (thrown? clojure.lang.ExceptionInfo (rows/uuid-path ["not-an-id"])))
    (is (= {} (rows/state [(assoc row :expression-kind nil :value-present false)])))
    (testing "Whole versus descendant is rejected across distinct persisted IDs"
      (is (thrown? clojure.lang.ExceptionInfo
            (rows/state [row (assoc row :id (random-uuid) :target-path [field child])]))))
    (testing "The same binding identity can appear independently in distinct uses"
      (let [usage (random-uuid)
            other (assoc row :scope-path [usage] :target-path [field child])
            state (rows/state [row other row other])]
        (is (= #{[[owner []] [field]] [[owner [usage]] [field child]]} (set (keys state))))
        (is (thrown? clojure.lang.ExceptionInfo (rows/state [row other (assoc other :target-path [field])])))))
    (testing "A repeated shared origin deduplicates"
      (is (= 1 (count (rows/state [row row])))))
    (is (nil? (get-in (rows/state [row]) [[[owner []] [field]] :expression :value])))))


(deftest root-binding-cannot-reference-a-foreign-input-contract-test
  (let [owner (random-uuid) descriptor (random-uuid)
        view {:fns {owner {:id owner :org-id "mine" :input-type-fn-id descriptor}
                    descriptor {:id descriptor :org-id "other"}}
              :fields {} :members {} :bindings {}}
        row {:id (random-uuid) :fn-id owner :org-id "mine" :scope-path [] :target-path []
             :expression-kind "value" :value-present true :value {}}]
    (is (thrown? clojure.lang.ExceptionInfo (input-storage/validate-row! view row)))
    (is (= row (input-storage/validate-row! (assoc-in view [:fns descriptor :org-id] nil) row)))))


(deftest a-default-source-validates-both-persisted-addresses-without-occupying-the-reader
  (let [[owner descriptor type reader source] (repeatedly 5 random-uuid)
        field (fn [id] {:id id :org-id "mine" :type-fn-id type})
        view {:fns {owner {:id owner :org-id "mine" :input-type-fn-id descriptor}
                    descriptor {:id descriptor :org-id "mine"}}
              :fields {reader (field reader) source (field source)}
              :members {descriptor [{:slot-id reader} {:slot-id source}]}
              :bindings {}}
        row {:id (random-uuid) :fn-id owner :org-id "mine" :scope-path [] :target-path [(str reader)]
             :value-present false :projection-scope-path [] :projection-path [(str source)]}
        persisted (input-storage/validate-row! view row)]
    (is (= [reader] (:target-path persisted)))
    (is (= [source] (:projection-path persisted)))
    (is (empty? (rows/state [persisted])))
    (is (thrown? clojure.lang.ExceptionInfo
          (rows/normalize (dissoc row :projection-scope-path))))
    (is (thrown? clojure.lang.ExceptionInfo
          (input-storage/validate-row! (assoc-in view [:fields source :org-id] "other") row)))))


(deftest competing-public-names-cannot-enter-one-branch-view
  (let [[owner descriptor type field left right] (repeatedly 6 random-uuid)
        row {:id left :fn-id owner :scope-path [] :target-path [field] :public-name "first"}
        view {:fns {owner {:id owner :input-type-fn-id descriptor} descriptor {:id descriptor} type {:id type}}
              :fields {field {:id field :type-fn-id type}}
              :members {descriptor [{:slot-id field}]}
              :bindings {left row}}
        conflict (assoc-in view [:bindings right] (assoc row :id right :public-name "second"))
        issue (try (input-storage/validate-view! conflict)
                   (catch clojure.lang.ExceptionInfo error (ex-data error)))]
    (is (= view (input-storage/validate-view! view)))
    (is (thrown? clojure.lang.ExceptionInfo
          (rows/normalize (assoc row :expression-kind "value" :value-present true :value "saved"))))
    (is (= :competing-public-names (:code issue)))))


(deftest renaming-an-inherited-field-cannot-hide-a-descendant-field
  (let [[parent child parent-type child-type text original other input-alias] (repeatedly 8 random-uuid)
        row {:id input-alias :fn-id parent :scope-path [] :target-path [original] :public-name "chosen"}
        view {:fns {parent {:id parent :input-type-fn-id parent-type}
                    child {:id child :input-type-fn-id child-type :parent-ids [parent]}
                    parent-type {:id parent-type} child-type {:id child-type} text {:id text}}
              :fields {original {:id original :type-fn-id text :name "original"}
                       other {:id other :type-fn-id text :name "chosen"}}
              :members {parent-type [{:slot-id original}] child-type [{:slot-id other}]}
              :bindings {input-alias row}}
        issue (try (input-storage/validate-view! view)
                   (catch clojure.lang.ExceptionInfo error (ex-data error)))
        safe (assoc-in view [:bindings input-alias :public-name] "different")]
    (is (= :ambiguous-public-name (:code issue)))
    (is (= safe (input-storage/validate-view! safe)))))


(deftest stored-scope-edges-are-normalized-once-within-a-postimage
  (let [[owner target descriptor use-id value-id] (repeatedly 5 random-uuid)
        view {:fns {owner {:id owner :input-type-fn-id descriptor}
                    target {:id target :input-type-fn-id descriptor}
                    descriptor {:id descriptor}}
              :members {} :fields {}
              :bindings {use-id {:id use-id :fn-id owner :scope-path [] :target-path []
                                 :expression-kind "ref" :ref-fn-id target}
                         value-id {:id value-id :fn-id owner :scope-path [(str use-id)] :target-path []
                                   :expression-kind "value" :value-present true :value {}}}}
        calls (atom [])
        normalize rows/normalize]
    (with-redefs [rows/normalize (fn [row] (swap! calls conj (:id row)) (normalize row))]
      (is (= view (input-storage/validate-view! view)))
      (is (= {use-id 1 value-id 1} (frequencies @calls))))
    (is (thrown? clojure.lang.ExceptionInfo
          (input-storage/validate-view! (assoc-in view [:bindings use-id :fn-id] target))))))


(deftest nested-scope-edges-belong-to-their-relative-owner
  (let [[root middle base sibling shared target descriptor enter step overlay alternate] (repeatedly 11 random-uuid)
        edge (fn [id owner scope to]
               {:id id :fn-id owner :scope-path scope :target-path [] :expression-kind "ref" :ref-fn-id to})
        view {:fns {root {:id root} middle {:id middle :parent-ids [base]}
                    base {:id base} sibling {:id sibling :parent-ids [base]} shared {:id shared}
                    target {:id target :input-type-fn-id descriptor} descriptor {:id descriptor}}
              :members {} :fields {}
              :bindings {enter (edge enter root [] middle) step (edge step base [] shared)
                         alternate (edge alternate base [] shared)
                         overlay (edge overlay middle [step] target)}}
        row {:id (random-uuid) :fn-id root :scope-path [enter step overlay] :target-path []
             :expression-kind "value" :value-present true :value {}}
        validate #(try (input-storage/validate-row! % row)
                       (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))]
    (is (= row (validate view)))
    (is (= row (validate (assoc-in view [:bindings overlay :fn-id] base))))
    (testing "A sibling can use the same declaration without gaining the other caller's overlay"
      (is (= :invalid-scope (validate (assoc-in view [:bindings enter :ref-fn-id] sibling)))))
    (testing "Another use of the same target has a different physical path"
      (is (= :invalid-scope (validate (assoc-in view [:bindings overlay :scope-path] [alternate])))))
    (testing "An owner deeper in the path cannot introduce an overlay at the earlier frame"
      (is (= :invalid-scope (validate (assoc-in view [:bindings overlay :fn-id] shared)))))))


(deftest inherited-membership-only-opens-the-top-level-input-field
  (let [[parent child sibling parent-input child-input sibling-input nested outer inner other]
        (repeatedly 10 random-uuid)
        text (ids/primitive-fn-id :text)
        view {:fns {parent {:id parent :input-type-fn-id parent-input}
                    child {:id child :input-type-fn-id child-input :parent-ids [parent]}
                    sibling {:id sibling :input-type-fn-id sibling-input}
                    parent-input {:id parent-input} child-input {:id child-input}
                    sibling-input {:id sibling-input} nested {:id nested} text {:id text}}
              :members {parent-input [{:slot-id outer}] sibling-input [{:slot-id other}] nested [{:slot-id inner}]}
              :fields {outer {:id outer :name "outer" :type-fn-id nested}
                       inner {:id inner :name "inner" :type-fn-id text}
                       other {:id other :name "outer" :type-fn-id nested}}
              :bindings {}}
        row {:id (random-uuid) :fn-id child :scope-path [] :target-path [outer inner]
             :expression-kind "value" :value-present true :value "ok"}
        check (fn [g r]
                (try (input-storage/validate-row! g r)
                     (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
    (is (= row (check view row)))
    (is (= :unknown-field (check view (assoc row :target-path [other]))))
    (is (= :unknown-field (check view (assoc row :target-path [outer outer]))))
    (is (= :invalid-reference (check (assoc-in view [:members parent-input 0 :org-id] "foreign") row)))
    (doseq [id [parent parent-input nested]]
      (is (= :invalid-reference (check (assoc-in view [:fns id :org-id] "foreign") row))))))


(deftest unrelated-rename-respects-canonical-parent-port-replacement
  (let [[parent child text other id] (repeatedly 5 random-uuid)
        source (ids/slot-id parent :arg)
        local (ids/slot-id child :arg)
        input #(migration/derived-id :input-type %)
        member (fn [owner field]
                 {:fn-id (input owner) :slot-id field
                  :id (migration/derived-id :membership owner (ids/fn-slot-id owner field))})
        row {:id id :fn-id child :scope-path [] :target-path [other] :public-name "renamed"}
        view {:fns {parent {:id parent :input-type-fn-id (input parent)}
                    child {:id child :input-type-fn-id (input child) :parent-ids [parent]}
                    (input parent) {:id (input parent)} (input child) {:id (input child)} text {:id text}}
              :fields {source {:id source :type-fn-id text :name "arg" :required true}
                       local {:id local :type-fn-id text :name "arg" :required true :source-slot-id source}
                       other {:id other :type-fn-id text :name "other"}}
              :members {(input parent) [(member parent source)] (input child) [(member child local) (member child other)]}
              :bindings {id row}}]
    (is (= view (input-storage/validate-view! view)))
    (doseq [changed [(assoc-in view [:fields local :source-slot-id] (random-uuid))
                     (assoc-in view [:fields local :required] false)
                     (assoc-in view [:members (input child) 0 :id] (random-uuid))
                     (assoc-in view [:bindings id :public-name] "arg")]]
      (is (= :ambiguous-public-name (try (input-storage/validate-view! changed)
                                         (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest inherited-explicit-nil-occupies-its-address
  (let [[parent child target input edge slot] (repeatedly 6 random-uuid)
        old (migration/derived-id :archived-ns-path-default parent [edge] slot)
        new (migration/derived-id :forwarded-lookup-default child [edge] slot old)
        view {:fns {parent {:id parent :input-type-fn-id input} child {:id child :parent-ids [parent] :input-type-fn-id input}
                    target {:id target :input-type-fn-id input} input {:id input}}
              :fields {slot {:id slot :name "default" :type-fn-id target}}
              :members {input [{:slot-id slot}]}
              :bindings {edge {:id edge :fn-id parent :scope-path [] :target-path [] :expression-kind "ref" :ref-fn-id target}
                         old {:id old :fn-id parent :scope-path [edge] :target-path [slot]
                              :expression-kind "value" :value-present true :value nil}
                         new {:id new :fn-id child :scope-path [edge] :target-path [slot]
                              :expression-kind "projection" :projection-scope-path [] :projection-path [slot]}}}]
    (is (= :occupied (try (input-storage/validate-view! view)
                          (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))
    (doseq [changed [(assoc-in view [:bindings old :value] "authored")
                     (assoc-in view [:bindings old :required] true)
                     (assoc-in view [:bindings new :id] (random-uuid))]]
      (is (= :occupied (try (input-storage/validate-view! changed)
                            (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest inherited-rows-are-normalized-once-before-occupancy
  (let [[parent input id] (repeatedly 3 random-uuid)
        children (repeatedly 64 random-uuid)
        view {:fns (into {parent {:id parent :input-type-fn-id input} input {:id input}}
                         (map (fn [child] [child {:id child :parent-ids [parent] :input-type-fn-id input}])) children)
              :fields {} :members {input []}
              :bindings {id {:id id :fn-id parent :scope-path [] :target-path []
                             :expression-kind "value" :value-present true :value nil}}}
        calls (atom 0)
        normalize rows/normalize]
    (with-redefs [rows/normalize (fn [row] (swap! calls inc) (normalize row))]
      (is (= view (input-storage/validate-view! view)))
      (is (= 1 @calls)))
    (is (= :invalid-expression
           (try (input-storage/validate-view! (assoc-in view [:bindings id :value-present] false))
                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))))
