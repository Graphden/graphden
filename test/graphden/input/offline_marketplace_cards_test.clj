(ns graphden.input.offline-marketplace-cards-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-marketplace-cards :as cards]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest category-reader-keys-are-recovered-only-for-the-matching-stock-history
  (let [base (ids/fn-id "core.logic" :const)
        field (ids/slot-id base :value)
        owner (ids/fn-id "app.marketplace" :listing-categories)
        id (ids/binding-id owner field)
        stamp (random-uuid)
        current {"theme" ["dark"] "fns" ["data"] "keymap" ["vim-like"]}
        previous (assoc current "theme" ["light"])
        writer {:id id :fn-id owner :slot-id field :value-present true :value current}
        target (assoc (dissoc writer :slot-id) :scope-path [] :target-path [field] :expression-kind "value")
        source {:fn [{:id owner :parent-ids [base]}] :binding [writer]
                :binding-version [(assoc writer :binding-id id :id stamp :value previous)]}
        other (assoc target :id (random-uuid) :fn-id (random-uuid))
        plan {:additions {:input-binding [target other]
                          :input-binding-version [(assoc target :input-binding-id id :id stamp :value previous)]}}
        result (cards/replay-item source plan)]
    (is (= ["dark"] (get-in result [:additions :input-binding 0 :value :theme])))
    (is (= ["light"] (get-in result [:additions :input-binding-version 0 :value :theme])))
    (is (= other (get-in result [:additions :input-binding 1])))
    (is (= result (cards/replay-item source result)))
    (doseq [changed [(assoc-in source [:fn 0 :org-id] "tenant")
                     (assoc-in source [:binding-version 0 :id] (random-uuid))
                     (assoc-in source [:binding 0 :value] previous)
                     (assoc-in source [:binding-version 0 :value] current)]]
      (is (= plan (cards/replay-item changed plan))))))


(deftest historical-card-readers-must-exist-at-the-call-and-stay-fixed
  (let [[root owner edge field] (repeatedly 4 random-uuid)
        begin #inst "2026-01-01"
        middle #inst "2026-01-02"
        end #inst "2026-01-03"
        paths [[[[edge] [field]]] []]
        event {:created-at begin}
        step {:branch-id root :fn-id owner :created-at begin :id (random-uuid)
              :input-binding-id edge :expression-kind "ref" :ref-fn-id (random-uuid)}
        timeline {:cuts (sorted-set begin middle end) :graph (constantly paths) :root-only? (constantly true)}
        ctx {:root root :timeline (delay timeline) :list-paths (delay {}) :projected {edge [step]}}
        observe (fn [c]
                  (with-redefs-fn {#'cards/observations (fn [graph _] graph)}
                    #(#'cards/stable-observations c event)))]
    (is (= paths (observe ctx)))
    (doseq [changed [(assoc-in ctx [:projected edge 0 :created-at] middle)
                     (assoc-in ctx [:projected edge 0 :branch-id] (random-uuid))
                     (update-in ctx [:projected edge] conj step)
                     (assoc ctx :timeline (delay (assoc timeline :root-only? (complement #{owner}))))
                     (assoc ctx :timeline (delay (assoc timeline :graph {begin paths middle [[] []] end paths})))]]
      (is (thrown? clojure.lang.ExceptionInfo (observe changed))))))


(deftest literal-map-must-reach-the-same-captured-reader-at-birth
  (let [[owner root id field label] (repeatedly 5 random-uuid)
        edge @#'cards/edge
        path [edge]
        stamp {:branch-id root :created-at (java.util.Date. 2000)}
        source (merge stamp {:id (random-uuid) :binding-id id :fn-id owner :slot-id field :value-present true :value {}})
        row {:id id :fn-id owner :target-path [field] :scope-path [] :expression-kind "value" :value-present true :value {}}
        reader {:uses path :callbacks [[edge]] :slot-id field}
        ctx {:root root :list-paths (delay {}) :histories {:binding {id [source]}}
             :target {:bindings {@#'cards/fold [{:id label :public-root true :public-name "reviews"
                                                 :scope-path path :target-path [field]}]}}
             :projected {label [(assoc stamp :id (random-uuid))]
                         edge [(assoc stamp :id (random-uuid) :expression-kind "ref")]
                         id [(migration/path-binding {} source true)]}
             :origins {[[owner []] [field]] id}}
        checked (fn [c sites]
                  (with-redefs [routes/captured-readers (constantly sites)]
                    (#'cards/captured-literal c row)))]
    (is (= [id {:scope-path path}] (checked ctx [reader])))
    (is (nil? (checked ctx [reader reader])))
    (is (nil? (checked ctx [(assoc reader :uses [label])])))
    (is (nil? (checked (assoc-in ctx [:projected edge 0 :created-at] (java.util.Date. 3000)) [reader])))
    (is (nil? (checked (assoc-in ctx [:origins [[owner path] [field]]] edge) [reader])))))
