(ns graphden.input.offline-package-frames-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-package-frames :as frames]))


(deftest reference-pins-are-independent-of-the-local-plan
  (let [before {:fn [{:id (random-uuid)}]}
        image {:input-binding [{:id (random-uuid) :fn-id (random-uuid) :scope-path [] :target-path [(random-uuid)]
                                :expression-kind "value" :value-present true :value false}]}
        pins {:source-fingerprint (migration/fingerprint before) :image-fingerprint (migration/fingerprint image)}
        verify #(frames/with-reference %1 %2 pins (constantly :checked))]
    (is (= :checked (verify before image)))
    (is (thrown? clojure.lang.ExceptionInfo (verify {} image)))
    (is (thrown? clojure.lang.ExceptionInfo (verify before (assoc-in image [:input-binding 0 :value] nil))))))


(deftest an-installed-frame-can-add-wiring-but-no-executable-payload
  (let [[owner input slot member child edge field root namespace-id] (repeatedly 9 random-uuid)
        row {:id owner :namespace-id namespace-id :input-type-fn-id input}
        start {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"}
        writer {:id edge :fn-id owner :scope-path [] :target-path [field] :expression-kind "ref" :ref-fn-id child}
        event (assoc writer :id (random-uuid) :input-binding-id edge :branch-id root
                     :created-at #inst "2026-01-02" :author-label "local")
        port {:id member :fn-id input :slot-id slot :position 0}
        route {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [field]
               :expression-kind "projection" :projection-scope-path [] :projection-path [slot] :value-present false}
        local {:fns {owner row input {:id input}} :fields {slot {:id slot :name "input"}}
               :bindings {owner [writer]} :by-id {edge writer}}
        package (-> local (assoc-in [:members input] [port]) (update-in [:bindings owner] conj route))
        original {owner [{:id owner :name "test"} [] [] [] []]}
        ctx {:stock package :target local :original original :installed original :root root
             :histories {:fn {owner [start]}} :projected {edge [event]}}
        propose #(#'frames/candidate % owner)
        frame (propose ctx)
        additions (:additions (#'frames/install {:additions {:fn-slot [] :fn-slot-version []
                                                             :input-binding [] :input-binding-version []}} frame))]
    (is (= [route] (:input-binding additions)))
    (is (= [port] (:fn-slot additions)))
    (is (= (:created-at start) (get-in additions [:fn-slot-version 0 :created-at])))
    (is (= (:created-at event) (get-in additions [:input-binding-version 0 :created-at])))
    (is (= "local" (get-in additions [:input-binding-version 0 :author-label])))
    (doseq [[k v] [[:ref-fn-id child] [:value false] [:value-present true] [:expression-kind "value"]
                   [:resolver-fn-id child] [:org-id (random-uuid)] [:scope-path []]]]
      (is (nil? (propose (assoc-in ctx [:stock :bindings owner 1 k] v))) k))
    (doseq [changed [(assoc-in ctx [:installed owner 0 :name] "edited")
                     (assoc-in ctx [:projected edge 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:histories :fn owner 0 :deleted-at] #inst "2026-01-03")
                     (update-in ctx [:histories :fn owner] conj start)
                     (assoc-in ctx [:target :bindings owner 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:stock :members input 0 :input-default] {:value nil})
                     (assoc-in ctx [:stock :fields slot :name] "changed")]]
      (is (nil? (propose changed))))))


(deftest every-inherited-reference-and-resolver-must-match
  (let [[owner parent child resolver] (repeatedly 4 random-uuid)
        graph {:fns {owner {:parent-ids [parent]}}
               :bindings {parent [{:ref-fn-id child :resolver-fn-id resolver}] child [{:ref-fn-id owner}]}}
        expected #{owner parent child resolver}]
    (is (= expected (#'frames/matched-closure graph expected owner)))
    (doseq [id expected]
      (is (nil? (#'frames/matched-closure graph (disj expected id) owner))))))


(deftest direct-port-requires-a-prior-membership-and-one-empty-declaration
  (let [[owner root id field native member] (repeatedly 6 random-uuid)
        row {:id id :fn-id owner :target-path [native] :scope-path [] :value-present false}
        route {:expression-kind "projection" :projection-scope-path [] :projection-path [field]}
        birth {:fn-id owner :slot-id field :fn-slot-id member :id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        writer {:id (random-uuid) :fn-id owner :slot-id native :binding-id id :value-present false
                :branch-id root :created-at #inst "2026-01-02"}
        event (migration/path-binding {} writer true)
        ctx {:root root :target {:fields {field {:id field :source-slot-id native}}}
             :histories {:fn-slot {member [birth]} :binding {id [writer]}}
             :installed {owner [{} [{:id member :slot-id field}]]} :projected {id [event]}}
        expected (merge row route)
        check #(#'frames/direct-route % row expected)]
    (is (= [id route] (check ctx)))
    (is (= (merge event route) (#'frames/project {id route} :input-binding-id event)))
    (is (= expected (#'frames/project {id route} :id row)))
    (is (nil? (#'frames/direct-route ctx row (assoc expected :public-root true))))
    (doseq [changed [(assoc-in ctx [:histories :fn-slot member 0 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:histories :binding id 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:projected id 0 :branch-id] (random-uuid))
                     (update-in ctx [:projected id] conj event)
                     (assoc-in ctx [:target :fields field :source-slot-id] field)]]
      (is (nil? (check changed))))))


(deftest native-address-needs-a-unique-established-port
  (let [[owner input root id old slot member] (repeatedly 7 random-uuid)
        birth {:fn-id input :slot-id slot :fn-slot-id member :id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        writer {:id (random-uuid) :fn-id owner :slot-id old :binding-id id :value-present true :value false
                :branch-id root :created-at #inst "2026-01-02"}
        event (migration/path-binding {} writer true)
        row (migration/path-binding {} {:id id :fn-id owner :slot-id old :value-present true :value false} false)
        desired (assoc row :target-path [slot])
        ctx {:root root :target {:fields {slot {:id slot :name "coll"} old {:id old :name "coll"}}
                                 :members {input [{:id member :slot-id slot}]} :bindings {owner [row]}}
             :histories {:binding {id [writer]}} :projected {id [event]}
             :member-events {member [birth]} :origins {[[owner []] [old]] id}}
        check #(#'frames/native-port % input row desired)]
    (is (= [id {:target-path [slot]}] (check ctx)))
    (is (nil? (#'frames/native-port ctx input row (assoc desired :value nil))))
    (doseq [changed [(assoc-in ctx [:member-events member 0 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:histories :binding id 0 :value] true)
                     (assoc-in ctx [:target :fields old :name] "key")
                     (update-in ctx [:target :members input] conj {:slot-id old})
                     (update-in ctx [:target :bindings owner] conj desired)
                     (assoc-in ctx [:origins [[owner []] [slot]]] (random-uuid))
                     (assoc-in ctx [:origins [[owner []] [old]]] (random-uuid))
                     (update-in ctx [:projected id] conj event)]]
      (is (nil? (check changed))))))


(deftest only-extend-receipts-on-stable-generated-inputs
  (let [owner {:id (random-uuid)} root (random-uuid)
        prior [:graphden.input/field-types-v1 [["a"] ["c"]]]
        approved [:graphden.input/field-types-v1 [["a"] ["b"] ["c"]]]
        row (assoc (migration/input-type-record owner) :constraint prior)
        id (:id row)
        event {:id (random-uuid) :branch-id root :fn-id id :constraint prior :created-at #inst "2026-01-02"}
        ctx {:root root :input-events {id [event]}}
        check #(#'frames/precision %1 owner row (assoc row :constraint %2))]
    (is (= approved (check ctx approved)))
    (is (nil? (check (update-in ctx [:input-events id] conj event) approved)))
    (is (nil? (check (assoc-in ctx [:input-events id 0 :constraint] nil) approved)))
    (is (nil? (check ctx [:graphden.input/field-types-v1 [["c"] ["a"]]])))
    (is (nil? (check ctx [:graphden.input/field-types-v1 [["a"]]])))
    (is (nil? (check ctx [:map])))))


(deftest new-parameters-can-only-route-through-a-writer-born-in-the-same-change
  (let [[owner root id change] (repeatedly 4 random-uuid)
        before {:fn-id owner :branch-id root :lambda-params nil :id (random-uuid) :created-at #inst "2026-01-01"}
        after (assoc before :lambda-params ["a"] :id (random-uuid) :created-at #inst "2026-01-02"
                     :change-id change :change-revision 1)
        writer (assoc (dissoc after :lambda-params) :binding-id id :id (random-uuid) :created-at #inst "2026-01-03")
        ctx {:root root :histories {:fn {owner [after before]} :binding {id [writer]}}}
        frame [{:id owner :lambda-params ["a"]} [] [{:name "a"}] [{:id id}]]
        check #(#'frames/parameter-event % frame [{:scope-path [id]}])]
    (is (= after (check ctx)))
    (is (nil? (#'frames/parameter-event ctx frame [])))
    (doseq [changed [(assoc-in ctx [:histories :fn owner 0 :name] "edited")
                     (assoc-in ctx [:histories :fn owner 0 :lambda-params] ["b"])
                     (assoc-in ctx [:histories :binding id 0 :change-id] (random-uuid))
                     (assoc-in ctx [:histories :binding id 0 :created-at] #inst "2026-01-01")]]
      (is (nil? (check changed))))))


(deftest lexical-reader-uses-the-writers-event-and-exact-address
  (let [[owner root id physical domain child] (repeatedly 6 random-uuid)
        input (:id (migration/input-type-record {:id owner}))
        field (migration/derived-id :lexical-field id)
        member {:id (migration/derived-id :lexical-member id) :fn-id input :slot-id field :position 1}
        writer {:id (random-uuid) :branch-id root :binding-id id :slot-id physical :fn-id owner
                :created-at #inst "2026-01-03" :value-present false :ref-fn-id child}
        event (migration/path-binding {} writer true)
        row (migration/path-binding {} {:id id :slot-id physical :fn-id owner :value-present false :ref-fn-id child} false)
        route {:id (random-uuid) :fn-id owner :scope-path [] :target-path [physical] :value-present false
               :projection-path [field] :projection-scope-path [] :expression-kind "projection"}
        ctx {:root root :target {:fields {physical {:type-fn-id domain}}}
             :histories {:binding {id [writer]}} :projected {id [event]} :origins {[[owner []] [physical]] id}}
        proposed #(#'frames/lexical-port %1 input [member] [%2] row)
        port (proposed ctx route)
        frame {:members [member] :routes [route] :events [{:id owner :created-at #inst "2025-01-01"}]
               :births {field (:event port)} :slots {field (:field port)} :projected {}}
        additions (:additions (#'frames/install {:mapping {:binding-origins {}}} frame))]
    (is (= event (:event port)))
    (is (= domain (:type-fn-id (first (:slot additions)))))
    (is (= (:created-at writer) (:created-at (first (:fn-slot-version additions)))))
    (is (= (:created-at writer) (:created-at (first (:input-binding-version additions)))))
    (is (nil? (proposed ctx (assoc route :target-path [field]))))
    (is (nil? (proposed ctx (assoc route :value false))))
    (is (nil? (proposed (assoc-in ctx [:target :fields field] {}) route)))
    (is (nil? (proposed (assoc-in ctx [:projected id 0 :ref-fn-id] (random-uuid)) route)))
    (is (nil? (proposed (assoc-in ctx [:origins [[owner []] [field]]] id) route)))))
