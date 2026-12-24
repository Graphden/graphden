(ns graphden.input.offline-query-parser-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-public-readers :as readers]
    [graphden.input.offline-query-parser :as parser]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest only-the-nonblank-branch-normalizes-the-string
  (let [[test-id body-id] (repeatedly 2 random-uuid)
        owner (ids/fn-id "core.strings" :parse-query-string)
        branch (ids/fn-id "core.logic" :if)
        split (ids/fn-id "core.strings" :str-split)
        address (fn [k] [owner (ids/slot-id branch k)])
        graph {:fn-map {owner {:parent-ids [branch]}}
               :binding-by-fn-slot {(address :test) {:id test-id}
                                    (address :then) {:value-present true :value nil}
                                    (address :else) {:id body-id}}}
        test {:slot-id (ids/slot-id (ids/fn-id "core.strings" :blank?) :string) :uses [test-id]}
        body {:slot-id (ids/slot-id split :string) :uses [body-id]}
        size {:slot-id (ids/slot-id split :limit) :uses [body-id]}
        trace (fn [g sites]
                (with-redefs [readers/ownership (constantly sites)
                              routes/native-reader-slots (fn [_ site] #{(:slot-id site)})]
                  (#'parser/direct-readers g)))
        sites {:string [body test] :limit [size]}
        paths (trace graph sites)
        [blank limit guard value fallback] (#'parser/direct-routes paths)]
    (is (= [test body size] paths))
    (is (= [test-id] (:scope-path blank)))
    (is (= (:projection-path blank) (:projection-path value)))
    (is (= [body-id (:id guard)] (:scope-path value) (:scope-path fallback)))
    (is (= "" (:value fallback)))
    (is (= [(:slot-id size)] (:target-path limit) (:projection-path limit)))
    (is (nil? (trace (assoc-in graph [:binding-by-fn-slot (address :then) :value] "") sites)))
    (is (nil? (trace graph (assoc-in sites [:limit 0 :uses] [test-id]))))
    (is (nil? (trace graph (assoc-in sites [:string 0 :callbacks] [test-id]))))))


(deftest a-partial-list-cannot-activate-the-parser
  (let [[root edge first-id second-id] (repeatedly 4 random-uuid)
        owner (ids/fn-id "core.strings" :_qs-decode-pair)
        stamp {:id (random-uuid) :branch-id root :created-at #inst "2026-03-01"}
        ctx {:root root :graph {:bindings-by-fn {owner [{:id edge}]}
                                :items-by-binding {edge [{:id first-id} {:id second-id}]}}
             :histories {:item {first-id [stamp] second-id [(assoc stamp :id (random-uuid))]}}}]
    (is (= (:created-at stamp) (:created-at (#'parser/pair-stamp ctx))))
    (is (nil? (#'parser/pair-stamp (update-in ctx [:histories :item] dissoc first-id))))
    (is (nil? (#'parser/pair-stamp (assoc-in ctx [:histories :item second-id 0 :created-at] #inst "2026-03-02"))))))


(deftest optional-request-preserves-the-original-required-fields
  (let [ring (ids/fn-id "web.ring-adapter" :ring-request-shape)
        query (random-uuid)
        uri (random-uuid)
        text (ids/primitive-fn-id :text)
        fields {query {:id query :name "query-string" :type-fn-id text :required true}
                uri {:id uri :name "uri" :type-fn-id text :required true}}
        members [{:slot-id query} {:slot-id uri}]
        source {:fn-slots-by-fn {ring members} :slot-map fields}
        target {:members {ring (vec (reverse members))} :fields fields}
        same? #'parser/same-request-shape?]
    (is (same? source target))
    (is (not (same? (assoc-in source [:slot-map uri :required] false) target)))
    (is (not (same? source (assoc-in target [:fields query :type-fn-id] (random-uuid)))))
    (is (not (same? source (assoc-in target [:members ring 1 :input-default] {:value nil}))))
    (is (not (same? source (update-in target [:members ring] pop))))))
