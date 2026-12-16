(ns graphden.input.offline-command-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-command-inputs :as commands]
    [graphden.input.stored-route-scopes :as partitions]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(deftest editor-command-retains-the-reader-type-with-a-local-membership
  (let [[reader slot key old input parent a b c] (repeatedly 9 random-uuid)
        intent (ids/fn-id "app.editor" :_inheritance-intent-command)
        schema [:union :null [:map :keyword :any]]
        from {:id old :slot-id slot :position 1 :input-default {:value nil}}
        index {:fns {reader {:input-type-fn-id parent} intent {:input-type-fn-id input}
                     parent {:constraint [receipt/tag [[(str slot) (str key) (str old) 1 schema]]]}}
               :members {parent [from] input [{:slot-id (random-uuid) :position 2}]}
               :fields {slot {:name "request" :type-fn-id key}}
               :by-id {c {:ref-fn-id reader}}}
        sites (set (repeatedly 3 #(vector [a b c (random-uuid)] [slot])))
        {:keys [member rows constraint]} (#'commands/editor-input index sites)
        entry (first (receipt/entries constraint))]
    (is (= (:id member) (ids/fn-slot-id input slot) (:membership-id entry)))
    (is (= (:position member) 3 (:position entry)))
    (is (= schema (:type entry)))
    (is (= {:value nil} (:input-default member)))
    (is (= [a b c] (:scope-path (first rows))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (#'commands/editor-input (assoc-in index [:members parent 0 :id] (random-uuid)) sites)))))


(deftest command-application-keeps-the-seven-parser-limit
  (let [owner (ids/fn-id "app.inheritance" :_inheritance-apply)
        single (ids/fn-id "app.inheritance" :_inheritance-wire-single)
        check (fn [n]
                (let [rows (repeatedly n #(hash-map :id (random-uuid) :expression-kind "ref" :fn-id owner
                                                    :ref-fn-id single :scope-path []))]
                  (partitions/command-partitions {:fns {single {:lambda-params ["body"]}}
                                                  :bindings (into {} (map (juxt :id identity)) rows)} owner)))]
    (is (= 7 (count (check 7))))
    (is (nil? (check 8)))
    (is (nil? (check 6)))))
