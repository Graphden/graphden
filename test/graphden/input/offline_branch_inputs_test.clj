(ns graphden.input.offline-branch-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-branch-inputs :as branch]
    [graphden.input.offline-forwarded-inputs :as forwarded]
    [graphden.input.offline-input-changes :as changes]))


(deftest named-input-keeps-each-physical-key-on-nil
  (let [[a b] (repeatedly 2 random-uuid)
        markers {:parsed (Object.) :resolved (Object.)}
        observed (fn [nil-keys]
                   (fn [arguments]
                     (let [supplied? (contains? arguments :parsed)
                           value (:parsed arguments)
                           field-keys (if (and supplied? (nil? value)) nil-keys [a b])]
                       {:complete? true
                        :reads (mapv (fn [reader key]
                                       {:reader reader
                                        :origin (if supplied?
                                                  {:kind :supplied :value value :input-key key}
                                                  {:kind :absent})})
                                     [:left :right] field-keys)})))
        readers #(#'forwarded/archived-reads (observed %) markers a :parsed nil)]
    (is (= #{:left :right} (readers [a b])))
    (is (nil? (readers [b a])))
    (is (nil? (readers [a a])))))


(deftest list-reader-follows-original-item-and-constructor-position
  (let [[owner fn-id binding item slot items constructor input operand] (repeatedly 9 random-uuid)
        reader {:fn-id fn-id :item-id item :item-position 1 :slot-id slot :list-slot-id items
                :item-owner fn-id :name :branch-id}
        graph {:items-by-binding {binding [{:id item :position 1 :value {:as :branch-id}}]}}
        index {:by-id {binding {:fn-id fn-id :expression-kind "ref" :scope-path [] :target-path [items]
                                :ref-fn-id constructor}
                       item {:fn-id fn-id :expression-kind "projection" :scope-path [binding]
                             :target-path [operand] :projection-scope-path [] :projection-path [slot]}}
               :fns {constructor {:input-type-fn-id input}}
               :members {input [{:slot-id operand :position 1}]}}
        site #(#'forwarded/item-site graph % owner [] reader)]
    (is (= [[owner [binding]] [operand]] (site index)))
    (is (nil? (site (assoc-in index [:members input 0 :position] 0))))
    (is (nil? (site (assoc-in index [:by-id item :projection-path] [items]))))
    (is (nil? (site (assoc-in index [:by-id binding :ref-fn-id] (random-uuid)))))))


(deftest command-replay-requires-complete-family-and-common-birth
  (let [commands @#'branch/commands
        plan {:exceptions (mapv #(hash-map :entity :fn :code :rename-projection-required :id %) commands)}
        partial-plan (update plan :exceptions pop)
        history {:graph {} :latest 3 :cuts (sorted-set 2 3)
                 :births (assoc (zipmap commands (repeat 2)) (first commands) 3)}]
    (is (identical? partial-plan (branch/replay {} partial-plan history nil nil)))
    (is (identical? plan (branch/replay {} plan history nil nil)))))


(deftest moving-copies-preserves-all-other-columns
  (let [id (random-uuid)
        member {:id id :slot-id (random-uuid) :fn-id (random-uuid) :position 1}
        version (assoc member :id (random-uuid) :fn-slot-id id :change-id (random-uuid))
        move #(#'changes/move-copies % :fn-slot-id {id [member 2]})]
    (is (= [(assoc version :position 2)] (move [version])))
    (is (thrown? clojure.lang.ExceptionInfo (move [version version])))
    (is (thrown? clojure.lang.ExceptionInfo (move [(assoc version :position 0)])))
    (is (thrown? clojure.lang.ExceptionInfo (move [(assoc version :deleted-at (java.util.Date.))])))))


(deftest command-replay-preserves-an-existing-mounted-caller
  (let [[route] @#'branch/command-routes
        before {:fns {route {:id route}}}
        after (assoc before :changed? true)]
    (with-redefs-fn {#'branch/executable-route? (fn [index id _] (and (= route id) (not (:changed? index))))}
      #(is (thrown? clojure.lang.ExceptionInfo (#'branch/preserve-command-routes! before after {}))))
    (with-redefs-fn {#'branch/executable-route? (constantly true)}
      #(is (nil? (#'branch/preserve-command-routes! before after {}))))))
