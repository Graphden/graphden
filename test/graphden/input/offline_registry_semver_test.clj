(ns graphden.input.offline-registry-semver-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.archived-alias-reads :as aliases]
    [graphden.input.offline-registry-import :as registry-import]
    [graphden.input.offline-registry-semver :as replay]
    [graphden.input.offline-registry-semver-replay :as selector]
    [graphden.input.offline-registry-versions :as versions]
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


(deftest alias-type-starts-at-the-copied-membership
  (let [[input slot member] (repeatedly 3 random-uuid)
        prior [:receipt [["original"]]]
        entry [(str slot) "type" (str member) 0 [:token]]
        approved (update prior 1 conj entry)
        birth {:fn-id input :created-at #inst "2026-01-01" :constraint prior :id (random-uuid)}
        port {:fn-id input :created-at #inst "2026-01-02" :fn-slot-id member
              :position 0 :slot-id slot :id (random-uuid) :branch-id (random-uuid)}
        revision #(#'replay/alias-revision birth %1 prior %2)
        result (revision port approved)]
    (is (= approved (:constraint result)))
    (is (= (select-keys port [:created-at :branch-id]) (select-keys result [:created-at :branch-id])))
    (is (not= (:id birth) (:id result)))
    (is (= result (revision port approved)))
    (doseq [changed [(assoc port :fn-id (random-uuid)) (assoc port :fn-slot-id (random-uuid))
                     (assoc port :position 1) (assoc port :created-at (:created-at birth))]]
      (is (nil? (revision changed approved))))
    (is (nil? (revision port (assoc-in approved [1 0] ["changed"]))))
    (is (nil? (revision port (update approved 1 conj entry))))))


(deftest lookup-arguments-declare-independent-names
  (let [[input source-id alias-id edge type-id] (repeatedly 5 random-uuid)
        field {:id source-id :name "pkg-version" :type-fn-id type-id :required false :source-slot-id alias-id}
        target {:fields {source-id field}}
        leaves {:pkg-version [{:address [[(random-uuid) [edge]] [source-id]]}]}
        create (fn [t] (#'versions/local-argument t input leaves 4 :pkg-version))
        {:keys [member rows slot] :as arg} (create target)]
    (is (= arg (create target)))
    (is (= (:id slot) (:slot-id member)))
    (is (= [(:id slot)] (:projection-path (first rows))))
    (is (= [(:id field)] (:target-path (first rows))))
    (is (= (assoc field :id (:id slot) :source-slot-id nil) slot))
    (is (thrown? clojure.lang.ExceptionInfo (create (assoc-in target [:fields (:id slot)] slot))))))


(deftest report-default-follows-the-original-lookup
  (let [[branch edge lookup] (repeatedly 3 random-uuid)
        stamp {:id (random-uuid) :branch-id branch :created-at #inst "2026-01-01"}
        history {edge [stamp] lookup [(assoc stamp :id (random-uuid))]}
        matches? (fn [events]
                   (#'registry-import/same-installation? {:root branch :projected events} stamp [edge lookup]))]
    (is (matches? history))
    (is (not (matches? (dissoc history edge))))
    (is (not (matches? (assoc-in history [lookup 0 :created-at] #inst "2026-01-02"))))
    (is (not (matches? (update history lookup conj stamp))))))


(deftest historical-callback-failure-requires-the-same-function-and-reason
  (let [id (random-uuid)
        before {:type :compile/invalid-lambda-params :fn-id id :unknown [:item] :declared [:item]}
        after {:type :input/unresolved-contract :code :invalid-lambda-params :fn-id id}
        same? #'selector/same-invalid-callback?]
    (is (same? before after))
    (is (not (same? before (assoc after :fn-id (random-uuid)))))
    (is (not (same? before (assoc after :code :missing-stored-input-dependency))))
    (is (not (same? (assoc before :unknown []) after)))
    (is (not (same? (dissoc before :fn-id) (dissoc after :fn-id))))))


(deftest a-version-argument-cannot-be-forwarded-to-a-sibling
  (let [[field edge other] (repeatedly 3 random-uuid)
        owner @#'selector/previous
        root [[owner []] [field]]
        site {:uses [edge] :slot-id field}
        result {:public-input {:routes {[:version] {:address root}}}
                :projections [{:source root :from [[owner [edge]] [field]]}]}
        matches? #(#'selector/same-argument? % :version site)]
    (is (matches? result))
    (is (not (matches? (assoc-in result [:projections 0 :from 0 1] [other]))))
    (is (not (matches? (update result :projections into (:projections result)))))
    (is (not (matches? (assoc-in result [:projections 0 :from 1] [other]))))))
