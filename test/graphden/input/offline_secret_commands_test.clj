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
