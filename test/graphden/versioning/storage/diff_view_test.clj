(ns ^:integration graphden.versioning.storage.diff-view-test
  "Tests for `graphden.versioning.storage.diff-view` — enriched facts
   for the graph-owned diff v2 display model: owning fn identities,
   slot-name labels, field-level before/after pairs, ref-value name
   resolution and one-sided previews.

   Storage stack mirrors `versioning.storage.core-test`."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.input.access :as access]
    [graphden.schema.graph.schema :as gds]
    [graphden.schema.malli.core :as mds]
    [graphden.schema.protocol.protocol :as ds]
    [graphden.schema.traits.schema :as vts]
    [graphden.schema.versioned.schema :as vds]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.protocol.postgres-test-helpers :as th]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.diff-view :as dv]))


(def ^:dynamic *container* nil)


(use-fixtures :once (th/create-container-fixture #'*container*))
(use-fixtures :each (th/create-clean-db-fixture #'*container*))


(defn- base-storage
  []
  (let [schema (-> (mds/create-builder)
                   (gds/extend-builder)
                   (vds/extend-builder)
                   (vts/extend-builder)
                   (ds/build))]
    (-> (pg/create-storage (th/get-container-config *container*))
        (sp/initialize-with-cleanup! schema))))


(defn- bind-input!
  [v owner field data]
  (let [id (random-uuid)
        fid (:id owner)
        input (or (:input-type-fn-id (sp/read-entity v :fn fid))
                  (:id (sp/create-entity v :fn {:name (str "input-" id)})))]
    (sp/create-entity v :fn-slot {:fn-id input :slot-id (:id field)
                                  :position (count (sp/query-entities v :fn-slot {:fn-id input}))})
    (binding [access/*package-input-types* {fid input}]
      (sp/update-entity v :fn fid {:input-type-fn-id input}))
    (access/with-binding-write
      fid id
      #(sp/create-entity v :input-binding
                         (merge {:id id :fn-id fid :scope-path [] :target-path [(:id field)]
                                 :expression-kind "value" :value-present true} data)))))


(defn- set-value!
  [v row value]
  (access/with-binding-write (:fn-id row) (:id row)
                             #(sp/update-entity v :input-binding (:id row) {:value value})))


(deftest diff-branches-view-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [main-id (vs/current-branch-id v)
            ;; Seed on main: owner fn + a slot + a bound value.
            type-fn (sp/create-entity v :fn {:name "dv-type" :parent-ids []
                                             :description "t"})
            owner (sp/create-entity v :fn {:name "dv-owner" :parent-ids []
                                           :description "d0"})
            slot  (sp/create-entity v :slot {:name "port"
                                             :type-fn-id (:id type-fn)})
            _     (sp/create-entity v :fn-slot {:fn-id (:id owner)
                                                :slot-id (:id slot)
                                                :position 0})
            bnd   (bind-input! v owner slot {:value 8080})
            feature (vs/create-branch! v "dv-feature")
            vf      (vs/switch-branch v (:id feature))
            ;; On the feature branch: retune the binding, touch the fn's
            ;; description, and add a brand-new fn.
            _ (set-value! vf bnd 9090)
            _ (sp/update-entity vf :fn (:id owner)
                                {:description "d1-on-feature"})
            fresh (sp/create-entity vf :fn {:name "dv-fresh" :parent-ids []
                                            :description "hi"})
            {:keys [rows] :as view} (dv/diff-branches-view-facts
                                      base (:id feature) main-id)
            owner-rows (filter #(= (str (:id owner)) (:fn-id %)) rows)
            fresh-rows (filter #(= (str (:id fresh)) (:fn-id %)) rows)]

        (testing "envelope carries branch ids + total row count"
          (is (= (:id feature) (:source-branch-id view)))
          (is (= main-id (:target-branch-id view)))
          (is (pos? (:count view))))

        (testing "modified owner fn facts identify its own row and binding"
          (is (seq owner-rows))
          (is (= "dv-owner" (:fn-name (first owner-rows))))
          (is (false? (:assets-only? (first owner-rows))))
          (is (false? (:branch-local? (first owner-rows))))
          (let [entries (map :entry owner-rows)
                fn-e (first (filter #(= :fn (:entity-name %)) entries))
                b-e  (first (filter #(= :input-binding (:entity-name %)) entries))]
            (is (= :modified (:change fn-e)))
            (is (some #(= "description" (:field %)) (:fields fn-e)))
            (is (true? (:source-literal b-e)))
            (is (= "port" (:slot-name b-e)) "binding labeled by its slot")
            (is (= (str (:id slot)) (:slot-id b-e)))
            (is (= (str (:id bnd)) (:binding-id b-e)))
            (let [vf-field (first (filter #(= "value" (:field %))
                                          (:fields b-e)))]
              (is (some? vf-field))
              (is (= "9090" (:source vf-field)))
              (is (= "8080" (:target vf-field))))))

        (testing "a fn present only on the source has its own owner facts"
          (is (seq fresh-rows))
          (is (= "dv-fresh" (:fn-name (first fresh-rows))))
          (let [fn-e (first (filter #(= :fn (:entity-name %))
                                    (map :entry fresh-rows)))]
            (is (= :added-in-source (:change fn-e)))
            (is (nil? (:fields fn-e)) "one-sided rows carry a preview, not fields")
            (is (= "“hi”" (:preview fn-e)))))

        (testing "diffing a branch against itself yields no rows"
          (let [self (dv/diff-branches-view-facts base (:id feature) (:id feature))]
            (is (zero? (:count self)))
            (is (empty? (:rows self))))))
      (finally (sp/close base)))))


(deftest sibling-tutorial-merge-sandbox-cleans-all-identities-test
  (let [base (base-storage)
        v (vs/wrap-with-versioning base)
        type-fn (sp/create-entity v :fn {:name "existing-public-type" :parent-ids []})
        counts #(into {} (map (fn [entity] [entity (count (sp/query-entities base entity {}))]))
                      [:branch :branch-merge :fn :fn-version :slot :fn-slot :fn-slot-version
                       :input-binding :input-binding-version])
        before (counts)]
    (try
      ;; Repeat the exact names, as a reader retaking the same lesson does.
      (dotimes [_ 2]
        (let [sandbox (vs/create-branch! v "tutorial-sandbox")
              common (vs/switch-branch v (:id sandbox))
              seed (sp/create-entity common :fn {:name "branch-demo" :parent-ids []})
              slot (sp/create-entity common :slot {:name "value" :type-fn-id (:id type-fn)})
              _ (sp/create-entity common :fn-slot {:fn-id (:id seed) :slot-id (:id slot) :position 0})
              binding (bind-input! common seed slot {:value 1})
              source (vs/create-branch! common "tutorial-branch")
              target (vs/create-branch! common "tutorial-merge-target")
              source-view (vs/switch-branch v (:id source))
              target-view (vs/switch-branch v (:id target))]
          (set-value! source-view binding 2)
          (sp/update-entity source-view :fn (:id seed) {:description "changed field"})
          (sp/create-entity source-view :fn {:name "branch-added" :parent-ids [(:id seed)]})
          (vs/merge-branch! target-view (:id source))
          (is (= 2 (:value (sp/read-entity target-view :input-binding (:id binding)))))
          (is (= "changed field" (:description (sp/read-entity target-view :fn (:id seed)))))
          (set-value! source-view binding 3)
          (vs/merge-branch! target-view (:id source))
          (is (= 3 (:value (sp/read-entity target-view :input-binding (:id binding)))))
          ;; The target has no children; removing it releases the source's
          ;; merge references. The common parent then has neither child.
          (doseq [branch [target source sandbox]]
            (is (true? (vs/delete-branch! v (:id branch)))))
          (is (= before (counts))
              "Actual identity counts return to baseline, including quota-counted fn rows")))
      (testing "exact UUID revival preserves identity; a reused fn name creates a new identity"
        (let [original (sp/create-entity v :fn {:name "revivable-tutorial-fn" :parent-ids []})]
          (binding [vs/*tombstone-delete?* true]
            (sp/delete-entity v :fn (:id original)))
          (is (nil? (sp/read-entity v :fn (:id original))))
          (is (true? (vs/revive-entity! v :fn (:id original))))
          (is (= (:id original) (:id (sp/read-entity v :fn (:id original)))))
          (is (= (inc (:fn before)) (:fn (counts))))
          (binding [vs/*tombstone-delete?* true]
            (sp/delete-entity v :fn (:id original)))
          (let [replacement (sp/create-entity v :fn {:name "revivable-tutorial-fn" :parent-ids []})]
            (is (not= (:id original) (:id replacement)))
            (is (= "revivable-tutorial-fn" (:name (sp/read-entity v :fn (:id replacement)))))
            (is (= (+ 2 (:fn before)) (:fn (counts))))
            ;; Names are labels, unlike binding/fn-slot natural keys.
            ;; Cleanup retains both exact UUIDs, including the tombstone.
            (sp/delete-entity v :fn (:id replacement))
            (sp/delete-entity v :fn (:id original))
            (is (= before (counts))))))
      (finally (sp/close base)))))


(deftest diff-branches-view-structural-test
  (let [base (base-storage)
        v    (vs/wrap-with-versioning base)]
    (try
      (let [main-id (vs/current-branch-id v)
            type-fn (sp/create-entity v :fn {:name "dvs-ref-target" :parent-ids []
                                             :description "t"})
            owner (sp/create-entity v :fn {:name "dvs-owner" :parent-ids []
                                           :description "d"})
            slot-c (sp/create-entity v :slot {:name "items"
                                              :type-fn-id (:id type-fn)})
            _ (sp/create-entity v :fn-slot {:fn-id (:id owner)
                                            :slot-id (:id slot-c)
                                            :position 0})
            item (bind-input! v owner slot-c {:value [1]})
            feature (vs/create-branch! v "dvs-feature")
            vf      (vs/switch-branch v (:id feature))
            ;; STRUCTURE grows on the branch: a new slot + a ref binding
            slot-b (sp/create-entity vf :slot {:name "handler"
                                               :type-fn-id (:id type-fn)})
            _ (sp/create-entity vf :fn-slot {:fn-id (:id owner)
                                             :slot-id (:id slot-b)
                                             :position 1})
            ref-row (bind-input! vf owner slot-b {:expression-kind "ref" :value-present false
                                                  :ref-fn-id (:id type-fn)})
            _ (set-value! vf item [2])
            {:keys [rows]} (dv/diff-branches-view-facts base (:id feature) main-id)
            owner-rows (filter #(= (str (:id owner)) (:fn-id %)) rows)
            entries (map :entry owner-rows)
            by-kind (group-by :entity-name entries)]

        (testing "everything carries the one owning fn"
          (is (seq owner-rows))
          (is (not-any? #(= :fn (:entity-name %)) entries)
              "the fn itself didn't change — only its parts moved"))

        (testing "a slot newly exposed on the branch → fn-slot entry"
          (let [fs (first (get by-kind :fn-slot))]
            (is (some? fs))
            (is (= :added-in-source (:change fs)))
            (is (= "handler" (:slot-name fs)))
            (is (= (str (:id slot-b)) (:slot-id fs)))
            (is (= "at position 1" (:preview fs)))))

        (testing "a new ref binding shows the referenced fn by NAME"
          (let [b (first (filter #(= (str (:id ref-row)) (:entity-id %)) entries))]
            (is (some? b))
            (is (= :added-in-source (:change b)))
            (is (= "handler" (:slot-name b)))
            (is (= "ref → :dvs-ref-target" (:preview b)))))

        (testing "list edits compare the complete input value"
          (let [it (first (filter #(= (str (:id item)) (:entity-id %)) entries))]
            (is (= :modified (:change it)))
            (is (= "items" (:slot-name it)))
            (is (= (str (:id slot-c)) (:slot-id it)))
            (is (= (str (:id item)) (:binding-id it)))
            (let [vf-field (first (filter #(= "value" (:field %)) (:fields it)))]
              (is (= "[2]" (:source vf-field)))
              (is (= "[1]" (:target vf-field)))))))
      (finally (sp/close base)))))
