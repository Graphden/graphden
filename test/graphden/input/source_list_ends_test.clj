(ns graphden.input.source-list-ends-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.list-builder :as builder]
    [graphden.input.source-list-ends :as list-ends]
    [graphden.input.source-reader-writers :as writers]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(deftest complete-original-table-closes-only-the-verified-use
  (let [source [{:namespace "core.collections" :name :zipmap
                 :args {:keys {:type '[:list k]} :vals {:type '[:list v]}} :return-type '[:map k v]}
                {:namespace "demo" :name :lookup-table :parent :core.collections/zipmap
                 :args {:keys ["left" "right"] :vals ["L" "R"]}}
                {:namespace "demo" :name :caller :args {:value {:type :any}} :return-type :any}
                {:namespace "demo" :name :read-table :parent :caller :args {:value :lookup-table}}]
        prepared (parse/prepare-module source {} {})
        records (group-by :kind (parse/parse-prepared-module prepared))
        graph (lookups/build-lookups {:fns (:fn records) :slots (:slot records) :fn-slots (:fn-slot records)
                                      :bindings (:binding records) :list-items (:binding-list-item records)})
        owner (ids/fn-id "demo" :lookup-table)
        caller (ids/fn-id "demo" :read-table)
        incoming (delay (writers/incoming-uses graph))
        use-id (get-in (first (get @incoming owner)) [:row :id])
        fragments (mapv (fn [row]
                          (let [name (keyword (get-in graph [:slot-map (:slot-id row) :name]))
                                raw (get-in (second source) [:args name])]
                            (assoc (builder/source-fragment row (get-in graph [:items-by-binding (:id row)]) raw {})
                                   :scope-path [] :target-path [(:slot-id row)])))
                        (get-in graph [:bindings-by-fn owner]))
        {:keys [builder-id binding-id tail-id] :as fragment} (first fragments)
        certificates (list-ends/certificates graph incoming fragments)
        ctx {:source-list-ends certificates :source-list-fragments {builder-id fragment}
             :bindings {use-id {:id use-id :ref-fn-id owner}}}
        contract {:fields [{:name :tail :id tail-id :required false :type '[:list k]}]}
        abi {:base-fn-id builder-id :generated-list {:owner-id owner :infer-return? true}
             :argument-paths {:tail [tail-id]}}
        row (fn [context scope] (builder/certified-terminal-row context builder-id scope contract abi))]
    (is (= 2 (count certificates)))
    (is (= (builder/empty-tail-binding fragment) (row ctx [owner [binding-id]]) (row ctx [caller [use-id binding-id]])))
    (is (nil? (row ctx [caller [(random-uuid) binding-id]])))
    (is (nil? (row (assoc-in ctx [:bindings use-id :ref-fn-id] (random-uuid)) [caller [use-id binding-id]])))
    (is (nil? (row (assoc-in ctx [:source-list-fragments builder-id :target-id] (random-uuid)) [owner [binding-id]])))
    (is (empty? (list-ends/certificates (assoc-in graph [:children-by-fn owner] #{caller}) incoming fragments)))
    (is (empty? (list-ends/certificates (update-in graph [:items-by-binding binding-id] #(vec (reverse %))) incoming fragments)))))
