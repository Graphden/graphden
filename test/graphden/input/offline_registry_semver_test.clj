(ns graphden.input.offline-registry-semver-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.archived-alias-reads :as aliases]
    [graphden.input.offline-registry-semver :as replay]
    [graphden.input.surface :as surface]))


(deftest a-late-list-reader-keeps-the-actual-change-boundary
  (let [[root change edge item callee] (repeatedly 5 random-uuid)
        before #inst "2026-01-01"
        cut #inst "2026-01-02"
        after #inst "2026-01-03"
        event {:branch-id root :change-id change :change-revision 7 :ref-fn-id callee}
        binding (assoc event :id (random-uuid) :binding-id edge :created-at before)
        operand (assoc event :id (random-uuid) :item-id item :binding-id edge :created-at cut)
        projected #(assoc %1 :id (random-uuid) :input-binding-id %2)
        choices {{:uses [edge item]} :first}
        timeline {:cuts (sorted-set before cut after) :root-only? (constantly true)
                  :graph {before {} cut choices after choices}}
        ctx {:root root :timeline (delay timeline)
             :histories {:binding {edge [binding]} :item {item [operand]}}
             :projected {edge [(projected binding edge)] item [(projected operand item)]}}
        check #(#'replay/reader-cut % choices)]
    (with-redefs-fn {#'replay/priorities identity}
      (fn []
        (is (= operand (check ctx)))
        (doseq [changed [(assoc-in ctx [:projected item 0 :created-at] before)
                         (assoc-in ctx [:histories :item item 0 :change-revision] 8)
                         (assoc-in ctx [:projected edge 0 :ref-fn-id] (random-uuid))
                         (update-in ctx [:histories :binding edge] conj binding)
                         (assoc ctx :timeline (delay (assoc-in timeline [:graph after] {})))
                         (assoc ctx :timeline (delay (assoc timeline :root-only? (constantly false))))]]
          (is (nil? (check changed))))))))


(deftest paired-alias-order-keeps-all-distinct-addresses
  (let [[owner primary local sibling] (repeatedly 4 random-uuid)
        field (fn [id] {:kind :input-field :address [[owner []] [id]]})
        entries (mapv field [primary sibling local])
        ctx {:fns {owner {:constraint (aliases/declaration {(random-uuid) (random-uuid)})}}
             :fields {local {:source-slot-id primary}}}
        ordered #(#'surface/paired-input-order % {:fn-id owner} entries)]
    (is (= (mapv field [local primary sibling]) (ordered ctx)))
    (is (nil? (ordered (dissoc ctx :fns))))
    (is (nil? (ordered (assoc-in ctx [:fields sibling :source-slot-id] primary))))))
