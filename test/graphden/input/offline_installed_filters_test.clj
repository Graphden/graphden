(ns graphden.input.offline-installed-filters-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-installed-filters :as filters]
    [graphden.packages.records.ids :as ids]))


(deftest defaults-are-specific-to-the-installed-domain
  (let [text (random-uuid)
        index {:fns {text {:constraint [:union :null :text]}}}
        accepted? #(#'filters/omission? index %1 %2)]
    (is (accepted? text {:value nil}))
    (is (accepted? (ids/primitive-fn-id :sequence) {:value []}))
    (is (accepted? (ids/primitive-fn-id :bool) {:value false}))
    (is (not (accepted? text {})))
    (is (not (accepted? (ids/primitive-fn-id :any) {:value nil})))
    (is (not (accepted? (ids/primitive-fn-id :bool) {:value true})))
    (is (not (accepted? (ids/primitive-fn-id :sequence) {:value [1]})))))


(deftest a-reordered-member-must-retain-every-position-and-identity
  (let [[root owner parent slot source] (repeatedly 5 random-uuid)
        input (migration/derived-id :input-type owner)
        member (migration/derived-id :membership owner source)
        current {:id member :fn-id input :slot-id slot :position 2}
        birth {:id (random-uuid) :branch-id root :fn-id parent :fn-slot-id source
               :slot-id slot :position 0 :created-at #inst "2025-01-01"}
        moved (assoc birth :id (random-uuid) :position 2 :created-at #inst "2025-02-01")
        copy #(assoc % :id (migration/derived-id :membership-version owner (:id %))
                     :fn-slot-id member :fn-id input)
        ctx {:root root :histories {:fn-slot {source [moved birth]}}
             :memberships {member {:id source :fn-id parent}}
             :member-events {member [(copy birth) (copy moved)]}}
        valid? #(#'filters/membership? % {:created-at #inst "2025-03-01"} owner current)]
    (is (valid? ctx))
    (is (not (valid? (update-in ctx [:member-events member] pop))))
    (is (not (valid? (assoc-in ctx [:member-events member 0 :position] 1))))
    (doseq [changed [(assoc moved :fn-id (random-uuid))
                     (assoc moved :created-at (:created-at birth))
                     (assoc moved :created-at #inst "2025-04-01")
                     (assoc moved :input-default {:value nil})
                     (assoc moved :deleted-at (:created-at moved))]]
      (is (not (valid? (-> ctx
                           (assoc-in [:histories :fn-slot source] [birth changed])
                           (assoc-in [:member-events member] [(copy birth) (copy changed)]))))))))


(deftest dependencies-must-belong-to-the-same-installation
  (let [[root change owner edge] (repeatedly 4 random-uuid)
        stamp {:id (random-uuid) :branch-id root :change-id change :change-revision 7 :created-at #inst "2025-01-01"}
        event (assoc stamp :id (random-uuid) :created-at #inst "2025-01-02" :expression-kind "ref" :ref-fn-id (random-uuid))
        frame {:owner owner :routes [{:scope-path [edge]}] :events [stamp]}
        ctx {:installed {owner [:definition]} :original {owner [:definition]} :root root :projected {edge [event]}}
        valid? #(filters/single-installation? % [frame])]
    (is (valid? ctx))
    (is (not (valid? (assoc-in ctx [:original owner] [:other]))))
    (is (not (valid? (assoc-in ctx [:projected edge 0 :change-revision] 8))))
    (is (not (valid? (assoc-in ctx [:projected edge 0 :change-id] (random-uuid)))))
    (is (not (valid? (assoc-in ctx [:projected edge 0 :branch-id] (random-uuid)))))
    (is (not (valid? (update-in ctx [:projected edge] conj event))))))


(deftest only-generated-versions-can-move-to-their-last-call
  (let [[root owner change edge id slot] (repeatedly 6 random-uuid)
        stamp {:id (random-uuid) :branch-id root :change-id change :change-revision 7 :created-at #inst "2025-01-01"}
        call (assoc stamp :id (random-uuid) :input-binding-id edge :expression-kind "ref"
                    :ref-fn-id (random-uuid) :created-at #inst "2025-01-02")
        row {:id id :fn-id owner :expression-kind "projection" :scope-path [edge] :target-path [slot]
             :projection-scope-path [] :projection-path [slot] :value-present false}
        event (merge row stamp {:input-binding-id id})
        ctx {:root root :target {:bindings {owner [row]}} :origins {} :projected {edge [call] id [event]}}
        plan {:mapping {:binding-origins {}} :additions {:input-binding-version [call event]}}
        check #(filters/complete-readers % plan [{:owner owner :events [stamp]}])
        result (check ctx)]
    (is (= [call (assoc event :created-at (:created-at call))]
           (get-in result [:additions :input-binding-version])))
    (is (= {[[owner [edge]] [slot]] id} (get-in result [:mapping :binding-origins])))
    (is (= plan (check (assoc-in ctx [:histories :binding id] [event]))))
    (is (nil? (check (assoc-in ctx [:origins [[owner [edge]] [slot]]] edge))))
    (is (nil? (check (assoc-in ctx [:projected edge 0 :change-revision] 8))))
    (is (nil? (check (assoc-in ctx [:projected id 0 :target-path] [(random-uuid)]))))
    (is (nil? (check (update ctx :projected dissoc edge))))))


(deftest filter-proposals-cannot-import-executable-bindings
  (let [[owner input edge id slot] (repeatedly 5 random-uuid)
        stamp {:id (random-uuid) :created-at #inst "2025-01-01"}
        projection {:id id :fn-id owner :scope-path [edge] :target-path [slot] :value-present false
                    :projection-scope-path [] :projection-path [slot] :expression-kind "projection"}
        propose (fn [row]
                  (#'filters/proposal {:stock {:bindings {owner [row]}}
                                       :target {:fns {owner {:input-type-fn-id input}} :fields {} :by-id {}}
                                       :projected {} :origins {}} stamp owner {} #{}))]
    (is (= [projection] (:routes (propose projection))))
    (doseq [changed [(assoc projection :fn-id (random-uuid))
                     (assoc projection :value-present true :value false)
                     (assoc projection :expression-kind "ref" :ref-fn-id (random-uuid))
                     (assoc projection :resolver-fn-id (random-uuid))]]
      (is (nil? (propose changed))))))
