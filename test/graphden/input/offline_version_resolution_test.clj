(ns graphden.input.offline-version-resolution-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-version-resolution :as versions]
    [graphden.packages.records.ids :as ids]))


(deftest optional-list-is-local-and-preserves-reader-activation
  (let [mapper (ids/fn-id "storage.versioned" :_rv-mapped-rows)
        resolver (ids/fn-id "storage.versioned" :resolve-versioned-rows)
        input (random-uuid)
        slot (random-uuid)
        root (random-uuid)
        port (ids/fn-slot-id input slot)
        direct (random-uuid)
        outer (random-uuid)
        reader (random-uuid)
        member {:id port :fn-id input :slot-id slot :position 3}
        birth {:id (random-uuid) :branch-id root :created-at (java.util.Date. 1)}
        activation (assoc birth :id (random-uuid) :created-at (java.util.Date. 2))
        path [(random-uuid) (random-uuid)]
        target {:fns {mapper {:input-type-fn-id input}}
                :members {input [member]}
                :fields {slot {:id slot :required false :source-slot-id (random-uuid)
                               :type-fn-id (ids/primitive-fn-id :sequence) :name "version-data-fields"}}
                :bindings {mapper [{:id direct :fn-id mapper :scope-path [] :target-path [slot]}
                                   {:id reader :fn-id mapper :scope-path path :target-path [slot]
                                    :expression-kind "projection" :projection-scope-path [] :projection-path [slot]}]
                           resolver [{:id outer :fn-id resolver :scope-path [(random-uuid)]
                                      :expression-kind "projection" :target-path [slot]}]}}
        ctx {:root root :target target :memberships {}
             :member-events {port [(merge member birth)]} :projected {direct [birth] reader [activation]}}
        recover #(#'versions/optional-list % "version-data-fields" :keyword 1)
        result (recover ctx)
        local (get-in result [:defaults port :slot-id])
        [value fallback] (:routes result)]
    (is (uuid? local))
    (is (not= slot local))
    (is (= [:union :null [:list :keyword]] (get-in result [:type :constraint])))
    (is (= {:value nil} (get-in result [:defaults port :input-default])))
    (is (= [local] (:projection-path value) (get-in result [:edits direct :target-path])
           (get-in result [:edits outer :target-path])))
    (is (= [] (:value fallback)))
    (is (= (conj path reader) (:scope-path value) (:scope-path fallback)))
    (is (= [activation activation] (mapv (:adapter-stamps result) [(:id value) (:id fallback)])))
    (is (nil? (recover (assoc-in ctx [:memberships port] {:id slot}))))
    (is (nil? (recover (assoc-in ctx [:target :fields local] {}))))
    (is (nil? (recover (assoc-in ctx [:target :fields slot :required] true))))
    (is (nil? (recover (update-in ctx [:member-events port] conj activation))))
    (is (nil? (recover (assoc-in ctx [:target :bindings mapper 1 :projection-scope-path] path))))
    (is (nil? (recover (assoc-in ctx [:target :by-id (:id value)] value))))))
