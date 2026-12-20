(ns graphden.input.offline-record-history-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-types :as offline]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.field-receipt :as receipt]))


(deftest historical-record-keeps-its-physical-field-when-the-published-type-allows-nil
  (let [module "web.ring-adapter"
        owner (ids/fn-id module :ring-request-shape)
        field (ids/slot-id owner :query-string)
        nullable (ids/fn-id "core.refinements" :nullable-text)
        text (ids/primitive-fn-id :text)
        names {:nullable-text nullable}
        definition {:namespace module :name :ring-request-shape :fn-id owner :type {:query-string :nullable-text}}
        rows (group-by :kind (parse/parse-fn-def definition names))
        root (random-uuid)
        ns-id (random-uuid)
        record (assoc (first (:fn rows)) :namespace-id ns-id)
        type-row {:id nullable :name "nullable-text" :constraint [:union :null :text]}
        version (fn [fk row date] (assoc row fk (:id row) :id (random-uuid) :branch-id root :created-at date))
        source {:branch [{:id root}] :ns [{:id ns-id :name module}]
                :fn [record type-row] :fn-slot (:fn-slot rows)
                :slot [(assoc (first (:slot rows)) :type-fn-id text)]
                :fn-version (mapv #(version :fn-id % #inst "2026-01-01") [record type-row])
                :fn-slot-version [(version :fn-slot-id (first (:fn-slot rows)) #inst "2026-01-02")]}
        recover #(offline/canonical-record-domains {:names names :declarations [definition]} %)
        result (recover source)
        body (get-in result [:fn 0 :constraint])
        entry (first (receipt/entries body))]
    (is (= field (:field-id entry)))
    (is (= text (:type-id entry)))
    (is (= [:union :null :text] (some-> entry :type history/resolve-token history/logical-body)))
    (is (= body (get-in result [:fn-version 0 :constraint])))
    (doseq [changed [(assoc-in source [:fn-version 1 :constraint] [:union :null :int])
                     (assoc-in source [:fn-slot-version 0 :position] 6)
                     (assoc-in source [:fn-slot-version 0 :branch-id] (random-uuid))
                     (assoc-in source [:slot 0 :type-fn-id] (ids/primitive-fn-id :int))
                     (assoc-in source [:fn-version 0 :author-id] (random-uuid))]]
      (is (empty? (:fn (recover changed)))))))
