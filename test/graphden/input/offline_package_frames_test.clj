(ns graphden.input.offline-package-frames-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-bound-predicates :as predicates]
    [graphden.input.offline-branch-overrides :as overrides]
    [graphden.input.offline-branch-popover :as popover]
    [graphden.input.offline-component-update :as component-update]
    [graphden.input.offline-conditional-requests :as conditional-requests]
    [graphden.input.offline-delegates :as delegates]
    [graphden.input.offline-delete-guards :as delete-guards]
    [graphden.input.offline-execution-inputs :as execution-inputs]
    [graphden.input.offline-execution-items :as execution-items]
    [graphden.input.offline-execution-results :as execution-results]
    [graphden.input.offline-feedback-inputs :as feedback-inputs]
    [graphden.input.offline-form-aliases :as form-aliases]
    [graphden.input.offline-form-branch :as form-branch]
    [graphden.input.offline-form-dispatch :as dispatch]
    [graphden.input.offline-form-resolver-replay :as form-resolver]
    [graphden.input.offline-history-requests :as history-requests]
    [graphden.input.offline-http-inputs :as http-inputs]
    [graphden.input.offline-inspector :as inspector-lint]
    [graphden.input.offline-inspector-arguments :as inspector]
    [graphden.input.offline-install-worklist :as worklist]
    [graphden.input.offline-marketplace-items :as market-items]
    [graphden.input.offline-marketplace-readers :as market-readers]
    [graphden.input.offline-mismatch :as mismatch]
    [graphden.input.offline-namespace-path :as namespace-path]
    [graphden.input.offline-native-links :as native-links]
    [graphden.input.offline-native-readers :as native-readers]
    [graphden.input.offline-nested-aliases :as nested-aliases]
    [graphden.input.offline-package-frames :as frames]
    [graphden.input.offline-paired-lists :as paired]
    [graphden.input.offline-preview-errors :as preview-errors]
    [graphden.input.offline-public-readers :as public-readers]
    [graphden.input.offline-publication-inputs :as publication]
    [graphden.input.offline-query :as query]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-record-renderer :as record-renderer]
    [graphden.input.offline-record-updates :as record-updates]
    [graphden.input.offline-refinements :as refinements]
    [graphden.input.offline-registry-dependencies :as dependencies]
    [graphden.input.offline-registry-forks :as forks]
    [graphden.input.offline-registry-hub :as hub]
    [graphden.input.offline-registry-publish :as publish]
    [graphden.input.offline-registry-pull :as pull]
    [graphden.input.offline-registry-update-inputs :as update-inputs]
    [graphden.input.offline-registry-versions :as versions]
    [graphden.input.offline-request-readers :as requests]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-service-popover :as service-popover]
    [graphden.input.offline-try-captures :as attempts]
    [graphden.input.offline-usage-rollups :as rollups]
    [graphden.input.offline-usage-rows :as usage-rows]
    [graphden.input.offline-validation-inputs :as validation-inputs]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.field-receipt :as receipt]))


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
    (let [[edge item ref] (repeatedly 3 random-uuid)
          via [edge item]
          step {:id (random-uuid) :branch-id root :input-binding-id edge :expression-kind "ref" :ref-fn-id ref
                :created-at (:created-at writer)}
          last-step (assoc step :input-binding-id item :id (random-uuid) :created-at #inst "2026-01-03")
          source {:id (random-uuid) :branch-id root :item-id item :binding-id edge
                  :ref-fn-id ref :created-at (:created-at last-step)}
          edges {edge {:id edge :ref-fn-id ref} item {:id item :ref-fn-id ref}}
          proof (-> ctx
                    (assoc :origins {[[owner []] [native]] id} :stock {:by-id (assoc edges id (assoc expected :scope-path via))})
                    (assoc-in [:target :by-id] edges)
                    (assoc-in [:histories :item item] [source])
                    (update :projected assoc edge [step] item [last-step]))
          propose #(#'frames/nested-alias % row)
          {:keys [edit transition]} (propose proof)]
      (is (= (assoc route :scope-path via) edit))
      (is (= (:created-at last-step) (:created-at transition)))
      (is (= id (:input-binding-id transition)))
      (is (= via (:scope-path transition)))
      (is (= {:id id :edit (assoc route :scope-path [edge]) :transition nil}
             (propose (assoc-in proof [:stock :by-id id :scope-path] [edge]))))
      (doseq [changed [(assoc-in proof [:histories :item item 0 :binding-id] (random-uuid))
                       (assoc-in proof [:histories :item item 0 :created-at] (:created-at writer))
                       (assoc-in proof [:projected item 0 :change-id] (random-uuid))
                       (assoc-in proof [:target :by-id item :ref-fn-id] (random-uuid))
                       (update-in proof [:projected edge] conj step)
                       (assoc-in proof [:origins [[owner via] [native]]] (random-uuid))]]
        (is (nil? (propose changed)))))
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


(deftest renamed-typed-writer-requires-an-exact-source-field
  (let [[owner input root id old slot member type-id] (repeatedly 8 random-uuid)
        source {:id old :name "source" :type-fn-id type-id :required false}
        field (assoc source :id slot :name "alias" :source-slot-id old)
        birth {:fn-id input :slot-id slot :fn-slot-id member :id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        writer {:id id :fn-id owner :slot-id old :type-override-fn-id type-id :value-present false}
        check (fn [writer field]
                (let [event (assoc writer :id (random-uuid) :binding-id id :branch-id root :created-at #inst "2026-01-02")
                      row (migration/path-binding {} writer false)
                      ctx {:root root :target {:fields {old source slot field} :members {input [{:id member :slot-id slot}]}
                                               :bindings {owner [row]}}
                           :histories {:binding {id [event]}} :projected {id [(migration/path-binding {} event true)]}
                           :member-events {member [birth]} :origins {[[owner []] [old]] id}}]
                  (#'frames/native-port ctx input row (assoc row :target-path [slot]))))]
    (is (= [id {:target-path [slot]}] (check writer field)))
    (doseq [delta [{:source-slot-id nil} {:source-slot-id (random-uuid)} {:type-fn-id (random-uuid)} {:required true}]]
      (is (nil? (check writer (merge field delta)))))
    (doseq [delta [{:type-override-fn-id nil} {:ref-fn-id (random-uuid)} {:value-present true :value false}]]
      (is (nil? (check (merge writer delta) field))))))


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
               :births {field (:event port)} :slots {field (:field port)} :steps {}}
        additions (:additions (#'frames/install {:mapping {:binding-origins {}}} frame))]
    (let [[parent slot] (repeatedly 2 random-uuid)
          later (assoc event :id (random-uuid) :created-at #inst "2026-01-04")
          reader (assoc route :target-path [slot])
          context (-> ctx
                      (assoc-in [:target :fields physical :name] "inputs")
                      (assoc-in [:target :fns owner :parent-ids] [parent])
                      (assoc-in [:target :bindings owner] [row])
                      (assoc-in [:stock :bindings owner] [reader]))
          shared {parent {:slots {slot {:id slot :name "inputs" :type-fn-id domain}} :births {slot later}}}
          check (fn [context shared]
                  (with-redefs [surface/public-free-entries (constantly [{:slot-id physical :ext-name :inputs}])
                                frames/candidate (fn [proof _]
                                                   (when (proposed proof reader)
                                                     (assoc frame :routes [reader] :edits {id {:target-path [field]}})))]
                    (#'frames/shared-parent-reader context shared owner)))
          result (check context shared)]
      (is (nil? (proposed context reader)))
      (is (= later (get-in result [:adapter-stamps (:id reader)])))
      (is (= (:created-at later) (:created-at (first (get-in (#'frames/install {} result) [:additions :input-binding-version])))))
      (is (nil? (check context (assoc-in shared [parent :births slot :change-revision] 8))))
      (is (nil? (check context (assoc-in shared [parent :slots slot :type-fn-id] (random-uuid)))))
      (is (nil? (check (update-in context [:target :bindings owner] conj row) shared))))
    (let [nested (assoc route :scope-path [(random-uuid)])]
      (is (= event (:event (proposed ctx nested))))
      (is (nil? (proposed (assoc-in ctx [:target :members input] [{:slot-id physical}]) nested)))
      (is (nil? (proposed ctx (assoc nested :projection-scope-path [(random-uuid)]))))
      (is (nil? (proposed ctx (assoc nested :target-path [(random-uuid)])))))
    (let [step (random-uuid)
          reference {:id (random-uuid) :branch-id root :input-binding-id step :expression-kind "ref"
                     :ref-fn-id child :created-at #inst "2026-01-02"}
          nested (assoc route :scope-path [step])
          local (assoc event :scope-path [step])
          context (assoc ctx :retired-edge step :origins {[[owner [step]] [physical]] id}
                         :projected {id [local] step [reference]})
          check #(#'frames/lexical-port % input [member] [nested] (assoc row :scope-path [step]))]
      (is (= local (:event (check context))))
      (is (nil? (check (dissoc context :retired-edge))))
      (is (nil? (check (assoc-in context [:projected step 0 :created-at] #inst "2026-01-04"))))
      (is (nil? (check (assoc-in context [:projected id 0 :scope-path] [])))))
    (is (= event (:event port)))
    (is (= domain (:type-fn-id (first (:slot additions)))))
    (is (= (:created-at writer) (:created-at (first (:fn-slot-version additions)))))
    (is (= (:created-at writer) (:created-at (first (:input-binding-version additions)))))
    (is (nil? (proposed ctx (assoc route :target-path [field]))))
    (is (nil? (proposed ctx (assoc route :value false))))
    (is (nil? (proposed (assoc-in ctx [:target :fields field] {}) route)))
    (is (nil? (proposed (assoc-in ctx [:projected id 0 :ref-fn-id] (random-uuid)) route)))
    (is (nil? (proposed (assoc-in ctx [:origins [[owner []] [field]]] id) route)))))


(deftest inherited-aliases-need-a-parent-read-and-a-child-membership
  (let [[parent child input alias-id slot root] (repeatedly 6 random-uuid)
        event {:branch-id root :created-at #inst "2026-01-01"}
        definitions {child [{:id child :parent-ids [parent]} [] [] [] []]
                     parent [{:id parent} [] [{:id alias-id :source-slot-id slot}] [] []]}
        ctx {:root root :installed definitions :original definitions
             :histories {:fn {parent [(assoc event :fn-id parent :id (random-uuid))]
                              child [(assoc event :fn-id child :id (random-uuid))]}}}
        trial {:fns {child {:input-type-fn-id input :parent-ids [parent]} parent {:id parent}}
               :members {input [{:slot-id alias-id}]}
               :bindings {parent [{:expression-kind "projection" :projection-scope-path []
                                   :projection-path [alias-id] :target-path [slot]}]}}
        check #(#'frames/inherited-aliases? %1 %2 {} child)]
    (is (check ctx trial))
    (is (not (check (assoc-in ctx [:installed parent 0 :name] "edited") trial)))
    (is (not (check (assoc-in ctx [:histories :fn child 0 :branch-id] (random-uuid)) trial)))
    (is (not (check ctx (assoc-in trial [:members input] []))))
    (is (not (check ctx (assoc-in trial [:bindings parent 0 :target-path] [alias-id]))))
    (is (not (check ctx (assoc-in trial [:bindings parent 0 :projection-scope-path] [(random-uuid)]))))))


(deftest inherited-source-needs-a-verified-parent-projection
  (let [[parent child input alias-id slot edge] (repeatedly 6 random-uuid)
        definitions {child [{:id child :parent-ids [parent]} [] [] [] []]
                     parent [{:id parent} [] [{:id alias-id :source-slot-id slot}] [] []]}
        ctx {:installed definitions :original definitions}
        edit {:expression-kind "projection" :target-path [alias-id]
              :projection-path [slot] :projection-scope-path []}
        frames {child {} parent {:edits {edge edit}}}
        writer {:expression-kind "ref" :scope-path [] :target-path [slot]}
        trial {:fns {child {:input-type-fn-id input :parent-ids [parent]} parent {:id parent}}
               :members {input [{:slot-id alias-id} {:slot-id slot}]}
               :bindings {parent [(assoc edit :id edge :scope-path [])] child [writer]}}
        check #(#'frames/inherited-aliases? ctx %1 %2 child)]
    (is (check trial frames))
    (is (not (check trial (assoc frames parent {}))))
    (doseq [changed [(assoc-in trial [:members input] [{:slot-id slot}])
                     (assoc-in trial [:members input] [{:slot-id alias-id}])
                     (assoc-in trial [:bindings child] [])
                     (update-in trial [:bindings child] conj writer)
                     (update-in trial [:bindings child] conj (assoc writer :target-path [alias-id]))
                     (assoc-in trial [:bindings parent 0 :projection-path] [alias-id])]]
      (is (not (check changed frames))))))


(deftest nil-default-requires-the-published-field-and-unchanged-copied-event
  (let [[owner root original] (repeatedly 3 random-uuid)
        parent (ids/fn-id "app.common" :route)
        slot (ids/slot-id parent :method)
        domain (ids/fn-id "core.refinements" :keyword-or-text)
        field {:id slot :type-fn-id domain :required true
               :source-slot-id (ids/slot-id (ids/fn-id "app.common" :method-map) :method)}
        source {:branch-id root :fn-id parent :fn-slot-id original :slot-id slot :position 1
                :id (random-uuid) :created-at #inst "2026-01-01"}
        input (migration/derived-id :input-type owner)
        member (migration/derived-id :membership owner original)
        row {:id member :fn-id input :slot-id slot :position 1}
        event (assoc source :id (migration/derived-id :membership-version owner (:id source))
                     :fn-slot-id member :fn-id input)
        ctx {:root root :target {:fields {slot field}} :member-events {member [event]}
             :histories {:fn-slot {original [source]}} :memberships {member {:id original :fn-id parent}}}
        entry [(str slot) (str domain) (str member) 1 [:graphden.input/field-abi-revision-v1 (str slot)]]
        declared {:constraint [:graphden.input/field-types-v1 [entry]]}
        edit {:input-default {:value nil}}
        check #(#'frames/omitted-nil %1 owner declared row (assoc row :input-default %2))]
    (is (= [member edit] (check ctx {:value nil})))
    (is (nil? (check ctx {:value false})))
    (doseq [changed [(assoc-in ctx [:target :fields slot :source-slot-id] (random-uuid))
                     (assoc-in ctx [:target :fields slot :required] false)
                     (assoc-in ctx [:member-events member 0 :position] 2)
                     (assoc-in ctx [:histories :fn-slot original 0 :input-default] {:value nil})
                     (update-in ctx [:histories :fn-slot original] conj source)]]
      (is (nil? (check changed {:value nil}))))))


(deftest nested-names-can-follow-a-previously-converted-typed-alias
  (let [[owner root id narrow physical field slot] (repeatedly 7 random-uuid)
        row {:id id :fn-id owner :slot-id slot :type-override-fn-id narrow :value-present false}
        approved (assoc row :type-override-fn-id physical)
        fields [{:id field :type-fn-id narrow :source-slot-id slot}]
        local [{:id owner} [] fields [row] []]
        stock (assoc local 3 [approved])
        event (assoc row :binding-id id :id (random-uuid) :branch-id root :created-at #inst "2026-01-01")
        aliases {id {:alias-id field}}
        ctx {:root root :histories {:binding {id [event]}}
             :target {:by-id {id (migration/path-binding aliases approved false)}}
             :projected {id [(migration/path-binding aliases (assoc event :type-override-fn-id physical) true)]}}
        routes [{:public-name "headers"}]
        check #(#'frames/same-definition? % local stock routes)]
    (is (check ctx))
    (is (not (#'frames/same-definition? ctx local stock [{:expression-kind "projection"}])))
    (is (not (#'frames/same-definition? ctx local (assoc-in stock [0 :name] "edited") routes)))
    (is (not (check (assoc-in ctx [:projected id 0 :type-override-fn-id] narrow))))
    (is (not (check (assoc-in ctx [:target :by-id id :projection-path] [slot]))))
    (is (not (check (assoc-in ctx [:histories :binding id 0 :value-present] true))))))


(deftest public-names-can-be-missing-without-a-writer-diagnostic
  (let [[owner helper] (repeatedly 2 random-uuid)
        trial {:bindings {owner [{:ref-fn-id helper}]}}
        frame {:routes [{:public-root true :public-name "wire-field"}]}
        frames {owner frame helper frame}
        compatible #{owner helper}
        check (partial #'frames/public-owners trial)
        inputs {owner :ordered helper :named}]
    (is (= #{owner} (check frames #{} compatible inputs)))
    (is (empty? (check frames #{owner} compatible inputs)))
    (is (empty? (check frames #{helper} compatible inputs)))
    (is (empty? (check frames #{} #{owner} inputs)))
    (is (empty? (check frames #{} compatible {owner :named})))
    (doseq [delta [{:routes [{:expression-kind "projection"}]} {:edits {owner {}}} {:members [{}]}
                   {:constraint [:other]} {:defaults {owner {}}} {:slots {helper {}}}]]
      (is (empty? (check (update frames helper merge delta) #{} compatible inputs))))))


(deftest inherited-name-can-feed-the-local-typed-alias
  (let [[owner root id alias-id native member inherited input type-id] (repeatedly 9 random-uuid)
        row {:id id :fn-id owner :target-path [native] :scope-path [] :value-present false :type-override-fn-id type-id}
        route {:expression-kind "projection" :target-path [alias-id] :projection-scope-path [] :projection-path [native]}
        birth {:fn-id owner :slot-id alias-id :fn-slot-id member :id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        writer {:id (random-uuid) :fn-id owner :slot-id native :binding-id id :value-present false
                :type-override-fn-id type-id :branch-id root :created-at #inst "2026-01-02"}
        event (migration/path-binding {} writer true)
        ctx {:root root :target {:fields {alias-id {:id alias-id :source-slot-id native :type-fn-id type-id}}
                                 :fns {owner {:input-type-fn-id input}}
                                 :members {input [{:id inherited :slot-id native}]}}
             :histories {:fn-slot {member [birth]} :binding {id [writer]}}
             :installed {owner [{} [{:id member :slot-id alias-id}]]} :projected {id [event]}
             :member-events {inherited [(assoc birth :fn-id input :slot-id native :fn-slot-id inherited :id (random-uuid))]}
             :origins {[[owner []] [native]] id}}
        check #(#'frames/direct-route % row (merge row route))]
    (is (= [id route] (check ctx)))
    (doseq [changed [(assoc-in ctx [:member-events inherited 0 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:member-events inherited 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:origins [[owner []] [alias-id]]] (random-uuid))
                     (assoc-in ctx [:target :bindings owner] [{:scope-path [] :target-path [alias-id]}])
                     (assoc-in ctx [:target :fields alias-id :type-fn-id] (random-uuid))
                     (dissoc ctx :origins)]]
      (is (nil? (check changed))))))


(deftest callback-inputs-retain-their-original-readers
  (let [[owner callback port edge local] (repeatedly 5 random-uuid)
        before {:names [:rows] :accepted #{:rows}}
        capture {:ext-name :stamp :slot-id port :captured? true :via callback :optional? false}
        entries [{:ext-name :rows} capture]
        fields [{:name :stamp :origin-field-id local :address [[owner []] [local]] :whole-bindable? true :required true}
                {:name :rows}]
        route {:scope-path [edge] :target-path [port] :expression-kind "projection"
               :projection-path [local] :projection-scope-path []}
        target {:by-id {edge {:ref-fn-id callback}} :bindings {owner [route]}}
        match? #(#'frames/captured-inputs? %1 owner before %2 %3)]
    (is (match? target entries fields))
    (is (match? target (assoc-in entries [1 :optional?] true) (assoc-in fields [0 :required] false)))
    (doseq [changed [(assoc-in target [:by-id edge :ref-fn-id] (random-uuid))
                     (assoc-in target [:bindings owner 0 :projection-scope-path] [edge])
                     (update-in target [:bindings owner] conj (assoc route :target-path [(random-uuid)]))
                     (assoc-in target [:bindings owner] [])]]
      (is (not (match? changed entries fields))))
    (doseq [changed [(assoc-in entries [1 :via] (random-uuid))
                     (assoc-in entries [1 :optional?] true)
                     (assoc-in entries [1 :captured?] false)
                     (conj entries capture)]]
      (is (not (match? target changed fields))))
    (is (not (match? target entries (assoc-in fields [0 :address] [[owner [edge]] [local]]))))
    (is (not (match? target entries (assoc-in fields [1 :name] :other))))))


(deftest lexical-readers-through-original-list-occurrences
  (let [[owner root id slot edge operand child item list-id port other] (repeatedly 11 random-uuid)
        event {:fn-id owner :binding-id id :slot-id slot}
        writer {:id id :value-present true :value "fallback"}
        entry {:item-id item :item-owner child :item-position 2 :slot-id port :uses [operand]}
        trace {:complete? true :readers-by-origin {{:binding-id id} [entry {:slot-id other :uses []}]}}
        ctx {:graph {:binding-by-fn-slot {[owner slot] writer}} :root root
             :fixed (delay (fn [i e] (and (= i owner) (= e event))))
             :list-paths (delay {operand {:path [edge operand]}})
             :histories {:item {item [{:id (random-uuid) :branch-id root :binding-id list-id
                                       :position 2 :created-at #inst "2026-01-01"}]}}
             :target {:by-id {item {:fn-id child :scope-path [list-id] :expression-kind "projection"
                                    :projection-scope-path [] :projection-path [port]}}}}
        rows [{:scope-path [edge operand] :target-path [port]} {:scope-path [] :target-path [other]}]
        matches (fn [ctx trace rows]
                  (with-redefs [routes/literal-reader-index (constantly trace)]
                    (#'frames/traced-ports? ctx event rows)))]
    (is (matches ctx trace rows))
    (doseq [changed [(assoc ctx :fixed (delay (constantly false)))
                     (assoc ctx :list-paths (delay {}))
                     (assoc-in ctx [:histories :item item 0 :position] 1)
                     (assoc-in ctx [:target :by-id item :projection-path] [other])]]
      (is (not (matches changed trace rows))))
    (is (not (matches ctx (assoc trace :complete? false) rows)))
    (is (not (matches ctx (assoc-in trace [:readers-by-origin {:binding-id id} 0 :callbacks] [edge]) rows)))
    (is (not (matches ctx trace (pop rows))))
    (is (not (matches ctx trace (conj rows (first rows)))))))


(deftest numbered-projections-preserve-the-original-declaration
  (let [root (random-uuid)
        birth {:branch-id root :fn-id (random-uuid) :id (random-uuid) :name "example"
               :change-id (random-uuid) :change-revision 7 :created-at #inst "2026-01-01"}
        edit (assoc birth :description "Edited" :id (random-uuid) :change-id (random-uuid)
                    :change-revision 12 :created-at #inst "2026-01-02")
        original #(#'frames/documented-birth root [% birth])]
    (is (= birth (original edit)))
    (doseq [changed [(assoc edit :created-at (:created-at birth))
                     (assoc edit :branch-id (random-uuid))
                     (assoc edit :return-type-fn-id (random-uuid))
                     (assoc edit :change-revision 6)
                     (assoc edit :change-revision 7)
                     (assoc edit :id (:id birth))
                     (assoc edit :deleted-at (:created-at edit))
                     (dissoc edit :change-id)]]
      (is (nil? (original changed))))))


(deftest forwarded-nullable-alias-needs-the-pinned-optional-field
  (let [[owner root original] (repeatedly 3 random-uuid)
        slot (ids/slot-id owner :note)
        optional (migration/derived-id :archived-optional-forwarded-input slot)
        field {:id slot :name "note" :source-slot-id (random-uuid) :required true
               :type-fn-id (ids/fn-id "core.refinements" :nullable-text)}
        source {:branch-id root :fn-id owner :fn-slot-id original :slot-id slot :position 0
                :id (random-uuid) :created-at #inst "2026-01-01"}
        input (migration/derived-id :input-type owner)
        member (migration/derived-id :membership owner original)
        row {:id member :fn-id input :slot-id slot :position 0}
        event (assoc source :id (migration/derived-id :membership-version owner (:id source))
                     :fn-slot-id member :fn-id input)
        ctx {:root root :target {:fields {slot field}} :member-events {member [event]}
             :stock {:fields {optional (assoc field :id optional :required false)}}
             :histories {:fn-slot {original [source]}} :memberships {member {:id original :fn-id owner}}}
        edit {:slot-id optional :input-default {:value nil}}
        check #(#'frames/omitted-nil % owner {} row (merge row edit))]
    (let [caller (random-uuid)
          edge (random-uuid)
          local (migration/derived-id :input-type caller)
          port (assoc row :id (ids/fn-slot-id local slot) :fn-id local :input-default {:value nil})
          birth {:id (random-uuid) :branch-id root :fn-id caller :created-at #inst "2025-12-01"}
          route {:id (random-uuid) :fn-id caller :scope-path [edge] :target-path [slot] :expression-kind "projection"
                 :projection-path [slot] :projection-scope-path [] :value-present false}
          relay (-> ctx
                    (assoc-in [:graph :fn-by-slot slot] owner)
                    (assoc-in [:histories :fn caller] [birth])
                    (assoc-in [:target :fields slot :required] false)
                    (assoc-in [:target :fns owner :input-type-fn-id] input)
                    (assoc-in [:target :members input] [row])
                    (assoc-in [:stock :fields slot] (assoc field :required false))
                    (assoc-in [:stock :bindings caller] [route])
                    (assoc-in [:stock :by-id edge :ref-fn-id] owner))
          proposal #(#'frames/added-default % caller {} port)]
      (is (= [slot event] (proposal relay)))
      (let [domain (ids/fn-id "core.refinements" :nullable-int)
            integer (-> relay
                        (assoc-in [:target :fields slot :type-fn-id] domain)
                        (assoc-in [:stock :fields slot :type-fn-id] domain))]
        (is (= [slot event] (proposal integer)))
        (is (nil? (proposal (assoc-in integer [:target :fields slot :type-fn-id] (ids/primitive-fn-id :int))))))
      (doseq [changed [(assoc-in relay [:stock :by-id edge :ref-fn-id] caller)
                       (assoc-in relay [:stock :bindings caller 0 :projection-path] [optional])
                       (assoc-in relay [:member-events member 0 :slot-id] optional)
                       (assoc-in relay [:histories :fn caller 0 :change-id] (random-uuid))
                       (assoc-in relay [:target :fields slot :required] true)
                       (assoc-in relay [:member-events (:id port)] [event])]]
        (is (nil? (proposal changed)))))
    (is (= [member edit] (check ctx)))
    (doseq [changed [(assoc-in ctx [:stock :fields optional :required] true)
                     (assoc-in ctx [:target :fields optional] field)
                     (assoc-in ctx [:target :fields slot :name] "other")
                     (assoc-in ctx [:stock :fields optional :source-slot-id] (random-uuid))
                     (assoc-in ctx [:target :fields slot :type-fn-id] (ids/primitive-fn-id :text))
                     (assoc-in ctx [:member-events member 0 :position] 1)]]
      (is (nil? (check changed))))))


(deftest public-labels-check-each-result-declaration
  (let [[owner root first-type second-type] (repeatedly 4 random-uuid)
        birth {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"
               :name "example" :return-type-fn-id first-type}
        edit (assoc birth :id (random-uuid) :created-at #inst "2026-01-03" :return-type-fn-id second-type)
        definition {:id owner :return-type-fn-id second-type}
        trial {:fns {owner definition first-type {:id first-type} second-type {:id second-type}}}
        ctx {:root root :target trial :histories {:fn {owner [edit birth]}}}
        labels [{:public-root true :public-name "key"}]
        accept #(#'frames/public-label-birth ctx definition % labels)]
    (is (= birth (accept [edit birth])))
    (let [ancestor #(#'frames/public-label-birth (assoc ctx :verified-ancestor? #{owner}) definition % nil)]
      (is (= birth (ancestor [edit birth])))
      (is (nil? (ancestor [edit (dissoc birth :created-at)])))
      (is (nil? (ancestor [edit (assoc birth :name "changed")]))))
    (is (nil? (#'frames/public-label-birth ctx definition [edit birth] [{:expression-kind "projection"}])))
    (doseq [changed [(assoc edit :lambda-params ["key"])
                     (assoc edit :branch-id (random-uuid))
                     (assoc edit :created-at (:created-at birth))
                     (assoc edit :name "other")
                     (assoc edit :return-type-fn-id first-type)]]
      (is (nil? (accept [birth changed]))))
    (is (nil? (accept [(assoc birth :return-type-fn-id (random-uuid)) edit])))
    (let [check (fn [results]
                  (with-redefs-fn {#'frames/input-match (fn [_ t _ id _] (results (get-in t [:fns id :return-type-fn-id])))}
                    #(#'frames/checked-inputs ctx {} trial {} owner)))]
      (is (= :ordered (check {first-type :ordered second-type :ordered})))
      (is (nil? (check {first-type :named second-type :ordered})))
      (is (nil? (check {second-type :ordered}))))))


(deftest retargeted-reference-dates-only-the-current-public-name
  (let [[root owner edge field old child] (repeatedly 6 random-uuid)
        before {:id (random-uuid) :branch-id root :binding-id edge :fn-id owner :slot-id field
                :created-at #inst "2026-01-02" :ref-fn-id old}
        after (assoc before :id (random-uuid) :created-at #inst "2026-01-03" :ref-fn-id child)
        emit #(-> % (dissoc :binding-id :slot-id)
                  (assoc :input-binding-id edge :expression-kind "ref" :scope-path [] :target-path [field]))
        current {:id edge :ref-fn-id child}
        ctx {:root root :target {:by-id {edge current}} :projected {edge [(emit after) (emit before)]}}
        route {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [field]
               :public-root true :public-name "key" :value-present false}
        check #(#'frames/latest-label-reference %1 :binding current %2 %3)
        latest (check ctx [after before] [route])
        added (#'frames/install {:additions {:input-binding-version []}}
                                {:events [(assoc before :created-at #inst "2026-01-01")]
                                 :steps {edge latest} :routes [route]})]
    (is (= (emit after) latest))
    (is (= (:created-at after) (get-in added [:additions :input-binding-version 0 :created-at])))
    (is (= latest (#'frames/latest-label-reference ctx :item current
                                                   (mapv #(assoc (dissoc % :binding-id) :item-id edge) [before after])
                                                   [route])))
    (is (nil? (check ctx [before after] [(assoc route :expression-kind "projection")])))
    (doseq [changed [(assoc-in ctx [:projected edge] [(emit after)])
                     (assoc-in ctx [:target :by-id edge :ref-fn-id] old)
                     (assoc-in ctx [:projected edge 1 :target-path] [(random-uuid)])
                     (assoc-in ctx [:projected edge 1 :ref-fn-id] child)
                     (assoc-in ctx [:projected edge 1 :author-label] "other")]]
      (is (nil? (check changed [before after] [route]))))
    (doseq [changed [(assoc before :branch-id (random-uuid))
                     (assoc before :created-at (:created-at after))
                     (assoc before :deleted-at (:created-at before))
                     (assoc before :slot-id (random-uuid))
                     (assoc before :ref-fn-id nil)]]
      (is (nil? (check (assoc-in ctx [:projected edge 1] (emit changed)) [changed after] [route]))))))


(deftest only-an-independently-selected-helper-can-support-another-public-name
  (let [[owner helper edge root] (repeatedly 4 random-uuid)
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        label {:id (random-uuid) :fn-id owner :public-root true :public-name "key" :scope-path [edge]}
        reader {:id (random-uuid) :fn-id helper :expression-kind "projection"}
        proposals {owner {:owner owner :routes [label] :events [event] :steps {edge event}}
                   helper {:owner helper :routes [reader] :events [event] :steps {}}}
        target {:fns {owner {:id owner} helper {:id helper}} :bindings {owner [{:ref-fn-id helper}]}}
        stock (reduce #'frames/add-frame target (vals proposals))
        ctx {:target target :stock stock :installed proposals}
        issue {:id helper :code :rename-projection-required}
        replay (fn [inputs exceptions]
                 (with-redefs-fn {#'frames/candidate (fn [_ id] (proposals id))
                                  #'frames/checked-inputs (fn [_ _ _ _ id] (inputs id))}
                   #(#'frames/replay-frames ctx {:exceptions exceptions} {} {})))
        ordered {owner :ordered helper :ordered}
        accepted (replay ordered [issue])]
    (is (empty? (:exceptions accepted)))
    (is (= #{label reader} (set (get-in accepted [:additions :input-binding]))))
    (is (empty? (:additions (replay ordered []))))
    (is (empty? (:additions (replay {owner :ordered} [issue]))))
    (is (= [reader] (get-in (replay {helper :ordered} [issue]) [:additions :input-binding])))))


(deftest nested-literal-preserves-history-and-needs-one-reader
  (let [[owner root input writer slot edge] (repeatedly 6 random-uuid)
        source {:id (random-uuid) :branch-id root :binding-id writer :fn-id owner :slot-id slot
                :value-present true :value false :created-at #inst "2026-01-03"}
        stored (-> source (dissoc :binding-id :branch-id :created-at) (assoc :id writer))
        row (migration/path-binding {} stored false)
        event (migration/path-binding {} source true)
        step {:id (random-uuid) :input-binding-id edge :branch-id root :created-at #inst "2026-01-01"
              :expression-kind "ref" :ref-fn-id (random-uuid)}
        expected (assoc row :scope-path [edge])
        trace {:complete? true :readers-by-origin {{:binding-id writer} [{:slot-id slot :uses [edge]}]}}
        ctx {:root root :histories {:binding {writer [source]}} :projected {writer [event] edge [step]}
             :origins {[[owner []] [slot]] writer} :target {:bindings {owner [row]}}
             :fixed (delay (constantly true)) :list-paths (delay {})
             :graph {:binding-by-fn-slot {[owner slot] stored}}}
        check (fn [ctx target trace]
                (with-redefs [routes/literal-reader-index (constantly trace)]
                  (#'frames/nested-literal ctx input row target)))]
    (is (= [writer {:scope-path [edge]}] (check ctx expected trace)))
    (doseq [changed [(assoc-in ctx [:projected edge 0 :created-at] #inst "2026-01-04")
                     (assoc-in ctx [:projected writer 0 :value] true)
                     (assoc-in ctx [:origins [[owner [edge]] [slot]]] (random-uuid))
                     (assoc-in ctx [:target :members input] [{:slot-id slot}])
                     (update-in ctx [:histories :binding writer] conj source)]]
      (is (nil? (check changed expected trace))))
    (is (nil? (check ctx (assoc expected :value nil) trace)))
    (is (nil? (check ctx expected (update-in trace [:readers-by-origin {:binding-id writer}] conj {:slot-id slot :uses []}))))))


(deftest repeated-map-writers-use-local-keys-and-keep-their-original-events
  (let [[owner root writer slot edge] (repeatedly 5 random-uuid)
        birth {:id (random-uuid) :branch-id root :binding-id writer :fn-id owner :slot-id slot
               :value-present true :value {:header "value"} :created-at #inst "2026-01-03"}
        late (assoc birth :id (random-uuid) :change-id (random-uuid) :created-at #inst "2026-01-04")
        stored (-> birth (dissoc :binding-id :branch-id :created-at) (assoc :id writer))
        declared (assoc stored :value {"header" "value"})
        local (migration/path-binding {} stored false)
        route (assoc (migration/path-binding {} declared false) :scope-path [edge])
        source {:binding [stored] :binding-version [late birth]}
        step {:id (random-uuid) :input-binding-id edge :branch-id root :created-at #inst "2026-01-01"
              :expression-kind "ref" :ref-fn-id (random-uuid)}
        emitted (mapv #(migration/path-binding {} % true) [birth late])
        ctx {:root root :histories {:binding {writer [late birth]}} :projected {writer emitted edge [step]}
             :origins {[[owner []] [slot]] writer} :target {:bindings {owner [local]} :by-id {writer local}}
             :stock {:bindings {owner [route]} :by-id {writer route}}
             :installed {owner [{} [] [] [stored]]} :original {owner [{} [] [] [declared]]}
             :list-paths (delay {}) :graph {:binding-by-fn-slot {[owner slot] stored}}}
        check (fn [ctx history]
                (with-redefs [routes/literal-reader-index
                              (constantly {:complete? true :readers-by-origin {{:binding-id writer} [{:slot-id slot :uses [edge]}]}})]
                  (#'frames/comparison-context ctx history)))]
    (with-redefs [scoped/immutable-literal-readers (constantly (constantly true))]
      (let [routed (-> ctx
                       (assoc-in [:target :by-id writer :scope-path] [edge])
                       (update-in [:projected writer] #(mapv (fn [e] (assoc e :scope-path [edge])) %)))
            result (check routed source)]
        (is (= (:value stored) (get-in result [:stock :by-id writer :value])))
        (is (= (:histories routed) (:histories result)))
        (is (= (:projected routed) (:projected result)))
        (is (= (:stock ctx) (:stock (check (assoc-in routed [:projected writer 0 :scope-path] []) source)))))
      (let [direct (-> ctx
                       (assoc-in [:stock :by-id writer :scope-path] [])
                       (assoc-in [:stock :bindings owner 0 :scope-path] []))
            result (check direct source)]
        (is (= local (get-in result [:stock :by-id writer])))
        (is (= (:histories direct) (:histories result)))
        (is (= (:projected direct) (:projected result))))
      (let [proof (check ctx source)]
        (is (= (:value stored) (get-in proof [:stock :by-id writer :value])))
        (is (= (:value stored) (get-in proof [:stock :bindings owner 0 :value])))
        (is (= [birth] (get-in proof [:histories :binding writer])))
        (is (= emitted (get-in ctx [:projected writer]))))
      (doseq [changed [(assoc-in ctx [:projected writer 1 :value] {:header "changed"})
                       (assoc-in ctx [:stock :by-id writer :value] {"header" "other"})
                       (assoc-in ctx [:stock :by-id writer :value] {"header" "value" :header "value"})
                       (assoc-in ctx [:original owner 3 0 :value] {"other" "value"})]]
        (is (= changed (check changed source))))
      (is (= ctx (check ctx (assoc-in source [:binding-version 0 :value] {:header "other"})))))))


(deftest generated-projections-compare-at-their-local-identity
  (let [[root owner local approved] (repeatedly 4 random-uuid)
        row {:id local :fn-id owner :expression-kind "projection" :value-present false
             :scope-path [(random-uuid)] :target-path [(random-uuid)]
             :projection-scope-path [] :projection-path [(random-uuid)]}
        other (assoc row :id approved)
        version (assoc row :id (random-uuid) :branch-id root :created-at #inst "2026-01-01" :input-binding-id local)
        index (fn [edge] {:bindings {owner [edge]} :by-id {(:id edge) edge}})
        ctx {:root root :target (index row) :stock (index other) :projected {local [version]}}
        extra (assoc row :id (random-uuid))]
    (is (= (:target ctx) (#'frames/aligned-stock ctx)))
    (doseq [changed [(assoc-in ctx [:histories :binding local] [version])
                     (assoc-in ctx [:histories :item approved] [version])
                     (assoc-in ctx [:projected approved] [version])
                     (assoc-in ctx [:projected local 0 :value] false)
                     (assoc-in ctx [:projected local 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:target :by-id (:id extra)] extra)
                     (assoc-in ctx [:target :by-id (:id extra)] (assoc extra :scope-path [approved]))
                     (assoc-in ctx [:stock :by-id approved :projection-path] [(random-uuid)])]]
      (is (= (:stock changed) (#'frames/aligned-stock changed))))))


(deftest optional-request-is-derived-from-the-local-call
  (let [[root owner input edge child old dest] (repeatedly 7 random-uuid)
        member {:id (random-uuid) :fn-id input :slot-id dest :position 2}
        {:keys [field type projection membership]} (query/request-port owner input [member] edge)
        ring (ids/fn-id "web.ring-adapter" :ring-request-shape)
        request (first (:target-path projection))
        stamp {:id (random-uuid) :branch-id root :created-at #inst "2026-01-02"}
        raw (assoc stamp :binding-id edge :fn-id owner :slot-id old :ref-fn-id child :value-present false)
        event (migration/path-binding {} raw true)
        writer (migration/path-binding {} {:id edge :fn-id owner :slot-id old :ref-fn-id child :value-present false} false)
        ctx {:root root :projected {edge [event]} :histories {:binding {edge [raw]}}
             :member-events {(:id member) [(merge member stamp)]} :origins {[[owner []] [old]] edge}
             :target {:fns {ring {:id ring} child {:parent-ids [(ids/fn-id "web.crud" :query-param)]}}
                      :fields {old {:name "text"} dest {:name "text"} request {:name "request" :type-fn-id ring}}
                      :by-id {edge writer} :members {input [member]}}
             :stock {:fns {(:id type) type} :by-id {edge (assoc writer :target-path [dest])}}}
        check #(#'frames/request-port % owner input [membership] [projection])
        installed (query/install-request-type {:additions {:fn [] :fn-version []}} type event)]
    (is (= {:field field :type type :event event} (check ctx)))
    (is (= 3 (:position membership)))
    (is (= [type] (get-in installed [:additions :fn])))
    (is (= (:created-at stamp) (get-in installed [:additions :fn-version 0 :created-at])))
    (doseq [changed [(assoc-in ctx [:target :fns child :parent-ids] [])
                     (assoc-in ctx [:stock :fns (:id type) :constraint] :any)
                     (assoc-in ctx [:target :fields (:id field)] field)
                     (assoc-in ctx [:member-events (:id membership)] [stamp])
                     (assoc-in ctx [:projected edge] [event event])
                     (assoc-in ctx [:target :fields request :type-fn-id] (random-uuid))]]
      (is (nil? (check changed))))))


(deftest inherited-request-keeps-the-write-before-the-parent-reader
  (let [[parent child input id old root] (repeatedly 6 random-uuid)
        {:keys [field membership]} (query/request-port parent input [] id)
        new-path [(:id field)]
        edge {:id id :fn-id child :expression-kind "ref" :target-path [old] :ref-fn-id (random-uuid)}
        birth {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01" :fn-id child}
        early (assoc birth :id (random-uuid) :created-at #inst "2026-02-01" :binding-id id)
        late (assoc birth :id (random-uuid) :created-at #inst "2026-03-01" :fn-id parent)
        version (merge edge (dissoc early :binding-id) {:input-binding-id id})
        ctx {:root root :target {:fns {child {:input-type-fn-id input :parent-ids [parent]}} :by-id {id edge}}
             :histories {:fn {child [birth]} :binding {id [early]}} :member-events {}
             :stock {:members {input [membership]}}}
        parent-frame {:routes [{:target-path [old]}] :request {:field field :event late}}
        edits {id {:target-path new-path}}
        check (fn [parent-frame]
                (with-redefs-fn {#'frames/candidate (constantly {:edits edits})}
                  #(#'frames/inherited-request ctx {parent parent-frame} child)))
        frame (check parent-frame)
        transition (:transition frame)
        result (#'frames/apply-writer-edits {:additions {:input-binding [edge] :input-binding-version [version]}}
                                            edits [transition])]
    (is (= [version transition] (get-in result [:additions :input-binding-version])))
    (is (= new-path (get-in result [:additions :input-binding 0 :target-path])))
    (is (= (:created-at late) (:created-at transition)))
    (is (= late (get-in frame [:births (:id field)])))
    (is (= (:ref-fn-id edge) (:ref-fn-id transition)))
    (is (= new-path (:target-path transition)))
    (is (nil? (check (assoc-in parent-frame [:routes 0 :target-path] [(random-uuid)]))))
    (is (nil? (:transition (check (assoc-in parent-frame [:request :event :created-at] #inst "2026-01-02")))))))


(deftest retargeted-list-reader-starts-with-the-new-reference
  (let [[root owner item binding field] (repeatedly 5 random-uuid)
        before {:id (random-uuid) :branch-id root :item-id item :binding-id binding
                :created-at #inst "2026-01-02" :ref-fn-id (random-uuid)}
        after (assoc before :id (random-uuid) :created-at #inst "2026-01-03" :ref-fn-id (random-uuid)
                     :change-id (random-uuid) :change-revision 7)
        emit #(-> % (dissoc :item-id :binding-id)
                  (assoc :fn-id owner :input-binding-id item :expression-kind "ref" :scope-path [] :target-path [field]))
        current {:id item :ref-fn-id (:ref-fn-id after)}
        ctx {:root root :target {:by-id {item current}} :projected {item [(emit before) (emit after)]}}
        route {:id (random-uuid) :fn-id owner :scope-path [item] :target-path [field] :value-present false
               :expression-kind "projection" :projection-scope-path [] :projection-path [(random-uuid)]}
        check #(#'frames/latest-label-reference %1 :item current [after before] [%2])
        stamp (check ctx route)]
    (is (= (emit after) stamp))
    (is (= stamp (#'frames/route-stamp [before] {item stamp} {} route)))
    (is (nil? (check (assoc-in ctx [:projected item 1 :change-revision] 8) route)))
    (is (nil? (check (assoc-in ctx [:projected item 1 :change-id] (random-uuid)) route)))
    (is (nil? (check ctx (assoc route :scope-path [binding]))))
    (is (nil? (check ctx (assoc route :projection-scope-path [binding]))))))


(deftest open-query-ports-require-a-single-verified-call-path
  (let [[owner input root first-step second-step helper child] (repeatedly 7 random-uuid)
        path [first-step second-step]
        {:keys [members readers type field]} (query/template-ports owner input [] path)
        stamp {:id (random-uuid) :branch-id root :created-at #inst "2026-01-03" :scope-path [] :expression-kind "ref"}
        event (assoc stamp :input-binding-id first-step :fn-id owner :ref-fn-id helper)
        nested (assoc stamp :id (random-uuid) :input-binding-id second-step :fn-id helper :ref-fn-id child)
        ctx {:root root :target {:fns {child {:parent-ids [(ids/fn-id "web.crud" :query-param)]}}
                                 :fields {(first (:target-path (first readers))) {:name "request"}
                                          (first (:target-path (second readers))) {:name "param-name"}}}
             :stock {:fns {(:id type) type}} :member-events {}
             :projected {first-step [event] second-step [nested]}}
        check #(#'frames/query-template % owner input members readers)]
    (is (= {:field field :type type :event event :parameter (:slot-id (second members))} (check ctx)))
    (doseq [changed [(assoc-in ctx [:projected first-step 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:projected second-step 0 :created-at] #inst "2026-01-04")
                     (assoc-in ctx [:projected first-step] [event event])
                     (assoc-in ctx [:member-events (:id (second members))] [stamp])
                     (assoc-in ctx [:target :fns child :parent-ids] [])]]
      (is (nil? (check changed))))
    (is (nil? (#'frames/query-template ctx owner input members (assoc-in readers [1 :scope-path] [second-step]))))))


(deftest query-name-literal-must-share-the-parent-change
  (let [[parent child id input parameter root] (repeatedly 6 random-uuid)
        called {:id (random-uuid) :branch-id root :created-at #inst "2026-01-03"}
        raw {:id id :fn-id child :slot-id parameter :value-present true :value "sort"}
        version (assoc (merge raw called) :binding-id id)
        definition {:id child :input-type-fn-id input :parent-ids [parent]}
        definitions {child [definition [] [] [raw] []]}
        frames {parent {:request {:event called :parameter parameter}}}
        ctx {:root root :target {:fns {child definition} :bindings {child [(migration/path-binding {} raw false)]}}
             :installed definitions :original definitions :origins {[[child []] [parameter]] id}
             :histories {:fn {child [(assoc called :id (random-uuid) :fn-id child)]} :binding {id [version]}}
             :projected {id [(migration/path-binding {} version true)]}}
        check #(#'frames/query-argument % frames child)]
    (is (= {:owner child :input input :argument id} (check ctx)))
    (let [moved (fn [t]
                  (check (-> ctx
                             (assoc-in [:histories :binding id 0 :created-at] t)
                             (assoc-in [:projected id 0 :created-at] t))))]
      (is (moved #inst "2026-01-04"))
      (is (nil? (moved #inst "2026-01-02"))))
    (doseq [changed [(assoc ctx :origins {})
                     (assoc-in ctx [:projected id 0 :value] "other")
                     (assoc-in ctx [:target :fns child :parent-ids] [parent (random-uuid)])
                     (assoc-in ctx [:original child 3 0 :value] "other")
                     (assoc-in ctx [:projected id 0 :created-at] #inst "2026-01-02")]]
      (is (nil? (check changed))))))


(deftest typed-callback-read-repeats-an-existing-local-declaration
  (let [[owner input parameter target type-id root] (repeatedly 6 random-uuid)
        declaration {:id owner :lambda-params ["value"]}
        field {:id parameter :name "value" :type-fn-id type-id}
        fields {parameter field target (assoc field :id target)}
        ctx {:target {:fields fields :fns {type-id {:id type-id}} :members {input [{:slot-id parameter}]}}
             :stock {:fields fields}}
        row {:id (random-uuid) :fn-id owner :scope-path [] :target-path [parameter]
             :value-present false :type-override-fn-id type-id}
        projection (assoc row :scope-path [(random-uuid)] :expression-kind "projection"
                          :target-path [target] :projection-scope-path [] :projection-path [parameter])
        check #(#'frames/parameter-read? %1 declaration input %2)
        birth {:id (random-uuid) :created-at #inst "2026-01-01" :branch-id root}
        port (assoc birth :slot-id parameter :created-at #inst "2026-01-02")]
    (is (check ctx row))
    (is (check ctx projection))
    (is (= port (#'frames/route-stamp [birth port] {} {} row)))
    (is (not (check (assoc-in ctx [:target :members input] []) row)))
    (is (not (check (assoc-in ctx [:stock :fields target :name] "other") projection)))
    (is (not (check ctx (assoc row :value :unexpected))))
    (is (not (check ctx (assoc projection :type-override-fn-id (random-uuid)))))
    (is (not (check ctx (assoc projection :projection-scope-path [(random-uuid)]))))))


(deftest reference-type-matches-the-local-port-and-original-version
  (let [[id child owner root field type-id] (repeatedly 6 random-uuid)
        raw {:id id :fn-id owner :ref-fn-id child :slot-id field :value-present false}
        row (migration/path-binding {} raw false)
        desired (assoc row :type-override-fn-id type-id)
        source (assoc raw :id (random-uuid) :binding-id id :branch-id root :created-at #inst "2026-01-01")
        fields {field {:id field :type-fn-id type-id}}
        ctx {:root root :target {:fields fields :fns {type-id {:id type-id}}} :stock {:fields fields}
             :histories {:binding {id [source]}} :projected {id [(migration/path-binding {} source true)]}}
        check #(#'frames/reference-type % row desired)]
    (is (= [id {:type-override-fn-id type-id}] (check ctx)))
    (is (nil? (check (assoc-in ctx [:projected id 0 :ref-fn-id] (random-uuid)))))
    (is (nil? (check (assoc-in ctx [:histories :binding id] [source source]))))
    (is (nil? (check (assoc-in ctx [:target :fields field :type-fn-id] (random-uuid)))))
    (is (nil? (#'frames/reference-type ctx desired desired)))))


(deftest occupied-reference-retires-only-the-generated-membership
  (let [[owner alias-id source nested child edge root key] (repeatedly 8 random-uuid)
        input (migration/derived-id :input-type owner)
        member-id (migration/derived-id :membership owner key)
        member {:id member-id :fn-id input :slot-id alias-id :position 0}
        born {:id (random-uuid) :branch-id root :fn-slot-id key :fn-id owner :slot-id alias-id
              :position 0 :created-at #inst "2026-01-01"}
        copy (assoc born :fn-id input :fn-slot-id member-id :id (migration/derived-id :membership-version owner (:id born)))
        writer {:id (random-uuid) :branch-id root :created-at #inst "2026-01-02" :binding-id edge
                :fn-id owner :slot-id source :ref-fn-id child :value-present false}
        event (migration/path-binding {} writer true)
        row (migration/path-binding {} {:id edge :fn-id owner :slot-id source :ref-fn-id child :value-present false} false)
        label {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [nested]
               :public-name "handler" :public-root true :value-present false}
        ctx {:root root :target {:fields {alias-id {:id alias-id :name "handler" :source-slot-id source}
                                          nested {:id nested :name "handler" :source-slot-id source}}
                                 :by-id {edge row}}
             :histories {:fn-slot {key [born]} :binding {edge [writer]}}
             :origins {[[owner []] [source]] edge} :memberships {member-id {:id key :fn-id owner}}
             :projected {edge [event]} :member-events {member-id [copy]}}
        check #(#'frames/occupied-alias % owner input member [label])
        retirement (check ctx)
        plan (#'frames/install {:additions {:fn-slot [member] :fn-slot-version [copy]}} {:retirement retirement})
        [earlier retired] (get-in plan [:additions :fn-slot-version])]
    (is (= {:member member :stamp event} retirement))
    (is (= copy earlier))
    (is (= (:created-at writer) (:deleted-at retired) (:created-at retired)))
    (is (= member-id (:fn-slot-id retired)))
    (is (= [member] (get-in plan [:additions :fn-slot])))
    (doseq [changed [(assoc-in ctx [:target :fields nested :name] "other")
                     (assoc-in ctx [:target :fields nested :source-slot-id] alias-id)
                     (assoc-in ctx [:member-events member-id] [copy copy])
                     (assoc-in ctx [:histories :binding (random-uuid)] [{:slot-id alias-id}])
                     (assoc-in ctx [:projected (random-uuid)] [{:projection-path [alias-id]}])
                     (assoc-in ctx [:projected edge 0 :ref-fn-id] (random-uuid))
                     (-> ctx
                         (assoc-in [:histories :binding edge 0 :created-at] (:created-at born))
                         (assoc-in [:projected edge 0 :created-at] (:created-at born)))]]
      (is (nil? (check changed))))))


(deftest sealed-list-label-needs-the-same-constructor-and-all-original-operands
  (let [[owner root id item slot child] (repeatedly 6 random-uuid)
        open {:id (random-uuid) :branch-id root :fn-id owner :binding-id id :slot-id slot
              :list-append true :created-at #inst "2026-01-01"}
        close (assoc open :id (random-uuid) :list-closed true :created-at #inst "2026-01-03")
        operand {:id (random-uuid) :branch-id root :item-id item :binding-id id :created-at #inst "2026-01-02"}
        emit #(assoc (migration/path-binding {} % true) :expression-kind "ref" :ref-fn-id child)
        frame [{:id owner} [] [] [{:id id :list-append true :list-closed true}] [{:id item :binding-id id}]]
        ctx {:root root :target {:by-id {id {:ref-fn-id child}}}
             :histories {:binding {id [close open]} :item {item [operand]}}
             :installed {owner frame} :original {owner frame} :projected {id [(emit close) (emit open)]}}
        check #(#'frames/label-step % id)]
    (is (= (emit open) (check ctx)))
    (doseq [changed [(assoc-in ctx [:histories :item item 0 :created-at] (:created-at close))
                     (assoc-in ctx [:histories :binding id 0 :value-present] true)
                     (assoc-in ctx [:projected id 1 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:original owner 4] [])
                     (assoc-in ctx [:histories :item item] [])]]
      (is (nil? (check changed))))))


(deftest recovered-labels-allow-only-verified-omission-defaults
  (let [[owner member] (repeatedly 2 random-uuid)
        frame {:owner owner :defaults {member {:input-default {:value nil}}}}
        labels [{:public-root true :public-name "handler"}]
        accepted {:match :ordered :frame (assoc frame :routes labels)}
        classify (fn [proposal checked]
                   (let [index (#'frames/default-labels {owner proposal} #{} #{owner} {owner checked})]
                     (#'frames/label-frame? (index owner))))]
    (is (classify frame accepted))
    (is (not (classify frame (assoc accepted :match :named))))
    (is (not (classify frame (assoc-in accepted [:frame :routes] []))))
    (is (not (classify frame (assoc-in accepted [:frame :routes 0 :expression-kind] "projection"))))
    (is (not (classify (assoc-in frame [:defaults member :slot-id] (random-uuid)) accepted)))
    (is (not (classify (assoc frame :edits {(random-uuid) {:target-path [(random-uuid)]}}) accepted)))))


(deftest unary-delegate-requires-an-existing-callback-and-whole-calls
  (let [[owner alias-id input result root type-id reader direct edge] (repeatedly 9 random-uuid)
        invoke (ids/fn-id "core.system" :invoke)
        func (ids/slot-id invoke :func)
        arg (ids/slot-id invoke :arg)
        declaration {:id owner :name "delegate" :namespace-id "example"}
        parameter {:id alias-id :name "next" :required false}
        field {:name "request" :type-fn-id input}
        exposed (assoc field :required true)
        callback [:fn {:arg [:graphden.input/nominal (str input)]} [:graphden.input/nominal (str result)]]
        blank {:id direct :fn-id owner :slot-id func :value-present false}
        reference {:id edge :fn-id owner :slot-id arg :value-present false :ref-fn-id reader}
        holder [{:id reader :parent-ids [(ids/fn-id "core.logic" :const)]} [] [field] [] []]
        local [(assoc declaration :parent-ids [invoke]) [{:slot-id alias-id}]
               [(assoc parameter :source-slot-id func)] [blank reference] []]
        current [(assoc declaration :parent-ids [] :return-type-fn-id result) [] [parameter exposed] [] []]
        stamp {:id (random-uuid) :branch-id root :created-at #inst "2026-01-02"}
        event (assoc (merge reference stamp) :binding-id edge)
        index {:fns {type-id {:constraint callback}} :by-id {edge (migration/path-binding {} reference false)}}
        ctx {:root root :target index :stock index :projected {edge [(migration/path-binding {} event true)]}
             :histories {:fn {type-id [(assoc stamp :id (random-uuid))]}
                         :binding {direct [(assoc stamp :id (random-uuid))] edge [event]}}
             :installed {owner local reader holder} :original {owner current reader holder}}
        trusted {owner {:signature {:namespace "example" :name :delegate :args {:next :any :request {:name :text}}}}}
        check #(delegates/evidence % owner trusted)]
    (is (= {:writer direct :parameter alias-id :type-id type-id} (check ctx)))
    (doseq [changed [(assoc-in ctx [:target :fns (random-uuid) :constraint] callback)
                     (assoc-in ctx [:histories :fn type-id 0 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:installed reader 0 :parent-ids] [])
                     (assoc-in ctx [:installed owner 3 0 :value] false)
                     (assoc-in ctx [:stock :fns type-id :constraint] :any)
                     (assoc-in ctx [:projected edge 0 :ref-fn-id] (random-uuid))
                     (-> ctx
                         (assoc-in [:stock :by-id direct] {:id direct :ref-fn-id owner})
                         (assoc-in [:stock :by-id edge :scope-path] [direct]))]]
      (is (nil? (check changed))))))


(deftest new-projection-group-waits-for-the-current-reference
  (let [[root owner input edge slot alias-id field child] (repeatedly 8 random-uuid)
        before {:id (random-uuid) :branch-id root :binding-id edge :fn-id owner :slot-id slot
                :created-at #inst "2026-01-02" :ref-fn-id (random-uuid)}
        after (assoc before :id (random-uuid) :created-at #inst "2026-01-04" :ref-fn-id child)
        emit #(migration/path-binding {} % true)
        current (assoc (dissoc after :binding-id :branch-id :created-at) :id edge)
        frame [{:id owner} [] [] [current]]
        ctx {:root root :target {:by-id {edge current}} :projected {edge [(emit after) (emit before)]}
             :histories {:binding {edge [before after]}} :current-projections? true
             :installed {owner frame} :original {owner frame}}
        route {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [field] :value-present false
               :expression-kind "projection" :projection-scope-path [] :projection-path [alias-id]}
        member {:id (random-uuid) :fn-id input :slot-id alias-id :position 0}
        check #(#'frames/current-step %1 [%2] edge)
        latest (check ctx route)
        births (#'frames/current-births [member] [route] [latest before])
        result (#'frames/install {:additions {:fn-slot-version [] :input-binding-version []}}
                                 {:members [member] :routes [route] :events [before]
                                  :steps {edge latest} :births births})]
    (let [row (assoc (dissoc (emit after) :input-binding-id :created-at :branch-id) :id edge)
          pinned (-> ctx (assoc-in [:target :by-id edge] row) (assoc-in [:stock :by-id edge] row))
          label (-> route (dissoc :expression-kind :projection-path :projection-scope-path)
                    (assoc :public-root true :public-name "parsed"))
          read-label #(#'frames/current-label-step %1 [%2] edge)]
      (let [source (assoc-in pinned [:histories :fn owner]
                             [{:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"}])
            copy (assoc route :public-root true :scope-path [(random-uuid)]
                        :projection-scope-path [edge] :projection-path [field])
            candidate {:owner owner :routes [route] :events [latest]}
            shared #(#'frames/shared-label-event %1 %2 [label %3])]
        (is (= latest (shared source candidate copy)))
        (let [caller (random-uuid)
              first-edge (random-uuid)
              public {:owner caller :events [before]}
              nested (assoc label :fn-id caller :scope-path [first-edge edge])
              linked (assoc copy :fn-id caller :projection-scope-path [first-edge edge])
              check #(#'frames/shared-label-event %1 %2 [nested linked])]
          (is (= latest (check source public)))
          (is (nil? (check source (assoc public :edits {edge {}}))))
          (is (nil? (check (assoc-in source [:projected first-edge] [before after]) public))))
        (is (nil? (shared source candidate (assoc copy :projection-path [slot]))))
        (is (nil? (shared source (assoc candidate :events [before]) copy)))
        (is (nil? (shared (update-in source [:projected edge] pop) candidate copy))))
      (is (= (emit after) (read-label pinned label)))
      (let [sibling (assoc route :scope-path [(random-uuid)])
            check-group #(#'frames/current-label-step pinned [label %] edge)]
        (is (= latest (check-group sibling)))
        (is (nil? (check-group route)))
        (is (nil? (check-group (assoc sibling :projection-scope-path [edge])))))
      (is (nil? (read-label pinned route)))
      (is (nil? (read-label (update-in pinned [:projected edge] pop) label)))
      (is (nil? (read-label (assoc-in pinned [:stock :by-id edge :target-path] [(random-uuid)]) label)))
      (is (nil? (read-label pinned (assoc label :scope-path [(random-uuid)])))))
    (is (= (emit after) latest))
    (is (= {alias-id latest} births))
    (is (= (:created-at after)
           (get-in result [:additions :fn-slot-version 0 :created-at])
           (get-in result [:additions :input-binding-version 0 :created-at])))
    (doseq [changed [(dissoc ctx :current-projections?)
                     (assoc-in ctx [:original owner 3 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:projected edge 0 :target-path] [(random-uuid)])
                     (assoc-in ctx [:projected edge 1 :deleted-at] (:created-at after))]]
      (is (nil? (check changed route))))
    (is (nil? (check ctx (assoc route :projection-scope-path [edge]))))
    (is (nil? (check ctx (assoc route :type-override-fn-id (random-uuid)))))))


(deftest native-port-retirement-preserves-the-inherited-version-until-replacement
  (let [[owner parent root type-id] (repeatedly 4 random-uuid)
        input (migration/derived-id :input-type owner)
        physical (ids/slot-id parent :method)
        local (ids/slot-id owner :method)
        field {:id physical :name "method" :type-fn-id type-id :required true}
        alias-field (assoc field :id local :source-slot-id physical :type-fn-id (random-uuid))
        original (fn [id slot] {:id (ids/fn-slot-id id slot) :fn-id id :slot-id slot :position 0})
        native (original parent physical)
        alias-member (original owner local)
        f {:id owner :parent-ids [parent] :input-type-fn-id input}
        copy (migration/input-membership-record f native)
        port (migration/input-membership-record f alias-member)
        stamp (fn [member at]
                (assoc member :id (random-uuid) :branch-id root :fn-slot-id (:id member) :created-at at))
        early (stamp native #inst "2026-01-01")
        later (stamp alias-member #inst "2026-01-03")
        emitted (fn [event member]
                  (assoc event :fn-id input :fn-slot-id (:id member)
                         :id (migration/derived-id :membership-version owner (:id event))))
        parent-frame [{:id parent} [native] [field] [] []]
        installed {owner [f [alias-member] [alias-field] [] []] parent parent-frame}
        target {:bindings {} :fns {owner f input {:id input}} :fields {physical field local alias-field}
                :members {input [copy port]}}
        ctx {:root root :target target :stock (assoc-in target [:members input] [port])
             :original installed :installed installed
             :memberships {(:id copy) native (:id port) alias-member}
             :member-events {(:id copy) [(emitted early copy)] (:id port) [(emitted later port)]}
             :histories {:fn {owner [{:fn-id owner :id (random-uuid) :branch-id root :created-at #inst "2026-01-02"}]
                              parent [{:fn-id parent :id (random-uuid) :branch-id root :created-at #inst "2025-12-31"}]}
                         :fn-slot {(:id native) [early] (:id alias-member) [later]}}}
        trusted {parent {:signature {:physical-abi {:arguments {:method {:field-id physical :type-id type-id :required true}}}}}}
        check #(#'frames/replaced-native-port % trusted owner)
        frame (check ctx)
        before (emitted early copy)
        result (#'frames/install {:additions {:fn-slot-version [before]}} frame)
        [saved retired] (get-in result [:additions :fn-slot-version])]
    (is (= local (get-in frame [:retirement :replacement])))
    (is (= before saved))
    (is (= (:id copy) (:fn-slot-id retired)))
    (is (= (:created-at later) (:created-at retired) (:deleted-at retired)))
    (is (= [port] (get-in (#'frames/add-frame target frame) [:members input])))
    (doseq [changed [(assoc-in ctx [:member-events (:id port) 0 :position] 1)
                     (assoc-in ctx [:histories :binding (random-uuid)] [{:fn-id owner :slot-id physical}])
                     (assoc-in ctx [:histories :fn-slot (:id native) 0 :deleted-at] (:created-at later))
                     (assoc-in ctx [:histories :fn owner 0 :created-at] #inst "2026-01-04")
                     (assoc-in ctx [:histories :fn parent 0 :created-at] #inst "2026-01-02")
                     (assoc-in ctx [:original parent 0 :name] "other")
                     (assoc-in ctx [:target :fields local :source-slot-id] (random-uuid))
                     (assoc-in ctx [:target :fields physical :type-fn-id] (random-uuid))
                     (assoc-in ctx [:stock :members input] [copy port])]]
      (is (nil? (check changed))))))


(deftest inherited-aliases-can-still-require-public-reader-projections
  (let [[owner root a b field donor] (repeatedly 6 random-uuid)
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        label {:id (random-uuid) :fn-id owner :scope-path [a] :target-path [donor]
               :public-name "key" :public-root true :value-present false}
        reader {:id (random-uuid) :fn-id owner :scope-path [b] :target-path [field]
                :projection-scope-path [a] :projection-path [donor] :public-root true
                :expression-kind "projection" :value-present false}
        target {:fns {owner {:id owner}} :bindings {} :members {} :fields {}}
        ctx {:target target :stock target :installed {}}
        issue {:id owner :code :rename-projection-required}
        proposal {:match :ordered :frame {:owner owner :routes [label reader] :events [event] :steps {a event b event}}}
        replay (fn [match result]
                 (with-redefs-fn {#'frames/inherited-aliases? (constantly true)
                                  #'frames/checked-inputs (constantly match)
                                  #'frames/public-only (constantly result)}
                   #(#'frames/replay-frames ctx {:exceptions [issue] :additions {:input-binding []}} {} {})))
        restored (replay nil proposal)]
    (is (empty? (:exceptions restored)))
    (is (= [label reader] (get-in restored [:additions :input-binding])))
    (is (= [issue] (:exceptions (replay nil nil))))
    (is (= {:input-binding []} (:additions (replay :ordered proposal))))))


(deftest installed-reader-requires-the-unchanged-list-and-earlier-reference-chain
  (let [[root edge item next-edge target] (repeatedly 5 random-uuid)
        via [edge item next-edge]
        step (fn [id]
               {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"
                :input-binding-id id :expression-kind "ref" :ref-fn-id target})
        projected (into {} (map #(vector % [(step %)])) via)
        birth (assoc (first (projected item)) :binding-id edge :item-id item)
        ctx {:root root :list-paths (delay {item {:path [edge item]}})
             :projected projected :histories {:item {item [birth]}}}
        check #(#'frames/installed-reader? % {:created-at #inst "2026-01-02"} via)]
    (is (check ctx))
    (doseq [changed [(assoc ctx :list-paths (delay {item {:path [next-edge item]}}))
                     (assoc-in ctx [:histories :item item 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:histories :item item 0 :binding-id] next-edge)
                     (assoc-in ctx [:projected next-edge 0 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:projected item 0 :branch-id] (random-uuid))
                     (update-in ctx [:projected edge] conj (step edge))]]
      (is (not (check changed))))))


(deftest unchanged-optional-field-needs-a-published-restoration
  (let [[root original] (repeatedly 2 random-uuid)
        owner (ids/fn-id "app.common.tests" :_anon-a2bb56dac96e0ebf)
        slot (ids/slot-id owner :route)
        domain (ids/primitive-fn-id :sequence)
        field {:id slot :type-fn-id domain :required false
               :source-slot-id (ids/slot-id (ids/fn-id "core.collections" :rest) :coll)}
        source {:branch-id root :fn-id owner :fn-slot-id original :slot-id slot :position 1
                :id (random-uuid) :created-at #inst "2026-01-01"}
        input (migration/derived-id :input-type owner)
        member (migration/derived-id :membership owner original)
        row {:id member :fn-id input :slot-id slot :position 1}
        event (assoc source :id (migration/derived-id :membership-version owner (:id source))
                     :fn-slot-id member :fn-id input)
        ctx {:root root :target {:fields {slot field}} :member-events {member [event]}
             :histories {:fn-slot {original [source]}} :memberships {member {:id original :fn-id owner}}}
        entry [(str slot) (str domain) (str member) 1 [:graphden.input/field-abi-revision-v1 (str slot)]]
        declared {:constraint [:graphden.input/field-types-v1 [entry]]}
        edit {:input-default {:value nil}}
        check #(#'frames/omitted-nil % owner declared row (merge row edit))]
    (is (= [member edit] (check ctx)))
    (is (nil? (check (assoc-in ctx [:target :fields slot :required] true))))
    (is (nil? (check (assoc-in ctx [:target :fields slot :source-slot-id] (random-uuid)))))))


(deftest nested-operand-requires-the-installed-list-and-both-reference-versions
  (let [[root owner edge builder item reader field] (repeatedly 7 random-uuid)
        birth {:id (random-uuid) :branch-id root :binding-id edge :fn-id owner :created-at #inst "2026-01-01"}
        before {:id (random-uuid) :branch-id root :item-id item :binding-id edge
                :created-at #inst "2026-01-02" :ref-fn-id (random-uuid)}
        after (assoc before :id (random-uuid) :created-at #inst "2026-01-03" :ref-fn-id (random-uuid))
        emit #(-> % (dissoc :item-id :binding-id)
                  (assoc :fn-id builder :input-binding-id item :expression-kind "ref" :value-present false :scope-path [] :target-path [field]))
        current {:id item :binding-id edge :ref-fn-id (:ref-fn-id after)}
        frame [{:id owner} [] [] [{:id edge :fn-id owner}] [current]]
        ctx {:root root :target {:by-id {item (assoc current :fn-id builder) edge {:ref-fn-id builder}}}
             :histories {:binding {edge [birth]} :item {item [after before]}}
             :projected {item [(emit before) (emit after)]} :current-projections? true
             :installed {owner frame} :original {owner frame}}
        route {:id (random-uuid) :fn-id reader :scope-path [edge item] :target-path [field] :value-present false
               :expression-kind "projection" :projection-scope-path [] :projection-path [(random-uuid)]}
        check #(#'frames/current-step %1 [%2] item)
        paths (fn [ctx row] @(:list-paths (#'frames/current-reader-paths (assoc ctx :list-paths (delay {})) [row])))]
    (is (= {item {:path [edge item]}} (paths ctx route)))
    (is (empty? (paths ctx (assoc route :scope-path [item]))))
    (is (empty? (paths (update-in ctx [:projected item] pop) route)))
    (let [row (assoc (dissoc (emit after) :input-binding-id :created-at :branch-id) :id item)
          pinned (-> ctx (assoc-in [:target :by-id item] row) (assoc-in [:stock :by-id item] row))
          label (-> route (dissoc :expression-kind :projection-path :projection-scope-path)
                    (assoc :public-root true :public-name "parsed"))
          read-label #(#'frames/current-label-step %1 [%2] item)]
      (is (= (emit after) (read-label pinned label)))
      (let [sibling (assoc route :scope-path [edge (random-uuid)])
            check-group #(#'frames/current-label-step pinned [label %] item)]
        (is (= (emit after) (check-group sibling)))
        (is (nil? (check-group route)))
        (is (nil? (check-group (assoc sibling :projection-scope-path [edge item])))))
      (is (nil? (read-label pinned route)))
      (is (nil? (read-label (update-in pinned [:projected item] pop) label)))
      (is (nil? (read-label (assoc-in pinned [:stock :by-id item :target-path] [(random-uuid)]) label)))
      (is (nil? (read-label pinned (assoc label :scope-path [(random-uuid)])))))
    (is (= (emit after) (check ctx route)))
    (is (nil? (check ctx (assoc route :scope-path [item]))))
    (doseq [changed [(dissoc ctx :current-projections?)
                     (assoc-in ctx [:original owner 4 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:target :by-id edge :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:projected item 0 :created-at] #inst "2025-01-01")
                     (update-in ctx [:histories :binding edge] conj birth)]]
      (is (nil? (check changed route))))))


(deftest published-sequence-annotation-can-accompany-root-labels
  (let [[owner binding slot] (repeatedly 3 random-uuid)
        physical (ids/primitive-fn-id :sequence)
        domain [(str owner) (str binding) [] [(str slot)] (str physical) [:list :text] (apply str (repeat 64 "a"))]
        proof [:graphden.input/binding-types-v1 [] [domain]]
        frame {:constraint proof :routes [{:public-root true :public-name "attrs"}]}
        row {:id binding :fn-id owner :scope-path [] :target-path [slot]
             :value-present false :type-override-fn-id physical}
        trial {:by-id {binding row} :bindings {owner [row]}}
        check #(#'frames/public-owners %1 {owner %2} #{} #{owner} {owner :ordered})]
    (is (= #{owner} (check trial frame)))
    (let [unlabelled (assoc frame :routes [])]
      (is (= #{owner} (check trial unlabelled)))
      (is (empty? (check trial (dissoc unlabelled :constraint))))
      (is (empty? (check trial (assoc unlabelled :members [{:slot-id slot}]))))
      (is (empty? (check trial (assoc unlabelled :request {:field slot}))))
      (is (empty? (#'frames/public-owners trial {owner unlabelled} #{} #{owner} {owner :named}))))
    (is (empty? (#'frames/public-owners trial {owner frame} #{owner} #{owner} {owner :ordered})))
    (is (empty? (#'frames/public-owners trial {owner frame} #{} #{owner} {owner :named})))
    (doseq [changed [(assoc-in frame [:constraint 2 0 0] (str (random-uuid)))
                     (assoc-in frame [:constraint 2 0 5] [:map :text :int])
                     (assoc-in frame [:constraint 2 0 3] [(str (random-uuid))])
                     (update-in frame [:constraint 2] conj domain)
                     (assoc frame :edits {binding {}})]]
      (is (empty? (check trial changed))))
    (doseq [changed [(assoc row :type-override-fn-id (random-uuid))
                     (assoc row :expression-kind "ref" :ref-fn-id (random-uuid))
                     (assoc row :value-present true)
                     (assoc row :scope-path [(random-uuid)])]]
      (is (empty? (check (assoc-in trial [:by-id binding] changed) frame))))))


(deftest shared-reference-requires-every-original-reader-and-an-existing-hidden-route
  (let [[owner target writer slot alias-id left right list-id] (repeatedly 8 random-uuid)
        source [[owner []] [slot]]
        hidden [[owner [left]] [slot]]
        visible [[owner [list-id right]] [alias-id]]
        path [:clauses :parsed]
        row {:id writer :target-path [slot] :scope-path [] :expression-kind "ref" :ref-fn-id target}
        trial {:fields {slot {:name "parsed"}} :bindings {owner [row]}}
        ctx {:graph {:binding-by-fn-slot {[owner slot] row}} :list-paths (delay {right {:path [list-id right]}})}
        analysis {:status :checked :hidden-input-addresses #{hidden}
                  :input-routes [{:from hidden :source source :role :dependency-input}]
                  :public-input {:routes {path {:kind :input-field :address visible :whole-bindable? true}}}}
        trace {:complete? true :readers-by-origin {{:binding-id writer} [{:uses [left] :slot-id slot}
                                                                         {:uses [right] :slot-id alias-id}]}}
        check (fn [a t]
                (with-redefs [routes/reference-reader-index (constantly t)]
                  (#'frames/shared-reference-readers ctx trial owner a slot)))
        [reader & more] (check analysis trace)]
    (is (empty? more))
    (is (= [[list-id right] [alias-id] [] [slot]]
           (mapv reader [:scope-path :target-path :projection-scope-path :projection-path])))
    (doseq [changed [(dissoc analysis :hidden-input-addresses)
                     (assoc-in analysis [:input-routes 0 :role] :callback)
                     (assoc-in analysis [:public-input :routes path :whole-bindable?] false)
                     (assoc-in analysis [:public-input :routes path :address] [[owner [right]] [alias-id]])]]
      (is (nil? (check changed trace))))
    (doseq [changed [(assoc trace :complete? false)
                     (update-in trace [:readers-by-origin {:binding-id writer}] pop)
                     (update-in trace [:readers-by-origin {:binding-id writer}] conj {:uses [left] :slot-id alias-id})
                     (assoc-in trace [:readers-by-origin {:binding-id writer} 0 :callbacks] [target])]]
      (is (nil? (check analysis changed))))))


(deftest gradual-conditional-with-a-nil-arm-needs-a-nullable-consumer
  (let [[owner edge slot branch] (repeatedly 4 random-uuid)
        root [[owner []] [slot]]
        address [[owner [edge]] [branch]]
        analysis {:scopes {[] {:bindings {root {:binding-id edge :expected-type :text
                                                :reference {:mode :value :actual-type :any}}}}
                           [edge] {:signature-source {:base-fn-id (ids/fn-id "core.logic" :if)
                                                      :argument-paths {:else [branch]}}
                                   :bindings {address {:expression {:kind :value :value nil}}}}}}
        check #'frames/rejects-nil-branch?]
    (is (check analysis))
    (is (check (assoc-in analysis [:scopes [] :bindings root :reference :actual-type] [:union :text :null])))
    (is (not (check (assoc-in analysis [:scopes [] :bindings root :expected-type] [:union :text :null]))))
    (is (not (check (assoc-in analysis [:scopes [edge] :bindings address :expression :value] "ok"))))
    (is (not (check (assoc-in analysis [:scopes [edge] :signature-source :argument-paths] {:test [branch]}))))))


(deftest request-forwarding-depends-on-both-original-writers
  (let [[owner input slot child edge root] (repeatedly 6 random-uuid)
        row {:id owner :input-type-fn-id input}
        birth {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"}
        original {:id (random-uuid) :binding-id edge :branch-id root :fn-id owner :slot-id slot
                  :ref-fn-id child :value-present false :created-at #inst "2026-01-02"}
        event (migration/path-binding {} original true)
        writer {:id edge :fn-id owner :scope-path [] :target-path [slot] :expression-kind "ref"
                :value-present false :ref-fn-id child}
        stamp {:id (random-uuid) :created-at #inst "2026-01-03"}
        request (:field (query/request-port child (random-uuid) [] (random-uuid)))
        source (:id request)
        direct {child {:request {:field request :event stamp}}}
        local {:fns {owner row input {:id input}} :bindings {owner [writer]} :by-id {edge writer}}
        installed {owner [{:id owner :name "wrapper"} [] [] [] []]}]
    (doseq [shared? [false true]]
      (let [field (if shared? source (migration/derived-id :archived-request-field owner))
            member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position 0 :input-default {:value nil}}
            reader {:id (migration/derived-id :archived-request-relay owner [edge] [source])
                    :fn-id owner :scope-path [edge] :target-path [source] :expression-kind "projection"
                    :projection-scope-path [] :projection-path [field] :value-present false}
            package (-> local (assoc-in [:members input] [member]) (assoc-in [:fields field] (assoc request :id field))
                        (update-in [:bindings owner] conj reader))
            ctx {:stock package :target local :original installed :installed installed :root root
                 :histories {:fn {owner [birth]} :binding {edge [original]}} :projected {edge [event]}
                 :origins {[[owner []] [slot]] edge} :member-events {}}
            propose (fn [context deps names]
                      (with-redefs [surface/surface-names (constantly {:names names})]
                        (#'frames/request-reader context deps owner)))
            frame (propose ctx direct [:request])
            installed-rows (:additions (#'frames/install {:additions {:fn-slot-version [] :input-binding-version []}} frame))]
        (is (= [member] (:members frame)))
        (is (= [reader] (:routes frame)))
        (is (= (not shared?) (contains? (:slots frame) field)))
        (is (= (:created-at stamp) (get-in installed-rows [:fn-slot-version 0 :created-at])
               (get-in installed-rows [:input-binding-version 0 :created-at])))
        (is (nil? (propose ctx {} [:request])))
        (is (nil? (propose ctx direct [:request :extra])))
        (doseq [change [(assoc ctx :origins {})
                        (assoc-in ctx [:stock :members input 0 :input-default] {:value {}})
                        (assoc-in ctx [:stock :fields field :required] true)
                        (assoc-in ctx [:stock :bindings owner 1 :target-path] [slot])
                        (assoc-in ctx [:stock :bindings owner 1 :scope-path] [edge edge])
                        (assoc-in ctx [:target :by-id edge :ref-fn-id] owner)
                        (assoc-in ctx [:projected edge 0 :author-label] "changed")
                        (assoc-in ctx [:member-events (:id member)] [birth])]]
          (is (nil? (propose change direct [:request]))))))))


(deftest implicit-input-borrows-only-a-default-from-the-same-change
  (let [[root owner] (repeatedly 2 random-uuid)
        parent (ids/fn-id "app.common.tests" :_anon-a2bb56dac96e0ebf)
        slot (ids/slot-id parent :route)
        domain (ids/primitive-fn-id :sequence)
        field {:id slot :type-fn-id domain :required false
               :source-slot-id (ids/slot-id (ids/fn-id "core.collections" :rest) :coll)}
        origin (ids/fn-slot-id parent slot)
        copy (migration/derived-id :membership parent origin)
        member (migration/derived-id :implicit-input-member owner slot)
        input (migration/derived-id :input-type parent)
        stamp {:branch-id root :change-id (random-uuid) :change-revision 7 :created-at #inst "2026-01-01"}
        birth (assoc stamp :id (random-uuid) :fn-id owner)
        source (assoc stamp :id (random-uuid) :fn-slot-id origin :fn-id parent :slot-id slot :position 1)
        edit {:input-default {:value nil}}
        original (merge edit {:id copy :fn-id input :slot-id slot :position 1})
        copied (merge source edit {:id (migration/derived-id :membership-version parent (:id source))
                                   :fn-id input :fn-slot-id copy})
        row {:id member :fn-id (migration/derived-id :input-type owner) :slot-id slot :position 4}
        event (merge row stamp {:id (migration/derived-id :lexical-version member (:id birth)) :fn-slot-id member})
        descriptor (fn [id position]
                     {:constraint [:graphden.input/field-types-v1
                                   [[(str slot) (str domain) (str id) position
                                     [:graphden.input/field-abi-revision-v1 (str slot)]]]]})
        ctx {:root root :graph {:fn-by-slot {slot parent}}
             :histories {:fn {owner [birth]} :fn-slot {origin [source]}}
             :target {:members {input [original]} :fields {slot field} :fns {input (descriptor copy 1)}}
             :member-events {member [event] copy [copied]}}
        check #(#'frames/implicit-default % owner (descriptor member 4) row (merge row edit))]
    (is (= [member edit] (check ctx)))
    (let [fresh (update ctx :member-events dissoc member)
          later #inst "2026-01-03"
          proposal #(#'frames/added-default % owner (descriptor member 4) (merge row edit))]
      (is (= [slot source] (proposal fresh)))
      (is (= [slot (assoc birth :created-at later)]
             (proposal (assoc-in fresh [:histories :fn owner 0 :created-at] later))))
      (is (= [slot (assoc source :created-at later)]
             (proposal (-> fresh
                           (assoc-in [:histories :fn-slot origin 0 :created-at] later)
                           (assoc-in [:member-events copy 0 :created-at] later)))))
      (is (nil? (proposal ctx)))
      (is (nil? (proposal (assoc-in fresh [:histories :fn owner 0 :change-revision] 8))))
      (is (nil? (proposal (assoc-in fresh [:member-events copy 0 :position] 3)))))
    (doseq [[path value] [[[:histories :fn owner 0 :change-revision] 8]
                          [[:histories :fn-slot origin 0 :branch-id] (random-uuid)]
                          [[:member-events member 0 :fn-slot-id] copy]
                          [[:member-events member 0 :position] 3]
                          [[:member-events copy 0 :input-default] nil]
                          [[:member-events copy] [copied copied]]
                          [[:target :members input 0 :input-default] nil]
                          [[:target :fns input] (descriptor copy 2)]
                          [[:target :fields slot :required] true]
                          [[:memberships member] {:id origin}]]]
      (is (nil? (check (assoc-in ctx path value))) (str path)))))


(deftest inherited-reads-follow-only-the-supplied-field-across-calls
  (let [[owner first-call second-call property port native] (repeatedly 6 random-uuid)
        root [[owner []] [property]]
        relay [[owner [first-call]] [port]]
        leaf [[owner [first-call second-call]] [property]]
        other [[owner [second-call]] [port]]
        projections [{:from relay :source root}
                     {:from leaf :source relay}
                     {:from [(first leaf) [native]] :source leaf}
                     {:from other :source root}]
        read-ports #(#'frames/projection-leaves owner [property] %)]
    (is (= #{{:scope-path [first-call second-call] :target-path [property]}
             {:scope-path [second-call] :target-path [port]}}
           (set (read-ports projections))))
    (is (empty? (read-ports (drop 1 (butlast projections)))))
    (doseq [changed [(conj projections {:from root :source leaf})
                     (conj projections {:from leaf :source root})
                     (assoc-in projections [1 :from 0 0] (random-uuid))
                     (assoc-in projections [1 :from 1] [property port])]]
      (is (nil? (read-ports changed))))))


(deftest retained-call-ids-follow-both-scopes-only-with-unchanged-history
  (let [[owner root ref-id slot other reader] (repeatedly 6 random-uuid)
        id (ids/binding-id owner slot)
        pinned (ids/binding-id owner other)
        binding {:id id :slot-id slot :fn-id owner :ref-fn-id ref-id :value-present false}
        approved (assoc binding :id pinned :slot-id other)
        writer (assoc (migration/path-binding {} binding false) :target-path [other])
        source (assoc binding :binding-id id :id (random-uuid) :branch-id root :created-at #inst "2026-01-02")
        event (assoc (migration/path-binding {} source true) :target-path [other])
        route {:id reader :fn-id owner :scope-path [reader pinned] :projection-scope-path [pinned]}
        ctx {:root root :origins {[[owner []] [other]] id}
             :graph {:slot-map {slot {:name "xs"} other {:name "xs"}}}
             :installed {owner [{} [] [] [binding] []]} :original {owner [{} [] [] [approved] []]}
             :histories {:binding {id [source]}} :projected {id [event]}
             :stock {:by-id {pinned (assoc writer :id pinned) reader route}}
             :target {:by-id {id writer}}}
        aligned (#'frames/align-references ctx)]
    (is (= (:target ctx) (:target aligned)))
    (is (= (:projected ctx) (:projected aligned)))
    (is (= writer (get-in aligned [:stock :by-id id])))
    (is (= (assoc route :scope-path [reader id] :projection-scope-path [id])
           (get-in aligned [:stock :by-id reader])))
    (is (nil? (get-in aligned [:stock :by-id pinned])))
    (doseq [bad [(assoc-in ctx [:histories :binding pinned] [source])
                 (assoc-in ctx [:histories :binding id] [source source])
                 (assoc-in ctx [:projected id 0 :created-at] #inst "2026-02-01")
                 (assoc-in ctx [:graph :slot-map other :name] "items")
                 (assoc-in ctx [:original owner 0 :description-changed] true)
                 (assoc-in ctx [:target :by-id id :ref-fn-id] (random-uuid))
                 (assoc ctx :origins {})
                 (let [extra (random-uuid)]
                   (assoc-in ctx [:stock :by-id extra] (assoc writer :id extra)))]]
      (is (= bad (#'frames/align-references bad))))))


(deftest local-literal-must-close-the-proven-inherited-source
  (let [[parent child input alias-id slot edge id] (repeatedly 7 random-uuid)
        writer {:id id :fn-id child :slot-id slot :value-present true :value false}
        owner {:id child :parent-ids [parent]}
        ctx {:installed {child [owner [] [] [writer] []]}
             :versioned #{parent} :origins {[[child []] [slot]] id}
             :graph {:slot-map {alias-id {:id alias-id :source-slot-id slot} slot {:id slot}}}}
        edit {:expression-kind "projection" :target-path [alias-id]
              :projection-path [slot] :projection-scope-path []}
        frames {parent {:edits {edge edit}}}
        trial {:fns {child (assoc owner :input-type-fn-id input)}
               :members {input [{:slot-id slot} {:slot-id alias-id}]}
               :bindings {parent [(assoc edit :id edge :scope-path [])]
                          child [(migration/path-binding {} writer false)]}}
        check #(#'frames/literal-child? %1 %2 frames child)]
    (is (check ctx trial))
    (is (not (#'frames/literal-child? ctx trial {} child)))
    (doseq [changed [(update ctx :versioned conj child)
                     (assoc-in ctx [:installed child 0 :branch-local?] true)
                     (assoc-in ctx [:original child] [owner])
                     (assoc-in ctx [:projected id] [{}])
                     (assoc-in ctx [:origins [[child []] [slot]]] (random-uuid))
                     (assoc-in ctx [:graph :slot-map alias-id :source-slot-id] (random-uuid))]]
      (is (not (check changed trial))))
    (doseq [changed [(assoc-in trial [:bindings child 0 :value] nil)
                     (assoc-in trial [:bindings parent 0 :projection-path] [alias-id])
                     (assoc-in trial [:members input] [{:slot-id slot}])
                     (assoc-in trial [:fns child :parent-ids] [(random-uuid)])]]
      (is (not (check ctx changed))))))


(deftest opaque-delegate-domain-starts-at-the-guarded-writer
  (let [owner (ids/fn-id "web.reitit" :proceed)
        input (migration/derived-id :input-type owner)
        parameter (ids/slot-id owner :next-handler)
        func (ids/slot-id (ids/fn-id "core.system" :invoke) :func)
        writer (ids/binding-id owner func)
        root (random-uuid)
        field {:id parameter :source-slot-id func :required false
               :type-fn-id (records/resolve-type-ref '[:fn {:arg a} b] {})}
        original (ids/fn-slot-id owner parameter)
        copy (migration/derived-id :membership owner original)
        member {:id copy :fn-id input :slot-id parameter :position 0}
        birth {:id (random-uuid) :branch-id root :fn-id input :created-at #inst "2026-01-01"}
        source {:id (random-uuid) :branch-id root :fn-slot-id original :fn-id owner
                :slot-id parameter :position 0 :created-at #inst "2026-01-02"}
        event (assoc source :id (migration/derived-id :membership-version owner (:id source))
                     :fn-slot-id copy :fn-id input)
        call {:id (random-uuid) :branch-id root :fn-id owner :input-binding-id writer :created-at #inst "2026-01-03"}
        ctx {:root root :target {:fields {parameter field} :members {input [member]}}
             :histories {:fn-slot {original [source]}} :memberships {copy {:id original :fn-id owner}}
             :input-events {input [birth]} :member-events {copy [event]} :projected {writer [call]}}
        revision #(#'frames/delegate-revision % owner input writer parameter)
        result (revision ctx)]
    (is (= (:created-at call) (:created-at result)))
    (is (= input (:fn-id result)))
    (is (= result (revision ctx)))
    (is (= copy (:membership-id (first (receipt/entries (:constraint result))))))
    (doseq [changed [(assoc-in ctx [:target :fields parameter :source-slot-id] (random-uuid))
                     (assoc-in ctx [:target :fields parameter :type-fn-id] (random-uuid))
                     (assoc-in ctx [:member-events copy 0 :position] 1)
                     (assoc-in ctx [:projected writer 0 :created-at] #inst "2026-01-01")
                     (assoc-in ctx [:projected writer 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:input-events input 0 :constraint] [:existing])
                     (update-in ctx [:input-events input] conj birth)]]
      (is (nil? (revision changed))))))


(deftest direct-capture-requires-the-archived-callback-and-physical-address
  (let [[owner callback port edge slot] (repeatedly 5 random-uuid)
        source [[owner []] [slot]]
        destination [[owner [edge]] [slot]]
        binding [[owner []] [port]]
        capture {:ext-name :name :via callback :slot-id slot :captured? true :optional? false}
        site {:fn-id callback :slot-id slot :uses [edge] :callbacks [[owner port callback edge]]}
        analysis {:status :checked
                  :public-input {:routes {[:name] {:kind :input-field :address source :type :text :required true :whole-bindable? true}}}
                  :scopes {[] {:fn-id owner
                               :bindings {binding {:binding-id edge :expression {:kind :ref :fn-id callback}
                                                   :reference {:mode :graph-callable :capture-resolved? true}}}}
                           [edge] {:fn-id callback}}
                  :input-routes [{:from destination :source source :role :capture :actual-type :text :required? true}]}
        check (fn [a readers]
                (with-redefs [routes/captured-readers (fn [_ _ _] readers)
                              surface/surface-names (fn [_ _] {:names [] :accepted #{}})]
                  (#'frames/captured-port {} owner [capture] a)))]
    (is (= {slot :name} (check analysis [site])))
    (doseq [changed [(assoc-in analysis [:input-routes 0 :actual-type] :int)
                     (assoc-in analysis [:input-routes 0 :role] :dependency-input)
                     (assoc-in analysis [:input-routes 0 :required?] false)
                     (assoc-in analysis [:input-routes 0 :from] [[owner [(random-uuid)]] [slot]])
                     (assoc-in analysis [:input-routes 0 :source] [[owner []] [(random-uuid)]])
                     (assoc-in analysis [:scopes [] :bindings binding :reference :capture-resolved?] false)
                     (assoc-in analysis [:public-input :routes [:name] :required] false)]]
      (is (nil? (check changed [site]))))
    (doseq [readers [[] [site site] [(assoc-in site [:callbacks 0 1] (random-uuid))]
                     [(assoc site :fn-id (random-uuid))] [(assoc site :uses [])]]]
      (is (nil? (check analysis readers))))))


(deftest shared-port-proves-every-use-and-derives-the-type-from-local-readers
  (let [[owner input a b edge other] (repeatedly 6 random-uuid)
        id (ids/slot-id owner :rows)
        t (ids/primitive-fn-id :sequence)
        field {:id id :name "rows" :required false :type-fn-id t}
        member {:fn-id input :slot-id id :id (ids/fn-slot-id input id) :position 0}
        sites [{:uses [edge] :slot-id a} {:uses [other] :slot-id b}]
        ctx {:graph {} :member-events {} :list-paths (delay {})
             :stock {:members {input [member]} :fields {id field}}
             :target {:fns {owner {:input-type-fn-id input} t {:id t}}
                      :fields {a (assoc field :id a) b (assoc field :id b :type-fn-id (ids/primitive-fn-id :any))}}}
        event {:id edge :created-at #inst "2026-02-01"}
        latest {:id other :created-at #inst "2026-02-02"}
        frame {:members [member] :steps {other latest} :events [event]
               :routes (mapv (fn [{:keys [uses slot-id]}]
                               {:scope-path uses :target-path [slot-id] :expression-kind "projection"
                                :projection-path [id] :projection-scope-path []}) sites)}
        check (fn [context candidate readers]
                (with-redefs [routes/supplied-reader-ownership (fn [_ _ _] {:readers readers})
                              surface/surface-names (fn [_ _] {:names [:rows] :accepted #{:rows}})
                              frames/candidate (fn [augmented _]
                                                 (when (= field (get-in augmented [:target :fields id])) candidate))]
                  (#'frames/shared-port context owner)))]
    (is (= (assoc frame :slots {id field} :births {id latest}) (check ctx frame sites)))
    (doseq [changed [(assoc-in ctx [:target :fields b :type-fn-id] (ids/primitive-fn-id :int))
                     (assoc-in ctx [:target :fields b :required] true)
                     (assoc-in ctx [:target :fields id] field)
                     (assoc-in ctx [:member-events (:id member)] [event])
                     (assoc-in ctx [:stock :fields id :type-fn-id] (ids/primitive-fn-id :int))]]
      (is (nil? (check changed frame sites))))
    (is (nil? (check ctx (assoc-in frame [:routes 0 :target-path] [b]) sites)))
    (is (nil? (check ctx frame (assoc-in sites [1 :callbacks] [[owner b other edge]]))))
    (is (nil? (check ctx frame (conj sites (first sites)))))))


(deftest repeated-captures-share-one-public-field-only-through-checked-projections
  (let [[owner callback port edge slot left right caller] (repeatedly 8 random-uuid)
        source (fn [id] [[owner [id]] [slot]])
        site (fn [id] {:fn-id callback :slot-id slot :uses [id edge] :callbacks [[caller port callback edge]]})
        entry {:ext-name :name :via callback :slot-id slot :captured? true :optional? false}
        field (fn [id] {:kind :input-field :address (source id) :type :text :required true :whole-bindable? true})
        scopes (into {} (mapcat (fn [id]
                                  [[[id] {:fn-id caller
                                          :bindings {[[owner [id]] [port]]
                                                     {:binding-id edge :expression {:kind :ref :fn-id callback}
                                                      :reference {:mode :graph-callable :capture-resolved? true}}}}]
                                   [[id edge] {:fn-id callback}]])) [left right])
        analysis {:status :checked :scopes scopes
                  :public-input {:routes {[:left :name] (field left) [:right :name] (field right)}}
                  :input-routes (mapv (fn [id]
                                        {:from [[owner [id edge]] [slot]] :source (source id)
                                         :role :capture :required? true :actual-type :text}) [left right])}
        check (fn [a]
                (with-redefs [routes/captured-readers (fn [_ _ _] [(site left) (site right)])
                              surface/surface-names (fn [_ _] {:names [] :accepted #{}})]
                  (#'frames/captured-port {} owner [entry] a)))
        [label projection] (#'frames/captured-labels owner (check analysis) analysis)
        named (assoc analysis :public-input {:routes {[:name] (field left)}}
                     :projections [{:from (source right) :source (source left) :actual-type :text}])]
    (is (= {slot :name} (check analysis) (check named)))
    (is (= ["name" [left] [slot]] ((juxt :public-name :scope-path :target-path) label)))
    (is (= ["projection" [right] [slot] [left] [slot]]
           ((juxt :expression-kind :scope-path :target-path :projection-scope-path :projection-path) projection)))
    (is (nil? (check (dissoc named :projections))))
    (is (nil? (check (assoc-in named [:projections 0 :source] (source right)))))
    (is (nil? (check (assoc-in named [:projections 0 :actual-type] :int))))
    (is (nil? (check (assoc-in analysis [:public-input :routes [:right :name] :type] :int))))))


(deftest captured-annotations-need-the-original-writer-version
  (let [[owner slot id root type-id] (repeatedly 5 random-uuid)
        row {:id id :slot-id slot :fn-id owner :value-present false :type-override-fn-id type-id}
        source (assoc row :binding-id id :id (random-uuid) :branch-id root :created-at #inst "2026-03-01")
        address [[owner []] [slot]]
        ctx {:root root :histories {:binding {id [source]}} :origins {address id}
             :projected {id [(migration/path-binding {} source true)]}}
        trial {:by-id {id (migration/path-binding {} row false)}}
        check (fn [c t]
                (with-redefs [frames/checked-analysis (fn [& _] {:public-input {:root {:fields [{:address address}]}}})
                              frames/captured-port (fn [& _] {slot :name})
                              surface/public-free-entries (fn [& _] [])]
                  (#'frames/captured-annotation? c t {} row)))]
    (is (check ctx trial))
    (doseq [changed [(assoc-in ctx [:origins address] (random-uuid))
                     (assoc-in ctx [:histories :binding id 0 :binding-id] (random-uuid))
                     (assoc-in ctx [:histories :binding id 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:projected id 0 :created-at] #inst "2026-03-02")
                     (assoc-in ctx [:projected id 0 :type-override-fn-id] (random-uuid))]]
      (is (not (check changed trial))))
    (is (not (check ctx (assoc-in trial [:by-id id :type-override-fn-id] (random-uuid)))))))


(deftest inherited-default-requires-the-same-original-member-and-parent-receipt
  (let [[root original owner] (repeatedly 3 random-uuid)
        parent (ids/fn-id "app.common.tests" :_anon-a2bb56dac96e0ebf)
        slot (ids/slot-id parent :route)
        domain (ids/primitive-fn-id :sequence)
        field {:id slot :type-fn-id domain :required false
               :source-slot-id (ids/slot-id (ids/fn-id "core.collections" :rest) :coll)}
        source {:branch-id root :fn-id parent :fn-slot-id original :slot-id slot :position 1
                :id (random-uuid) :created-at #inst "2026-01-01"}
        input #(migration/derived-id :input-type %)
        member #(migration/derived-id :membership % original)
        row (fn [id] {:id (member id) :fn-id (input id) :slot-id slot :position 1})
        event #(assoc source :id (migration/derived-id :membership-version % (:id source))
                      :fn-slot-id (member %) :fn-id (input %))
        receipt-for (fn [id]
                      [:graphden.input/field-types-v1
                       [[(str slot) (str domain) (str (member id)) 1 [:graphden.input/field-abi-revision-v1 (str slot)]]]])
        restored {:input-default {:value nil}}
        birth {:id (random-uuid) :fn-id (input owner) :branch-id root :created-at #inst "2026-02-01"}
        child {:id owner :parent-ids [parent] :input-type-fn-id (input owner)}
        descriptor {:id (input owner)}
        ctx {:root root :installed {owner true}
             :target {:fields {slot field}
                      :fns {parent {:input-type-fn-id (input parent)} owner child
                            (input parent) {:constraint (receipt-for parent)} (input owner) descriptor}
                      :members {(input owner) [(row owner)] (input parent) [(merge (row parent) restored)]}}
             :stock {:fns {owner child (input owner) (assoc descriptor :constraint (receipt-for owner))}
                     :members {(input owner) [(merge (row owner) restored)]}}
             :input-events {(input owner) [birth]}
             :member-events {(member owner) [(event owner)] (member parent) [(merge (event parent) restored)]}
             :histories {:fn-slot {original [source]}} :memberships {(member owner) {:id original :fn-id parent}}}
        plan {:exceptions [{:code :cross-reference-input :id (random-uuid)}]
              :additions {:fn [descriptor] :fn-version [birth] :fn-slot [(row owner)] :fn-slot-version [(event owner)]}}
        patched (#'frames/restore-inherited-defaults ctx plan)]
    (is (= (:exceptions plan) (:exceptions patched)))
    (is (= [(merge (row owner) restored)] (get-in patched [:additions :fn-slot])))
    (is (= [(merge (event owner) restored)] (get-in patched [:additions :fn-slot-version])))
    (is (= [(assoc birth :constraint (receipt-for owner))] (get-in patched [:additions :fn-version])))
    (is (= [(assoc descriptor :constraint (receipt-for owner))] (get-in patched [:additions :fn])))
    (is (thrown? clojure.lang.ExceptionInfo
          (#'frames/restore-inherited-defaults
           (update-in ctx [:stock :fns (input owner) :constraint 1] into (second (receipt-for parent))) plan)))
    (doseq [changed [(assoc-in ctx [:member-events (member parent) 0 :id] (random-uuid))
                     (assoc-in ctx [:target :members (input parent) 0 :input-default] nil)
                     (assoc-in ctx [:target :fns (input parent) :constraint] nil)
                     (assoc-in ctx [:stock :fns owner :parent-ids] [])
                     (let [other [(random-uuid)]]
                       (-> ctx
                           (assoc-in [:stock :fns owner :parent-ids] other)
                           (assoc-in [:target :fns owner :parent-ids] other)))
                     (assoc-in ctx [:stock :members (input owner) 0 :input-default] {:value "override"})
                     (update-in ctx [:stock :fns (input owner) :constraint 1] conj
                                (assoc (first (second (receipt-for parent))) 0 (str (random-uuid))))
                     (update-in ctx [:histories :fn-slot original] conj (assoc source :id (random-uuid)))]]
      (is (= plan (#'frames/restore-inherited-defaults changed plan))))))


(deftest a-record-parent-keeps-the-precise-list-domain-on-its-copied-field
  (let [[root owner parent slot origin] (repeatedly 5 random-uuid)
        input (migration/derived-id :input-type owner)
        member (migration/derived-id :membership owner origin)
        domain (ids/primitive-fn-id :sequence)
        receipt-for (fn [id] [:graphden.input/field-types-v1 [[(str slot) (str domain) (str id) 0 [:list :uuid]]]])
        record {:id parent :parent-ids [] :constraint (receipt-for origin)}
        child {:id owner :parent-ids [parent] :input-type-fn-id input}
        row {:id origin :fn-id parent :slot-id slot :position 0}
        copied (assoc row :id member :fn-id input)
        source {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"
                :fn-slot-id origin :fn-id parent :slot-id slot :position 0}
        event (assoc source :id (migration/derived-id :membership-version owner (:id source))
                     :fn-slot-id member :fn-id input)
        ctx {:root root :memberships {member {:id origin :fn-id parent}}
             :histories {:fn-slot {origin [source]}} :member-events {member [event]}
             :input-events {input [{:id (random-uuid) :branch-id root :created-at #inst "2026-01-01" :fn-id input}]}
             :target {:fns {owner child parent record input {:id input}}
                      :fields {slot {:id slot :type-fn-id domain :required true}}
                      :members {parent [row] input [copied]}}
             :stock {:fns {owner child parent record input {:id input :constraint (receipt-for member)}}
                     :members {input [copied]}}}
        check #(#'frames/inherited-contract % owner)]
    (is (= {:owner owner :input input :defaults {} :constraint (receipt-for member)} (check ctx)))
    (doseq [changed [(assoc-in ctx [:target :fns parent :constraint] nil)
                     (assoc-in ctx [:target :members parent 0 :position] 1)
                     (assoc-in ctx [:stock :fns input :constraint 1 0 4] [:list :text])
                     (assoc-in ctx [:stock :fns owner :parent-ids] [(random-uuid)])
                     (assoc-in ctx [:target :fields slot :type-fn-id] (ids/primitive-fn-id :text))
                     (assoc-in ctx [:target :members input 0 :input-default] {:value nil})
                     (assoc-in ctx [:member-events member 0 :branch-id] (random-uuid))
                     (update-in ctx [:histories :fn-slot origin] conj (assoc source :id (random-uuid)))]]
      (is (nil? (check changed))))))


(deftest projected-list-read-preserves-the-history-of-sibling-literals
  (let [[root owner edge builder port item ref-id author] (repeatedly 8 random-uuid)
        before {:id (random-uuid) :branch-id root :item-id item :binding-id edge :position 0
                :created-at (java.util.Date. 1) :author-id author :value :old}
        after (assoc before :id (random-uuid) :created-at (java.util.Date. 2) :value :new)
        operand {:id item :binding-id edge :position 0 :value :new}
        row {:id item :fn-id builder :scope-path [] :target-path [port]
             :expression-kind "value" :value-present true :value :new}
        emit #(merge (dissoc row :id) (dissoc % :item-id :binding-id :position) {:input-binding-id item})
        ctx {:root root :current-projections? true :stock {:by-id {item row}}
             :target {:by-id {item row edge {:ref-fn-id builder}}}
             :projected {item [(emit before) (emit after)]}}
        route {:fn-id owner :scope-path [edge ref-id] :projection-scope-path []}
        check #(#'frames/literal-item-event %1 operand %2 [%3])]
    (is (= after (check ctx [after before] route)))
    (doseq [changed [(dissoc ctx :current-projections?)
                     (assoc-in ctx [:stock :by-id item :value] :other)
                     (assoc-in ctx [:target :by-id edge :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:projected item 0 :author-id] (random-uuid))
                     (assoc-in ctx [:projected item 0 :value] :new)
                     (assoc-in ctx [:projected item 0 :target-path] [(random-uuid)])
                     (update-in ctx [:projected item] pop)]]
      (is (nil? (check changed [before after] route))))
    (doseq [changed [(assoc before :position 1) (assoc before :binding-id (random-uuid))
                     (assoc before :ref-fn-id ref-id) (assoc before :value "old")
                     (assoc before :created-at (:created-at after)) (assoc before :deleted-at (:created-at before))]]
      (is (nil? (check (assoc-in ctx [:projected item 0] (emit changed)) [changed after] route))))
    (is (nil? (check ctx [before after] (assoc route :scope-path [edge item]))))))


(deftest moving-scoped-writers-preserves-each-origin-in-any-order
  (let [[owner scope field a b c] (repeatedly 6 random-uuid)
        root [[owner []] [field]]
        nested [[owner [scope]] [field]]
        deeper [[owner [scope field]] [field]]
        unrelated [[owner []] [scope]]
        before {root a nested b unrelated c}]
    (doseq [[destination expected] [[deeper {nested a deeper b unrelated c}]
                                    [root {nested a root b unrelated c}]]
            :let [moves [[root nested a] [nested destination b]]]]
      (is (= expected (#'frames/move-origins before moves)))
      (is (= expected (#'frames/move-origins before (reverse moves)))))))


(deftest public-label-can-supply-several-root-reads-of-one-original-slot
  (let [[owner first-use second-use third-use field other] (repeatedly 6 random-uuid)
        graph {:fn-map {owner {:id owner}}}
        label {:scope-path [first-use] :target-path [field] :public-root true :value-present false :public-name "diff"}
        read-at (fn [edge]
                  (-> label (dissoc :public-name)
                      (assoc :scope-path [edge] :expression-kind "projection"
                             :projection-scope-path [first-use] :projection-path [field])))
        frame {:owner owner :routes [label (read-at second-use) (read-at third-use)]}
        accepted? (fn [candidate]
                    (#'frames/shared-label-owners {} graph {} {} {owner candidate} #{} #{owner}))
        entry {:slot-id field :ext-name :diff}]
    (with-redefs [surface/public-free-entries (fn [& _] [entry])
                  frames/checked-inputs (constantly :ordered)]
      (is (= #{owner} (accepted? frame)))
      (let [child (random-uuid)
            call {:routes [{:public-root true :public-name "rows"}]}
            trial {:bindings {child [{:ref-fn-id owner}]}}
            check (fn [params]
                    (#'frames/shared-label-owners {} (assoc-in graph [:fn-map owner :lambda-params] params)
                                                  trial {} {owner frame child call} #{} #{owner child}))]
        (with-redefs [surface/surface-names (constantly {:names [:diff]})]
          (is (= #{owner child} (check ["diff"])))
          (doseq [params [[] ["other"] ["diff" "extra"]]]
            (is (empty? (check params))))
          (with-redefs [surface/public-free-entries (constantly [(assoc entry :captured? true)])]
            (is (empty? (check ["diff"])))))
        (with-redefs [surface/surface-names (constantly {:names [:other]})]
          (is (empty? (check ["diff"])))))
      (is (empty? (#'frames/shared-label-owners {} graph {} {} {owner frame} #{owner} #{owner})))
      (is (empty? (#'frames/shared-label-owners {} graph {} {} {owner frame} #{} #{})))
      (doseq [delta [{:public-root false} {:target-path [other]} {:projection-path [other]}
                     {:projection-scope-path [third-use]} {:scope-path [first-use]} {:ref-fn-id other}]]
        (is (empty? (accepted? (update-in frame [:routes 1] merge delta)))))
      (is (empty? (accepted? (assoc frame :edits {other {}}))))
      (with-redefs [frames/checked-inputs (constantly :named)]
        (is (empty? (accepted? frame))))
      (doseq [changed [{:slot-id other} {:ext-name :other} {:captured? true}]]
        (with-redefs [surface/public-free-entries (fn [& _] [(merge entry changed)])]
          (is (empty? (accepted? frame))))))))


(deftest shared-label-replay-preserves-reader-births-without-a-rename-issue
  (let [[owner field root left right] (repeatedly 5 random-uuid)
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        later (assoc event :id (random-uuid) :created-at #inst "2026-01-02")
        label {:id (random-uuid) :fn-id owner :public-root true :value-present false
               :scope-path [left] :target-path [field] :public-name "shared"}
        reader {:id (random-uuid) :fn-id owner :public-root true :value-present false
                :scope-path [right] :target-path [field] :expression-kind "projection"
                :projection-scope-path [left] :projection-path [field]}
        proposal {:owner owner :routes [label reader] :events [event] :steps {left event right later}}
        target {:fns {owner {:id owner}} :bindings {} :members {} :fields {}}
        ctx {:target target :stock (#'frames/add-frame target proposal) :installed {owner [{}]}}
        prior {:exceptions [] :additions {:input-binding [] :input-binding-version []} :mapping {:binding-origins {}}}
        graph {:fn-map {owner {:id owner}}}
        replay (fn [ctx]
                 (with-redefs [frames/candidate (constantly proposal)
                               frames/checked-inputs (constantly :ordered)
                               surface/public-free-entries (constantly [{:slot-id field :ext-name :shared}])]
                   (#'frames/replay-frames ctx prior graph {})))
        patched (replay ctx)]
    (is (= [label reader] (get-in patched [:additions :input-binding])))
    (is (= [[(:id label) (:created-at event)] [(:id reader) (:created-at later)]]
           (mapv (juxt :input-binding-id :created-at) (get-in patched [:additions :input-binding-version]))))
    (is (= {[[owner [left]] [field]] (:id label) [[owner [right]] [field]] (:id reader)}
           (get-in patched [:mapping :binding-origins])))
    (is (= prior (replay (assoc ctx :stock target))))))


(deftest native-revisions-require-an-unchanged-leaf-and-a-single-input-version
  (let [id (random-uuid) input (random-uuid) root (random-uuid)
        field #uuid "adcd9256-8ddf-5006-82aa-065caf6b07fe"
        physical #uuid "dd121b9c-4cfd-562a-bdd9-b9d95daf4b35"
        token [:graphden.input/field-abi-revision-v1 (str field)]
        entry [(str field) (str physical) (str (random-uuid)) 0 token]
        frame {:owner id :input input :constraint [receipt/tag [entry]]}
        event {:id (random-uuid) :branch-id root :fn-id input :created-at #inst "2026-01-02"}
        ctx {:root root :input-events {input [event]}
             :target {:fields {field {:id field :type-fn-id physical}}}}
        trusted {id {:impl identity}}
        check #'frames/native-receipt?]
    (is (check ctx trusted id frame))
    (is (not (check ctx {} id frame)))
    (doseq [changed [(update-in ctx [:input-events input] conj event)
                     (assoc-in ctx [:target :bindings id] [{}])
                     (assoc-in ctx [:target :fields field :type-fn-id] (random-uuid))
                     (assoc-in ctx [:target :fns input :constraint] :any)]]
      (is (not (check changed trusted id frame))))
    (doseq [changed [(assoc frame :routes [{}]) (assoc frame :members [{}])
                     (assoc frame :transition {}) (assoc frame :edits {id {}})
                     (assoc-in frame [:constraint 1 0 4] [:list :text])
                     (assoc-in frame [:constraint 1 0 0] (str (random-uuid)))]]
      (is (not (check ctx trusted id changed))))))


(deftest receiver-proof-uses-the-installed-versions-and-addresses
  (let [[owner root id edge slot input member] (repeatedly 7 random-uuid)
        row {:id id :fn-id owner :scope-path [] :target-path [slot]}
        issue {:id id :code :cross-reference-input}
        address [[owner []] [slot]]
        path [[owner [edge]] [slot]]
        origins {address id}
        event {:input-binding-id id :scope-path []}
        birth {:fn-id input :constraint :restored}
        port {:fn-slot-id member :input-default {:value nil}}
        plan {:exceptions [issue] :mapping {:binding-origins origins}
              :additions {:fn-version [birth] :fn-slot-version [port]
                          :input-binding [row] :input-binding-version [event]}}
        resolved {:input-binding [row] :fn [{:id input :constraint :restored}]}
        proof (fn [ctx _ writer]
                (when (and (= id writer) (= origins (:origins ctx))
                           (= :restored (get-in ctx [:target :fns input :constraint]))
                           (= [event] (get-in ctx [:projected id]))
                           (= [birth] (get-in ctx [:input-events input]))
                           (= [port] (get-in ctx [:member-events member])))
                  {:owner owner :input input :edits {id {:scope-path [edge]}}}))
        result (with-redefs-fn {#'revisions/structured-root (fn [_ current branch] (when (and (= root branch) (= plan current)) resolved))
                                #'frames/receiver-move proof}
                 #(#'frames/replay-receivers {:root root :target {} :origins {}} {} plan {}))]
    (is (empty? (:exceptions result)))
    (is (= {path id} (get-in result [:mapping :binding-origins])))
    (is (= [edge] (get-in result [:additions :input-binding 0 :scope-path])))
    (is (= [edge] (get-in result [:additions :input-binding-version 0 :scope-path])))))


(deftest replacing-a-reference-with-an-alias-keeps-the-first-writer
  (let [[owner root writer slot alias-id member-id reference] (repeatedly 7 random-uuid)
        field {:id alias-id :source-slot-id slot}
        member {:id member-id :slot-id alias-id}
        row {:id writer :fn-id owner :scope-path [] :target-path [slot] :value-present false}
        event {:fn-id owner :slot-id slot :binding-id writer :branch-id root :value-present false}
        before (assoc event :id (random-uuid) :ref-fn-id reference :created-at (java.util.Date. 1))
        after (assoc event :id (random-uuid) :created-at (java.util.Date. 3))
        copy (migration/derived-id :membership owner member-id)
        birth {:id (random-uuid) :slot-id alias-id :fn-id owner :fn-slot-id member-id
               :branch-id root :created-at (java.util.Date. 2)}
        emitted (assoc birth :id (random-uuid) :fn-id (migration/derived-id :input-type owner) :fn-slot-id copy)
        versions (mapv #(migration/path-binding {} % true) [before after])
        ctx {:root root :histories {:binding {writer [after before]} :fn-slot {member-id [birth]}}
             :projected {writer versions} :member-events {copy [emitted]}
             :origins {[[owner []] [slot]] writer}}
        proposal #(#'frames/released-reference % owner member row field)
        edit {:expression-kind "projection" :projection-scope-path [] :projection-path [alias-id]}]
    (let [[old new] (repeatedly 2 random-uuid)
          annotation (assoc event :id (:id before) :type-override-fn-id old :created-at (java.util.Date. 3))
          narrowed (assoc after :type-override-fn-id new :created-at (java.util.Date. 6))
          type-event (fn [id instant] {:fn-id id :branch-id root :id (random-uuid) :created-at (java.util.Date. instant)})
          original (type-event old 1)
          split (assoc (type-event old 5) :constraint [:union :state :elsewhere])
          declaration (assoc (type-event new 4) :name "state")
          context (-> ctx
                      (assoc-in [:histories :fn] {old [original split] new [declaration]})
                      (assoc-in [:target :fns old :constraint] [:union [:graphden.input/nominal (str new)] :elsewhere])
                      (assoc-in [:histories :binding writer] [narrowed annotation])
                      (assoc-in [:projected writer] (mapv #(migration/path-binding {} % true) [annotation narrowed])))
          check #(#'frames/released-reference % owner member (assoc row :type-override-fn-id new) (assoc field :type-fn-id new))]
      (is (= {:version (:id narrowed) :edit edit} (check context)))
      (doseq [changed [(assoc-in context [:histories :fn new 0 :created-at] (:created-at narrowed))
                       (assoc-in context [:histories :fn old 1 :constraint] [:union :elsewhere :state])
                       (assoc-in context [:target :fns old :constraint] :any)
                       (assoc-in context [:histories :fn new 0 :branch-id] (random-uuid))
                       (assoc-in context [:projected writer 0 :type-override-fn-id] new)]]
        (is (nil? (check changed)))))
    (is (= {:version (:id after) :edit edit} (proposal ctx)))
    (is (nil? (proposal (assoc ctx :origins {}))))
    (is (nil? (proposal (assoc-in ctx [:projected writer 0 :ref-fn-id] (random-uuid)))))
    (is (nil? (proposal (assoc-in ctx [:histories :binding writer 1 :branch-id] (random-uuid)))))
    (is (nil? (proposal (update-in ctx [:histories :binding writer] conj before))))
    (is (nil? (proposal (assoc-in ctx [:member-events copy 0 :created-at] (java.util.Date. 4)))))
    (is (nil? (proposal (-> ctx
                            (assoc-in [:member-events copy 0 :created-at] (:created-at after))
                            (assoc-in [:histories :fn-slot member-id 0 :created-at] (:created-at after))))))
    (with-redefs [frames/released-alias (fn [_ _ id]
                                          (when (= id owner)
                                            (assoc (proposal ctx) :writer writer
                                                   :frame {:owner id :edits {writer edit}})))]
      (let [issue {:code :rename-projection-required :id owner}
            plan {:exceptions [issue] :additions {:input-binding-version versions}}
            [updated result] (#'frames/release-aliases (assoc ctx :target {:bindings {owner [row]} :by-id {writer row}}) plan {})]
        (is (empty? (:exceptions result)))
        (is (= [(first versions) (merge (second versions) edit)]
               (get-in result [:additions :input-binding-version]) (get-in updated [:projected writer])))
        (is (= (merge row edit) (get-in updated [:target :by-id writer])))))))


(deftest optional-inputs-still-have-to-match-under-each-return-annotation
  (let [[owner root result member] (repeatedly 4 random-uuid)
        before {:fn-id owner :branch-id root :id (random-uuid) :created-at (java.util.Date. 1)}
        after (assoc before :id (random-uuid) :created-at (java.util.Date. 2) :return-type-fn-id result)
        row {:id owner :return-type-fn-id result}
        target {:fns {owner row result {:id result}}}
        ctx {:root root :target target :histories {:fn {owner [before after]}}}
        frame {:owner owner :defaults {member {:input-default {:value nil}}}
               :routes [{:expression-kind "projection"}]}
        propose (fn [candidate]
                  (with-redefs [frames/candidate (fn [context id]
                                                   (when (#'frames/public-label-birth context row
                                                                                      (get-in context [:histories :fn id]) (:routes candidate))
                                                     candidate))]
                    (#'frames/optional-proposals ctx {} [owner])))]
    (is (= {owner frame} (propose frame)))
    (is (empty? (propose (dissoc frame :defaults))))
    (is (empty? (propose (assoc-in frame [:routes 0 :expression-kind] "ref"))))
    (is (nil? (#'frames/public-label-birth (assoc ctx :check-outputs? true) row
                                           [(assoc before :name "different") (assoc after :name "current")] nil)))
    (with-redefs [frames/input-match (fn [_ g _ id _]
                                       (if (get-in g [:fns id :return-type-fn-id]) :ordered :named))]
      (is (nil? (#'frames/checked-inputs ctx {} target {} owner))))
    (with-redefs [frames/input-match (constantly :ordered)]
      (is (= :ordered (#'frames/checked-inputs ctx {} target {} owner))))))


(deftest inherited-alias-preserves-a-separately-supplied-parent
  (let [[owner parent slot local-field edge domain] (repeatedly 6 random-uuid)
        edit {:expression-kind "projection" :projection-scope-path [] :projection-path [local-field]}
        frame {:owner owner :edits {edge edit}}
        graph {:fn-map {owner {:parent-ids [parent]}}
               :slot-map {local-field {:id local-field :name "primary" :type-fn-id domain :source-slot-id slot :required false}
                          slot {:id slot :name "inherited" :type-fn-id domain}}
               :fn-slots-by-fn {owner [{:slot-id local-field}]}
               :bindings-by-fn {owner [{:id edge :slot-id slot :value-present false}]}}
        row (merge edit {:id edge :scope-path [] :target-path [slot] :value-present false})
        trial {:bindings {owner [row]}}
        restore (fn [g t f] (#'frames/inherited-alias-default g t owner f))]
    (with-redefs [surface/surface-names (constantly {:names [:primary :inherited]})]
      (is (= (assoc-in frame [:edits edge :expression-kind] nil) (restore graph trial frame)))
      (is (nil? (restore (assoc-in graph [:slot-map local-field :required] true) trial frame)))
      (is (nil? (restore (assoc-in graph [:slot-map local-field :source-slot-id] owner) trial frame)))
      (is (nil? (restore graph (assoc-in trial [:bindings owner 0 :value-present] true) frame)))
      (is (nil? (restore graph (update-in trial [:bindings owner] conj row) frame)))
      (is (nil? (restore graph trial (assoc frame :routes [row])))))
    (with-redefs [surface/surface-names (constantly {:names [:primary]})]
      (is (nil? (restore graph trial frame))))))


(deftest inherited-writer-traces-hidden-required-and-optional-reads
  (let [[owner first-use last-use slot] (repeatedly 4 random-uuid)
        field (fn [path] [[owner path] [slot]])
        source (field [])
        inner (field [first-use])
        leaf (field [first-use last-use])
        graph {:hidden-input-addresses #{inner leaf}
               :input-routes [{:from inner :source source :role :dependency-input :via first-use :required? true}
                              {:from leaf :source inner :role :dependency-input :via last-use :required? false}]}
        leaves #(#'frames/projection-leaves owner [slot] (#'frames/inherited-links owner %))]
    (is (= [{:scope-path [first-use last-use] :target-path [slot]}] (leaves graph)))
    (is (= [{:scope-path [first-use] :target-path [slot]}] (leaves (assoc-in graph [:input-routes 1 :role] :capture))))
    (is (empty? (leaves (dissoc graph :hidden-input-addresses))))
    (is (empty? (leaves (assoc-in graph [:input-routes 0 :via] last-use))))))


(deftest installed-writer-can-only-repeat-the-archived-field-type
  (let [[owner slot edge ref-id domain] (repeatedly 5 random-uuid)
        field {:id slot :type-fn-id domain :name "status"}
        source {:id (random-uuid) :binding-id edge :fn-id owner :slot-id slot :value-present false :ref-fn-id ref-id}
        original (migration/path-binding {} source true)
        event (assoc original :type-override-fn-id domain)
        writer {:id edge :target-path [slot] :type-override-fn-id domain}
        ctx {:stock {:fields {slot field} :by-id {edge writer}}
             :target {:fields {slot field} :fns {domain {:id domain}}}}
        same? #(#'frames/same-writer-event? %1 source %2 writer)]
    (is (same? ctx original))
    (is (same? ctx event))
    (is (not (same? ctx (assoc event :ref-fn-id domain))))
    (is (not (same? ctx (assoc event :created-at #inst "2025-01-01"))))
    (is (not (same? (assoc-in ctx [:target :fields slot :type-fn-id] ref-id) event)))
    (is (not (same? (update ctx :stock dissoc :by-id) event)))))


(deftest inherited-type-needs-both-unmodified-membership-events
  (let [[root owner parent slot origin] (repeatedly 5 random-uuid)
        domain (ids/primitive-fn-id :sequence)
        input #(migration/derived-id :input-type %)
        member #(migration/derived-id :membership % origin)
        source {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"
                :fn-slot-id origin :fn-id parent :slot-id slot :position 0}
        row #(hash-map :id (member %) :fn-id (input %) :slot-id slot :position 0)
        event #(assoc source :id (migration/derived-id :membership-version % (:id source))
                      :fn-slot-id (member %) :fn-id (input %))
        receipt-for (fn [id] [receipt/tag [[(str slot) (str domain) (str (member id)) 0 [:list :uuid]]]])
        original {:id origin :fn-id parent}
        child {:id owner :parent-ids [parent] :input-type-fn-id (input owner)}
        target {:fns {owner child parent {:id parent :input-type-fn-id (input parent)}
                      (input parent) {:id (input parent) :constraint (receipt-for parent)}
                      (input owner) {:id (input owner)}}
                :members {(input owner) [(row owner)] (input parent) [(row parent)]}
                :fields {slot {:id slot :type-fn-id domain :required true}}}
        ctx {:root root :target target :stock (assoc-in target [:fns (input owner) :constraint] (receipt-for owner))
             :histories {:fn-slot {origin [source]}}
             :input-events {(input owner) [{:id (random-uuid) :branch-id root :fn-id (input owner)
                                            :created-at #inst "2026-01-01"}]}
             :memberships {(member owner) original (member parent) original}
             :member-events {(member owner) [(event owner)] (member parent) [(event parent)]}}
        check #(#'frames/inherited-contract % owner)]
    (is (= {:owner owner :input (input owner) :defaults {} :constraint (receipt-for owner)} (check ctx)))
    (doseq [changed [(assoc-in ctx [:member-events (member parent) 0 :id] (random-uuid))
                     (assoc-in ctx [:member-events (member owner) 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:memberships (member parent) :id] (random-uuid))
                     (assoc-in ctx [:stock :fns (input owner) :constraint 1 0 4] [:list :text])
                     (assoc-in ctx [:target :members (input parent) 0 :position] 1)
                     (assoc-in ctx [:target :fns (input parent) :constraint] nil)
                     (assoc-in ctx [:target :fields slot :org-id] (random-uuid))]]
      (is (nil? (check changed))))))


(deftest revised-output-projections-require-one-complete-reader-change
  (let [[owner root a b field] (repeatedly 5 random-uuid)
        before {:fn-id owner :branch-id root :id (random-uuid) :created-at (java.util.Date. 1)}
        after (assoc before :id (random-uuid) :created-at (java.util.Date. 2)
                     :change-id (random-uuid) :change-revision 7 :return-type-fn-id (random-uuid))
        stamp (select-keys after [:change-id :change-revision :branch-id])
        route {:id (random-uuid) :fn-id owner :value-present false :expression-kind "projection"
               :projection-path [field] :projection-scope-path [] :target-path [(random-uuid)] :scope-path [a b]}
        frame {:owner owner :routes [route] :steps {a stamp b stamp}}
        checked? #(#'frames/revised-projections? [after before] %)]
    (is (checked? frame))
    (doseq [changed [(update frame :steps dissoc b)
                     (assoc-in frame [:steps a :change-id] (random-uuid))
                     (assoc-in frame [:steps b :branch-id] (random-uuid))
                     (assoc-in frame [:steps b :change-revision] 8)
                     (assoc-in frame [:routes 0 :projection-scope-path] [a])
                     (assoc-in frame [:routes 0 :expression-kind] "ref")
                     (assoc frame :edits {a {:slot-id field}})
                     (assoc frame :members [{:slot-id field}])]]
      (is (not (checked? changed))))
    (is (not (#'frames/revised-projections? [before] frame)))))


(deftest shared-callback-read-is-proven-at-both-physical-addresses
  (let [[owner port edge via slot child second-edge other] (repeatedly 8 random-uuid)
        entry {:ext-name :url :slot-id slot :via via :captured? true :optional? false}
        leader {:name :url :callbacks [[owner port via edge]] :uses [edge] :slot-id slot :fn-id via}
        reader (assoc leader :uses [edge second-edge] :slot-id other :fn-id child)
        source [[owner [edge]] [slot]]
        dest [[owner [edge second-edge]] [other]]
        field {:kind :input-field :required true :whole-bindable? true :type :text :address source}
        binding {:binding-id edge :expression {:kind :ref :fn-id via}
                 :reference {:mode :graph-callable :capture-resolved? true}}
        analysis {:status :checked
                  :scopes {[] {:fn-id owner :bindings {[[owner []] [port]] binding}}
                           [edge] {:fn-id via} [edge second-edge] {:fn-id child}}
                  :dependencies [{:from [[owner [edge]] [port]] :to [owner [edge second-edge]]
                                  :mode :value :target-fn-id child :binding-id second-edge}]
                  :public-input {:routes {[:body :url] field [:body :nested :url] (assoc field :address dest)}}}
        linked (-> analysis
                   (assoc-in [:public-input :routes] {[:url] field})
                   (assoc :projections [{:source source :from dest :required? true :actual-type :text}]))
        check (fn [a r]
                (with-redefs [surface/surface-names (fn [_ _] {:names [] :accepted #{}})
                              routes/captured-readers (fn [& _] #{leader r})]
                  (#'frames/shared-callback-labels {} owner [entry] a)))]
    (let [[label link] (check analysis reader)]
      (is (= "url" (:public-name label)))
      (is (= [[edge] [slot] [edge second-edge] [other]]
             ((juxt :projection-scope-path :projection-path :scope-path :target-path) link))))
    (is (= [] (check linked reader)))
    (is (nil? (check (assoc-in linked [:projections 0 :source] dest) reader)))
    (is (nil? (check (assoc-in analysis [:dependencies 0 :binding-id] (random-uuid)) reader)))
    (is (nil? (check (assoc-in analysis [:public-input :routes [:body :nested :url] :type] :int) reader)))
    (is (nil? (check analysis (assoc reader :callbacks []))))
    (is (nil? (check analysis (assoc reader :name :other))))))


(deftest named-defaults-do-not-become-positional-callback-arguments
  (let [entries [{:ext-name :input :optional? false} {:ext-name :default :optional? true}]
        fields [{:name :input :kind :input-field :required true :required-now? true}
                {:name :default :kind :input-field :required false :required-now? false}]
        accept #'frames/named-parameters?]
    (is (accept ["input"] entries fields))
    (is (not (accept [] entries fields)))
    (is (not (accept ["input" "default"] entries fields)))
    (is (not (accept ["input"] (assoc-in entries [1 :captured?] true) fields)))
    (is (not (accept ["input"] entries (reverse fields))))
    (is (not (accept ["input"] entries (assoc-in fields [1 :required-now?] true))))
    (is (not (accept ["input"] entries (pop fields))))))


(deftest nested-use-does-not-install-the-helpers-own-public-projections
  (let [[owner helper other] (repeatedly 3 random-uuid)
        frame {:routes [{:public-root true :public-name "input"}
                        {:public-root true :expression-kind "projection"}]}
        required (fn [candidate]
                   (#'frames/invocation-frames {owner frame helper candidate} owner #{owner helper other}))]
    (is (= #{owner other} (required frame)))
    (doseq [changed [(assoc frame :members [{:slot-id (random-uuid)}])
                     (assoc frame :edits {(random-uuid) {:target-path [(random-uuid)]}})
                     (assoc frame :transition {:id (random-uuid)})
                     (update frame :routes conj {:expression-kind "projection"})]]
      (is (= #{owner helper other} (required changed))))))


(deftest a-second-handler-must-read-the-exact-captured-input
  (let [[owner primary port target edge list-id item child slot field] (repeatedly 10 random-uuid)
        source [[owner []] [slot]]
        path [edge list-id item]
        callback [[owner []] [port]]
        binding {:binding-id edge :expression {:kind :ref :fn-id target} :reference {:mode :graph-callable}}
        graph {:items-by-binding {list-id [{:id item :binding-id list-id :ref-fn-id child}]}}
        entry {:ext-name :path :via primary :slot-id slot}
        reader {:uses [edge item] :name :path :callbacks [[owner port target edge]] :fn-id child :slot-id field}
        analysis {:public-input {:routes {[:path] {:type :text}}}
                  :scopes {[] {:bindings {callback binding}} [edge] {:fn-id target} path {:fn-id child}}
                  :projections [{:source source :from [[owner path] [field]] :actual-type :text}]
                  :dependencies [{:from [[owner [edge]] [port]] :to [owner [edge list-id]] :mode :value :binding-id list-id}
                                 {:from [[owner [edge list-id]] [port]] :to [owner path] :mode :value :binding-id item}]}
        check #(#'frames/projected-handler-read? %1 owner %2 entry %3)]
    (is (check graph analysis reader))
    (is (not (check {} analysis reader)))
    (is (not (check (assoc-in graph [:items-by-binding list-id 0 :ref-fn-id] primary) analysis reader)))
    (is (not (check graph (assoc-in analysis [:dependencies 0 :mode] :graph-callable) reader)))
    (is (not (check graph (assoc-in analysis [:projections 0 :source] [[owner []] [field]]) reader)))
    (is (not (check graph analysis (assoc reader :uses [edge (random-uuid)]))))
    (is (not (check graph analysis (assoc reader :callbacks [[owner port primary edge]]))))))


(deftest nested-comparison-keeps-all-meaningful-annotations
  (let [[owner input slot] (repeatedly 3 random-uuid)
        index {:members {input [{:slot-id slot}]} :fields {slot {:id slot}} :bindings {}
               :fns {owner {:id owner :input-type-fn-id input} input {:id input}}}
        empty-row {:id (random-uuid) :fn-id owner :scope-path [] :target-path [slot] :value-present false}
        same? #(#'frames/same-nested-call? index (assoc-in index [:bindings owner] [%]) owner)]
    (is (same? empty-row))
    (doseq [change [{:required false} {:type-override-fn-id (random-uuid)} {:description "label"}
                    {:target-path [(random-uuid)]} {:scope-path [(random-uuid)]}
                    {:expression-kind "value" :value-present true :value nil}]]
      (is (not (same? (merge empty-row change)))))))


(deftest nested-contract-excludes-the-helpers-own-public-routes
  (let [[owner input edge slot] (repeatedly 4 random-uuid)
        index {:members {} :fields {} :bindings {} :fns {owner {:id owner :input-type-fn-id input} input {:id input}}}
        label {:id (random-uuid) :fn-id owner :public-root true :scope-path [edge]
               :target-path [slot] :public-name "arg" :value-present false}
        link (assoc (dissoc label :public-name) :expression-kind "projection"
                    :projection-scope-path [] :projection-path [slot])
        add #(assoc-in index [:bindings owner] [%])
        same? #'frames/same-nested-call?]
    (is (same? index (add label) owner))
    (is (same? (add link) index owner))
    (is (not= (#'frames/contract index owner) (#'frames/contract (add label) owner)))
    (is (not (same? index (add (dissoc link :public-root)) owner)))
    (is (not (same? index (add (assoc label :fn-id (random-uuid))) owner)))
    (is (not (same? index (add (assoc label :scope-path [])) owner)))
    (is (not (same? index (assoc-in (add link) [:fns input :constraint] "changed") owner)))
    (is (not (same? index {} owner)))))


(deftest inherited-receipt-unlocks-only-verified-root-projections
  (let [[owner input field edge helper branch] (repeatedly 6 random-uuid)
        event {:id (random-uuid) :branch-id branch :created-at #inst "2026-01-01"}
        later (assoc event :id (random-uuid) :created-at #inst "2026-01-02")
        route {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [field]
               :value-present false :expression-kind "projection" :projection-scope-path [] :projection-path [field]}
        call {:id edge :fn-id owner :ref-fn-id helper}
        proposal {:owner owner :input input :routes [route] :events [event] :steps {edge later}}
        prior {:fns {owner {:id owner :input-type-fn-id input} input {:id input} helper {:id helper}}
               :bindings {owner [call]} :by-id {edge call} :members {} :fields {}}
        target (assoc-in prior [:fns input :constraint] [:published])
        ctx {:target target :stock (#'frames/add-frame target proposal) :graph {:bindings-by-fn {owner [call]}}}
        issue {:code :rename-projection-required :id owner}
        unrelated {:code :rename-projection-required :id helper}
        plan {:exceptions [issue unrelated] :additions {:input-binding [] :input-binding-version []}}
        replay (fn [ctx before frame]
                 (with-redefs [frames/candidate (fn [_ id] (when (= owner id) frame))
                               frames/checked-inputs (constantly :ordered)]
                   (#'frames/replay-inherited-projections ctx before plan {})))
        patched (replay ctx prior proposal)]
    (is (= [unrelated] (:exceptions patched)))
    (is (= [route] (get-in patched [:additions :input-binding])))
    (is (= [(:created-at later)] (mapv :created-at (get-in patched [:additions :input-binding-version]))))
    (is (= plan (replay ctx target proposal)))
    (is (= plan (replay (assoc-in ctx [:stock :fns helper :name] "changed") prior proposal)))
    (doseq [delta [{:defaults {field {:input-default {:value nil}}}}
                   {:constraint [:other]} {:edits {edge {:scope-path []}}}
                   {:routes [(assoc route :projection-scope-path [edge])]}]]
      (is (= plan (replay ctx prior (merge proposal delta)))))))


(deftest imported-object-operands-keep-all-local-versions
  (let [[owner root builder edge field id] (repeatedly 6 random-uuid)
        value [:div {:style {:hidden false :color nil}}]
        declared [:div {:style {"hidden" false "color" nil}}]
        item {:id id :binding-id edge :position 0 :value value}
        row {:id id :fn-id builder :scope-path [] :target-path [field]
             :expression-kind "value" :value-present true :value value}
        route (assoc row :value declared)
        birth (assoc item :id (random-uuid) :branch-id root :item-id id :created-at #inst "2026-01-03")
        late (assoc birth :id (random-uuid) :change-id (random-uuid) :created-at #inst "2026-01-04")
        emit #(#'frames/projected-item-version builder [field] %)
        ctx {:root root :target {:by-id {id row edge {:id edge :fn-id owner :ref-fn-id builder}}}
             :original {owner [{} [] [] [] [(assoc item :value declared)]]}
             :installed {owner [{} [] [] [] [item]]}
             :stock {:bindings {builder [route]} :by-id {id route}}
             :histories {:item {id [late birth]}} :projected {id [(emit birth) (emit late)]}}
        check #(#'frames/local-map-item % id (get-in % [:histories :item id]))]
    (is (= (assoc ctx :verified-map-items #{id} :stock {:bindings {builder [row]} :by-id {id row}}) (check ctx)))
    (doseq [changed [(assoc late :value [:div {}]) (assoc late :branch-id (random-uuid))
                     (assoc late :created-at (:created-at birth)) (assoc late :position 1)
                     (assoc late :id (:id birth)) (assoc late :literal true) (assoc late :deleted-at #inst "2026-01-05")]]
      (is (nil? (check (-> ctx
                           (assoc-in [:histories :item id 0] changed)
                           (assoc-in [:projected id 1] (emit changed)))))))
    (is (nil? (check (update-in ctx [:projected id] pop))))
    (is (nil? (check (assoc-in ctx [:target :by-id id :target-path] [(random-uuid)]))))
    (is (nil? (check (assoc-in ctx [:original owner 4 0 :position] 1))))
    (is (not (#'frames/imported-keys? {"a" nil :a false} {:a false "a" nil})))
    (is (not (#'frames/imported-keys? {"a" false "b" false} {:a false "a" false})))
    (is (not (#'frames/imported-keys? {"a" 1} {:ns/a 1})))
    (is (not (#'frames/imported-keys? {"a" 1} {:a 1.0})))
    (is (not (#'frames/imported-keys? [{"a" "v"}] (list {:a "v"}))))))


(deftest direct-callback-writer-requires-one-resolved-lexical-capture
  (let [[owner callback port edge slot id] (repeatedly 6 random-uuid)
        source [[owner []] [slot]]
        destination [[owner [edge]] [slot]]
        site [[owner []] [port]]
        writer {:id id :fn-id owner :slot-id slot :ref-fn-id (random-uuid)}
        event {:fn-id owner :slot-id slot :binding-id id}
        reader {:fn-id callback :slot-id slot :uses [edge] :callbacks [[owner port callback edge]]}
        capture {:from destination :source source :role :capture :via edge :required? true}
        ctx {:graph {:binding-by-fn-slot {[owner slot] writer}} :fixed (delay #(and (= owner %1) (= event %2)))}
        analysis {:closures {site {:captures [capture]}}
                  :scopes {[] {:fn-id owner
                               :bindings {site {:binding-id edge :expression {:kind :ref :fn-id callback}
                                                :reference {:mode :graph-callable :capture-resolved? true}}}}
                           [edge] {:fn-id callback}}
                  :input-routes [(assoc capture :actual-type :text)]}
        check (fn [ctx a readers]
                (with-redefs [routes/reference-reader-index
                              (constantly {:complete? true :readers-by-origin {{:binding-id id} readers}})]
                  (#'frames/direct-writer-capture? ctx event a)))]
    (is (check ctx analysis [reader]))
    (is (not (check (assoc ctx :fixed (delay (constantly false))) analysis [reader])))
    (doseq [changed [(assoc-in analysis [:input-routes 0 :from] source)
                     (assoc-in analysis [:closures site :captures 0 :via] (random-uuid))
                     (assoc-in analysis [:closures site :external-captures] [capture])
                     (assoc-in analysis [:scopes [] :bindings site :reference :capture-resolved?] false)
                     (update analysis :input-routes conj capture)]]
      (is (not (check ctx changed [reader]))))
    (doseq [readers [[] [reader reader] [(assoc reader :slot-id (random-uuid))] [(assoc reader :item-id id)]]]
      (is (not (check ctx analysis readers))))))


(deftest nested-alias-order-requires-a-bijection-and-intact-projections
  (let [[owner root a b x y] (repeatedly 6 random-uuid)
        row {:id owner}
        input (migration/derived-id :input-type owner)
        port (fn [id position] {:id (random-uuid) :fn-id owner :slot-id id :position position})
        ports [(port a 0) (port b 1)]
        fields [{:id a :source-slot-id x} {:id b :source-slot-id y}]
        swap #(mapv (fn [r] (update r :position (partial - 1))) %)
        member #(assoc % :fn-id input :id (migration/derived-id :membership owner (:id %)))
        stamp #(assoc % :fn-slot-id (:id %) :branch-id root :created-at #inst "2026-02-01" :id (random-uuid))
        original (mapv stamp ports)
        event (fn [port birth]
                (assoc birth :fn-slot-id (:id (member port)) :fn-id input
                       :id (migration/derived-id :membership-version owner (:id birth))))
        projection (fn [{:keys [id source-slot-id]}]
                     {:id (random-uuid) :fn-id owner :scope-path [] :target-path [source-slot-id]
                      :expression-kind "projection" :projection-scope-path [] :projection-path [id]})
        trial {:fns {owner (assoc row :input-type-fn-id input) input {:id input}}
               :members {input (mapv member ports)} :bindings {owner (mapv projection fields)}
               :fields (into {} (map (juxt :id identity)) fields)}
        ctx {:root root :installed {owner [row ports fields]} :original {owner [row (swap ports) fields]}
             :stock (update-in trial [:members input] swap)
             :memberships (zipmap (map (comp :id member) ports) ports)
             :histories {:fn-slot (group-by :fn-slot-id original)}
             :member-events (group-by :fn-slot-id (map event ports original))}
        check (fn [ctx target outcome]
                (with-redefs-fn {#'frames/checked-inputs (constantly outcome)}
                  #(#'frames/reordered-aliases? ctx target {} owner)))]
    (is (check ctx trial :ordered))
    (is (not (check ctx trial :named)))
    (is (not (check (dissoc ctx :member-events) trial :ordered)))
    (is (not (check (assoc-in ctx [:original owner 1 0 :position] 0) trial :ordered)))
    (is (not (check (assoc-in ctx [:installed owner 0 :lambda-params] ["item"]) trial :ordered)))
    (is (not (check ctx (assoc-in trial [:bindings owner 0 :projection-path] [b]) :ordered)))
    (is (not (check ctx (assoc-in trial [:members input 1 :position] 0) :ordered)))))


(deftest original-list-operand-needs-its-own-version
  (let [[root owner item slot binding] (repeatedly 5 random-uuid)
        birth {:id (random-uuid) :branch-id root :item-id item :binding-id binding :position 0
               :created-at (java.util.Date. 1)}
        version (-> birth (dissoc :item-id) (assoc :input-binding-id item))
        reader {:item-id item :item-owner owner :item-position 0 :slot-id slot}
        ctx {:root root :histories {:item {item [birth]}}
             :target {:by-id {item {:fn-id owner :scope-path [binding] :expression-kind "projection"
                                    :projection-scope-path [] :projection-path [slot]}}}}
        stamp (fn [versions] (#'frames/original-item-stamp (assoc ctx :projected {item versions}) reader))]
    (is (= version (stamp [version])))
    (doseq [versions [[] [version version] [(assoc version :created-at (java.util.Date. 0))]
                      [(assoc version :id item)] [(assoc version :input-binding-id slot)]
                      [(assoc version :change-id (random-uuid))]]]
      (is (nil? (stamp versions))))))


(deftest optional-leaf-lookup-cannot-feed-a-strict-uuid
  (let [owner (ids/fn-id "app.secrets" :_list-secrets-row-is-pure-secret?)
        lookup (ids/fn-id "app.secrets" :_list-secrets-leaf-id)
        leaf #uuid "294eb5c5-8acb-5b52-930f-3f085b5c86b2"
        graph {:bindings {owner [{:target-path [leaf] :ref-fn-id lookup}]}}
        closure (fn [type-id]
                  (#'frames/matched-closure (assoc-in graph [:fields leaf :type-fn-id] type-id)
                                            (constantly true) owner))]
    (is (nil? (closure (ids/fn-id "core.types" :uuid))))
    (is (= #{owner lookup} (closure (ids/fn-id "core.refinements" :nullable-uuid))))))


(deftest captured-read-through-an-inherited-slot-needs-the-same-producer
  (let [[owner parent child left right slot alias-id callee callback] (repeatedly 9 random-uuid)
        scope [owner []]
        address [scope [alias-id]]
        destination [scope [slot]]
        call {:origin-fn-id child :binding-id left :expression {:kind :ref :fn-id callee}
              :reference {:mode :value}}
        projection {:origin-fn-id parent :binding-id right
                    :expression {:kind :projection :scope scope :path [alias-id]}
                    :reference {:mode :projection :source address}}
        graph {:slot-map {alias-id {:source-slot-id slot}}
               :binding-by-fn-slot {[child alias-id] {:id left :ref-fn-id callee} [parent slot] {:id right}}}
        analysis {:scopes {[] {:fn-id child :bindings {address call destination projection}}
                           [left] {:fn-id callee}}}
        a {:uses [left callback] :callbacks [[callee slot owner callback]] :slot-id slot}
        b (assoc a :uses [right callback])
        sites (fn [g x readers] (#'frames/distinct-captures g owner x readers))]
    (is (= [a] (sites graph analysis [b a])))
    (doseq [g [(assoc-in graph [:slot-map alias-id :source-slot-id] alias-id)
               (assoc-in graph [:binding-by-fn-slot [child alias-id] :ref-fn-id] child)
               (assoc-in graph [:binding-by-fn-slot [parent slot] :value-present] true)]]
      (is (= 2 (count (sites g analysis [a b])))))
    (doseq [x [(assoc-in analysis [:scopes [] :bindings destination :reference :source] destination)
               (assoc-in analysis [:scopes [] :bindings address :reference :mode] :graph-callable)
               (assoc-in analysis [:scopes [left] :fn-id] parent)]]
      (is (= 2 (count (sites graph x [b a])))))
    (is (= 2 (count (sites graph analysis [a (assoc b :slot-id alias-id)]))))
    (is (= 2 (count (sites graph analysis [a (assoc b :uses [right owner])]))))
    (is (= 3 (count (sites graph analysis [a b a]))))))


(deftest router-position-repair-requires-an-unchanged-generated-copy
  (let [[owner parent root slot origin extra] (repeatedly 6 random-uuid)
        input (migration/derived-id :input-type owner)
        id (migration/derived-id :membership owner origin)
        member {:id id :fn-id input :slot-id slot :position 0}
        stored {:id (random-uuid) :branch-id root :fn-id parent :fn-slot-id origin :slot-id slot
                :position 0 :created-at #inst "2026-01-01"}
        copy (assoc stored :id (migration/derived-id :membership-version owner (:id stored)) :fn-slot-id id :fn-id input)
        start {:id (random-uuid) :fn-id owner :branch-id root :created-at #inst "2026-01-02"}
        added {:id (ids/fn-slot-id input extra) :fn-id input :slot-id extra :position 2}
        local {:fns {owner {:id owner :input-type-fn-id input} input {:id input}}
               :members {input [member]} :fields {slot {:id slot} extra {:id extra}}}
        original {owner [{:id owner} [] [] [] []]}
        ctx {:root root :target local :original original :installed original
             :stock (assoc-in local [:members input] [(assoc member :position 5) added])
             :histories {:fn {owner [start]} :fn-slot {origin [stored]}}
             :memberships {id {:id origin :fn-id parent}} :member-events {id [copy]} :projected {}}
        propose #(#'frames/router-frame % owner [{:move [id [member 5]]} {:member added}])
        frame (propose ctx)]
    (is (= {id {:position 5}} (:defaults frame)))
    (is (= [added] (:members frame)))
    (doseq [changed [(assoc-in ctx [:member-events id 0 :position] 1)
                     (assoc-in ctx [:histories :fn-slot origin 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:stock :members input 0 :position] 4)
                     (assoc-in ctx [:stock :members input 1 :slot-id] (random-uuid))
                     (update-in ctx [:histories :fn owner] conj start)]]
      (is (nil? (propose changed))))))


(deftest lexical-result-follows-only-an-unchanged-direct-specialization
  (let [[root child base slot] (repeatedly 4 random-uuid)
        domain (ids/primitive-fn-id :any)
        result (ids/primitive-fn-id :jsonb)
        local {child {:id child :parent-ids [base]}
               base {:id base :parent-ids [] :return-type-fn-id result}}
        birth (fn [id]
                {:id (random-uuid) :branch-id root :fn-id id :created-at #inst "2026-01-01"
                 :return-type-fn-id (:return-type-fn-id (local id))})
        event {:ref-fn-id child :created-at #inst "2026-01-02" :expression-kind "ref"}
        ctx {:root root :target {:fns local} :stock {:fns local :fields {slot {:type-fn-id result}}}
             :original local :installed local :histories {:fn {child [(birth child)] base [(birth base)]}}}
        infer #(#'frames/inherited-result % event domain slot)]
    (is (= result (infer ctx)))
    (doseq [changed [(assoc-in ctx [:installed child :name] "edited")
                     (assoc-in ctx [:stock :fields slot :type-fn-id] domain)
                     (assoc-in ctx [:target :fns child :parent-ids] [base (random-uuid)])
                     (assoc-in ctx [:histories :fn child 0 :created-at] #inst "2026-01-03")
                     (update-in ctx [:histories :fn base] conj (birth base))]]
      (is (nil? (infer changed))))
    (is (nil? (#'frames/inherited-result ctx (assoc event :type-override-fn-id domain) domain slot)))))


(deftest exported-member-order-needs-one-new-reference-per-name
  (let [[owner input a b left right] (repeatedly 6 random-uuid)
        member (fn [id position]
                 {:fn-id input :slot-id id :position position :id (ids/fn-slot-id input id)})
        writer (fn [id slot] {:id id :fn-id owner :scope-path [] :target-path [slot] :expression-kind "ref"})
        label (fn [id public] {:public-root true :scope-path [id] :public-name public})
        trial {:by-id {left (writer left a) right (writer right b)}}
        frame {:owner owner :input input :members [(member a 3) (member b 4)]
               :routes [(label left "left") (label right "right")]}
        reorder #(#'frames/exported-members trial % [:right :left])]
    (is (= [(member b 3) (member a 4)] (reorder frame)))
    (doseq [changed [(assoc-in frame [:routes 0 :scope-path] [right])
                     (assoc-in frame [:routes 1 :public-name] "left")
                     (assoc-in frame [:members 0 :id] (random-uuid))
                     (assoc-in frame [:members 0 :position] 4)
                     (assoc-in frame [:members 0 :input-default] {:value nil})]]
      (is (nil? (reorder changed))))))


(deftest nested-constant-keeps-local-text-vectors-and-their-entire-history
  (let [[owner writer root change] (repeatedly 4 random-uuid)
        base (ids/fn-id "core.logic" :const)
        row {:id owner :parent-ids [base]}
        local {:id writer :fn-id owner :slot-id (ids/slot-id base :value) :value-present true :value ["local"]}
        event (assoc (dissoc local :id) :binding-id writer :branch-id root)
        versions [(assoc event :id (random-uuid) :created-at 1 :value ["previous"])
                  (assoc event :id (random-uuid) :created-at 2 :change-id change :change-revision 7)]
        target {:fns {owner row} :members {} :fields {} :bindings {owner [(migration/path-binding {} local false)]}}
        context {:root root :installed {owner [row [] [] [local] []]}
                 :stock (assoc-in target [:bindings owner 0 :value] ["release" "extra"])
                 :histories {:binding {writer versions}}
                 :projected {writer (mapv #(migration/path-binding {} % true) versions)}}
        matches? #(#'frames/local-constant? %1 %2 owner)]
    (let [result (random-uuid)
          sequence-id (ids/primitive-fn-id :sequence)
          local-target (assoc-in target [:fns owner :return-type-fn-id] sequence-id)
          birth {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01" :return-type-fn-id sequence-id}
          typed (-> context
                    (assoc-in [:histories :fn owner] [birth])
                    (assoc-in [:stock :bindings] (:bindings target))
                    (assoc-in [:stock :fns owner :return-type-fn-id] result)
                    (assoc-in [:stock :fns result] {:id result :parent-ids [] :element-fn-id (ids/primitive-fn-id :text)}))]
      (is (matches? typed local-target))
      (doseq [changed [(assoc-in typed [:stock :fns result :constraint] {:min 2})
                       (assoc-in typed [:stock :bindings owner 0 :value] ["other"])
                       (assoc-in typed [:histories :fn owner 0 :return-type-fn-id] result)
                       (-> typed
                           (assoc-in [:histories :binding writer 0 :value] [42])
                           (assoc-in [:projected writer 0 :value] [42]))]]
        (is (not (matches? changed local-target)))))
    (is (matches? context target))
    (doseq [changed [(update-in context [:projected writer] subvec 1)
                     (assoc-in context [:projected writer 1 :change-revision] 8)
                     (assoc-in context [:histories :binding writer 0 :value] ["changed"])
                     (assoc-in context [:stock :bindings owner 0 :value] [:keyword])
                     (assoc-in context [:stock :bindings owner 0 :public-root] true)
                     (assoc-in context [:installed owner 0 :parent-ids] [(random-uuid)])]]
      (is (not (matches? changed target))))
    (is (not (matches? context (assoc-in target [:bindings owner 0 :value] ["release" "extra"]))))))


(deftest constant-records-retain-their-keys-and-use-only-data-values
  (let [template {:items [{:visible true :name "one"}]}]
    (is (#'frames/constant-data? template {:items [{:name "local"} {:name "other"}]}))
    (doseq [changed [{:other []} {:items [:keyword]} {:items [(random-uuid)]}
                     {:items [{1 "value"}]} {:items ['(call)]} []]]
      (is (not (#'frames/constant-data? template changed))))))


(deftest shared-member-belongs-to-the-writer-before-the-sibling-changes
  (let [[owner input root slot edge other child source] (repeatedly 8 random-uuid)
        member {:id (random-uuid) :fn-id input :slot-id slot :position 0}
        owner-row {:id owner :input-type-fn-id input}
        birth {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"}
        writer (assoc birth :id (random-uuid) :binding-id edge :slot-id slot :ref-fn-id source)
        before (assoc birth :id (random-uuid) :binding-id other :slot-id (random-uuid) :ref-fn-id (random-uuid))
        after (assoc before :id (random-uuid) :created-at #inst "2026-01-03" :ref-fn-id child)
        original (fn [e] (assoc (dissoc e :branch-id :created-at :binding-id) :id (:binding-id e)))
        archived [owner-row [] [] (mapv original [writer after]) []]
        emit #(migration/path-binding {} % true)
        rows (mapv #(migration/path-binding {} (original %) false) [writer after])
        trial {:fns {owner owner-row input {:id input}} :members {} :fields {slot {:id slot}}
               :bindings {owner rows} :by-id (into {} (map (juxt :id identity)) rows)}
        ctx {:root root :target trial :stock (assoc-in trial [:members input] [member])
             :installed {owner archived} :original {owner archived}
             :histories {:fn {owner [birth]} :binding {edge [writer] other [before after]}}
             :projected {edge [(emit writer)] other [(emit after) (emit before)]}}
        reader {:id (random-uuid) :fn-id owner :scope-path [other] :target-path [(random-uuid)]
                :projection-scope-path [] :projection-path [slot] :expression-kind "projection" :value-present false}
        check (fn [c readers]
                (with-redefs [frames/checked-analysis (constantly {:status :checked})
                              frames/shared-reference-readers (constantly readers)]
                  (#'frames/shared-member c trial {} owner)))
        candidate (check ctx [reader])]
    (is (= [member] (:members candidate)))
    (is (= writer (get-in candidate [:births slot])))
    (is (= #{reader} (:shared-readers candidate)))
    (is (nil? (check ctx [(assoc reader :scope-path [edge])])))
    (is (nil? (check (update-in ctx [:projected other] pop) [reader])))
    (is (nil? (check (assoc-in ctx [:projected edge 0 :ref-fn-id] child) [reader])))
    (is (nil? (check (assoc-in ctx [:histories :binding other 1 :branch-id] (random-uuid)) [reader])))))


(deftest paired-relay-requires-both-inputs-at-each-call
  (let [[owner helper left right a b] (repeatedly 6 random-uuid)
        stock {:fns {owner {:parent-ids [helper]}}
               :by-id {left {:ref-fn-id helper} right {:ref-fn-id helper}}}
        paths (vec (for [edge [left right] field [a b]]
                     {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [field]
                      :expression-kind "projection" :projection-scope-path [] :projection-path [field]
                      :value-present false}))
        source #(#'frames/relay-source %1 owner #{a b} false %2)
        inherited #(#'frames/relay-source (assoc-in stock [:bindings owner] %1) owner #{a b} true %2)
        writers (mapv (fn [id] {:scope-path [] :target-path [id] :expression-kind "ref" :ref-fn-id (random-uuid)}) [a b])]
    (is (= helper (source stock paths)))
    (is (nil? (source stock (pop paths))))
    (is (nil? (source stock (assoc paths 1 (first paths)))))
    (is (nil? (source stock (assoc-in paths [1 :projection-path] [a]))))
    (is (nil? (source (assoc-in stock [:by-id left :ref-fn-id] owner) paths)))
    (is (= helper (inherited writers [])))
    (is (nil? (inherited writers paths)))
    (is (nil? (inherited (pop writers) [])))
    (is (nil? (inherited (assoc-in writers [1 :expression-kind] "literal") [])))))


(deftest checked-grouping-adapter-preserves-the-writer-revision-and-reserves-all-addresses
  (let [stamp {:id (random-uuid) :branch-id (random-uuid) :change-id (random-uuid)
               :change-revision 7 :created-at #inst "2026-01-01"}
        getter (ids/fn-id "app.execution" :_execution-item-arg-id)
        target {:fns {getter {:namespace-id (random-uuid)}}}
        ctx {:target target :source {} :origins {} :projected {} :member-events {}}
        extra (#'execution-items/checked-key target stamp)
        [input callback] (:fn extra)
        reader (first (:input-binding extra))
        address [[(:fn-id reader) []] (:target-path reader)]
        plan (execution-items/install-key {:additions {} :mapping {}} {:extra extra})]
    (is (#'execution-items/vacant-key? ctx extra))
    (is (= (:id callback) (get-in plan [:mapping :input-types (:id input)])))
    (is (= (:id reader) (get-in plan [:mapping :binding-origins address])))
    (doseq [kind [:fn-version :fn-slot-version :input-binding-version]
            event (get-in plan [:additions kind])]
      (is (= (dissoc stamp :id) (select-keys event (keys (dissoc stamp :id))))))
    (doseq [changed [(assoc-in ctx [:target :fns (:id callback)] {})
                     (assoc-in ctx [:source :fn-version] [{:id (:id (first (:fn-version extra)))}])
                     (assoc-in ctx [:origins address] (random-uuid))
                     (assoc-in ctx [:projected (:id reader)] [stamp])
                     (assoc-in ctx [:member-events (:id (first (:fn-slot extra)))] [stamp])]]
      (is (not (#'execution-items/vacant-key? changed extra))))))


(deftest inherited-writer-follows-only-the-proved-parent-alias
  (let [[parent owner root slot origin edge child argument] (repeatedly 8 random-uuid)
        input (migration/derived-id :input-type owner)
        port (migration/derived-id :archived-optional-forwarded-input slot)
        member-edit {:slot-id port :input-default {:value nil}}
        member (migration/derived-id :membership owner origin)
        row {:id member :fn-id input :slot-id slot :position 0}
        birth {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"}
        source (assoc birth :id (random-uuid) :fn-id parent :fn-slot-id origin :slot-id slot :position 0)
        copy (assoc source :id (migration/derived-id :membership-version owner (:id source)) :fn-id input :fn-slot-id member)
        original (assoc birth :id (random-uuid) :binding-id edge :slot-id slot :ref-fn-id child :value-present false)
        writer {:id edge :fn-id owner :scope-path [] :target-path [slot] :expression-kind "ref"
                :value-present false :ref-fn-id child}
        reader {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [argument] :expression-kind "projection"
                :projection-scope-path [] :projection-path [argument] :value-present false}
        local {:fns {owner {:id owner :parent-ids [parent] :input-type-fn-id input} input {:id input}}
               :members {input [row]} :fields {argument {:id argument}} :bindings {owner [writer]} :by-id {edge writer}}
        optional {:id port :name "id" :required false}
        package (-> local
                    (assoc-in [:fields port] optional)
                    (assoc-in [:members input] [(merge row member-edit) {:id (random-uuid) :fn-id input :slot-id argument :position 1}])
                    (assoc-in [:bindings owner] [(assoc writer :target-path [port]) reader])
                    (assoc-in [:by-id edge :target-path] [port]))
        installed {owner [{:id owner} [] [] [] []]}
        ctx {:root root :target local :stock package :original installed :installed installed
             :histories {:fn {owner [birth]} :fn-slot {origin [source]} :binding {edge [original]}}
             :projected {edge [(migration/path-binding {} original true)]} :origins {[[owner []] [slot]] edge}
             :member-events {member [copy]} :memberships {member {:id origin :fn-id parent}}}
        deps {parent {:slots {port optional} :defaults {(migration/derived-id :membership parent origin) member-edit}}}
        check #(#'frames/inherited-optional-writer %1 %2 owner)
        frame (check ctx deps)]
    (is (= {edge {:target-path [port]}} (:edits frame)))
    (is (= {member member-edit} (:defaults frame)))
    (is (= [reader] (:routes frame)))
    (is (nil? (check ctx (assoc-in deps [parent :defaults] {}))))
    (doseq [changed [(assoc-in ctx [:origins [[owner []] [port]]] (random-uuid))
                     (assoc-in ctx [:member-events member 0 :position] 2)
                     (assoc-in ctx [:projected edge 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:stock :by-id edge :ref-fn-id] (random-uuid))]]
      (is (nil? (check changed deps))))))


(deftest late-alias-keeps-the-original-open-writer-until-the-field-exists
  (let [[owner root writer slot port original] (repeatedly 6 random-uuid)
        input (migration/derived-id :input-type owner)
        member (migration/derived-id :membership owner original)
        field {:id port :name "arg" :source-slot-id slot}
        declared {:id original :fn-id owner :slot-id port :position 0}
        binding-row {:id writer :fn-id owner :slot-id slot :value-present false}
        local {owner [{:id owner} [declared] [field] [binding-row] []]}
        birth {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"}
        source (merge (dissoc binding-row :id) birth {:id (random-uuid) :binding-id writer :created-at #inst "2026-01-02"})
        added (assoc birth :id (random-uuid) :fn-slot-id original :slot-id port :position 0 :created-at #inst "2026-01-03")
        copy (assoc added :id (migration/derived-id :membership-version owner (:id added)) :fn-id input :fn-slot-id member)
        row (migration/path-binding {} binding-row false)
        target {:fns {owner {:id owner :input-type-fn-id input} input {:id input}}
                :fields {port field} :members {input [(assoc declared :id member :fn-id input)]}
                :by-id {writer row} :bindings {owner [row]}}
        pin (migration/path-binding {writer {:alias-id port}} binding-row false)
        ctx {:root root :target target :stock (assoc-in target [:bindings owner] [pin])
             :original local :installed local :origins {[[owner []] [slot]] writer}
             :histories {:fn {owner [birth]} :fn-slot {original [added]} :binding {writer [source]}}
             :projected {writer [(migration/path-binding {} source true)]}
             :memberships {member declared} :member-events {member [copy]}}
        check (fn [c optional?]
                (with-redefs [surface/public-free-entries (fn [_ _] [{:slot-id port :optional? optional?}])]
                  (#'frames/late-alias c writer)))
        frame (check ctx false)
        plan {:additions {:input-binding [row] :input-binding-version (get-in ctx [:projected writer])}}
        result (#'frames/apply-writer-edits plan (:edits frame) [(:transition frame)])
        [before after :as events] (get-in result [:additions :input-binding-version])]
    (is (= 2 (count events)))
    (is (= (first (get-in ctx [:projected writer])) before))
    (is (= [writer (:created-at added) [port] nil]
           ((juxt :input-binding-id :created-at :projection-path :change-revision) after)))
    (is (nil? (check ctx true)))
    (doseq [changed [(assoc ctx :origins {})
                     (assoc-in ctx [:projected writer 0 :value-present] true)
                     (assoc-in ctx [:member-events member 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:stock :bindings owner 0 :projection-path] [slot])]]
      (is (nil? (check changed false))))))


(deftest generated-wrapper-can-expose-a-call-before-its-own-request
  (let [[owner input slot payload edge nested] (repeatedly 6 random-uuid)
        request {:id (migration/derived-id :json-wrapper-member owner slot)
                 :fn-id input :slot-id slot :position 2}
        call {:id (ids/fn-slot-id input payload) :fn-id input :slot-id payload :position 3}
        read-port (fn [id via]
                    {:fn-id owner :scope-path via :target-path [id] :expression-kind "projection"
                     :projection-scope-path [] :projection-path [id]})
        trial {:fields {slot {:name "request"}}
               :by-id {edge {:fn-id owner :scope-path [] :expression-kind "ref" :target-path [payload]}}}
        frame {:owner owner :input input :members [call request]
               :routes [(read-port slot [edge]) (read-port payload [nested])]}
        reorder #(#'frames/wrapper-members trial % [:limit :request])]
    (is (= [(assoc call :position 2) (assoc request :position 3)] (reorder frame)))
    (doseq [changed [(assoc-in frame [:members 1 :id] (random-uuid))
                     (assoc-in frame [:members 0 :position] 2)
                     (assoc-in frame [:members 0 :input-default] {:value nil})
                     (assoc-in frame [:routes 0 :scope-path] [edge nested])
                     (assoc-in frame [:routes 1 :projection-path] [slot])
                     (assoc-in frame [:routes 0 :target-path] [payload])]]
      (is (nil? (reorder changed))))
    (is (nil? (#'frames/wrapper-members trial frame [:request :limit])))))


(deftest shared-reader-follows-only-a-verified-immediate-projection
  (let [[owner outer inner slot field] (repeatedly 5 random-uuid)
        source [[owner [outer]] [slot]]
        address [[owner [outer inner]] [field]]
        route {:from address :source source :required? true :actual-type :uuid}
        binding {:expression {:kind :projection} :expected-type :uuid}
        infer (fn [edge read-row stamped?]
                (with-redefs [frames/label-step (fn [_ id] (and stamped? (= inner id)))]
                  (#'frames/reader-relays {} owner {:scopes {[outer inner] {:bindings {address read-row}}}
                                                    :projections [edge]})))]
    (is (= {[[outer inner] [field]] [[outer] [slot]]} (infer route binding true)))
    (is (empty? (infer route binding false)))
    (is (empty? (infer (assoc route :required? false) binding true)))
    (is (empty? (infer (assoc route :source [[owner []] [slot]]) binding true)))
    (is (empty? (infer route (assoc binding :expected-type :text) true)))
    (is (empty? (infer route (assoc binding :expression {:kind :value}) true)))))


(deftest optional-relay-preserves-physical-identity-and-presence
  (let [[owner outer inner slot] (repeatedly 4 random-uuid)
        source [[owner [outer]] [slot]]
        address [[owner [outer inner]] [slot]]
        route {:from address :source source :required? false :actual-type :any}
        binding {:expression {:kind :projection} :expected-type :any}
        field {:kind :input-field :address source :type :any :required false :required-now? false :whole-bindable? true}
        infer (fn [edge exposed]
                (with-redefs [frames/label-step (constantly true)]
                  (#'frames/reader-relays {} owner {:scopes {[outer inner] {:bindings {address binding}}}
                                                    :public-input {:routes {[:arg] exposed}}
                                                    :projections [edge]})))]
    (is (= {[[outer inner] [slot]] [[outer] [slot]]} (infer route field)))
    (is (empty? (infer route (assoc field :required-now? true))))
    (is (empty? (infer route (assoc field :type :text))))
    (let [other [[owner [outer]] [(random-uuid)]]]
      (is (empty? (infer (assoc route :source other) (assoc field :address other)))))))


(deftest new-writers-can-use-only-their-own-installations-member-order
  (let [[root owner slot member change writer] (repeatedly 6 random-uuid)
        before {:id (random-uuid) :branch-id root :fn-slot-id member :fn-id owner :slot-id slot
                :position 0 :created-at #inst "2026-01-01"}
        after (assoc before :id (random-uuid) :change-id change :change-revision 12
                     :created-at #inst "2026-01-02" :position 2)
        current {:id member :fn-id owner :slot-id slot :position 2}
        event (assoc (select-keys after [:branch-id :change-id :change-revision :created-at])
                     :id (random-uuid) :binding-id writer :fn-id owner)
        check (fn [row versions]
                (#'frames/moved-input {:root root :histories {:binding {writer versions}}}
                                      row [before after] [{:id writer}]))]
    (is (= after (check current [event])))
    (is (nil? (check (assoc current :position 0) [event])))
    (is (nil? (check current [(assoc event :change-id (random-uuid))])))
    (is (nil? (check current [(assoc event :change-revision 11)])))
    (is (nil? (check current [event (assoc event :id (random-uuid))])))))


(deftest generated-projections-stop-at-an-inherited-identity-relay
  (let [[root owner base parent child edge link key field source-field change] (repeatedly 11 random-uuid)
        event (fn [id row]
                (merge row {:id (random-uuid) :input-binding-id id :branch-id root :change-id change
                            :change-revision 7 :created-at #inst "2026-01-01"}))
        row {:id key :fn-id owner :scope-path [edge link] :target-path [field] :value-present false
             :expression-kind "projection" :projection-scope-path [] :projection-path [source-field]}
        expected (assoc row :scope-path [edge])
        relay (assoc row :id (random-uuid) :fn-id parent :scope-path [link] :projection-path [field])
        ctx {:root root :target {:fns {owner {:parent-ids [base]}}}
             :stock {:bindings {parent [relay]}}
             :projected {key [(event key row)]
                         edge [(event edge {:fn-id base :expression-kind "ref" :ref-fn-id parent})]
                         link [(event link {:fn-id parent :expression-kind "ref" :ref-fn-id child})]}}
        propose #(#'frames/forwarded-projection % row expected)]
    (is (= [key {:scope-path [edge]}] (propose ctx)))
    (is (nil? (propose (assoc-in ctx [:projected link 0 :change-revision] 8))))
    (is (nil? (propose (assoc-in ctx [:stock :bindings parent 0 :projection-path] [source-field]))))
    (is (nil? (propose (assoc-in ctx [:target :fns owner :parent-ids] [parent]))))
    (is (nil? (propose (assoc-in ctx [:origins [[owner [edge]] [field]]] (random-uuid)))))
    (is (nil? (propose (assoc-in ctx [:histories :binding key] [{}]))))
    (is (nil? (propose (update-in ctx [:projected key] conj (event key row)))))))


(deftest effect-only-changes-retain-the-original-function-event
  (let [[root owner] (repeatedly 2 random-uuid)
        before {:fn-id owner :branch-id root :id (random-uuid) :created-at #inst "2026-01-01"
                :expects-effects ["io"]}
        after (assoc before :id (random-uuid) :created-at #inst "2026-01-02" :expects-effects [])
        birth #(#'frames/effect-declaration-birth root {:id owner :expects-effects []} [% before])]
    (is (= before (birth after)))
    (is (nil? (birth (assoc after :expects-effects ["network"]))))
    (is (nil? (birth (assoc after :branch-id (random-uuid)))))
    (is (nil? (birth (assoc after :return-type-fn-id (random-uuid)))))
    (is (nil? (birth (assoc after :lambda-params ["request"]))))))


(deftest inherited-empty-request-annotation-follows-the-parent-change
  (let [[root owner input id slot field] (repeatedly 6 random-uuid)
        source {:fn-id owner :slot-id slot :value-present false :binding-id id :branch-id root
                :id (random-uuid) :created-at #inst "2026-02-01"}
        original [{:id owner} [] [] [] []]
        local (assoc original 3 [{:id id :fn-id owner :slot-id slot :value-present false}])
        row {:id id :fn-id owner :scope-path [] :target-path [slot] :value-present false}
        member {:id (random-uuid) :slot-id field :fn-id input}
        stamp {:id (random-uuid) :branch-id root :change-id (random-uuid) :change-revision 5 :created-at #inst "2026-03-01"}
        parent {:routes [{:target-path [slot] :expression-kind "projection"
                          :projection-scope-path [] :projection-path [field]}]}
        ctx {:root root :target {:bindings {owner [row]} :fields {slot {:name "request"}}}
             :stock {:fields {field {:name "request"}}}
             :origins {[[owner []] [slot]] id}
             :histories {:binding {id [source]}} :projected {id [(migration/path-binding {} source true)]}
             :installed {owner local} :original {owner original}}
        check #(#'frames/request-annotation % owner parent member stamp)
        frame (check ctx)]
    (is (= (assoc row :target-path [field]) (:request-annotation frame)))
    (is (= [id 5 [field]] ((juxt :input-binding-id :change-revision :target-path) (:transition frame))))
    (is (nil? (check (assoc-in ctx [:target :bindings owner 0 :required] true))))
    (is (nil? (check (assoc-in ctx [:installed owner 3 0 :value-present] true))))
    (is (nil? (check (assoc-in ctx [:origins [[owner []] [field]]] (random-uuid)))))
    (is (nil? (check (assoc-in ctx [:projected id 0 :target-path] [field]))))
    (is (nil? (check (update-in ctx [:histories :binding id] conj source))))
    (is (nil? (#'frames/request-annotation ctx owner parent member (assoc stamp :created-at #inst "2026-01-01"))))))


(deftest nested-record-readers-must-have-the-same-source-before-moving
  (let [[owner via nested port record-id field] (repeatedly 6 random-uuid)
        trial {:by-id {via {:ref-fn-id owner}}}
        route {:id (random-uuid) :fn-id (random-uuid) :value-present false :expression-kind "projection"
               :projection-scope-path [] :projection-path [port] :scope-path [via] :target-path [record-id]}
        child (assoc route :id (random-uuid) :scope-path [via nested] :target-path [field])
        frame {:routes [route child]}
        readers [(assoc child :id (random-uuid) :scope-path [nested] :projection-path [record-id])]
        check #(#'frames/duplicate-readers trial % owner readers)]
    (is (= #{child} (check frame)))
    (is (nil? (check (assoc-in frame [:routes 1 :projection-path] [(random-uuid)]))))
    (is (nil? (check (assoc-in frame [:routes 1 :public-root] true))))
    (is (nil? (check (assoc-in frame [:routes 1 :scope-path] [via (random-uuid)]))))
    (is (nil? (check (update frame :routes conj child))))))


(deftest historical-request-paths-require-an-unchanged-visible-reference
  (let [[root id target] (repeatedly 3 random-uuid)
        source {:change-id (random-uuid) :change-revision 5 :created-at #inst "2025-01-02"}
        row {:id id :expression-kind "ref" :ref-fn-id target}
        step {:id (random-uuid) :branch-id root :input-binding-id id :created-at #inst "2025-01-01"
              :expression-kind "ref" :ref-fn-id target :change-id (random-uuid) :change-revision 4}
        visible (fn [& events]
                  (#'history-requests/reference-at
                   {:root root :target {:by-id {id row}} :projected {id events}} source id))]
    (is (= step (visible step)))
    (is (visible (merge step source {:created-at #inst "2025-01-03"})))
    (is (nil? (visible step step)))
    (doseq [changed [{:change-revision 6} {:created-at #inst "2025-01-03"} {:change-revision 5}
                     {:ref-fn-id (random-uuid)} {:input-binding-id (random-uuid)} {:id nil}
                     {:branch-id (random-uuid)} {:deleted-at #inst "2025-01-02"}]]
      (is (nil? (visible (merge step changed)))))))


(deftest resolver-version-proof-checks-intermediate-events
  (let [[root branch id] (repeatedly 3 random-uuid)
        event {:id (random-uuid) :branch-id root :fn-id id :created-at #inst "2025-01-01" :position 0}
        stamp {:created-at #inst "2025-01-02"}
        middle (assoc event :id (random-uuid) :created-at #inst "2025-01-03" :change-revision 3)
        latest (assoc event :id (random-uuid) :created-at #inst "2025-01-04" :change-revision 4)
        stable? #(#'form-resolver/unchanged-since? root stamp %)]
    (is (stable? [latest event middle]))
    (is (stable? [event (assoc middle :branch-id branch :position 2) latest]))
    (is (not (stable? [middle latest])))
    (is (not (stable? [event (assoc middle :position 1) latest])))
    (is (not (stable? [event (assoc middle :deleted-at (:created-at middle)) latest])))))


(deftest installed-resolver-keeps-the-identity-of-the-retired-fields
  (let [[root reader nested shape leaf change] (repeatedly 6 random-uuid)
        descriptor (ids/fn-id "app.forms" :_build-value-form-descriptor)
        active (ids/slot-id descriptor :eff-type)
        old (ids/slot-id (ids/fn-id "app.forms" :resolve-form) :type-expr)
        member (fn [owner field] {:id (random-uuid) :fn-id owner :slot-id field :position 0})
        base (member shape old)
        local-member (member shape active)
        input (member leaf nested)
        early {:branch-id root :created-at #inst "2025-01-01"}
        stamp (assoc early :id (random-uuid) :change-id change :change-revision 5 :created-at #inst "2025-01-02")
        version (fn [m e] [(assoc e :id (random-uuid) :fn-slot-id (:id m))])
        ctx {:root root :target {:fns {descriptor {:input-type-fn-id shape} reader {:input-type-fn-id leaf}}
                                 :members {shape [base local-member] leaf [input]}}
             :memberships (zipmap (map :id [base local-member input]) (repeat {:fn-id descriptor}))
             :member-events {(:id base) (version base early) (:id local-member) (version local-member early)
                             (:id input) (version input stamp)}}
        proof {:heirs #{descriptor} :reader {:fn-id reader :slot-id nested}}
        recover #(#'form-resolver/installed-members % stamp proof)
        {:keys [new retired]} (recover ctx)]
    (is (= #{(:id base) (:id local-member)} (set (map :fn-slot-id retired))))
    (is (= #{old active} (set (map :slot-id retired))))
    (is (every? #(= (:created-at stamp) (:deleted-at %)) retired))
    (is (= 1 (count new)))
    (is (not= (:id base) (:id (first new))))
    (is (= {:value nil} (:input-default (first new))))
    (is (nil? (recover (assoc-in ctx [:member-events (:id input) 0 :change-id] (random-uuid)))))
    (is (nil? (recover (assoc-in ctx [:member-events (:id base) 0 :created-at] (:created-at stamp)))))
    (is (nil? (recover (assoc-in ctx [:target :members shape 0 :input-default] {:value 3}))))))


(deftest installed-presence-record-must-be-complete-and-contemporaneous
  (let [root (random-uuid)
        event {:id (random-uuid) :branch-id root :change-id (random-uuid) :change-revision 7 :created-at (java.util.Date.)}
        owner (random-uuid)
        input (random-uuid)
        rows (:rows (form-aliases/two-selectors {} owner input (random-uuid) :value))
        [record] (:fn rows)
        id (:id record)
        members (filterv #(= id (:fn-id %)) (:fn-slot rows))
        fields (set (map :slot-id members))
        target {:fns {id record} :members {id members}
                :fields (into {} (keep #(when (fields (:id %)) [(:id %) %])) (:slot rows))}
        ctx {:root root :target target :input-events {id [event]}
             :member-events (zipmap (map :id members) (repeat [event]))}
        reuse #(#'form-aliases/reuse-presence % event rows)
        proposal (reuse ctx)]
    (is (nil? (:fn proposal)))
    (is (= (:input-binding rows) (:input-binding proposal)))
    (is (= (remove (comp fields :id) (:slot rows)) (:slot proposal)))
    (is (= (remove (comp fields :slot-id) (:fn-slot rows)) (:fn-slot proposal)))
    (is (nil? (reuse (update-in ctx [:target :members id] pop))))
    (is (nil? (reuse (assoc-in ctx [:target :fields (first fields) :required] :changed))))
    (is (nil? (reuse (assoc-in ctx [:input-events id 0 :change-revision] 8))))
    (is (nil? (reuse (assoc-in ctx [:member-events (:id (first members)) 0 :change-id] (random-uuid)))))
    (is (nil? (reuse (update-in ctx [:input-events id] conj event))))))


(deftest installed-alias-order-precedes-new-branch-ports
  (let [existing [{:id :base :position 0} {:id :current :position 0} {:id :value :position 1}]
        expected [{:id :index :position 3} {:id :type :position 1}
                  {:id :current :position 0} {:id :value :position 2} {:id :base :position 0}]
        result (#'frames/branch-members expected existing)]
    (is (= {:base 0 :current 0 :value 1 :type 2 :index 3}
           (into {} (map (juxt :id :position)) result)))
    (is (= result (#'frames/branch-members expected result)))))


(deftest selector-origins-never-overwrite-a-different-writer
  (let [owner (random-uuid)
        root (random-uuid)
        id (random-uuid)
        field (random-uuid)
        path [[owner []] [field]]
        row {:id id :fn-id owner :scope-path [] :target-path [field] :expression-kind "projection"}
        stamp {:id (random-uuid) :branch-id root :change-id (random-uuid) :change-revision 7 :created-at (java.util.Date.)}
        frame {:owner owner :events [stamp]}
        ctx {:root root :target {:bindings {owner [row]}}
             :projected {id [(assoc (merge row stamp) :input-binding-id id)]}}
        recover #(#'frames/selector-origins %1 %2 frame)]
    (is (= {path id} (recover ctx {})))
    (is (= {path id} (recover ctx {path id})))
    (is (nil? (recover ctx {path (random-uuid)})))
    (is (nil? (recover ctx {[[owner []] [(random-uuid)]] id})))
    (is (nil? (recover (assoc-in ctx [:projected id 0 :change-revision] 8) {})))
    (is (nil? (recover (assoc-in ctx [:projected id 0 :scope-path] [(random-uuid)]) {})))
    (is (nil? (recover (update-in ctx [:target :bindings owner] conj (assoc row :id (random-uuid))) {})))))


(deftest option-capture-requires-the-same-enum-and-an-empty-default
  (let [[root owner collection field] (repeatedly 4 random-uuid)
        enum (ids/fn-id "app.forms" :_control-enum)
        mapper (ids/fn-id "core.hof" :map)
        getter (ids/fn-id "core.collections" :get)
        ref-row (fn [id port callee]
                  {:id (random-uuid) :fn-id id :scope-path [] :target-path [port]
                   :expression-kind "ref" :ref-fn-id callee :value-present false})
        literal (fn [key value]
                  {:id (random-uuid) :fn-id collection :scope-path [] :target-path [(ids/slot-id getter key)]
                   :expression-kind "value" :value value :value-present true})
        writer (ref-row owner field enum)
        callback (ref-row owner (ids/slot-id mapper :func) (random-uuid))
        input (ref-row owner (ids/slot-id mapper :coll) collection)
        source (ref-row collection (ids/slot-id getter :coll) enum)
        key-row (literal :key :members)
        default (literal :default [])
        rows [writer callback input source key-row default]
        stamp {:id (random-uuid) :branch-id root :change-id (random-uuid) :change-revision 7 :created-at (java.util.Date.)}
        projected (into {} (map (fn [row] [(:id row) [(assoc stamp :input-binding-id (:id row))]])) rows)
        ctx {:root root :target {:bindings (group-by :fn-id rows) :by-id (into {} (map (juxt :id identity)) rows)
                                 :fns {collection {:parent-ids [getter]}}}
             :list-paths (delay {}) :projected projected}
        frame {:owner owner :members [{:slot-id field}]
               :routes [{:scope-path [(:id callback)] :expression-kind "projection"
                         :projection-scope-path [] :projection-path [field]}]}
        nested {:routes [{:scope-path [(:id input) (:id writer)]}]}
        prepare #(form-branch/prepare-render %1 [%2 nested] (constantly true))
        [updated [guarded caller]] (prepare ctx frame)
        check (migration/derived-id :archived-guarded-capture (:id writer))]
    (is (= [check] (get-in guarded [:edits (:id writer) :scope-path])))
    (is (= [(:id input) check (:id writer)] (get-in caller [:routes 0 :scope-path])))
    (is (= [check (:id writer)] (get-in @(:list-paths updated) [(:id writer) :path])))
    (is (= 7 (get-in updated [:projected check 0 :change-revision])))
    (is (nil? (prepare ctx (assoc-in frame [:routes 0 :scope-path] [(:id input)]))))
    (doseq [changed [(assoc-in ctx [:target :bindings collection 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:target :bindings collection 2 :value] [nil])
                     (update-in ctx [:target :bindings collection] pop)
                     (assoc-in ctx [:projected (:id default) 0 :change-revision] 8)
                     (assoc-in ctx [:target :by-id check] writer)]]
      (is (nil? (prepare changed frame))))))


(deftest branch-path-relay-preserves-the-authored-field-and-every-reader
  (let [[owner caller input field other id first-edge second-edge] (repeatedly 8 random-uuid)
        prefix [(random-uuid) (random-uuid)]
        text (ids/primitive-fn-id :text)
        annotation {:id id :fn-id owner :scope-path [] :target-path [field] :type-override-fn-id text}
        context {:target {:fields {field {:name "form-path" :type-fn-id text}} :bindings {owner [annotation]}}
                 :list-paths (delay {})}
        sites [{:uses [first-edge] :slot-id field} {:uses [second-edge] :slot-id other}]
        rows (mapv (fn [{:keys [uses slot-id]}]
                     {:id (random-uuid) :fn-id caller :scope-path (into prefix uses) :target-path [slot-id]
                      :expression-kind "projection" :projection-scope-path [] :projection-path [field]}) sites)
        reference {:by-id {} :fns {owner {:input-type-fn-id input}}
                   :members {input [{:id (random-uuid) :slot-id other :position 4}]}
                   :bindings {owner [(assoc annotation :scope-path [first-edge])] caller rows}}
        convert (fn [model readers]
                  (with-redefs [routes/supplied-reader-ownership (fn [& _] {:readers readers})]
                    (#'form-branch/relay-path context model owner caller prefix (random-uuid) (random-uuid))))
        result (convert reference sites)]
    (is (= annotation (get-in result [:by-id id])))
    (is (= [field 5] ((juxt :slot-id :position) (last (get-in result [:members input])))))
    (is (= [[prefix [field]]] (mapv (juxt :scope-path :target-path) (get-in result [:bindings caller]))))
    (is (= #{[[first-edge] [field]] [[second-edge] [other]]}
           (into #{} (map (juxt :scope-path :target-path)) (rest (get-in result [:bindings owner])))))
    (is (nil? (convert reference (pop sites))))
    (is (nil? (convert (update-in reference [:bindings caller] pop) sites)))
    (is (nil? (convert (assoc-in reference [:bindings owner 0 :id] (random-uuid)) sites)))
    (is (nil? (convert (assoc-in reference [:bindings caller 1 :projection-scope-path] [second-edge]) sites)))
    (is (nil? (convert reference (assoc-in sites [1 :callbacks] [[owner field caller first-edge]]))))))


(deftest preexisting-form-reader-requires-one-earlier-matching-root-version
  (let [[root id target] (repeatedly 3 random-uuid)
        row {:id id :expression-kind "ref" :ref-fn-id target :scope-path [] :target-path [(random-uuid)]}
        version (assoc row :id (random-uuid) :branch-id root :input-binding-id id :created-at (java.util.Date. 1))
        stamp {:change-id (random-uuid) :change-revision 7 :created-at (java.util.Date. 2)}
        context {:root root :stock {:by-id {id row}} :target {:by-id {id row}} :projected {id [version]}}
        valid? #(#'frames/form-step? % stamp [id version])]
    (is (valid? context))
    (is (not (valid? (assoc context :root (random-uuid)))))
    (is (not (valid? (assoc-in context [:target :by-id id :ref-fn-id] (random-uuid)))))
    (is (not (valid? (assoc-in context [:stock :by-id id :scope-path] [(random-uuid)]))))
    (is (not (valid? (update-in context [:projected id] conj version))))
    (is (not (#'frames/form-step? context (assoc stamp :created-at (java.util.Date. 0)) [id version])))))


(deftest child-ports-must-be-absent-at-every-original-occurrence
  (doseq [port [:attrs :children]]
    (let [[owner writer child a b] (repeatedly 5 random-uuid)
          hiccup (ids/fn-id "web.html" :hiccup)
          field (ids/slot-id hiccup port)
          graph {:items-by-binding {writer [{:id a :ref-fn-id child} {:id b :ref-fn-id child}]}
                 :fn-map {child {:parent-ids [hiccup]}}}
          children {a child b child}
          occurrence (fn [id]
                       {:reader {:fn-id child :slot-id field :uses [id] :callbacks []}
                        :origin {:kind :absent}})
          trace {:complete? true :reads [(occurrence a) (occurrence b)]}
          accepted? (fn [model observe]
                      (with-redefs [surface/surface-entries (constantly [])
                                    surface/surface-names (constantly {:names [:item]})
                                    surface/translate-arguments (fn [_ args] args)
                                    routes/forwarding-origin-index (fn [_ _ args] (observe args))
                                    routes/native-reader-slots (fn [_ _] #{field})]
                        (#'execution-items/omitted-port? model owner writer children port)))]
      (is (accepted? graph (constantly trace)))
      (is (not (accepted? (assoc-in graph [:binding-by-fn-slot [child field]] {:value-present true}) (constantly trace))))
      (is (not (accepted? graph #(if (false? (:item %)) (assoc-in trace [:reads 1 :origin :kind] :supplied) trace))))
      (doseq [changed [(assoc trace :complete? false)
                       (assoc-in trace [:reads 0 :reader :fn-id] owner)
                       (assoc-in trace [:reads 0 :reader :callbacks] [a])
                       (update trace :reads pop)
                       (update trace :reads conj (occurrence a))]]
        (is (not (accepted? graph (constantly changed))))))))


(deftest naming-an-occupied-service-port-preserves-the-writer-origin
  (let [[owner field writer input edge] (repeatedly 5 random-uuid)
        stamp {:id (random-uuid) :branch-id (random-uuid) :created-at #inst "2026-01-01"}
        birth (assoc stamp :id (random-uuid) :created-at #inst "2026-01-02")
        label {:id (random-uuid) :fn-id owner :scope-path [] :target-path [field]
               :public-name "merged-headers" :value-present false}
        route {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [input]
               :expression-kind "projection" :projection-scope-path [] :projection-path [field] :value-present false}
        address [[owner []] [field]]
        plan {:mapping {:binding-origins {address writer}}
              :additions {:input-binding [] :input-binding-version []}}
        result (#'frames/install plan {:events [stamp] :steps {edge stamp} :routes [route]
                                       :labels [label] :adapter-stamps {(:id label) birth}})]
    (is (= {address writer [[owner [edge]] [input]] (:id route)} (get-in result [:mapping :binding-origins])))
    (is (= [route label] (get-in result [:additions :input-binding])))
    (let [free (#'frames/install (assoc plan :mapping {:binding-origins {}}) {:events [stamp] :labels [label]})]
      (is (= (:id label) (get-in free [:mapping :binding-origins address]))))
    (is (= [[(:id route) (:created-at stamp)] [(:id label) (:created-at birth)]]
           (mapv (juxt :input-binding-id :created-at) (get-in result [:additions :input-binding-version]))))))


(deftest a-verified-family-does-not-exempt-an-independent-use-of-its-dependency
  (let [[owner checked shared] (repeatedly 3 random-uuid)
        trial {:bindings {owner [{:ref-fn-id checked}] checked [{:ref-fn-id shared}]}}
        walk #(#'frames/matched-closure % #{owner} owner #{checked})]
    (is (= #{owner checked} (walk trial)))
    (is (nil? (walk (update-in trial [:bindings owner] conj {:ref-fn-id shared}))))
    (is (nil? (walk (assoc-in trial [:fns owner :parent-ids] [shared]))))))


(deftest header-callers-use-the-installed-parent-before-checking-the-child
  (let [[parent child] (sort (repeatedly 2 random-uuid))
        [a b] (repeatedly 2 random-uuid)
        ctx {:target {:by-id {a {:fn-id parent} b {:fn-id child}}}}
        plan {:exceptions [{:id a :code :cross-reference-input} {:id b :code :cross-reference-input}]}
        calls (atom [])
        check (fn [current result _ verified issues owner]
                (swap! calls conj owner)
                (cond
                  (= parent owner) [(assoc current :installed parent) (update result :exceptions subvec 1) parent]
                  (and (= parent (:installed current)) (verified parent) (= #{b} (set (keys issues))))
                  [current (assoc result :exceptions []) child]))]
    (with-redefs-fn {#'frames/header-caller check}
      #(is (empty? (:exceptions (#'frames/header-callers ctx plan {} #{})))))
    (is (= [parent child] @calls))))


(deftest retargeting-preserves-the-writer-birth-and-the-current-call-separately
  (let [[root owner slot id] (repeatedly 4 random-uuid)
        before {:branch-id root :fn-id owner :slot-id slot :binding-id id :id (random-uuid)
                :value-present false :ref-fn-id (random-uuid) :created-at #inst "2025-01-01"}
        after (assoc before :id (random-uuid) :ref-fn-id (random-uuid) :created-at #inst "2025-03-01")
        versions (mapv #(migration/path-binding {} % true) [after before])
        row (migration/path-binding {} (assoc (dissoc after :binding-id) :id id) false)
        ctx {:root root :histories {:binding {id [after before]}} :projected {id versions}
             :origins {[[owner []] [slot]] id} :target {:by-id {id row}}}
        check #(#'frames/writer-history % id)
        proof (check ctx)]
    (is (= before (::frames/writer-birth proof)))
    (is (= (first versions) (::frames/writer-current proof)))
    (is (nil? (check (assoc ctx :origins {}))))
    (is (nil? (check (update-in ctx [:projected id] pop))))
    (is (nil? (check (assoc-in ctx [:target :by-id id :ref-fn-id] (:ref-fn-id before)))))
    (doseq [changed [(assoc after :branch-id (random-uuid)) (assoc after :slot-id (random-uuid))
                     (assoc after :created-at (:created-at before)) (assoc after :deleted-at (:created-at after))
                     (assoc after :value-present true) (assoc after :ref-fn-id (:ref-fn-id before))]]
      (is (nil? (check (-> ctx
                           (assoc-in [:histories :binding id 0] changed)
                           (assoc-in [:projected id 0] (migration/path-binding {} changed true)))))))))


(deftest optional-descendant-relays-require-the-pinned-projection-and-every-step
  (let [[owner parent root outer middle inner slot local id] (repeatedly 9 random-uuid)
        source [[owner [outer]] [slot]]
        address [[owner [outer middle inner]] [local]]
        row {:id id :fn-id parent :expression-kind "projection" :scope-path [middle inner]
             :projection-scope-path [] :target-path [local] :projection-path [slot]}
        binding {:binding-id id :origin-fn-id parent :expression {:kind :projection} :expected-type :any}
        route {:from address :source source :required? false :actual-type :any}
        field {:kind :input-field :address source :type :any :required false :required-now? false :whole-bindable? true}
        analysis {:scopes {[outer] {:fn-id parent} [outer middle inner] {:bindings {address binding}}}
                  :public-input {:routes {[:arg] field}} :projections [route]}
        target {:by-id {id row} :fields {slot {:name "arg"} local {:name "arg"}}}
        ctx {::frames/installed-readers true :root root :target target :stock target
             :projected (into {} (map (fn [edge] [edge [{:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}]])
                                      [middle inner id]))}
        infer #(#'frames/reader-relays % owner analysis)]
    (is (= {[[outer middle inner] [local]] [[outer] [slot]]} (infer ctx)))
    (is (empty? (infer (dissoc ctx ::frames/installed-readers))))
    (is (empty? (infer (update ctx :projected dissoc middle))))
    (is (empty? (infer (assoc-in ctx [:target :fields slot :name] "other"))))
    (is (empty? (infer (assoc-in ctx [:stock :by-id id :scope-path] [inner]))))))


(deftest installed-reference-can-feed-two-visible-aliases-without-a-hidden-read
  (let [[owner target writer slot left right a b] (repeatedly 8 random-uuid)
        row {:id writer :target-path [slot] :scope-path [] :expression-kind "ref" :ref-fn-id target}
        trial {:fields {slot {:name "arg"}} :bindings {owner [row]}}
        ctx {::frames/installed-readers true :graph {:binding-by-fn-slot {[owner slot] row}} :list-paths (delay {})}
        field (fn [edge id] {:kind :input-field :address [[owner [edge]] [id]] :whole-bindable? true})
        analysis {:status :checked :public-input {:routes {[:left :arg] (field left a) [:right :arg] (field right b)}}}
        reads [{:uses [left] :slot-id a} {:uses [right] :slot-id b}]
        check (fn [context actual]
                (with-redefs [routes/reference-reader-index
                              (constantly {:complete? true :readers-by-origin {{:binding-id writer} actual}})]
                  (#'frames/shared-reference-readers context trial owner analysis slot)))]
    (is (= #{[a] [b]} (set (map :target-path (check ctx reads)))))
    (is (nil? (check (dissoc ctx ::frames/installed-readers) reads)))
    (is (nil? (check ctx (pop reads))))
    (is (nil? (check ctx (assoc-in reads [0 :uses] [right]))))))


(deftest independent-labels-need-stable-steps-and-the-same-projection-history
  (let [[owner edge writer slot root] (repeatedly 5 random-uuid)
        event {:input-binding-id writer :id (random-uuid) :branch-id root :created-at #inst "2025-01-01"}
        ctx {:root root :installed {owner [:definition]} :projected {edge [(assoc event :input-binding-id edge)]}}
        route {:id (random-uuid) :fn-id owner :scope-path [(random-uuid)] :target-path [slot]
               :expression-kind "projection" :projection-scope-path [] :projection-path [slot] :value-present false}
        frame {:owner owner :routes [route] :events [event]}
        label {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [slot]
               :public-name "input" :public-root true :value-present false}
        check (fn [context f names]
                (with-redefs [frames/original-events
                              (fn [proof installed routes]
                                (when (and (:current-projections? proof) (= [:definition] installed) (= [route] routes))
                                  [event]))]
                  (#'frames/independent-labels? context f names)))]
    (is (check ctx frame [label]))
    (is (not (check (update-in ctx [:projected edge] conj event) frame [label])))
    (is (not (check ctx (assoc frame :events [(assoc event :id (random-uuid))]) [label])))
    (is (not (check ctx frame [label route])))
    (is (not (check ctx frame [(assoc label :fn-id (random-uuid))])))))


(deftest installed-refinement-keeps-omission-local-to-the-guard
  (let [owner (ids/fn-id "core.refinements" :ensure-positive-int)
        input (random-uuid)
        [value constraint label] (repeatedly 3 random-uuid)
        fields {value {:name "value"} constraint {:name "constraint"} label {:name "refine-name"}}
        absent (migration/derived-id :refinement-omitted-value owner)
        writers (mapv (fn [id]
                        {:id (random-uuid) :fn-id owner :scope-path [] :target-path [id]
                         :expression-kind "value" :value-present true}) [constraint label])
        issues (mapv #(select-keys % [:id]) writers)
        stamp {:id (random-uuid) :created-at 4}
        ctx {:target {:fns {owner {:input-type-fn-id input}} :fields fields
                      :members {input [{:slot-id value :position 0}]}
                      :by-id (into {} (map (juxt :id identity)) writers)}
             :origins (into {} (map (fn [r] [[[owner []] (:target-path r)] (:id r)])) writers)
             :projected {} :stock {:members {input [{:slot-id absent}]}}}
        candidate (fn [c _]
                    (when (empty? (get-in c [:stock :members input]))
                      {:members [{:slot-id label :position 1} {:slot-id constraint :position 2}]
                       :routes [] :events [stamp {:id (random-uuid) :created-at 2}]}))
        propose #(refinements/installed-frame % owner issues candidate)
        frame (propose ctx)
        [literal fallback] (:routes frame)]
    (is (= 3 (:position (last (:members frame)))))
    (is (= [absent] (:target-path literal) (:projection-path fallback)))
    (is (:value-present literal))
    (is (nil? (:value literal)))
    (is (= [value] (:target-path fallback)))
    (is (= stamp (get-in frame [:births absent]) (get-in frame [:adapter-stamps (:id fallback)])))
    (is (nil? (propose (assoc-in ctx [:target :fields absent] {}))))
    (is (nil? (propose (assoc-in ctx [:origins [[owner []] [value]]] (random-uuid)))))
    (is (nil? (propose (assoc-in ctx [:projected (:id literal)] [stamp]))))
    (is (nil? (propose (assoc-in ctx [:target :by-id (:id (first writers)) :value-present] false))))))


(deftest child-reader-follows-the-inherited-reference-before-its-projection
  (let [[parent edge port head tail branch] (repeatedly 6 random-uuid)
        scope [head edge tail]
        stored {:id edge :fn-id parent :scope-path [head] :target-path [port]
                :expression-kind "ref" :ref-fn-id (random-uuid) :value-present false}
        lexical [(migration/derived-id :lexical-field edge)]
        key-id (migration/derived-id :lexical-read edge [head] [port])
        reader {:id key-id :fn-id parent :scope-path [head] :target-path [port]
                :expression-kind "projection" :projection-scope-path [] :projection-path lexical :value-present false}
        stamp {:id (random-uuid) :created-at #inst "2026-04-04" :branch-id branch}
        ctx {:root branch :stock {:by-id {edge stored}}
             :target {:by-id {edge (assoc stored :scope-path [] :target-path lexical) key-id reader}}
             :projected (zipmap (conj scope key-id) (repeat [stamp]))}
        redirect #(#'frames/inherited-lexical-path % parent scope stamp)]
    (is (= [edge tail] (redirect ctx)))
    (doseq [changed [(assoc-in ctx [:target :by-id edge :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:target :by-id key-id :public-root] true)
                     (assoc-in ctx [:target :by-id key-id :projection-path] [(random-uuid)])
                     (assoc-in ctx [:projected key-id 0 :created-at] #inst "2026-04-05")
                     (update ctx :projected dissoc head)]]
      (is (nil? (redirect changed))))))


(deftest forwarded-members-require-the-original-single-input
  (let [[owner field edge] (repeatedly 3 random-uuid)
        ctx {:target {:fields {field {:name "request"}}}}
        frame {:owner owner :members [{:slot-id field}] :routes [{:scope-path [edge] :target-path [field] :projection-path [field]}]}
        plan (fn [proposed accepted]
               (with-redefs [surface/surface-names (constantly {:names [:request] :accepted accepted})]
                 (#'frames/forwarded-member ctx proposed)))]
    (is (= frame (plan frame #{:request})))
    (is (nil? (plan frame #{:request :alias})))
    (doseq [changed [(assoc-in frame [:routes 0 :target-path] [(random-uuid)])
                     (assoc-in frame [:routes 0 :projection-path] [(random-uuid)])
                     (assoc-in frame [:routes 0 :public-root] true)
                     (update frame :members conj {:slot-id (random-uuid)})]]
      (is (nil? (plan changed #{:request}))))))


(deftest forwarded-members-install-only-complete-ordered-chains
  (let [[outer inner unrelated] (repeatedly 3 random-uuid)
        ctx {:installed {outer [] inner [] unrelated []}
             :target {:bindings {outer [{:ref-fn-id inner}]}}}
        selected (fn [failure]
                   (with-redefs [frames/missing-projections (fn [_ id] {:owner id :members [id]})
                                 frames/forwarded-member (fn [_ frame] frame)
                                 frames/add-frame (fn [trial _] trial)
                                 frames/same-nested-call? (fn [_ _ id] (not= failure [:contract id]))
                                 frames/checked-inputs (fn [_ _ _ _ id] (if (= failure [:order id]) :named :ordered))
                                 frames/install-support (fn [_ _ support _] (set (map :owner support)))]
                     (#'frames/replay-forwarded-members ctx {} {})))]
    (is (= #{outer inner unrelated} (selected nil)))
    (is (= #{inner unrelated} (selected [:order outer])))
    (is (= #{unrelated} (selected [:order inner])))
    (is (= #{unrelated} (selected [:contract inner])))))


(deftest existing-field-needs-a-unique-direct-reader
  (let [[owner input field target edge root] (repeatedly 6 random-uuid)
        frame {:owner owner :input input :members []
               :routes [{:scope-path [edge] :target-path [target] :projection-path [field]}]}
        source {:ext-name :chain :slot-id target}
        site {:uses [edge] :slot-id target}
        ctx {:root root :projected {edge [{:id (random-uuid) :branch-id root :created-at #inst "2026-03-04"}]}
             :target {:members {input [{:slot-id field}]}
                      :fields {field {:name "chain"} target {:name "chain"}}
                      :by-id {edge {:expression-kind "ref" :ref-fn-id (random-uuid)}}}}
        accepted? (fn [context entries reads]
                    (with-redefs [frames/same-nested-call? (constantly true)
                                  surface/public-free-entries (constantly entries)
                                  routes/supplied-reader-ownership (constantly {:readers reads})]
                      (#'frames/forwarded-existing? context frame)))]
    (is (accepted? ctx [source] [site]))
    (is (not (accepted? ctx [source] [site site])))
    (is (not (accepted? ctx [source] [(assoc site :callbacks [[owner]])])))
    (is (not (accepted? ctx [source] [(assoc site :uses [(random-uuid)])])))
    (is (not (accepted? ctx [(assoc source :captured? true)] [site])))
    (is (not (accepted? (assoc ctx :projected {}) [source] [site])))))


(deftest existing-reader-sees-installed-forwarding-chain
  (let [[parent child] (repeatedly 2 random-uuid)
        ctx {:installed {parent [] child []} :target {}}
        selected (fn [order]
                   (with-redefs [frames/missing-projections (fn [_ id] {:owner id :members (when (= child id) [id])})
                                 frames/forwarded-member (fn [_ frame] (seq (:members frame)))
                                 frames/forwarded-existing? (constantly true)
                                 frames/add-frame (fn [trial frame] (assoc trial (:owner frame) true))
                                 frames/same-nested-call? (constantly true)
                                 frames/checked-inputs (fn [_ _ trial _ id] (if (= id child) order (when (trial child) :ordered)))
                                 frames/install-support (fn [_ _ support _] (mapv :owner support))]
                     (#'frames/replay-forwarded-members ctx {} {})))]
    (is (= [child parent] (selected :ordered)))
    (is (= [] (selected :different)))))


(deftest conditional-labels-require-the-same-port-in-both-references
  (let [[test then port field] (repeatedly 4 random-uuid)
        branch (fn [id] {:id id :scope-path [] :expression-kind "ref"})
        reader (fn [id]
                 {:scope-path [id (random-uuid)] :target-path [field]
                  :expression-kind "projection" :projection-scope-path [] :projection-path [port]})
        rows [(branch test) (branch then) (reader test) (reader then)]
        shared #'frames/shared-condition-port]
    (is (= [port] (shared rows)))
    (doseq [[key value] [[:public-root true] [:scope-path [test]] [:target-path [(random-uuid)]]
                         [:projection-path [(random-uuid)]] [:projection-scope-path [test]]]]
      (is (nil? (shared (assoc-in rows [3 key] value)))))
    (is (nil? (shared (pop rows))))
    (is (nil? (shared (conj rows (reader test)))))))


(deftest historical-alias-can-repeat-only-its-own-type
  (let [[owner port source narrow native id] (repeatedly 6 random-uuid)
        field {:id port :source-slot-id source :type-fn-id narrow}
        writer {:id id :slot-id source :value-present false :type-override-fn-id narrow}
        approved (assoc writer :type-override-fn-id native)
        row {:fn-id owner :scope-path [] :target-path [source] :expression-kind "projection"
             :projection-scope-path [] :projection-path [port] :type-override-fn-id native}
        target {:fields {source {:type-fn-id native}} :by-id {id row}}
        matches #(boolean (#'frames/repeated-alias-type? %1 owner %2 %3 approved))]
    (is (matches target [field] writer))
    (is (not (matches target [field field] writer)))
    (is (not (matches target [(assoc field :type-fn-id native)] writer)))
    (is (not (matches target [field] (assoc writer :ref-fn-id (random-uuid)))))
    (doseq [[key value] [[:fn-id (random-uuid)] [:projection-path [source]] [:target-path [port]]
                         [:scope-path [(random-uuid)]] [:type-override-fn-id narrow]]]
      (is (not (matches (assoc-in target [:by-id id key] value) [field] writer))))))


(deftest switched-callback-operand-requires-an-intact-projection
  (let [[root owner edge builder slot item callee] (repeatedly 7 random-uuid)
        birth {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"
               :binding-id edge :fn-id owner :list-append true}
        row {:id item :binding-id edge :position 0 :ref-fn-id callee}
        latest (assoc row :id (random-uuid) :branch-id root :item-id item :created-at #inst "2026-03-01")
        prior (assoc latest :id (random-uuid) :ref-fn-id (random-uuid) :created-at #inst "2026-02-01")
        frame {owner [nil nil nil nil [row]]}
        ctx {:root root :original frame :installed frame :histories {:binding {edge [birth]}}
             :target {:by-id {edge {:ref-fn-id builder}
                              item {:fn-id builder :target-path [slot] :scope-path [] :ref-fn-id callee}}}
             :projected {item (mapv (partial #'frames/projected-item-version builder [slot]) [prior latest])}}
        proof #(#'frames/switched-operand % [item [latest prior]])]
    (is (= [item {:path [edge item] :reader-event latest}] (proof ctx)))
    (let [literal (assoc prior :ref-fn-id nil :value [:div "Hint"])
          check #(#'frames/switched-operand % [item [literal latest]])
          replaced (assoc-in ctx [:projected item 0] (#'frames/projected-item-version builder [slot] literal))]
      (is (= [item {:path [edge item] :reader-event latest}] (check replaced)))
      (is (nil? (check ctx)))
      (is (nil? (check (assoc-in replaced [:projected item 0 :value] [:div "Edited"])))))
    (let [ordinary {slot {:path [slot]}}
          paths #(-> % (assoc :list-paths (delay ordinary))
                     (assoc-in [:histories :item item] [latest prior])
                     (#'frames/with-reader-history) :list-paths deref)]
      (is (= (assoc ordinary item (second (proof ctx))) (paths ctx)))
      (is (= ordinary (paths (update-in ctx [:projected item] rest))))
      (let [issue {:code :cross-reference-input :id edge}
            replay (fn [ctx]
                     (with-redefs-fn {#'frames/writer-family
                                      (fn [current plan _ _ _]
                                        (when (= latest (get-in @(:list-paths current) [item :reader-event]))
                                          [current (assoc plan :exceptions [])]))}
                       #(#'frames/replay-writers (-> ctx
                                                     (assoc :list-paths (delay ordinary))
                                                     (assoc-in [:histories :item item] [latest prior])
                                                     (assoc-in [:target :by-id edge :fn-id] owner))
                                                 {:exceptions [issue]} nil)))]
        (is (empty? (:exceptions (replay ctx))))
        (is (= [issue] (:exceptions (replay (update-in ctx [:projected item] rest)))))))
    (doseq [changed [(update-in ctx [:projected item] rest)
                     (assoc-in ctx [:projected item 0 :ref-fn-id] callee)
                     (assoc-in ctx [:installed owner 4 0 :position] 1)
                     (assoc-in ctx [:target :by-id edge :ref-fn-id] (random-uuid))]]
      (is (nil? (proof changed))))
    (doseq [changed [(assoc prior :position 1) (assoc prior :branch-id (random-uuid))
                     (assoc prior :created-at (:created-at latest))]]
      (is (nil? (#'frames/switched-operand ctx [item [latest changed]]))))))


(deftest installed-table-and-csv-transitions-keep-earlier-bindings-and-memberships
  (doseq [foreign [:fn-slot-id :input-binding-id]]
    (let [[early simultaneous other author] (repeatedly 4 random-uuid)
          activation {:id (random-uuid) :created-at #inst "2026-03-01" :author-id author}
          before {:id (random-uuid) foreign early :created-at #inst "2026-01-01" :position 0}
          current (assoc activation foreign simultaneous :position 1)
          untouched (assoc before foreign other :id (random-uuid))
          changes {early {:id early :position 2 :author-id nil}
                   simultaneous {:id simultaneous :position 3 :author-id nil}}
          version (fn [key row] (assoc activation key (:id row) :position (:position row)))
          actual (#'paired/transition-versions [before current untouched] foreign changes activation version)]
      (is (= [before (assoc current :position 3) untouched (assoc activation foreign early :position 2)] actual)))))


(deftest usage-adapters-activate-without-overwriting-existing-calls
  (let [[root owner binding author] (repeatedly 4 random-uuid)
        prior {:id (random-uuid) :branch-id root :input-binding-id binding :fn-id owner
               :created-at #inst "2026-01-01" :target-path [(random-uuid)]}
        current (assoc prior :target-path [(random-uuid)])
        stamp {:id (random-uuid) :branch-id root :change-id (random-uuid) :change-revision 7
               :author-id author :created-at #inst "2026-03-01"}
        path [:additions :input-binding-version]
        replay (fn [events at]
                 (get-in (#'rollups/activate-edits (assoc-in {} path events) (assoc-in {} path [prior])
                                                   :input-binding-version :input-binding-id at) path))
        [before after] (replay [current] stamp)]
    (is (= prior before))
    (is (= [binding owner (:target-path current) author 7 (:created-at stamp)]
           (mapv after [:input-binding-id :fn-id :target-path :author-id :change-revision :created-at])))
    (is (not= (:id prior) (:id after)))
    (is (= [prior] (replay [prior] stamp)))
    (is (thrown? clojure.lang.ExceptionInfo (replay [current] (assoc stamp :branch-id (random-uuid)))))
    (is (thrown? clojure.lang.ExceptionInfo (replay [current] (assoc stamp :created-at (:created-at prior)))))
    (is (thrown? clojure.lang.ExceptionInfo (replay [current (assoc current :id (random-uuid))] stamp)))))


(deftest usage-reports-forward-only-checked-requests
  (let [[report exporter unrelated] (repeatedly 3 random-uuid)
        pins {report [:report] exporter [:export] unrelated [:other]}
        issue (fn [id] {:code :rename-projection-required :id id})
        plan {:exceptions (mapv issue [report exporter unrelated])}
        target {:bindings {exporter [{:ref-fn-id report}]}}
        replay (fn [installed matches]
                 (with-redefs [frames/installed-context (fn [_ _ current] {:target target :plan current})
                               requests/installed-relay (fn [ctx id _]
                                                          (when (or (= report id)
                                                                    (not-any? #{(issue report)} (get-in ctx [:plan :exceptions])))
                                                            {:owner id}))
                               frames/install-support (fn [_ current _ lifted]
                                                        (update current :exceptions (partial remove (set lifted))))
                               frames/checked-inputs (fn [_ _ _ _ id] (matches id))]
                   (:exceptions (#'frames/usage-reports {:original pins :installed installed}
                                                        {} plan {} #{report}))))]
    (is (= [(issue unrelated)] (replay pins {report :ordered exporter :ordered})))
    (is (= [(issue exporter) (issue unrelated)] (replay pins {report :ordered exporter :named})))
    (is (= (:exceptions plan) (replay pins {report :different exporter :ordered})))
    (is (= (:exceptions plan) (replay (assoc pins report [:changed]) {report :ordered exporter :ordered})))))


(deftest revised-input-does-not-inherit-a-future-constraint
  (let [[input other] (repeatedly 2 random-uuid)
        birth {:fn-id input :created-at #inst "2026-01-01"}
        typed (assoc birth :constraint [:list :text])
        revision (assoc birth :created-at #inst "2026-02-01" :constraint [:list :int])
        constraints {input {:constraint [:list :int]} other {:constraint [:list :uuid]}}
        prior {:fn-id other}]
    (is (= [(assoc birth :constraint nil) (merge prior (constraints other)) revision]
           (#'frames/input-versions [birth prior] constraints [revision])))
    (is (= [typed revision] (#'frames/input-versions [typed] constraints [revision])))))


(deftest historical-failure-lists-retain-their-versions-across-a-move
  (let [[root binding slot new-slot] (repeatedly 4 random-uuid)
        first-edit {:id (random-uuid) :branch-id root :input-binding-id binding :created-at #inst "2026-01-01"
                    :target-path [slot] :scope-path [(random-uuid)] :value [{:runs 1}]}
        second-edit (assoc first-edit :id (random-uuid) :value [{:runs 2}] :created-at #inst "2026-03-01")
        stamp {:id (random-uuid) :branch-id root :created-at #inst "2026-02-01"
               :change-id (random-uuid) :change-revision 7}
        location {:target-path [new-slot] :scope-path []}
        move #(#'rollups/writer-transition root stamp % location)
        [prior transition current] (move [second-edit first-edit])]
    (is (= first-edit prior))
    (is (= (merge second-edit location) current))
    (is (= [binding (:value first-edit) [] [new-slot] (:created-at stamp) 7]
           (mapv transition [:input-binding-id :value :scope-path :target-path :created-at :change-revision])))
    (doseq [changed [(assoc second-edit :branch-id (random-uuid))
                     (assoc second-edit :input-binding-id (random-uuid))
                     (assoc second-edit :created-at (:created-at stamp))
                     (assoc second-edit :created-at (:created-at first-edit))
                     (assoc second-edit :deleted-at (:created-at second-edit))]]
      (is (thrown? clojure.lang.ExceptionInfo (move [first-edit changed]))))))


(deftest restored-writer-helpers-require-the-original-public-order
  (let [[owner input a b] (repeatedly 4 random-uuid)
        stock {:fns {owner {:id owner :input-type-fn-id input} input {:id input}}
               :members {input [{:id (random-uuid) :slot-id a :position 0}
                                {:id (random-uuid) :slot-id b :position 1}]}
               :fields {a {:id a} b {:id b}} :bindings {}}
        local (-> stock (assoc-in [:members input 0 :position] 1) (assoc-in [:members input 1 :position] 0))
        pinned {owner [:installed]}
        proof (fn [target match]
                (with-redefs [frames/checked-inputs (constantly match)]
                  (#'frames/restored-helper? {:stock stock :target target :installed pinned :original pinned} {} owner)))]
    (is (proof local :ordered))
    (is (not (proof local :named)))
    (doseq [changed [(assoc-in local [:members input 0 :input-default] {:value nil})
                     (assoc-in local [:members input 0 :id] (random-uuid))
                     (assoc-in local [:fields b :required] true)
                     (assoc-in local [:bindings owner] [{:id (random-uuid) :expression-kind "value"}])]]
      (is (not (proof changed :ordered))))))


(deftest numbered-callback-reader-keeps-the-list-owner-and-item-stamp
  (let [[root owner edge builder slot item callee] (repeatedly 7 random-uuid)
        birth {:id (random-uuid) :branch-id root :change-id (random-uuid) :change-revision 7
               :created-at #inst "2026-01-01" :binding-id edge :fn-id owner :list-append true}
        row {:id item :binding-id edge :position 0 :ref-fn-id callee}
        event (-> (merge birth row)
                  (dissoc :fn-id :list-append)
                  (assoc :id (random-uuid) :item-id item :created-at #inst "2026-01-02"))
        frame {owner [nil nil nil nil [row]]}
        ctx {:root root :original frame :installed frame :histories {:binding {edge [birth]} :item {item [event]}}
             :target {:by-id {edge {:ref-fn-id builder}
                              item {:fn-id builder :target-path [slot] :scope-path [] :ref-fn-id callee}}}
             :projected {item [(#'frames/projected-item-version builder [slot] event)]}}
        path {:revision 7 :path [edge item]}
        proof #(#'frames/numbered-reader % item path)]
    (is (= (assoc path :reader-event (assoc event :fn-id owner)) (proof ctx)))
    (doseq [changed [(assoc-in ctx [:histories :binding edge 0 :change-id] (random-uuid))
                     (assoc-in ctx [:histories :binding edge 0 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:histories :item item] [event event])
                     (assoc-in ctx [:installed owner 4 0 :position] 1)
                     (assoc-in ctx [:projected item 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:projected item 0 :target-path] [(random-uuid)])]]
      (is (= path (proof changed))))
    (doseq [changed [(assoc path :revision 8) (assoc path :path [item edge])]]
      (is (= changed (#'frames/numbered-reader ctx item changed))))))


(deftest a-shared-journal-needs-exactly-the-body-and-handler-reads
  (let [owner (random-uuid)
        slot (ids/slot-id (ids/fn-id "core.system" :try) :on-throw)
        journal {:id (random-uuid) :slot-id (random-uuid)}
        edge {:id (random-uuid) :ref-fn-id (random-uuid)}
        graph {:binding-by-fn-slot {[owner slot] edge [owner (:slot-id journal)] journal}}
        body {:name :journal :slot-id (:slot-id journal) :fn-id (random-uuid) :uses [(random-uuid)]}
        handler {:name :journal :slot-id (random-uuid) :fn-id (:ref-fn-id edge) :uses [(:id edge)]
                 :callbacks [[owner slot (:ref-fn-id edge) (:id edge)]]}
        trusted (set (map :fn-id [body handler]))
        prove (fn [complete? readers]
                (with-redefs [routes/reference-reader-index
                              (fn [_ _ _ _] {:complete? complete? :reads (mapv #(hash-map :reader %) readers)})]
                  (#'attempts/journal-readers graph trusted owner journal body)))]
    (is (= handler (prove true [handler body])))
    (is (nil? (prove false [body handler])))
    (is (nil? (prove true [body handler body])))
    (is (nil? (prove true [body (assoc handler :callbacks [])])))
    (is (nil? (prove true [(assoc body :slot-id (random-uuid)) handler])))))


(deftest validation-test-keeps-both-reference-versions
  (let [root (random-uuid)
        id (random-uuid)
        old {:id (random-uuid) :branch-id root :binding-id id :slot-id (random-uuid)
             :ref-fn-id (random-uuid) :created-at (java.util.Date. 1)}
        current (assoc old :id (random-uuid) :created-at (java.util.Date. 2) :ref-fn-id (random-uuid))
        binding {:id id :ref-fn-id (:ref-fn-id current)}
        verify (fn [versions emitted]
                 (#'validation-inputs/history
                  {:root root :histories {:binding {id versions}}
                   :projected {id (mapv #(migration/path-binding {} % true) emitted)}} [binding]))]
    (is (= [old current] (verify [current old] [old current])))
    (is (nil? (verify [old current] [current])))
    (is (nil? (verify [old current] [(assoc old :ref-fn-id (:ref-fn-id current)) current])))
    (is (nil? (verify [old current] [old (assoc current :created-at (:created-at old))])))
    (is (nil? (verify [old] [old])))))


(deftest missing-reference-ports-require-the-original-writer-and-every-projection
  (let [[owner input slot target writer root edge-id] (repeatedly 7 random-uuid)
        event {:id (random-uuid) :branch-id root :binding-id writer :fn-id owner :ref-fn-id target
               :created-at #inst "2026-03-01" :slot-id slot :value-present false}
        edge (migration/path-binding {} event true)
        member {:id (random-uuid) :fn-id input :slot-id slot :position 1}
        reader {:id (random-uuid) :fn-id owner :scope-path [edge-id] :target-path [slot]
                :expression-kind "projection" :projection-scope-path [] :projection-path [slot] :value-present false}
        fields {slot {:id slot :name "source"}}
        ctx {:root root :histories {:binding {writer [event]}} :projected {writer [edge]}
             :target {:fields fields :by-id {writer (assoc edge :id writer)}}
             :stock {:fields fields :members {input [member]} :bindings {owner [reader]}}}
        check #(#'frames/installed-reference-port % owner input {:id writer})]
    (with-redefs-fn {#'frames/matching-ports? (fn [_ stamp rows] (and (= event stamp) (= [reader] rows)))}
      (fn []
        (is (= {:member member :event event :readers [reader]} (check ctx)))
        (is (nil? (check (assoc-in ctx [:projected writer] [edge edge]))))
        (is (nil? (check (assoc-in ctx [:target :by-id writer :scope-path] [edge-id]))))
        (is (nil? (check (assoc-in ctx [:target :members input] [member]))))
        (is (nil? (check (assoc-in ctx [:stock :bindings owner 0 :value-present] true))))
        (is (nil? (check (assoc-in ctx [:stock :bindings owner 0 :projection-path] [(random-uuid)]))))
        (is (nil? (check (assoc-in ctx [:stock :bindings owner] [reader reader]))))))))


(deftest a-stock-literal-can-precede-its-numbered-list-operand
  (let [[owner edge item field id root change builder callee port] (repeatedly 10 random-uuid)
        input (:id (migration/input-type-record {:id owner}))
        path [edge item]
        stamp {:branch-id root :change-id change :change-revision 7 :created-at java.time.Instant/EPOCH}
        source {:fn-id owner :id id :slot-id field :value-present true :value 0}
        event (merge source stamp {:binding-id id :id (random-uuid)})
        birth (assoc stamp :id (random-uuid) :binding-id edge :item-id item :position 0
                     :ref-fn-id callee :created-at (java.time.Instant/ofEpochSecond 2))
        type-id (ids/primitive-fn-id :int)
        approved {:id id :fn-id owner :scope-path path :target-path [field]
                  :expression-kind "value" :value-present true :value 0}
        stock {:fns {owner {:input-type-fn-id input}} :fields {field {:type-fn-id type-id}}
               :members {input []} :bindings {owner [approved]} :by-id {id approved}}
        extra (:additions (scoped/shared-writer {} (constantly nil) source
                                                {:paths [[path [field]]] :projection-births {path birth}}
                                                type-id 0 [event]))
        reader (first (:input-binding extra))
        slot (first (:slot extra))
        local (assoc approved :scope-path [] :target-path [(:id slot)])
        target {:fields {(:id slot) slot} :members {input (:fn-slot extra)}
                :by-id {id local (:id reader) reader edge {:ref-fn-id builder}
                        item {:fn-id builder :target-path [port]}}}
        ctx {:root root :target target :stock stock :installed {owner [source]} :original {owner [source]}
             :graph {:binding-by-fn-slot {[owner field] source}}
             :histories {:binding {id [event]} :item {item [birth]}}
             :projected {id [(assoc (migration/path-binding {} event true) :target-path [(:id slot)])]
                         item [(#'frames/projected-item-version builder [port] birth)]
                         (:id reader) (:input-binding-version extra)}
             :member-events (group-by :fn-slot-id (:fn-slot-version extra))}
        align #'frames/align-delayed-literals
        actual (align ctx)]
    (is (= [local reader] (get-in actual [:bindings owner])))
    (is (= (:fn-slot extra) (get-in actual [:members input])))
    (doseq [changed [(assoc-in ctx [:target :by-id id :value] 1)
                     (assoc-in ctx [:histories :item item 0 :change-revision] 8)
                     (assoc-in ctx [:projected item 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:projected (:id reader) 0 :created-at] (:created-at event))
                     (assoc ctx :member-events {})]]
      (is (= stock (align changed))))))


(deftest usage-row-target-only-falls-back-on-omission
  (let [parent (ids/fn-id "app.secrets" :_find-fn-usages-parent-owners)
        direct (set (for [n (range 4)] {:fn-id parent :name :fn-id :uses [n]}))
        targets (set (for [n (range 240)] {:name :target-fn-id :uses [n]}))
        samples {[:fn-id :target-fn-id] direct
                 [:fn-id] (into direct targets)
                 [:target-fn-id] targets
                 [:target-fn-id :fn-id] targets}
        observe (fn [cases]
                  (with-redefs [surface/surface-names (fn [_ _] {:names [:target-fn-id :fn-id]})
                                routes/usage-readers (fn [_ owner inputs] (when (= owner usage-rows/owner) (cases inputs)))
                                routes/supplied-reader-ownership (constantly {:readers []})]
                    (#'usage-rows/observed {})))]
    (is (= [direct targets []] (observe samples)))
    (doseq [changed [(assoc samples [:fn-id] direct)
                     (assoc samples [:target-fn-id :fn-id] (into direct targets))
                     (update samples [:fn-id :target-fn-id] disj (first direct))]]
      (is (thrown? clojure.lang.ExceptionInfo (observe changed))))))


(deftest lookup-preserves-the-guard-and-every-table-reader
  (let [[edge test-edge field operand] (repeatedly 4 random-uuid)
        guard [[test-edge] [field]]
        accepts? (fn [amend]
                   (with-redefs [surface/surface-names (constantly {:names [:fn-id :target-fn-id]})
                                 routes/usage-readers
                                 (fn [_ owner args]
                                   (if (= usage-rows/owner owner)
                                     [{:uses [operand] :slot-id field}]
                                     (amend args (cond-> [{:uses [edge operand] :slot-id field}]
                                                   (= :fn-id (first args)) (conj {:uses [test-edge] :slot-id field})))))]
                     (#'usage-rows/matches-lookup? {} {} edge guard)))]
    (is (accepts? (fn [_ xs] xs)))
    (is (not (accepts? (fn [args xs] (if (= [:fn-id] args) (pop xs) xs)))))
    (is (not (accepts? (fn [_ xs] (assoc-in xs [0 :uses] [operand])))))
    (is (not (accepts? (fn [_ xs] (conj xs {:uses [test-edge] :slot-id field})))))))


(deftest deletion-keeps-parsed-and-explicit-target-reads-separate
  (let [[edge field] (repeatedly 2 random-uuid)
        parsed #{{:uses [edge] :slot-id field}}
        direct #{{:uses [:guard]}}
        target #{{:uses [:lookup]}}
        both (into direct target)
        route {:scope-path [edge] :target-path [field]}
        reads (fn
                ([_ args] (case args [:fn-id] both [:target-fn-id] target direct))
                ([_ _ args] (if (= :parsed (first args)) parsed target)))
        accepts? (fn [explicit row]
                   (with-redefs [surface/surface-names (constantly {:names [:target-fn-id :parsed]})
                                 routes/usage-readers reads
                                 routes/reference-reader-index
                                 (fn [_ _ _ args]
                                   {:complete? true :readers-by-origin {:source (if (contains? args :target-fn-id) explicit both)}})]
                     (#'usage-rows/same-deletion-reads? {} {} {} row)))]
    (is (accepts? direct route))
    (is (not (accepts? both route)))
    (is (not (accepts? direct (assoc route :scope-path []))))))


(deftest dispatch-follows-the-current-parser-at-its-own-list-position
  (let [[root clause item old current] (repeatedly 5 random-uuid)
        row {:id item :binding-id clause :position 13 :ref-fn-id current}
        version (fn [id n]
                  {:id (random-uuid) :branch-id root :created-at (java.util.Date. n)
                   :ref-fn-id id :binding-id clause :item-id item :position 13})
        events [(version old 1) (version current 2)]
        projected (mapv #(assoc % :id (random-uuid) :input-binding-id item
                                :expression-kind "ref" :scope-path []) events)
        ctx {:root root :target {:by-id {item row}}
             :histories {:item {item events}} :projected {item projected}}
        stamp #(#'dispatch/operand % row)]
    (is (= (peek projected) (stamp ctx)))
    (is (nil? (stamp (assoc-in ctx [:histories :item item 0 :position] 12))))
    (is (nil? (stamp (assoc-in ctx [:histories :item item 1 :binding-id] (random-uuid)))))
    (is (nil? (stamp (assoc-in ctx [:projected item 0 :ref-fn-id] current))))
    (is (nil? (stamp (assoc-in ctx [:projected item 1 :created-at] (java.util.Date. 1)))))
    (is (nil? (stamp (assoc-in ctx [:target :by-id item :ref-fn-id] old))))))


(deftest validation-relay-waits-for-both-the-reader-and-its-field
  (let [[root owner input child port field edge] (repeatedly 7 random-uuid)
        event (fn [n] {:id (random-uuid) :branch-id root :created-at (java.util.Date. n)})
        activation (assoc (event 2) :change-id (random-uuid) :change-revision 7)
        target {:by-id {edge {:ref-fn-id child}} :fns {child {:input-type-fn-id input}}
                :members {input [{:id port :slot-id field}]} :fields {field {:name "request"}}}
        site (#'dispatch/reader-port target :request [[edge (random-uuid)] [(random-uuid)]])
        relay (fn [step stamps]
                (#'dispatch/validation-route {:target target :root root :member-events {port stamps}}
                                             owner {edge step} field site))
        later (event 3)]
    (is (= [[edge] [field]] site))
    (is (= activation (second (relay (event 1) [activation]))))
    (is (= later (second (relay later [activation]))))
    (is (nil? (relay nil [activation])))
    (is (nil? (relay later [(event 1) activation])))))


(deftest published-order-requires-a-permutation-of-copied-owner-fields
  (let [[owner parent root a b] (repeatedly 5 random-uuid)
        local [{:id a :position 0} {:id b :position 1}]
        approved [{:id a :position 1} {:id b :position 0}]
        ctx {:root root :memberships {a {:fn-id owner} b {:fn-id owner}}}
        before (fn [id]
                 {:id (random-uuid) :branch-id root :fn-id (random-uuid)
                  :fn-slot-id id :slot-id (random-uuid) :created-at (java.util.Date. 1)})
        original {a (assoc (before a) :position 0) b (assoc (before b) :position 1)}
        stamp {:id (random-uuid) :branch-id root :change-id (random-uuid)
               :change-revision 9 :created-at (java.util.Date. 2)}
        publish #(#'frames/published-order %1 owner local %2 %3)]
    (with-redefs-fn {#'frames/copied-port-event (fn [_ _ member] (original (:id member)))}
      (fn []
        (let [events (publish ctx approved stamp)]
          (is (= {a 1 b 0} (into {} (map (juxt :fn-slot-id :position)) events)))
          (is (= [9 9] (mapv :change-revision events))))
        (is (nil? (publish (assoc-in ctx [:memberships b :fn-id] parent) approved stamp)))
        (is (nil? (publish ctx (assoc-in approved [0 :position] 2) stamp)))
        (is (nil? (publish ctx approved (dissoc stamp :change-id))))))))


(deftest parsed-write-annotation-preserves-the-retired-reader
  (let [[branch owner field type-id edge old current] (repeatedly 7 random-uuid)
        row {:id edge :fn-id owner :scope-path [] :target-path [field]
             :expression-kind "ref" :ref-fn-id current}
        version (fn [id n]
                  (assoc row :id (random-uuid) :branch-id branch :input-binding-id edge
                         :ref-fn-id id :created-at (java.util.Date. n)))
        prior (version old 1)
        latest (version current 2)
        edit {:type-override-fn-id type-id}
        target {:fns {type-id {:id type-id}} :by-id {edge row} :fields {field {:type-fn-id type-id}}}
        ctx {:root branch :target target :stock (assoc-in target [:by-id edge] (merge row edit))
             :projected {edge [latest prior]}}]
    (is (= {(:id latest) edit} (#'frames/parsed-write-types ctx [row])))
    (is (nil? (#'frames/parsed-write-types (assoc-in ctx [:projected edge] [prior]) [row])))
    (is (nil? (#'frames/parsed-write-types (assoc-in ctx [:target :fields field :type-fn-id] (random-uuid)) [row])))))


(deftest write-relays-only-stop-at-an-existing-local-label
  (let [[edge child step field] (repeatedly 4 random-uuid)
        row {:scope-path [step] :target-path [field] :public-root true :public-name "result"}
        matches? (fn [entry]
                   (#'dispatch/local-label? {:by-id {edge {:ref-fn-id child}} :bindings {child [entry]}}
                                            :result [[edge step] [field]]))]
    (is (matches? row))
    (is (not (matches? (assoc row :public-root false))))
    (is (not (matches? (assoc row :public-name "parsed"))))
    (is (not (matches? (assoc row :scope-path []))))
    (is (not (matches? (assoc row :target-path [(random-uuid)]))))))


(deftest nullable-record-label-requires-both-package-declarations
  (let [field (ids/slot-id (ids/fn-id "app.forms" :_form-field-label-el) :field-name)
        row {:name "field-name" :id field :required false :type-fn-id (ids/primitive-fn-id :text)}
        before [{} [] [row] [] [{:position 0 :value "label"} {:position 2 :value {:as :field-name :type :text}}]]
        after (-> before
                  (assoc-in [2 0 :type-fn-id] (ids/fn-id "core.refinements" :nullable-text))
                  (assoc-in [4 1 :value :type] :nullable-text))
        matches? (fn [value] (#'record-renderer/corrected-label before value))]
    (is (matches? after))
    (is (not (matches? (assoc after 2 (nth before 2)))))
    (is (not (matches? (assoc after 4 (nth before 4)))))
    (is (not (matches? (assoc-in after [4 0 :value] "another label"))))
    (is (not (matches? (assoc-in after [2 0 :id] (random-uuid)))))))


(deftest restored-declaration-matches-physical-reader
  (let [owner (random-uuid)
        field (random-uuid)
        edge (random-uuid)
        via [edge (random-uuid)]
        writer {:id edge :target-path [field]}
        site {:uses via :slot-id field :callbacks []}
        readers {:source #{site}}
        projection {:scope-path via :target-path [field] :expression-kind "projection"
                    :projection-path [field] :projection-scope-path []}
        label {:scope-path via :target-path [field] :public-root true :public-name "source"}
        reference (assoc writer :expression-kind "ref")
        addresses #'frames/reader-addresses]
    (is (= {:source [[owner []] [field]]} (addresses owner writer projection readers)))
    (is (= {:source [[owner via] [field]]} (addresses owner reference label readers)))
    (is (nil? (addresses owner reference projection readers)))
    (is (nil? (addresses owner writer (assoc projection :projection-path [(random-uuid)]) readers)))
    (is (nil? (addresses owner (assoc reference :id (random-uuid)) label readers)))
    (is (nil? (addresses owner reference label {:source #{(assoc site :callbacks [edge])}})))
    (is (nil? (addresses owner reference label {:source #{site (assoc site :uses [edge])}})))
    (is (nil? (addresses owner reference (assoc label :scope-path [edge]) readers)))))


(deftest conditional-request-reader-follows-the-installed-callee
  (let [id (random-uuid)
        root (random-uuid)
        prior (random-uuid)
        current (random-uuid)
        event {:input-binding-id id :branch-id root :ref-fn-id prior :created-at (java.util.Date. 1) :id (random-uuid)}
        later (assoc event :ref-fn-id current :created-at (java.util.Date. 2) :id (random-uuid))
        ctx {:root root :target {:by-id {id {:expression-kind "ref" :ref-fn-id current}}}}
        step #(try (#'conditional-requests/step (assoc ctx :projected {id %}) id)
                   (catch clojure.lang.ExceptionInfo _ nil))]
    (is (= later (step [later event])))
    (is (nil? (step [event])))
    (is (nil? (step [event (assoc later :created-at (:created-at event))])))
    (is (nil? (step [event (assoc later :branch-id (random-uuid))])))
    (is (nil? (step [event (assoc later :deleted-at (:created-at later))])))))


(deftest conditional-route-waits-for-the-inner-declaration
  (let [root (random-uuid)
        call (random-uuid)
        callee (random-uuid)
        input (random-uuid)
        field (random-uuid)
        member (random-uuid)
        event {:id (random-uuid) :branch-id root :fn-id input :slot-id field
               :fn-slot-id member :created-at (java.util.Date. 22)}
        route {:scope-path [call] :target-path [field]}
        target {:by-id {call {:ref-fn-id callee}}
                :fns {callee {:input-type-fn-id input}}
                :members {input [{:slot-id field :id member}]}}
        lookup #(try (#'conditional-requests/destination-event
                      {:root root :target target :member-events {member %}} route)
                     (catch clojure.lang.ExceptionInfo _ nil))]
    (is (= event (lookup [event])))
    (is (nil? (lookup [])))
    (is (nil? (lookup [(assoc event :fn-id (random-uuid))])))
    (is (nil? (lookup [event (assoc event :created-at (java.util.Date. 23))])))))


(deftest mounted-handler-reuses-the-existing-direct-arguments
  (let [[owner child edge root] (repeatedly 4 random-uuid)
        call {:id edge :fn-id owner :ref-fn-id child :scope-path []}
        labels (#'conditional-requests/public-arguments owner edge child [:request :default :limit])
        at {:created-at #inst "2026-03-01"}
        birth (assoc at :id (random-uuid) :branch-id root)
        context {:target {:bindings {owner (conj labels call)}
                          :by-id (into {} (map (juxt :id identity)) labels)
                          :fns {child {:parent-ids [(ids/fn-id "core.logic" :cond)]}}}
                 :projected (zipmap (map :id labels) (repeat [birth])) :root root}
        arguments #(conditional-requests/installed-arguments % owner at)
        id (:id (first labels))]
    (is (= ["request" "default" "limit"] (mapv :public-name (arguments context))))
    (is (nil? (arguments (assoc-in context [:target :by-id id :public-name] "other"))))
    (is (nil? (arguments (update-in context [:target :bindings owner] conj call))))
    (is (nil? (arguments (update-in context [:projected id] conj birth))))
    (is (nil? (arguments (assoc-in context [:projected id 0 :created-at] #inst "2026-03-02"))))))


(deftest branch-overrides-keep-distinct-lazy-defaults
  (let [[owner input left right source target record] (repeatedly 7 random-uuid)
        override (ids/slot-id owner :branch-row)
        slot {:id override :name "branch-row" :type-fn-id (ids/primitive-fn-id :any) :required false}
        reader (fn [id field]
                 {:id id :fn-id owner :scope-path [(random-uuid)] :target-path [(random-uuid)]
                  :projection-path [field] ::conditional-requests/override true})
        a (reader left source)
        b (reader right target)
        first-read {:created-at #inst "2026-01-01"}
        later {:created-at #inst "2026-02-01"}
        select (fn [rows]
                 (#'overrides/select-branches
                  {:target {:fields {}} :projected {}} record
                  [{:owner owner :input input :routes rows :adapter-stamps {left first-read right later}
                    :slots {} :members [] :births {}}
                   {:slot slot :member {:slot-id override}}]))
        {:keys [routes adapter-stamps births]} (select [b a])
        getter (ids/fn-id "core.collections" :get)
        fallback (fn [r]
                   (let [call (first (filter #(= (:scope-path r) (:scope-path %)) routes))
                         via (conj (:scope-path r) (:id call))]
                     (is (= getter (:ref-fn-id call)))
                     (is (= (adapter-stamps (:id call)) (if (= a r) first-read later)))
                     (some #(when (and (= via (:scope-path %)) (= [(ids/slot-id getter :default)] (:target-path %)))
                              (:projection-path %)) routes)))]
    (is (= first-read (births override)))
    (is (= [source] (fallback a)))
    (is (= [target] (fallback b)))
    (is (thrown? clojure.lang.ExceptionInfo (select [a (assoc b :projection-path [source])])))
    (is (thrown? clojure.lang.ExceptionInfo (select [a])))))


(deftest package-name-labels-are-local-to-the-declaring-call
  (let [[owner peer field peer-field a b] (repeatedly 6 random-uuid)
        original [[owner [a]] [field]]
        other [[owner [b]] [peer-field]]
        labels #(#'market-readers/labels owner field %)
        rows (labels #{original other})
        label (first (filter :public-name rows))
        projection (first (filter :expression-kind rows))]
    (is (= 2 (count rows)))
    (is (every? :public-root rows))
    (is (= ["pkg-name" [a] [field]] ((juxt :public-name :scope-path :target-path) label)))
    (is (= [[b] [peer-field] [a] [field]]
           ((juxt :scope-path :target-path :projection-scope-path :projection-path) projection)))
    (is (thrown? clojure.lang.ExceptionInfo (labels #{other})))
    (is (thrown? clojure.lang.ExceptionInfo (labels #{original [[peer [b]] [peer-field]]})))))


(deftest catalog-cell-uses-both-inherited-and-local-membership-dates
  (let [[parent child a b field x y root edge] (repeatedly 9 random-uuid)
        event (fn [input member date]
                {:id (random-uuid) :branch-id root :fn-id input :slot-id field
                 :fn-slot-id member :created-at date})
        earlier (event a x #inst "2026-03-01")
        later (event b y #inst "2026-04-01")
        ctx {:root root
             :target {:fns {parent {:input-type-fn-id a}
                            child {:input-type-fn-id b :parent-ids [parent]}}
                      :by-id {edge {:ref-fn-id child}}
                      :members {a [{:id x :slot-id field}] b [{:id y :slot-id field}]}}
             :member-events {x [earlier] y [later]}}
        birth #(#'market-items/destination % {:scope-path [edge] :target-path [field]})]
    (is (= later (birth ctx)))
    (is (= earlier (birth (update-in ctx [:target :members] dissoc b))))
    (is (thrown? clojure.lang.ExceptionInfo (birth (assoc-in ctx [:member-events y] [earlier]))))
    (is (thrown? clojure.lang.ExceptionInfo (birth (update-in ctx [:member-events x] conj earlier))))))


(deftest catalog-attrs-are-read-only-through-the-lazy-default
  (let [owner (random-uuid)
        relay (ids/slot-id owner :$cell-attrs)
        [call coll key fallback :as rows] (#'market-items/optional-attrs owner relay)
        getter (ids/fn-id "core.collections" :get)]
    (is (= rows (#'market-items/optional-attrs owner relay)))
    (is (= [getter [relay]] ((juxt :ref-fn-id :target-path) call)))
    (is (= [{} :missing] (mapv :value [coll key])))
    (is (every? #(= [(:id call)] (:scope-path %)) [coll key fallback]))
    (is (= [[(ids/slot-id getter :default)] [] [(ids/slot-id (ids/fn-id "web.html" :hiccup) :attrs)]]
           ((juxt :target-path :projection-scope-path :projection-path) fallback)))))


(deftest view-inputs-must-be-distinct-from-the-row-parameter
  (let [[parent edge child] (repeatedly 3 random-uuid)
        hof (ids/fn-id "core.hof" :map)
        slot (ids/slot-id hof :func)
        site {:callbacks [[parent slot child edge]] :uses [edge]}
        ctx {:graph {:fn-map {child {:lambda-params ["row"]}}}
             :target {:fns {parent {:parent-ids [hof]} child {:lambda-params ["row"]}}
                      :fields {slot {:name "func"}}
                      :by-id {edge {:fn-id parent :scope-path [] :target-path [slot]
                                    :ref-fn-id child :expression-kind "ref"}}}}
        capture? #(#'frames/view-capture? % :inputs site)]
    (is (capture? ctx))
    (is (not (capture? (assoc-in ctx [:target :by-id edge :ref-fn-id] (random-uuid)))))
    (is (not (capture? (assoc-in ctx [:target :fns child :lambda-params] ["other"]))))
    (is (not (capture? (-> ctx
                           (assoc-in [:graph :fn-map child :lambda-params] ["inputs"])
                           (assoc-in [:target :fns child :lambda-params] ["inputs"])))))
    (is (not (#'frames/view-capture? ctx :inputs (assoc site :uses [edge edge]))))))


(deftest conditional-storage-keeps-existing-local-sources
  (let [[owner edge storage-edge request parsed other] (repeatedly 6 random-uuid)
        storage (ids/slot-id (ids/fn-id "storage.protocol" :storage-query-call) :storage-query)
        site (fn [via field] {:uses via :slot-id field})
        writers {parsed {:sites [(site [] parsed) (site [edge] other)]}}
        sites {:storage-query [(site [storage-edge] storage)] :request [(site [] request)]}
        leaf (fn [via field] {:kind :input-field :address [[owner via] [field]]})
        analysis {:status :checked
                  :public-input {:routes {:content (leaf [edge] other)
                                          :query (leaf [storage-edge] storage)
                                          :request (leaf [] request)}}}
        recover #(#'conditional-requests/storage-readers {:list-paths (delay {})} owner % writers %2 request)
        rows (recover analysis sites)]
    (is (= [[[edge] [other] [parsed]] [[storage-edge] [storage] [storage]]]
           (mapv (juxt :scope-path :target-path :projection-path) rows)))
    (is (thrown? clojure.lang.ExceptionInfo (recover (update-in analysis [:public-input :routes] dissoc :query) sites)))
    (is (thrown? clojure.lang.ExceptionInfo (recover analysis (assoc sites :request [(site [] other)]))))))


(deftest mounted-request-defaults-cover-all-and-only-the-open-relays
  (let [[caller owner writer edge a b field x y] (repeatedly 9 random-uuid)
        event {:created-at #inst "2026-01-02"}
        relay (fn [id]
                {:fn-id owner :scope-path [id] :target-path [field]
                 :projection-path [field] :expression-kind "projection"})
        proposal {:source {:fn-id caller :ref-fn-id owner :id writer}
                  :scope [edge] :direct-relays [(relay a) (relay b)] :activation event
                  :observations {{:name :request :slot-id field} #{{:kind :absent}}}}
        pin (fn [id path]
              {:id id :fn-id caller :scope-path [edge writer path] :target-path [field]
               :expression-kind "value" :value-present true :value nil})
        pins [(pin x a) (pin y b)]
        ctx {:stock {:bindings {caller pins}} :target {:by-id {}} :origins {}
             :installed {owner [] caller []} :original {owner [] caller []}}
        port (fn [id]
               {:name :request :kind :input-field :whole-bindable? true :required-now? false
                :type :any :address [[caller [edge writer id]] [field]]})
        routes {[:a] (port a) [:b] (port b)}
        run (fn [c p fields]
              (with-redefs [surface/surface-names (constantly {:names [] :accepted #{}})
                            frames/checked-analysis (constantly {:public-input {:routes fields}})]
                (#'frames/mounted-request-default c {} p)))]
    (is (= {:owner caller :adapter-stamps {x event y event} :routes pins}
           (run ctx proposal routes)))
    (is (nil? (run ctx (assoc proposal :direct-relays [(relay a) (relay a)]) routes)))
    (is (nil? (run ctx proposal (assoc-in routes [[:b] :required-now?] true))))
    (is (nil? (run (assoc-in ctx [:stock :bindings caller 1 :value] false) proposal routes)))
    (is (nil? (run (assoc-in ctx [:stock :bindings caller] [(first pins)]) proposal routes)))
    (is (nil? (run ctx (assoc proposal :observations {{:name :request :slot-id field} #{{:kind :writer}}}) routes)))))


(deftest public-readers-start-at-the-replacement-of-a-list-or-call
  (let [[root owner edge slot child field src] (repeatedly 7 random-uuid)
        before {:id (random-uuid) :branch-id root :binding-id edge :fn-id owner :slot-id slot
                :created-at #inst "2026-01-02" :list-append true :value-present false}
        after (assoc (dissoc before :list-append) :id (random-uuid) :created-at #inst "2026-01-04" :ref-fn-id child)
        emit #(migration/path-binding {} % true)
        former (-> (emit before) (assoc :expression-kind "ref" :ref-fn-id (:builder-id (builder/origin owner slot edge))))
        current (assoc (dissoc after :binding-id :branch-id :created-at) :id edge)
        frame [{:id owner} [] [] [current]]
        target {:by-id {edge (migration/path-binding {} current false)}}
        ctx {:root root :target target :stock target :projected {edge [(emit after) former]}
             :histories {:binding {edge [before after]}} :installed {owner frame} :original {owner frame}}
        label {:id (random-uuid) :fn-id owner :scope-path [src] :target-path [field] :value-present false
               :public-name "key" :public-root true}
        read-row (assoc (dissoc label :public-name) :id (random-uuid) :scope-path [edge]
                        :expression-kind "projection" :projection-scope-path [src] :projection-path [field])
        resolve-step #(#'frames/replaced-reader-step %1 %2 edge)
        check #(resolve-step % [label read-row])]
    (is (= (emit after) (check ctx)))
    (let [call (assoc (dissoc before :list-append) :ref-fn-id (random-uuid))]
      (is (= (emit after) (check (-> ctx (assoc-in [:histories :binding edge 0] call)
                                     (assoc-in [:projected edge 1] (emit call)))))))
    (is (nil? (resolve-step ctx [read-row])))
    (is (nil? (resolve-step ctx [label (assoc read-row :projection-scope-path [edge])])))
    (is (nil? (resolve-step ctx [label (assoc read-row :projection-path [slot])])))
    (doseq [changed [(assoc-in ctx [:projected edge 1 :ref-fn-id] child)
                     (assoc-in ctx [:projected edge 0 :created-at] (:created-at before))
                     (assoc-in ctx [:histories :binding edge 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:original owner 3 0 :slot-id] field)
                     (assoc-in ctx [:stock :by-id edge :target-path] [field])
                     (update-in ctx [:projected edge] pop)]]
      (is (nil? (check changed))))))


(deftest shared-sequence-writer-gets-its-domain-at-the-writer-event
  (let [[root owner input writer slot ref-id] (repeatedly 6 random-uuid)
        physical (ids/primitive-fn-id :sequence)
        birth {:id (random-uuid) :branch-id root :fn-id input :created-at #inst "2026-01-01"}
        source {:id (random-uuid) :branch-id root :binding-id writer :fn-id owner
                :slot-id slot :type-override-fn-id physical :ref-fn-id ref-id
                :created-at #inst "2026-01-02" :author-label "writer"}
        event (migration/path-binding {} source true)
        row (assoc (migration/path-binding {} source false) :id writer)
        ctx {:root root :histories {:binding {writer [source]}} :input-events {input [birth]}
             :projected {writer [event]} :target {:by-id {writer row}}}
        frame {:owner owner :input input :constraint [:proof]}
        entry {:owner owner :id writer :scope [] :target [slot] :fk physical :domain [:list :jsonb]}
        check #(#'frames/list-writer-revision %1 frame %2)
        revision (check ctx entry)]
    (is (= [input (:created-at source) "writer" [:proof]]
           (mapv revision [:fn-id :created-at :author-label :constraint])))
    (is (not= (:id birth) (:id revision)))
    (is (nil? (check ctx (assoc entry :domain :text))))
    (is (nil? (check ctx (assoc entry :target [(random-uuid)]))))
    (is (nil? (check (assoc-in ctx [:projected writer 0 :ref-fn-id] (random-uuid)) entry)))
    (is (nil? (check (assoc-in ctx [:input-events input 0 :created-at] (:created-at source)) entry)))
    (is (nil? (check (update-in ctx [:projected writer] conj event) entry)))))


(deftest dependency-projections-start-at-the-verified-annotation
  (let [root (random-uuid)
        parent (ids/fn-id "app.registry" :missing-package-dependencies)
        owner (random-uuid)
        writer (random-uuid)
        child (random-uuid)
        domain (random-uuid)
        event {:id (random-uuid) :branch-id root :created-at #inst "2025-01-01"
               :binding-id writer :fn-id owner :slot-id (ids/slot-id parent :dependencies)
               :ref-fn-id child :type-override-fn-id (ids/primitive-fn-id :sequence)}
        stamp {:id (random-uuid) :branch-id root :created-at #inst "2025-01-02"
               :change-id (random-uuid) :change-revision 7}
        before (migration/path-binding {} event true)
        after (#'dependencies/annotation-version before stamp writer domain)
        ctx {:root root :histories {:binding {writer [event]}}
             :stock {:by-id {writer {:type-override-fn-id domain}}}
             :target {:fns {owner {:parent-ids [parent]}
                            domain {:constraint [:union :null [:list [:union :keyword :text]]]}}
                      :by-id {writer {:fn-id owner :ref-fn-id child :type-override-fn-id domain}}}}
        step (fn [versions] (#'dependencies/annotation-step (assoc ctx :projected {writer versions}) writer stamp))]
    (is (= after (step [after before])))
    (is (nil? (step [before (assoc after :ref-fn-id (random-uuid))])))
    (is (nil? (step [before (assoc after :change-revision 8)])))
    (is (nil? (step [before before after])))
    (is (nil? (step [after])))))


(deftest promoted-list-reader-needs-the-original-literal-and-final-reference
  (let [[root edge id builder field target] (repeatedly 6 random-uuid)
        binding {:id (random-uuid) :branch-id root :binding-id edge :list-append true :created-at #inst "2026-01-01"}
        start {:id (random-uuid) :branch-id root :item-id id :binding-id edge :position 4
               :created-at #inst "2026-01-01" :value false}
        end (assoc start :id (random-uuid) :created-at #inst "2026-02-01" :ref-fn-id target :value nil)
        history (mapv (partial @#'frames/projected-item-version builder [field]) [start end])
        ctx {:root root :histories {:binding {edge [binding]}} :projected {id history}
             :target {:by-id {edge {:ref-fn-id builder} id {:fn-id builder :target-path [field] :scope-path [] :ref-fn-id target}}}
             :stock {:by-id {id {:ref-fn-id target}}}}
        check #(#'frames/promoted-operand %1 [id %2])]
    (is (= [id {:path [edge id] :reader-event (last history)}] (check ctx [end start])))
    (is (nil? (check ctx [start])))
    (is (nil? (check ctx [start end end])))
    (doseq [changed [(assoc-in ctx [:projected id 0 :value] true)
                     (assoc-in ctx [:projected id 1 :created-at] (:created-at start))
                     (assoc-in ctx [:stock :by-id id :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:target :by-id id :target-path] [(random-uuid)])
                     (assoc-in ctx [:histories :binding edge 0 :list-append] false)]]
      (is (nil? (check changed [start end]))))))


(deftest nested-validator-keeps-the-public-request-on-its-own-port
  (let [[slot via other] (repeatedly 3 random-uuid)
        leader {:fn-id validation-inputs/owner :scope-path [via] :target-path [slot]
                :public-root true :public-name "request"}
        check #(validation-inputs/shared-request % slot via)
        rows (check [leader])]
    (is (= [[via]] (mapv :scope-path rows)))
    (is (every? #(= [[] [slot] nil] (mapv % [:projection-scope-path :projection-path :public-root])) rows))
    (is (nil? (check [])))
    (is (nil? (check [leader leader])))
    (is (nil? (check [(assoc leader :scope-path [other])])))
    (is (nil? (check [(assoc leader :expression-kind "value")])))))


(deftest mcp-fallback-inherits-only-the-proven-return-declaration
  (let [[root caller child result] (repeatedly 4 random-uuid)
        run (ids/fn-id "app.mcp" :_mcp-exec-run)
        parent (ids/fn-id "app.execution" :_execute-fn-row)
        execute (ids/fn-id "app.execution" :_execute-apply)
        branch (ids/binding-id run (ids/slot-id (ids/fn-id "core.logic" :if) :else))
        field (ids/slot-id execute :fn-row)
        edge (ids/binding-id caller field)
        fns {child {:id child :parent-ids [parent]} caller {:id caller :parent-ids [execute]}
             parent {:id parent :return-type-fn-id result} result {:id result}}
        birth {:branch-id root :created-at #inst "2026-01-01"}
        versions (update-vals fns #(vector (merge % birth {:id (random-uuid) :fn-id (:id %)})))
        version (first (versions child))
        reference (assoc birth :id (random-uuid) :binding-id edge :fn-id caller :slot-id field :ref-fn-id child)
        ctx {:root root :original fns :installed fns :histories {:fn versions :binding {edge [reference]}}
             :stock {:fns (assoc-in fns [child :return-type-fn-id] result)}
             :target {:fns fns :by-id {branch {:ref-fn-id caller}
                                       edge {:ref-fn-id child :fn-id caller :scope-path [] :target-path [field]
                                             :expression-kind "ref"}}}}
        plan {:changes {:fn [(fns child)] :fn-version [version]}}
        [id target updated] (validation-inputs/inherited-row ctx plan)]
    (is (= child id))
    (is (= result (get-in target [:fns child :return-type-fn-id])
           (get-in updated [:changes :fn 0 :return-type-fn-id])
           (get-in updated [:changes :fn-version 0 :return-type-fn-id])))
    (is (= {(:id version) nil} (get-in updated [:mapping :return-type-origins child :source-versions])))
    (doseq [changed [(assoc-in ctx [:target :fns child :parent-ids] [parent caller])
                     (assoc-in ctx [:stock :fns child :return-type-fn-id] (random-uuid))
                     (assoc-in ctx [:histories :binding edge 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:histories :fn result 0 :created-at] #inst "2026-01-02")
                     (assoc-in ctx [:installed caller :org-id] (random-uuid))]]
      (is (nil? (validation-inputs/inherited-row changed plan))))
    (is (nil? (validation-inputs/inherited-row ctx (assoc-in plan [:mapping :return-type-origins child] {}))))))


(deftest install-rechecks-only-resolved-list-writers-in-the-call-tree
  (let [[owner blocked edge pending unverified unrelated local] (repeatedly 7 random-uuid)
        ctx {:installed (zipmap [owner blocked pending unverified unrelated] (repeat true))
             :target {:by-id {edge {:fn-id blocked}}}}
        calls (atom #{})
        writers (with-redefs-fn
                  {#'frames/candidate (fn [_ id] (swap! calls conj id) {:owner id})
                   #'frames/shared-list-writer (fn [_ _ frame] (when (= owner (:owner frame)) frame))}
                  #(#'frames/install-list-writers ctx {} #{owner blocked pending unverified local}
                                                  [{:entity :binding :id edge} {:entity :fn :id pending}]))]
    (is (= #{owner unverified} @calls))
    (is (= [{:owner owner}] writers))))


(deftest namespace-walk-keeps-one-declared-cursor
  (let [[walk initial slot cursor] (repeatedly 4 random-uuid)
        owner (ids/fn-id "app.lookups" :fn-ns-path)
        target {:by-id {walk {:ref-fn-id (ids/fn-id "app.lookups" :_nsp-run)}
                        initial {:ref-fn-id (ids/fn-id "app.lookups" :_nsp-initial)}}
                :fields {slot {:name "ns-id" :required true}}}
        declared {:kind :input-field :address [[owner [walk]] [slot]] :type [:union :null :uuid] :required true}
        reader {:kind :input-field :address [[owner [walk initial]] [cursor]] :type :any :required false}
        check (fn [target fields]
                (namespace-path/installed-argument {:target target}
                                                   {:status :checked :public-input {:routes fields}}))]
    (with-redefs [surface/surface-names (fn [_ _] {:names [:ns-id] :accepted #{:ns-id}})
                  routes/supplied-reader-ownership
                  (fn [_ _ _] {:readers [{:slot-id cursor :uses [walk initial]}]})]
      (let [[label projection] (check target {:walk declared :cursor reader})]
        (is (= ["ns-id" [slot]] ((juxt :public-name :target-path) label)))
        (is (= [[walk] [slot] [walk initial] [cursor]]
               ((juxt :projection-scope-path :projection-path :scope-path :target-path) projection))))
      (is (nil? (check target {:walk declared})))
      (is (nil? (check target {:walk (assoc declared :type :any) :cursor reader})))
      (is (nil? (check (assoc-in target [:fields slot :required] false) {:walk declared :cursor reader})))
      (is (nil? (check (assoc-in target [:by-id walk :ref-fn-id] (random-uuid)) {:walk declared :cursor reader}))))))


(deftest late-native-input-keeps-the-single-annotated-reader
  (let [[owner local physical type-id] (repeatedly 4 random-uuid)
        graph {:slot-map {local {:type-fn-id type-id}}}
        event {:fn-id owner :slot-id local :value-present false :type-override-fn-id type-id}
        site {:fn-id owner :slot-id local :uses [] :callbacks []}
        check (fn [e readers fields]
                (with-redefs [routes/supplied-reader-ownership (fn [_ _ _] {:readers readers})
                              routes/native-reader-slots (fn [_ _] fields)]
                  (#'native-links/supplied-native-port? graph owner local physical :name e)))]
    (is (check event [site] #{physical}))
    (doseq [edit [{:ref-fn-id (random-uuid)} {:value-present true} {:required false}
                  {:type-override-fn-id (random-uuid)} {:type-override-fn-id nil}]]
      (is (not (check (merge event edit) [site] #{physical}))))
    (doseq [sites [[] [site site] [(assoc site :uses [(random-uuid)])] [(assoc site :slot-id physical)]]]
      (is (not (check event sites #{physical}))))
    (is (not (check event [site] #{local physical})))))


(deftest pull-reader-history-requires-monotonic-ownership
  (let [a [[(random-uuid)] [(random-uuid)]]
        b [[(random-uuid)] [(random-uuid)]]
        first-event {:id (random-uuid)}
        later {:id (random-uuid)}
        prior {a [:branch-name first-event]}
        reads {:branch-name #{a} :request #{b}}
        advance #'pull/births]
    (is (= (assoc prior b [:request later]) (advance prior reads later)))
    (is (= prior (advance prior {:branch-name #{a}} nil)))
    (is (nil? (advance prior reads nil)))
    (is (nil? (advance prior {:request #{a}} later)))
    (is (nil? (advance prior {:request #{b}} later)))
    (is (nil? (advance prior {:request #{a b} :branch-name #{a}} later)))))


(deftest pull-request-stops-at-the-first-declared-argument
  (let [edge (random-uuid)
        child (ids/fn-id "app.registry" :_sync-pull-target)
        input (random-uuid)
        slot (random-uuid)
        context {:by-id {edge {:ref-fn-id child}}
                 :fns {child {:input-type-fn-id input}}
                 :members {input [{:slot-id slot}]}
                 :fields {slot {:name "request"}}}
        read-port #(#'pull/request-port % pull/pull [edge (random-uuid)])]
    (is (= [[edge] [slot]] (read-port context)))
    (is (nil? (read-port (assoc-in context [:fields slot :name] "body"))))
    (is (nil? (read-port (assoc-in context [:by-id edge :ref-fn-id] (random-uuid)))))
    (is (nil? (read-port (update-in context [:members input] conj {:slot-id slot}))))))


(deftest pull-reader-stamp-keeps-the-original-change
  (let [root (random-uuid)
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-09-24"}
        sibling (assoc event :id (random-uuid))
        choose #(#'pull/cut-stamp root [event %])]
    (is (= (first (sort-by :id [sibling event])) (choose sibling)))
    (is (nil? (choose (assoc sibling :change-id (random-uuid) :change-revision 1))))
    (is (nil? (choose (assoc sibling :branch-id (random-uuid)))))
    (is (nil? (choose (assoc sibling :deleted-at #inst "2026-09-25"))))))


(deftest import-body-pin-requires-the-unchanged-decoder-edge
  (let [parser (ids/fn-id "app.registry" :_import-parsed)
        decoder (ids/fn-id "app.registry" :parse-graph-edn)
        body (ids/fn-id "app.registry" :_import-body-text)
        string (ids/slot-id decoder :string)
        text (ids/primitive-fn-id :text)
        [edge root] (repeatedly 2 random-uuid)
        row {:id edge :fn-id parser :slot-id string :ref-fn-id body :value-present false}
        event (assoc row :binding-id edge :id (random-uuid) :branch-id root :created-at #inst "2026-08-26")
        projected (migration/path-binding {} event true)
        ctx {:root root :histories {:binding {edge [event]}} :projected {edge [projected]}
             :target {:bindings {parser [(migration/path-binding {} row false)]}
                      :fields {string {:type-fn-id text}} :fns {parser {:parent-ids [decoder]}}}}
        pin #'pull/parser-pin]
    (is (= [edge {:type-override-fn-id text}] (pin ctx)))
    (doseq [changed [(assoc-in ctx [:target :bindings parser 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:target :fields string :type-fn-id] (ids/primitive-fn-id :any))
                     (assoc-in ctx [:target :fns parser :parent-ids] [])
                     (assoc-in ctx [:projected edge 0 :created-at] #inst "2026-08-27")
                     (assoc-in ctx [:histories :binding edge 0 :branch-id] (random-uuid))
                     (update-in ctx [:histories :binding edge] conj event)]]
      (is (nil? (pin changed))))))


(deftest import-body-readers-precede-query-parameter-installation
  (let [body [1 2 3]
        named {:names [:request] :accepted #{:request}}
        early {:names [:value :default :request] :accepted #{:request :value :default}}
        complete (concat body (mapcat #(repeat 3 %) [4 5 6]))
        accept #'pull/request-reads?]
    (is (accept pull/upload early body))
    (is (accept pull/upload named complete))
    (is (not (accept pull/upload named body)))
    (is (not (accept pull/upload early complete)))
    (is (not (accept pull/pull named complete)))))


(deftest hub-reader-ownership-stops-at-the-response
  (let [response (ids/fn-id "app.registry" :_hub-push-response)
        [slot edge operand tail writer source] (repeatedly 6 random-uuid)
        roots (vec (repeatedly 6 random-uuid))
        site (fn [id] {:uses [id operand tail] :slot-id slot :callbacks (if (= id (first roots)) [edge] [])})
        sites (mapv site roots)
        prefixes (set (map #(vector % edge operand) roots))
        ctx {:target {:by-id {operand {:ref-fn-id response} tail {:ref-fn-id response}}}
             :list-paths (delay {operand {:path [edge operand]}})}
        graph {:binding-by-fn-slot {[hub/push slot] {:id writer :ref-fn-id source}}}
        event {:binding-id writer :slot-id slot :ref-fn-id source}
        check (fn [readers stamp]
                (with-redefs [routes/supplied-reader-ownership (fn [_ _ _] {:readers readers})]
                  (#'hub/push-sites? ctx graph prefixes [:target stamp])))]
    (is (check sites event))
    (is (not (check (pop sites) event)))
    (is (not (check (assoc sites 1 (last sites)) event)))
    (is (not (check (assoc-in sites [0 :callbacks] []) event)))
    (is (not (check sites (assoc event :ref-fn-id (random-uuid)))))))


(deftest comparison-items-stay-in-the-selected-call
  (let [[owner edge callback item field other] (repeatedly 6 random-uuid)
        rows (ids/fn-id "app.registry" :_dep-change-rows)
        ctx {:target {:by-id {edge {:ref-fn-id rows}}} :projected {} :origins {}}
        comparison {:owner owner :routes [{:scope-path [edge callback]}] :steps {edge {:id edge}}}
        reader {:id (random-uuid) :fn-id rows :scope-path [callback item]
                :projection-scope-path [callback] :target-path [field]}
        items {:routes [reader] :steps {callback {:id callback}}}
        bind-items #'publish/local-items
        result (bind-items ctx comparison items)
        local (last (:routes result))]
    (is (= owner (:fn-id local)))
    (is (= [edge callback item] (:scope-path local)))
    (is (= [edge callback] (:projection-scope-path local)))
    (is (= {:id callback} (get-in result [:steps callback])))
    (is (nil? (bind-items ctx comparison (assoc-in items [:routes 0 :projection-scope-path] [other]))))
    (is (nil? (bind-items ctx (assoc comparison :steps {}) items)))
    (is (nil? (bind-items (assoc-in ctx [:origins [[owner [edge callback item]] [field]]] other) comparison items)))))


(deftest comparison-order-preserves-existing-package-arguments
  (let [[a b old fresh bundle] (repeatedly 5 random-uuid)
        writer {:slot-id old :binding-id a :created-at #inst "2026-11-04"}
        frame {:members [{:slot-id old :position 3} {:slot-id fresh :position 1} {:slot-id bundle :position 2}]
               :events [writer (assoc writer :slot-id fresh :binding-id b)]
               :slots {fresh {:id fresh}}
               :routes [{:public-name "pkg-name"} {:public-name "pkg-version"} {:target-path [old]}]}
        order #(#'publish/comparison-order % [{:id a} {:id b}])
        result (order frame)]
    (is (= [old bundle fresh] (mapv :slot-id (:members result))))
    (is (= [1 2 3] (mapv :position (:members result))))
    (is (= writer (get-in result [:births bundle])))
    (is (= [{:target-path [old]}] (:routes result)))
    (is (nil? (order (assoc-in frame [:events 1 :created-at] #inst "2026-11-05"))))
    (is (nil? (order (assoc-in frame [:routes 0 :public-name] "other"))))))


(deftest publication-readers-follow-the-innermost-checked-port
  (let [[branch item list-id entry source field sibling] (repeatedly 7 random-uuid)
        outer [[branch] [source]]
        inner [[branch list-id entry] [field]]
        site {:uses [branch item] :slot-id field}
        lists {item {:path [list-id entry]}}
        layout {outer :pkg-version inner :pkg-version}
        reader (partial paths/reader-port lists)]
    (is (= inner (reader layout :pkg-version site)))
    (is (= outer (reader {outer :pkg-version} :pkg-version site)))
    (is (nil? (reader layout :request site)))
    (is (nil? (reader {inner :pkg-version} :pkg-version (assoc site :slot-id sibling))))
    (is (nil? (reader layout :pkg-version (assoc site :uses [sibling item]))))))


(deftest publication-routes-require-live-source-and-reference-at-the-observed-cut
  (let [[root step field row] (repeatedly 4 random-uuid)
        before #inst "2026-01-01"
        cut #inst "2026-01-02"
        after #inst "2026-01-03"
        event {:branch-id root :id (random-uuid) :created-at before :expression-kind "ref"}
        route {:id row :scope-path [step] :projection-path [field]}
        active? (fn [birth events]
                  (#'publication/available? {:root root :projected {step events}}
                                            {row {:created-at cut}} {field {:created-at birth}} route))]
    (is (active? cut [event]))
    (is (not (active? after [event])))
    (is (not (active? before [(assoc event :created-at after)])))
    (is (not (active? before [event (assoc event :created-at cut :deleted-at cut :id (random-uuid))])))
    (is (not (active? before [(assoc event :branch-id (random-uuid))])))
    (is (not (active? before [event (assoc event :id (random-uuid))])))))


(deftest fork-reader-starts-with-the-selected-callee-and-its-field
  (let [[root owner input field member step old callee] (repeatedly 8 random-uuid)
        before #inst "2026-01-01"
        switch #inst "2026-01-02"
        after #inst "2026-01-03"
        ref {:fn-id owner :expression-kind "ref" :ref-fn-id callee :scope-path [] :target-path [field]}
        version (assoc ref :branch-id root :created-at switch :id (random-uuid))
        original (assoc version :created-at before :id (random-uuid) :ref-fn-id old)
        installed {:id (random-uuid) :branch-id root :created-at before}
        ctx {:root root :target {:by-id {step ref} :fns {callee {:input-type-fn-id input}}
                                 :members {input [{:id member :slot-id field}]}}
             :projected {step [original version]} :member-events {member [installed]}}
        birth #(:created-at (#'forks/reader-event % [[step] [field]]))]
    (is (= switch (birth ctx)))
    (is (= after (birth (assoc-in ctx [:member-events member 0 :created-at] after))))
    (is (thrown? clojure.lang.ExceptionInfo (birth (assoc-in ctx [:projected step] [original]))))
    (is (thrown? clojure.lang.ExceptionInfo (birth (assoc-in ctx [:projected step 1 :deleted-at] switch))))
    (is (thrown? clojure.lang.ExceptionInfo (birth (assoc ctx :member-events {}))))))


(deftest raw-query-return-requires-the-unchanged-lookup-and-its-original-version
  (let [[branch version binding event] (repeatedly 4 random-uuid)
        ring (partial ids/fn-id "web.ring-adapter")
        owner (ring :ring-query-string)
        text (ids/primitive-fn-id :text)
        nullable (ids/fn-id "core.refinements" :nullable-text)
        stamp {:branch-id branch :created-at #inst "2026-01-01"}
        source {:id owner :parent-ids [(ring :ring-request-field)] :return-type-fn-id text}
        approved (assoc source :return-type-fn-id nullable)
        field {:id binding :fn-id owner :value :query-string :value-present true :expression-kind "value"}
        current (assoc source :fn-id owner :id version)
        writer (assoc stamp :id event :binding-id binding :fn-id owner :value :query-string)
        ctx {:root branch :installed {owner [source]} :original {owner [approved]}
             :stock {owner [approved]} :target {:bindings {owner [field]} owner [source]
                                                :fns {owner source nullable {:constraint [:union :null :text]}}}
             :histories {:fn {owner [(merge current stamp)] nullable [(assoc stamp :id (random-uuid))]}
                         :binding {binding [writer]}}
             :projected {binding [(merge stamp field {:id event :input-binding-id binding})]}}
        plan {:changes {:fn [source] :fn-version [current]}}
        recover #(http-inputs/query-return % plan get)
        fixed (recover ctx)]
    (is (= approved (first (get-in fixed [:changes :fn]))))
    (is (= (assoc current :return-type-fn-id nullable) (first (get-in fixed [:changes :fn-version]))))
    (is (= {version text} (get-in fixed [:mapping :return-type-origins owner :source-versions])))
    (is (nil? (recover (assoc-in ctx [:target :bindings owner 0 :value] :uri))))
    (is (nil? (recover (assoc-in ctx [:installed owner 0 :parent-ids] []))))
    (is (nil? (recover (assoc-in ctx [:histories :fn owner 0 :branch-id] (random-uuid)))))
    (is (nil? (http-inputs/query-return ctx fixed get)))))


(deftest table-transition-switches-the-list-type-and-default-at-the-same-revision
  (let [[id required optional actor version-id] (repeatedly 5 random-uuid)
        before {:id (random-uuid) :fn-slot-id id :slot-id required :created-at #inst "2026-01-01"
                :position 0 :author-id (random-uuid)}
        stamp {:change-id (random-uuid) :change-revision 7 :created-at #inst "2026-03-01" :author-id actor}
        replacement {:id id :slot-id optional :position 2 :input-default {:value nil}}
        version (fn [key row] (merge stamp (dissoc row :id) {:id version-id key (:id row)}))
        rows (#'paired/transition-versions [before] :fn-slot-id {id replacement} stamp version)]
    (is (= before (first rows)))
    (is (= [before (merge stamp {:id version-id :fn-slot-id id :slot-id optional :position 2 :input-default {:value nil}})]
           rows))))


(deftest result-pane-keeps-its-local-execution-field
  (let [field {:name "exec" :id (random-uuid) :required true
               :type-fn-id (random-uuid) :source-slot-id (random-uuid)}
        local (assoc field :required false :id (random-uuid))]
    (is (= (:id local) (#'execution-results/local-exec field local)))
    (doseq [[k v] [[:name "value"] [:type-fn-id (random-uuid)] [:source-slot-id (random-uuid)] [:required true]]]
      (is (thrown? clojure.lang.ExceptionInfo (#'execution-results/local-exec field (assoc local k v)))))))


(deftest branch-list-capture-stops-at-the-mapper
  (let [[edge child field nested] (repeatedly 4 random-uuid)
        active @#'popover/active
        target {:by-id {edge {:ref-fn-id active}}}
        site [:branches {:uses [edge child] :slot-id nested}]]
    (is (= [[edge] [field]] (#'popover/endpoint target {} {:branches field} site)))
    (is (= [[edge child] [nested]] (#'popover/endpoint {} {} {:branches field} site)))))


(deftest only-the-moved-final-list-reference-can-change-its-owner
  (let [[owner slot edge item field callee] (repeatedly 6 random-uuid)
        id (:builder-id (builder/origin owner slot edge))
        mask ["graphden.input/list-constructor/2" (str owner) (str slot) "" "" [false true] "" (str edge)]
        ref {:id item :fn-id id :scope-path [] :target-path [field] :expression-kind "ref" :ref-fn-id callee}
        ctx {:stock {:fns {id {:constraint mask}} :bindings {id [ref]}}
             :histories {:item {item [{:binding-id edge}]}}
             :target {:fns {id {:constraint (assoc mask 5 [false false])}}
                      :fields {field {:name "item-1"}}
                      :by-id {edge {:fn-id owner :target-path [slot] :ref-fn-id id}
                              item (assoc ref :fn-id owner :scope-path [edge])}}}]
    (is (popover/scoped-item? ctx id))
    (is (not (popover/scoped-item? (assoc-in ctx [:target :by-id item :ref-fn-id] (random-uuid)) id)))
    (is (not (popover/scoped-item? (assoc-in ctx [:target :fields field :name] "item-0") id)))
    (is (not (popover/scoped-item? (assoc-in ctx [:histories :item item] []) id)))))


(deftest service-instance-inputs-require-the-original-seven-sites
  (let [owner (random-uuid)
        fields (repeatedly 3 random-uuid)
        labels [:enriched-services :current-branch-id :fn-id]
        sites (for [n [0 0 0 1 2 2 2]]
                [(labels n) {:uses [(random-uuid)] :slot-id (nth fields n)}])
        routes (into {} (for [[k {:keys [uses slot-id]}] sites]
                          [[(first uses) k] {:kind :input-field :address [[owner uses] [slot-id]]}]))
        verify (fn [rs]
                 (#'service-popover/instance-links owner {} {:status :checked :public-input {:routes rs}}
                                                   [fields (frequencies sites)]))
        [path route] (first routes)]
    (is (= (zipmap fields [3 1 3]) (frequencies (map (comp first :projection-path) (verify routes)))))
    (is (thrown? clojure.lang.ExceptionInfo (verify (dissoc routes path))))
    (is (thrown? clojure.lang.ExceptionInfo (verify (assoc-in routes [path :address 0 1] [(random-uuid)]))))
    (is (thrown? clojure.lang.ExceptionInfo (verify (assoc routes [(random-uuid) :fn-id] route))))))


(deftest service-captures-keep-omitted-identifiers-and-reject-incomplete-traces
  (let [input (random-uuid)
        slot (random-uuid)
        read-input #(get (#'service-popover/optional-member input % slot 2) :input-default)]
    (is (= {:value nil} (read-input :current-branch-id) (read-input :fn-id)))
    (is (nil? (read-input :branches)))
    (is (nil? (read-input :enriched-services)))
    (with-redefs [routes/forwarding-origin-index (constantly {:complete? false :reads []})]
      (is (thrown? clojure.lang.ExceptionInfo (#'service-popover/label-sites {}))))))


(deftest service-reader-stops-before-already-bound-fields
  (let [[edge child leaf field exposed] (repeatedly 5 random-uuid)
        row {:scope-path [leaf] :target-path [field] :expression-kind "projection"
             :projection-scope-path [] :projection-path [exposed]}
        target {:by-id {edge {:ref-fn-id child}} :bindings {child [row]}}
        physical [[edge leaf] [field]]
        follow #(#'service-popover/consumer % physical)]
    (is (= [[edge] [exposed]] (follow target)))
    (is (= physical (follow (assoc-in target [:bindings child 0 :expression-kind] "ref"))))
    (is (thrown? clojure.lang.ExceptionInfo (follow (update-in target [:bindings child] conj row))))
    (is (thrown? clojure.lang.ExceptionInfo
          (follow (update-in target [:bindings child 0] assoc
                             :projection-scope-path [leaf] :projection-path [field]))))))


(deftest service-method-keeps-request-selectors-inside-the-handler
  (let [handler @#'service-popover/handler
        route @#'service-popover/route
        [mount writer html content branches coll read-id request source fallback record] (repeatedly 11 random-uuid)
        direct {:body {:id html} :hiccup {:id content :ref-fn-id @#'service-popover/body}
                :fn-id {:id read-id} :branches {:id branches} :coll {:id coll}}
        build (fn [sources]
                (#'service-popover/method-layout
                 {:target {:fns {handler {:lambda-params ["storage-query" "request"]}}} :list-paths (delay {})}
                 {} {:writer {:id writer} :reader {:uses [mount] :slot-id @#'service-popover/handler-port}
                     :request-ids sources} record))]
    (with-redefs-fn
      {#'service-popover/direct (fn [_ _ k] (direct k))
       #'paths/slot (fn [_ _ k] ({"request" request "default" fallback} k))
       #'surface/public-free-entries (fn [owner _]
                                       (if (= handler owner)
                                         [{:ext-name :request :slot-id source}]
                                         [{:ext-name :default :slot-id fallback}]))}
      (fn []
        (let [{:keys [rows constraint]} (build #{source})
              selectors (last constraint)]
          (is (= ["storage-query" "storage-query" "request"] (mapv #(get-in % [1 1]) selectors)))
          (is (= (str source) (get-in selectors [2 2 1])))
          (is (= [html content branches coll] (:scope-path (first rows))))
          (is (= [[handler [html content] "storage-query"]
                  [handler [html content read-id] "request"]
                  [handler [html content] "default"]
                  [route [mount writer html content] "default"]]
                 (mapv (juxt :fn-id :scope-path :public-name) (rest rows))))
          (is (thrown? clojure.lang.ExceptionInfo (build #{request}))))))))


(deftest inherited-callback-requires-the-actual-readers-of-both-ports
  (let [[parent edge callee captured item sibling] (repeatedly 6 random-uuid)
        call {:id edge :ref-fn-id callee :expression-kind "ref" :scope-path []}
        port (fn [id label] {:public-root true :public-name label :scope-path [edge] :target-path [id]})
        rows [call (port captured "allowed") (port item "candidate")]
        graph {:bindings-by-fn {parent [call]}}
        evidence (fn [label]
                   {:fn-id callee :slot-id ({:allowed captured :candidate item} label)
                    :uses [edge] :name label})
        read-ports (fn [bindings update-reader]
                     (with-redefs [routes/supplied-reader-ownership
                                   (fn [_ _ label] {:readers [(update-reader (evidence label))]})]
                       (#'nested-aliases/inherited-ports graph {:bindings {parent bindings}} parent)))]
    (is (= (rest rows) (read-ports rows identity)))
    (doseq [patch [{:slot-id sibling} {:uses [sibling]} {:fn-id sibling}
                   {:callbacks [sibling]} {:item-id sibling}]]
      (is (thrown? clojure.lang.ExceptionInfo (read-ports rows #(merge % patch)))))
    (is (thrown? clojure.lang.ExceptionInfo (read-ports (assoc-in rows [2 :target-path] [captured]) identity)))
    (is (thrown? clojure.lang.ExceptionInfo (read-ports (conj rows call) identity)))))


(deftest shared-public-readers-appear-together-at-the-last-dependency
  (let [[branch change left right] (repeatedly 4 random-uuid)
        birth {:branch-id branch :change-id change :change-revision 8 :created-at #inst "2026-01-01"}
        first-edge (assoc birth :created-at #inst "2026-01-02")
        last-edge (assoc birth :created-at #inst "2026-01-03")
        item (assoc birth :created-at #inst "2026-01-04")
        routes [{:scope-path [left]} {:scope-path [right] :projection-scope-path [left]}]
        activation (fn [edge events] (#'frames/reader-activation birth {left first-edge right edge} routes events))]
    (is (= last-edge (activation last-edge [birth first-edge])))
    (is (= item (activation last-edge [item])))
    (doseq [edit [{:change-revision 9} {:change-id (random-uuid)} {:branch-id (random-uuid)}]]
      (is (nil? (activation (merge last-edge edit) [])))
      (is (nil? (activation last-edge [(merge item edit)]))))))


(deftest recovered-readers-keep-optional-arguments-optional
  (let [valid? (fn [fields] (#'frames/reader-contract? {} (random-uuid) {:public-input {:root {:fields fields}}}))
        required {:name :key :required-now? true}
        optional {:name :default :required-now? false}]
    (with-redefs [surface/public-free-entries (fn [_ _]
                                                [{:ext-name :key :optional? false}
                                                 {:ext-name :default :optional? true}])]
      (is (valid? [required optional]))
      (is (not (valid? [required (assoc optional :required-now? true)])))
      (is (not (valid? [optional required])))
      (is (not (valid? [required]))))))


(deftest record-validation-guards-replace-the-original-final-literals
  (let [root (random-uuid)
        builder (random-uuid)
        clauses @#'record-updates/clauses
        target [(random-uuid)]
        pairs (for [[position former name] [[6 true :_update-record-type-pkg-blocked?] [7 nil :_update-record-type-err-pkg]]
                    :let [id (ids/binding-list-item-id clauses position)
                          prior {:id (random-uuid) :branch-id root :binding-id clauses :position position
                                 :item-id id :created-at #inst "2026-01-01" :value former}]]
                [id [prior (assoc prior :id (random-uuid) :created-at #inst "2026-01-02" :value nil
                                  :ref-fn-id (ids/fn-id "web.crud" name))]])
        emit #'frames/projected-item-version
        ctx {:root root :histories {:item (into {} pairs)}
             :target {:by-id (into {clauses {:ref-fn-id builder}} (for [[id] pairs] [id {:target-path target}]))}
             :projected (into {} (for [[id events] pairs] [id (mapv (partial emit builder target) events)]))}
        changed #(#'record-updates/changed-clauses % emit)
        first-id (ffirst pairs)]
    (is (= [clauses first-id] (get-in (changed ctx) [first-id :path])))
    (doseq [patch [{:position 7} {:value false} {:branch-id (random-uuid)} {:ref-fn-id (random-uuid)}]]
      (is (thrown? clojure.lang.ExceptionInfo (changed (update-in ctx [:histories :item first-id 0] merge patch)))))
    (is (thrown? clojure.lang.ExceptionInfo (changed (update-in ctx [:projected first-id] pop))))))


(deftest record-process-keeps-the-original-test-change
  (let [root (random-uuid)
        edge @#'record-updates/branch-test
        old {:binding-id edge :id (random-uuid) :branch-id root :created-at #inst "2026-01-01"
             :slot-id (ids/slot-id (ids/fn-id "core.logic" :if) :test)
             :fn-id record-updates/process :ref-fn-id (random-uuid)}
        active (assoc old :id (random-uuid) :created-at #inst "2026-01-02"
                      :ref-fn-id (ids/fn-id "web.crud" :rejected?))
        ctx {:root root :histories {:binding {edge [active old]}}
             :projected {edge (mapv #(migration/path-binding {} % true) [old active])}
             :timeline (delay {:graph (constantly {:fn-map {}})})}
        activation #'record-updates/process-activation]
    (is (= active (activation ctx)))
    (doseq [changed [(assoc-in ctx [:histories :binding edge 1 :branch-id] (random-uuid))
                     (assoc-in ctx [:projected edge 0 :id] (random-uuid))
                     (assoc-in ctx [:histories :binding edge 0 :created-at] (:created-at old))
                     (assoc ctx :timeline (delay {:graph (constantly {:fn-map {(:ref-fn-id old) old}})}))]]
      (is (thrown? clojure.lang.ExceptionInfo (activation changed))))))


(deftest record-route-requires-both-header-lists-at-one-revision
  (let [root (random-uuid)
        owner (ids/fn-id "web.errors" :_jer-headers-json)
        event {:fn-id owner :branch-id root :change-id (random-uuid)
               :change-revision 42 :created-at #inst "2026-03-01"}
        pairs (for [k [:keys :vals]
                    :let [slot (ids/slot-id (ids/fn-id "core.collections" :zipmap) k)
                          id (ids/binding-id owner slot)]]
                [id [(assoc event :id (random-uuid) :binding-id id :slot-id slot :list-append true)]])
        projected (into {} (for [[id [row]] pairs]
                             [id [(migration/path-binding {} (assoc row :ref-fn-id (random-uuid)) true)]]))
        ctx {:root root :histories {:binding (into {} pairs)} :projected projected}
        edge (ffirst pairs)
        activation #'record-updates/header-activation]
    (is (= (first (projected edge)) (activation ctx)))
    (doseq [changed [(update ctx :projected dissoc edge)
                     (assoc-in ctx [:projected edge 0 :id] (random-uuid))
                     (assoc-in ctx [:histories :binding edge 0 :list-append] false)
                     (-> ctx
                         (assoc-in [:histories :binding edge 0 :change-revision] 43)
                         (assoc-in [:projected edge 0 :change-revision] 43))]]
      (is (thrown? clojure.lang.ExceptionInfo (activation changed))))))


(deftest fallback-move-requires-a-single-direct-coalesce-reader
  (let [owner (random-uuid)
        source (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        parent (ids/fn-id "core.logic" :coalesce)
        slot (ids/slot-id parent :default)
        id (random-uuid)
        writer {:slot-id source :binding-id id}
        site {:fn-id owner :slot-id slot :name :default :uses [] :callbacks []}
        trace {:complete? true :readers-by-origin {{:binding-id id} #{site}}}
        graph {:fn-map {owner {:parent-ids [parent]}}
               :binding-by-fn-slot {[owner source] {:id id}}}
        check (fn [g evidence]
                (with-redefs [routes/reference-reader-index (constantly evidence)
                              routes/literal-reader-index (constantly evidence)]
                  (#'frames/fallback-reader? g owner writer slot)))]
    (is (check graph trace))
    (is (check (assoc-in graph [:binding-by-fn-slot [owner source] :value-present] true) trace))
    (is (not (check (assoc-in graph [:fn-map owner :parent-ids] []) trace)))
    (is (not (check graph (assoc trace :complete? false))))
    (doseq [sites [#{} #{(assoc site :uses [id])} #{(assoc site :slot-id source)} #{site (assoc site :fn-id id)}]]
      (is (not (check graph (assoc-in trace [:readers-by-origin {:binding-id id}] sites)))))))


(deftest inspector-requests-cover-every-physical-reader
  (let [[owner first-edge second-edge field] (repeatedly 4 random-uuid)
        site (fn [id] {:slot-id field :uses [id]})
        node (fn [id]
               {:kind :input-field :address [[owner [id]] [field]]
                :name :request :whole-bindable? true})
        analysis {:status :checked :public-input {:routes {[:a :request] (node first-edge)
                                                           [:b :request] (node second-edge)}}}
        check (fn [a readers]
                (with-redefs [surface/public-free-entries (constantly [{:ext-name :request}])
                              routes/supplied-reader-ownership (constantly {:readers readers})]
                  (#'inspector/request-reads {} owner a {})))
        readers [(site first-edge) (site second-edge)]]
    (is (= #{[first-edge] [second-edge]} (set (map :scope-path (check analysis readers)))))
    (is (thrown? clojure.lang.ExceptionInfo (check analysis (pop readers))))
    (is (thrown? clojure.lang.ExceptionInfo (check analysis (conj readers (site (random-uuid))))))
    (is (thrown? clojure.lang.ExceptionInfo
          (check (assoc-in analysis [:public-input :routes [:a :request] :whole-bindable?] false) readers)))))


(deftest inspector-actions-preserve-the-selected-request-contract
  (let [[owner first-edge second-edge field port] (repeatedly 5 random-uuid)
        site (fn [id] {:slot-id field :uses [id]})
        node (fn [id]
               {:kind :input-field :address [[owner [id]] [field]]
                :name :request :whole-bindable? true})
        analysis {:public-input {:routes {[:a :request] (node first-edge)
                                          [:b :request] (node second-edge)}}}
        check (fn [captured? readers]
                (with-redefs [routes/captured-readers (constantly readers)
                              routes/supplied-reader-ownership (constantly {:readers (reverse readers)})]
                  (#'actions/public-reads {} owner analysis {} {:request port}
                                          {:ext-name :request :slot-id field :captured? captured?})))
        readers [(site first-edge) (site second-edge)]
        [selected rows :as result] (check false readers)]
    (is (= port selected))
    (is (= result (check true readers)))
    (is (= #{[port]} (set (map :projection-path rows))))
    (is (= #{[field]} (set (map :target-path rows))))
    (is (thrown? clojure.lang.ExceptionInfo (check true (pop readers))))
    (is (thrown? clojure.lang.ExceptionInfo (check false (conj readers (site (random-uuid))))))))


(deftest inherited-predicate-keeps-each-version-of-its-bound-input
  (let [[owner root callee] (repeatedly 3 random-uuid)
        field (ids/slot-id (ids/fn-id "core.strings" :non-blank?) :string)
        id (ids/binding-id owner field)
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-01-02"
               :binding-id id :slot-id field :fn-id owner :ref-fn-id callee :value-present false}
        prior (assoc event :id (random-uuid) :created-at #inst "2026-01-01" :ref-fn-id (random-uuid))
        writer {:id id :ref-fn-id callee}
        ctx {:root root :origins {[[owner []] [field]] id}
             :histories {:binding {id [event prior]}}
             :projected {id (mapv #(migration/path-binding {} % true) [prior event])}}
        check #(#'predicates/unchanged-writer? % owner writer event)]
    (is (check ctx))
    (is (not (check (update-in ctx [:projected id] rest))))
    (is (not (check (assoc-in ctx [:projected id 0 :ref-fn-id] callee))))
    (is (not (check (assoc-in ctx [:histories :binding id 1 :branch-id] (random-uuid)))))
    (is (not (#'predicates/unchanged-writer? ctx owner writer prior)))))


(deftest feedback-reader-keeps-the-mounted-prefix-exactly-once
  (let [[parent item edge body split field] (repeatedly 6 random-uuid)
        api (ids/fn-id "app.routes" :api-feedback)
        handler (ids/fn-id "app.feedback" :feedback-handler)
        target {:by-id {edge {:fn-id api :ref-fn-id handler :expression-kind "ref" :scope-path [parent item]}
                        body {:expression-kind "ref"}}}
        site {:uses [edge body split] :name :limit :slot-id field}
        ctx {:target target :list-paths (delay {item {:path [parent item]}})}
        check (fn [c]
                (with-redefs [routes/ambient-readers (constantly [site])]
                  (#'feedback-inputs/observations c {} api {} :limit)))]
    (is (= #{[[api [parent item edge body split]] [field]]} (check ctx)))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in ctx [:target :by-id edge :ref-fn-id] (random-uuid)))))))


(deftest feedback-callback-keeps-its-optional-input-in-the-handler
  (let [api (ids/fn-id "app.routes" :api-feedback)
        handler (ids/fn-id "app.feedback" :feedback-handler)
        limit (ids/slot-id (ids/fn-id "core.strings" :str-split) :limit)
        edge (random-uuid)
        site {:uses [edge] :name :limit :slot-id limit}
        ctx {:target {:by-id {edge {:fn-id api :ref-fn-id handler :expression-kind "ref" :scope-path []}}}
             :list-paths (delay {})}
        route {:kind :input-field :address [[api [edge]] [limit]] :name :limit :whole-bindable? true}
        check (fn [node]
                (with-redefs [routes/ambient-readers (constantly [site])]
                  (#'feedback-inputs/public-rows ctx {} api {:public-input {:routes {[:limit] node}}} :limit limit)))
        [row] (check route)]
    (is (= [[edge] [limit] true "limit"] (mapv row [:scope-path :target-path :public-root :public-name])))
    (is (not (contains? row :projection-path)))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc route :whole-bindable? false))))))


(deftest delete-annotation-requires-validation-before-storage
  (let [crud (partial ids/fn-id "web.crud")
        process (crud :process-delete-entity)
        parent (ids/fn-id "core.logic" :cond)
        port (ids/slot-id parent :clauses)
        writer (ids/binding-id process port)
        items [{:position 0 :ref-fn-id (crud :_delete-request-invalid?)}
               {:position 1 :ref-fn-id (crud :_delete-err-invalid-request)}
               {:position 2 :ref-fn-id (crud :_delete-apply)}]
        check (fn [xs]
                (#'delete-guards/validated? {:fn-map {process {:parent-ids [parent]}}
                                             :binding-by-fn-slot {[process port] {:id writer}}
                                             :items-by-binding {writer xs}}))]
    (is (check items))
    (is (not (check (reverse items))))
    (is (not (check (assoc-in items [1 :ref-fn-id] (crud :_delete-apply)))))))


(deftest declared-aliases-keep-their-original-physical-reader
  (let [[owner port-id source changed] (repeatedly 4 random-uuid)
        graph {:fn-slots-by-fn {owner [{:slot-id port-id}]}
               :slot-map {port-id {:id port-id :name "options" :source-slot-id source}}}
        check (fn [entry] (#'actions/declared-ports graph owner [entry]))
        entry {:ext-name :options :slot-id source}]
    (is (= {:options port-id} (check entry)))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc entry :slot-id changed))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc entry :captured? true))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc entry :ext-name :other))))))


(deftest nested-aliases-do-not-project-the-declaration-onto-itself
  (let [[owner port-id source edge] (repeatedly 4 random-uuid)
        node (fn [via port]
               {:kind :input-field :address [[owner via] [port]]
                :name :options :whole-bindable? true})
        a {:public-input {:routes {[:options] (node [] port-id) [:body :options] (node [edge] source)}}}
        read-rows (fn [uses]
                    (with-redefs [routes/supplied-reader-ownership (constantly {:readers [{:uses uses :slot-id source}]})]
                      (#'actions/nested-reads {} owner a {} [{:ext-name :options :slot-id source}] {:options port-id})))]
    (is (= [[[edge] [source] [port-id]]] (mapv (juxt :scope-path :target-path :projection-path) (read-rows [edge]))))
    (is (thrown? clojure.lang.ExceptionInfo (read-rows [(random-uuid)])))))


(deftest preview-message-shares-only-equivalent-request-ports
  (let [[owner first-read second-read request other] (repeatedly 5 random-uuid)
        field {:name "request" :type-fn-id request}
        t {:fields {first-read field second-read field} :fns {request {} other {}}}
        port (ids/slot-id owner :request)
        share (fn [target]
                (#'preview-errors/shared-port target owner :request
                                              [{:target-path [first-read]} {:target-path [second-read]}]))]
    (is (= {:id port :name "request" :type-fn-id request :required true} (share t)))
    (is (thrown? clojure.lang.ExceptionInfo (share (assoc-in t [:fields second-read :type-fn-id] other))))
    (is (thrown? clojure.lang.ExceptionInfo (share (assoc-in t [:fields second-read :name] "body"))))
    (is (thrown? clojure.lang.ExceptionInfo (share (assoc-in t [:fields port] field))))))


(deftest historical-callback-without-operands-keeps-the-declaration-pending
  (let [owner (random-uuid)
        error {:type :compile/invalid-lambda-params :fn-id (random-uuid) :declared [:finding] :unknown [:finding]}
        check (fn [probe]
                (with-redefs [surface/surface-names (constantly {:names [:request]})
                              public-readers/ownership probe]
                  (#'frames/same-declaration-readers? {} owner [:request] {:request #{}})))
        fail (fn [data] (fn [& _] (throw (ex-info "Invalid callback" data))))]
    (is (true? (check (constantly {:request #{}}))))
    (is (false? (check (fail error))))
    (is (thrown? clojure.lang.ExceptionInfo (check (fail (assoc error :type :unexpected)))))
    (is (thrown? clojure.lang.ExceptionInfo (check (fail (dissoc error :unknown)))))))


(deftest component-writer-must-supply-all-inherited-reader-aliases
  (let [owner (ids/fn-id "app.ui-account-menu" :root-update)
        [root id port child other] (repeatedly 5 random-uuid)
        writer {:id id :fn-id owner :slot-id port :ref-fn-id child :value-present false}
        event (assoc writer :id (random-uuid) :branch-id root :binding-id id :created-at (java.util.Date. 1))
        row (migration/path-binding {} writer false)
        ctx {:root root :histories {:binding {id [event]}}
             :projected {id [(migration/path-binding {} event true)]} :origins {[[owner []] [port]] id}
             :graph {:binding-by-fn-slot {[owner port] writer} :slot-map {port {:name "event"}}}}
        readers [{:slot-id port :uses [(random-uuid)]} {:slot-id other :uses [(random-uuid)]}]
        check (fn [sites]
                (with-redefs [routes/reference-reader-index (constantly {:complete? true :readers-by-origin {{:binding-id id} sites}})
                              routes/supplied-reader-ownership (constantly {:readers readers})]
                  (#'component-update/checked-writer ctx event row)))]
    (is (= [:event row] (check (reverse readers))))
    (is (thrown? clojure.lang.ExceptionInfo (check (pop readers))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in readers [1 :uses] [(random-uuid)]))))))


(deftest signed-count-adapter-keeps-the-original-storage-limit
  (let [owner (random-uuid)
        writer (random-uuid)
        limit (random-uuid)
        stamp {:id (random-uuid) :branch-id (random-uuid) :change-id (random-uuid)
               :change-revision 7 :created-at (java.util.Date.)}
        storage {:id (random-uuid) :fn-id owner :expression-kind "projection"
                 :projection-path [limit] :scope-path [(random-uuid)] :target-path [(random-uuid)]}
        source {:additions {:input-binding [{:id writer :fn-id owner} storage]
                            :input-binding-version [(assoc stamp :input-binding-id writer)]}}
        result (#'execution-inputs/clamped-count source owner writer limit stamp)
        [check unchanged maximum cons-row domain zero item] (get-in result [:additions :input-binding])
        versions (get-in result [:additions :input-binding-version])]
    (is (= storage unchanged))
    (is (= writer (:id check)))
    (is (= [writer (:id maximum) (:id cons-row)] (:scope-path zero) (:scope-path item)))
    (is (= [0] (:value zero)))
    (is (= [:refine :int [:>= 0]] (:value domain)))
    (is (= [limit] (:projection-path item)))
    (is (= 6 (count versions)))
    (is (every? #(= (dissoc stamp :id) (select-keys % (keys (dissoc stamp :id)))) versions))))


(deftest materialization-retains-every-version-reader-through-repeated-calls
  (let [owner (random-uuid)
        child (random-uuid)
        slot (random-uuid)
        edges [(random-uuid) (random-uuid)]
        calls (mapv #(hash-map :id % :ref-fn-id child) edges)
        names [:pkg-name :spec :pkg-version]
        check (fn [paths]
                (with-redefs [surface/surface-names (fn [_ _] {:accepted (set names) :names names})
                              routes/supplied-reader-ownership
                              (fn [_ id k]
                                {:readers (mapv #(hash-map :uses % :slot-id slot :name k)
                                                (cond (= child id) [[]]
                                                      (= k :spec) paths
                                                      :else (mapv vector edges)))})]
                  (#'versions/forwarded-version-readers? {} owner calls)))]
    (is (check (mapv vector edges)))
    (is (not (check [[(first edges)]])))
    (is (not (check [[(first edges)] [(first edges)]])))
    (is (not (check (conj (mapv vector edges) []))))))


(deftest pin-version-label-does-not-replace-the-resolver
  (let [owner (random-uuid)
        field (random-uuid)
        requested (random-uuid)
        resolver (random-uuid)
        writer [[owner []] [field]]
        label (fn [id value]
                {:id (random-uuid) :fn-id owner :scope-path [] :target-path [id]
                 :value-present false :public-name value})
        labels [(label field "resolved-version") (label requested "pkg-version")]
        stamp {:id (random-uuid) :branch-id (random-uuid) :created-at (java.util.Date.)}
        plan (#'frames/install {:mapping {:binding-origins {writer resolver}}}
                               {:labels labels :events [stamp] :adapter-stamps (zipmap (map :id labels) (repeat stamp))})
        origins (get-in plan [:mapping :binding-origins])]
    (is (= resolver (origins writer)))
    (is (= (:id (second labels)) (origins [[owner []] [requested]])))
    (is (= (set labels) (set (get-in plan [:additions :input-binding]))))))


(deftest package-version-alias-must-name-the-original-list-item
  (let [owner (random-uuid)
        field (random-uuid)
        binding (random-uuid)
        id (random-uuid)
        site {:fn-id owner :name :pkg-version :uses [(random-uuid)] :slot-id (random-uuid)}
        reader (assoc site :item-id id :item-owner owner :item-position 0 :list-slot-id field)
        item {:id id :position 0 :binding-id binding :value {:as :pkg-version}}
        read-site (fn [value]
                    (#'update-inputs/supplied-site {:binding-by-fn-slot {[owner field] {:id binding}}
                                                    :items-by-binding {binding [value]}} reader))]
    (is (= site (read-site item)))
    (doseq [changed [(assoc item :id (random-uuid)) (assoc item :position 1)
                     (assoc item :literal true) (assoc item :value {:as :spec})]]
      (is (thrown? clojure.lang.ExceptionInfo (read-site changed))))))


(deftest worklist-list-operand-needs-its-own-unique-constructor
  (let [t {:by-id {:item {:fn-id :list} :builder {:ref-fn-id :list} :other {:ref-fn-id :list}}}
        paths {[:a :builder :item] {}}
        advance (fn [idx scopes] (#'worklist/advance idx scopes {} :owner [:a] :item))]
    (is (= [:a :builder :item] (advance t paths)))
    (is (thrown? clojure.lang.ExceptionInfo (advance (assoc-in t [:by-id :builder :ref-fn-id] :unrelated) paths)))
    (is (thrown? clojure.lang.ExceptionInfo (advance t (assoc paths [:a :other :item] {}))))))


(deftest worklist-uses-the-projected-writer-in-its-checked-scope
  (let [t {:by-id {:reader {:target-path [:init]}}
           :bindings {:wrapper [{:id :writer :target-path [:env] :scope-path []}]}}
        scopes {[:wrapper] {:fn-id :wrapper} [:wrapper :writer] {}}
        links {[[:owner [:wrapper]] [:init]] [[:owner [:wrapper]] [:env]]}
        advance (fn [s] (#'worklist/advance t s links :owner [:wrapper] :reader))]
    (is (= [:wrapper :writer] (advance scopes)))
    (is (thrown? clojure.lang.ExceptionInfo (advance (dissoc scopes [:wrapper :writer]))))))


(deftest parsed-type-reader-moves-both-reference-versions-together
  (let [[root id via field retired] (repeatedly 5 random-uuid)
        owner (ids/fn-id "app.editor" :_partial-mismatch-expected-type)
        parent (ids/fn-id "app.forms" :resolve-slot-effective-type)
        target (ids/fn-id "app.forms" :_slot-effective-type-resolved)
        parsed (ids/fn-id "app.editor" :_partial-binding-parsed)
        row {:id id :fn-id owner :scope-path [] :target-path [field] :expression-kind "ref" :ref-fn-id parsed}
        event {:id (random-uuid) :branch-id root :created-at (java.util.Date. 1)}
        first-ref (merge event (assoc row :input-binding-id id :ref-fn-id retired))
        last-ref (assoc first-ref :id (random-uuid) :created-at (java.util.Date. 2) :ref-fn-id parsed)
        versions [last-ref first-ref]
        ctx {:root root :origins {}
             :target {:fns {owner {:parent-ids [parent]}} :fields {field {:name "parsed"}}
                      :bindings {owner [row] parent [{:id via :scope-path [] :ref-fn-id target}]}}
             :histories {:binding {id (mapv #(assoc % :binding-id id :slot-id field) versions)}}
             :projected {id versions via [(assoc event :id (random-uuid))]}}
        move #'mismatch/parsed-move]
    (is (= [row (assoc row :scope-path [via])] (move ctx)))
    (doseq [changed [(assoc-in ctx [:projected id 0 :deleted-at] (java.util.Date. 3))
                     (assoc-in ctx [:projected id 1 :branch-id] (random-uuid))
                     (assoc-in ctx [:histories :binding id 1 :ref-fn-id] parsed)
                     (assoc-in ctx [:origins [[owner [via]] [field]]] (random-uuid))
                     (assoc-in ctx [:projected via 0 :created-at] (java.util.Date. 2))]]
      (is (nil? (move changed))))))


(deftest inherited-response-reads-match-the-body-writer
  (let [[root body relay slot reader leaf parsed step] (repeatedly 8 random-uuid)
        owner (ids/fn-id "app.editor" :_partial-mismatch-handler)
        expected (ids/fn-id "app.editor" :_partial-mismatch-expected-type)
        event {:branch-id root :created-at (java.util.Date. 1)}
        ctx {:root root :list-paths (delay {})
             :projected {body [(assoc event :id (random-uuid))] relay [(assoc event :id (random-uuid))]}
             :target {:bindings {owner [{:id body :expression-kind "ref" :scope-path [] :target-path [slot]}]
                                 expected [{:id parsed :scope-path [step]}]}
                      :by-id {relay {:id relay :expression-kind "projection" :scope-path []
                                     :projection-scope-path [] :projection-path [slot]}}}}
        sites [{:uses [body reader] :slot-id leaf} {:uses [relay reader] :slot-id leaf}]
        replay (fn [state rows]
                 (with-redefs [routes/supplied-reader-ownership (fn [_ _ _] {:readers rows})]
                   (#'mismatch/handler-paths state)))]
    (is (= {relay {:path [body]} parsed {:path [step parsed]}} (replay ctx sites)))
    (is (nil? (replay ctx (assoc-in sites [1 :uses 1] (random-uuid)))))
    (is (nil? (replay ctx (assoc-in sites [1 :slot-id] (random-uuid)))))
    (is (nil? (replay ctx (conj sites (first sites)))))
    (is (nil? (replay (assoc-in ctx [:target :by-id relay :projection-path] [leaf]) sites)))))


(deftest lint-handler-requires-the-same-local-and-inherited-header-source
  (let [[test check lookup inherited get-header slot coll headers decoder] (repeatedly 9 random-uuid)
        site {:name :request :fn-id decoder :slot-id slot :callbacks []}
        direct (assoc site :uses [test check lookup get-header])
        indirect (assoc site :uses [test check inherited get-header])
        target {:by-id {lookup {:id lookup :expression-kind "ref" :target-path [headers]}
                        inherited {:expression-kind "projection" :target-path [coll]
                                   :projection-scope-path [] :projection-path [headers]}
                        get-header {:target-path [coll] :ref-fn-id decoder}}}
        verify #(#'inspector-lint/header-path %1 [indirect %2])]
    (is (= (:uses direct) (verify target direct)))
    (is (nil? (verify target (assoc direct :uses [test lookup get-header]))))
    (is (nil? (verify target (assoc direct :slot-id headers))))
    (is (nil? (verify (assoc-in target [:by-id inherited :projection-path] [coll]) direct)))
    (is (nil? (verify (assoc-in target [:by-id inherited :projection-scope-path] [check]) direct)))))


(deftest native-forwarding-keeps-one-public-reader
  (let [[owner a b field] (repeatedly 4 random-uuid)
        near [[a] [field]]
        far [[a b] [field]]
        forward #(#'native-readers/forwards owner :group field %)
        [label link] (forward [far near])]
    (is (= [true "group" [a]] ((juxt :public-root :public-name :scope-path) label)))
    (is (= [[a b] [a] [field]] ((juxt :scope-path :projection-scope-path :projection-path) link)))
    (doseq [ports [[near] [near far far] [near [[b] [a]]] [[[] [field]] far]]]
      (is (thrown? clojure.lang.ExceptionInfo (forward ports))))))


(deftest native-transition-checks-readers-at-the-last-dependency-change
  (let [[owner root id old slot] (repeatedly 5 random-uuid)
        event (fn [ms] {:id (random-uuid) :branch-id root :created-at (java.util.Date. ms)})
        source (assoc (event 1) :fn-id owner :slot-id old :binding-id id)
        gap (event 2)
        restored (event 3)
        sites [{:slot-id slot :uses [id]}]
        graph (fn [ts] {:binding-by-fn-slot {[owner old] {:id id}} :ts ts})
        ctx {:root root :timeline (delay {:graph graph})}
        check (fn [events]
                (with-redefs [revisions/closure-events (constantly events)
                              native-links/direct-native-reader (constantly slot)
                              routes/supplied-reader-ownership
                              (fn [g _ _] {:readers (if (= (:ts g) (:created-at gap)) [{:slot-id old}] sites)})]
                  (#'native-readers/activation ctx #{owner} source slot :group sites)))]
    (is (= restored (check [restored source gap])))
    (is (= restored (check [restored source])))
    (is (nil? (check [source gap])))
    (is (nil? (check [source gap (assoc restored :change-id (random-uuid))])))))


(deftest execute-reuses-only-identical-validation-histories
  (let [[root left right] (repeatedly 3 random-uuid)
        events (mapv (fn [n name]
                       {:branch-id root :created-at (java.util.Date. n)
                        :ref-fn-id (ids/fn-id "app.execution" name) :scope-path [] :expression-kind "ref"})
                     [1 2] [:_execute-validation :_execute-validation-http])
        match? (fn [other]
                 (#'validation-inputs/same-validation? {:root root :projected {left events right other}}
                                                       {:id left} {:id right}))]
    (is (match? (reverse events)))
    (doseq [changed [(pop events) (assoc-in events [1 :required] true)
                     (assoc-in events [0 :ref-fn-id] (random-uuid))
                     (assoc-in events [1 :created-at] (java.util.Date. 3))
                     (assoc-in events [0 :branch-id] (random-uuid))]]
      (is (not (match? changed))))))


(deftest execute-exports-rebase-both-ends-of-a-shared-read
  (let [[handler edge child source slot] (repeatedly 5 random-uuid)
        row {:scope-path [child] :projection-scope-path [source]
             :projection-path [slot] :target-path [slot] :public-root true}
        moved (#'validation-inputs/rebase-export handler edge row)]
    (is (= handler (:fn-id moved)))
    (is (= [edge child] (:scope-path moved)))
    (is (= [edge source] (:projection-scope-path moved)))
    (is (not= (:id moved) (:id (#'validation-inputs/rebase-export handler (random-uuid) row))))))


(deftest inspector-usage-reads-keep-distinct-group-and-state-occurrences
  (let [[inputs state group] (repeatedly 3 random-uuid)
        sites (fn [id n] (vec (repeatedly n #(hash-map :slot-id id :uses [(random-uuid)]))))
        grouped (mapv #(assoc % :fn-id (#'inspector-lint/inspector :_usage-group-rows)) (sites group 15))
        supplied {:inputs (sites inputs 14) :state (sites state 4)}
        reads (fn [rows public]
                (with-redefs [surface/public-free-entries (fn [& _]
                                                            [{:slot-id inputs :ext-name :inputs}
                                                             {:slot-id state :ext-name :state}])
                              paths/original-reads (constantly rows)
                              routes/supplied-reader-ownership (fn [_ _ name] {:readers (public name)})]
                  (#'inspector-lint/usage-readers {} {} {} {})))]
    (is (= [inputs state] (first (reads grouped supplied))))
    (is (= [15 14 4] (mapv count (second (reads grouped supplied)))))
    (is (thrown? clojure.lang.ExceptionInfo (reads (assoc-in grouped [0 :fn-id] (random-uuid)) supplied)))
    (is (thrown? clojure.lang.ExceptionInfo (reads grouped (assoc-in supplied [:state 1] (first (:state supplied))))))))


(deftest inspector-test-reader-waits-for-the-final-request-edge
  (let [[root owner a b x y port] (repeatedly 7 random-uuid)
        event (fn [t] {:id (random-uuid) :branch-id root :created-at (java.util.Date. t) :expression-kind "ref"})
        early (event 1)
        late (assoc (event 2) :change-id (random-uuid) :change-revision 2)
        ctx {:root root :projected {a [early] b [late]} :origins {}}
        labels [{:id x :scope-path [a] :target-path [port] :public-root true :public-name "trigger"}
                {:id y :scope-path [a b] :target-path [port] :public-root true :public-name "request"}]
        stamp #(try (#'inspector-lint/test-reader-stamp % owner labels)
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))]
    (is (= late (stamp ctx)))
    (is (= ::paths/unsupported (stamp (update ctx :projected dissoc b))))
    (is (= ::paths/unsupported (stamp (assoc-in ctx [:projected b] [early late]))))
    (is (= ::paths/unsupported (stamp (assoc-in ctx [:origins [[owner [a]] [port]]] x))))))


(deftest update-aliases-follow-the-original-atomic-arguments
  (let [writer (random-uuid)
        fields (vec (repeatedly 5 #(hash-map :id (random-uuid) :source-slot-id (random-uuid) :required true)))
        rows (mapv (fn [{:keys [id source-slot-id]}]
                     {:expression-kind "projection" :scope-path [writer (random-uuid)] :projection-scope-path []
                      :projection-path [id] :target-path [source-slot-id]}) fields)
        matches? #(#'frames/update-aliases? fields % writer)]
    (is (matches? (reverse rows)))
    (is (not (matches? (assoc-in rows [2 :target-path] (:target-path (first rows))))))
    (is (not (matches? (assoc-in rows [0 :scope-path] [(random-uuid)]))))
    (is (not (matches? (pop rows))))
    (is (not (matches? (conj rows (first rows)))))
    (is (not (#'frames/update-aliases? (assoc-in fields [0 :required] false) rows writer)))))
