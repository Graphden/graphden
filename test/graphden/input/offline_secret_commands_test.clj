(ns graphden.input.offline-secret-commands-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-secret-commands :as commands]
    [graphden.packages.records.ids :as ids]))


(deftest command-alignment-keeps-every-call-and-list-operand
  (let [[owner a b child] (repeatedly 4 random-uuid)
        model (fn [id]
                [{:id owner} [] [] [{:fn-id owner :slot-id id :id (ids/binding-id owner id)
                                     :ref-fn-id child}] [{:position 0}]])
        ctx {:original {owner (model a)} :installed {owner (model b)}
             :stock {:fields {a {:name "parsed"}}} :target {:fields {b {:name "parsed"}}}}
        matches? #(#'commands/equivalent-command? % owner)]
    (is (matches? ctx))
    (doseq [patch [{:id (random-uuid)} {:ref-fn-id (random-uuid)} {:required false}]]
      (is (not (matches? (update-in ctx [:installed owner 3 0] merge patch)))))
    (is (not (matches? (assoc-in ctx [:target :fields b :name] "other"))))
    (is (not (matches? (assoc-in ctx [:installed owner 4 0 :position] 1))))))


(deftest absent-values-select-the-original-rejection-before-a-uuid-read
  (let [[owner list-id operand predicate source lookup parsed] (repeatedly 7 random-uuid)
        branch (ids/fn-id "core.logic" :if)
        path [list-id operand]
        build #(#'commands/guard owner path predicate source %)]
    (doseq [reader [nil {:ref-fn-id lookup :projection-path [parsed]}]]
      (let [{:keys [step rows]} (build reader)
            [test-row arg then absent read-id] rows]
        (is (= (build reader) {:step step :rows rows}))
        (is (= (count rows) (count (set (map :id rows)))))
        (is (= [path [(ids/slot-id branch :then)] step predicate]
               (mapv then [:scope-path :target-path :id :ref-fn-id])))
        (is (= [path [(ids/slot-id branch :else)] true true]
               (mapv absent [:scope-path :target-path :value-present :value])))
        (is (= (conj path (:id test-row)) (:scope-path arg)))
        (is (= [source] (:projection-path (or read-id arg))))
        (when reader
          (is (= lookup (:ref-fn-id arg)))
          (is (= [parsed] (:target-path read-id)))
          (is (= (conj path (:id test-row) (:id arg)) (:scope-path read-id))))))))


(deftest cleanup-accepts-only-the-empty-parsed-declaration
  (let [owner (ids/fn-id "app.secrets" :_delete-secret-apply-do-storage-cleanup)
        slot (random-uuid)
        row {:id (ids/binding-id owner slot) :fn-id owner :slot-id slot :value-present false}
        model [{:id owner} [] [] [] []]
        ctx {:original {owner model} :installed {owner (assoc model 3 [row])}
             :target {:fields {slot {:name "parsed"}}}}
        matches? #(#'commands/cleanup-owner? % owner {:target-path [slot]})]
    (is (matches? ctx))
    (doseq [patch [{:id (random-uuid)} {:ref-fn-id (random-uuid)} {:value-present true}]]
      (is (not (matches? (update-in ctx [:installed owner 3 0] merge patch)))))
    (is (not (matches? (assoc-in ctx [:target :fields slot :name] "other"))))
    (is (not (matches? (assoc-in ctx [:installed owner 4] [{:position 0}]))))))


(deftest usage-writer-preserves-one-existing-list-field
  (let [[input old port other id] (repeatedly 5 random-uuid)
        target {:fields {port {:name "usages" :required false :type-fn-id (ids/primitive-fn-id :sequence)}}}
        writer {:id id :ref-fn-id (ids/fn-id "app.secrets" :_delete-secret-usages) :target-path [old]}
        frame {:input input :members [{:slot-id old :position 2}]
               :routes [{:target-path [other] :projection-path [old]}
                        {:target-path [port] :projection-path [old]}]}
        result (#'commands/usage-list frame target writer)]
    (is (= [{:id (ids/fn-slot-id input port) :slot-id port :position 2}] (:members result)))
    (is (= {:target-path [port]} (get-in result [:edits id])))
    (is (= [[port] [port]] (mapv :projection-path (:routes result))))
    (doseq [patch [{:required true} {:name "other"} {:type-fn-id (ids/primitive-fn-id :any)}]]
      (is (thrown? clojure.lang.ExceptionInfo
            (#'commands/usage-list frame (update-in target [:fields port] merge patch) writer))))
    (is (thrown? clojure.lang.ExceptionInfo
          (#'commands/usage-list (update frame :routes conj (last (:routes frame))) target writer)))))


(deftest inline-rotation-guards-only-the-original-binding-id-lookup
  (let [[reader lookup parsed] (repeatedly 3 random-uuid)
        entity (ids/fn-id "web.crud" :get-entity)
        getter (ids/fn-id "core.collections" :get)
        literal (fn [key value]
                  {:scope-path [] :target-path [(ids/slot-id getter key)]
                   :expression-kind "value" :value-present true :value value})
        idx {:fns {lookup {:parent-ids [entity]} reader {:parent-ids [getter]}}
             :bindings {lookup [{:scope-path [] :target-path [(ids/slot-id entity :id)] :ref-fn-id reader}]
                        reader [(literal :key :binding-id) (literal :default nil)
                                {:scope-path [] :target-path [(ids/slot-id getter :coll)]
                                 :expression-kind "projection" :projection-scope-path [] :projection-path [parsed]}]}}
        identify #(#'commands/parsed-lookup % lookup reader :binding-id)]
    (is (= {:ref-fn-id reader :projection-path [parsed]} (identify idx)))
    (doseq [changed [(assoc-in idx [:bindings reader 0 :value] :fn-id)
                     (assoc-in idx [:bindings reader 1 :value] (random-uuid))
                     (assoc-in idx [:bindings reader 2 :projection-scope-path] [(random-uuid)])
                     (assoc-in idx [:bindings lookup 0 :ref-fn-id] (random-uuid))
                     (assoc-in idx [:fns reader :parent-ids] [entity])]]
      (is (thrown? clojure.lang.ExceptionInfo (identify changed))))))
