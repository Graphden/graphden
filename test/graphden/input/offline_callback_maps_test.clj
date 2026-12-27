(ns graphden.input.offline-callback-maps-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as callbacks]
    [graphden.input.offline-forwarded-defaults :as defaults]
    [graphden.input.offline-method-captures :as method-captures]
    [graphden.input.raw-ring-lookup :as raw-ring]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]))


(deftest historical-route-requires-visible-immutable-edges
  (let [[branch owner target reader edge item field] (repeatedly 7 random-uuid)
        event {:id (random-uuid) :branch-id branch :created-at #inst "2026-01-01"}
        stamp (assoc event :created-at #inst "2026-01-02")
        append {:id edge :fn-id owner :slot-id field :list-append true}
        context {:branch branch :source-rows {edge append}
                 :versions {edge [(assoc (merge append event) :binding-id edge)]}
                 :function-versions (into {} (map #(vector % [(assoc event :fn-id %)])) [owner target reader])
                 :list-uses {item {:event (assoc event :binding-id edge :item-id item)}}}
        visible? #(#'callbacks/historical-route? % stamp target {:fn-id reader :uses [item]} {:fn-id owner})]
    (is (visible? context))
    (doseq [changed [(assoc context :branch (random-uuid))
                     (assoc context :list-uses {})
                     (assoc-in context [:versions edge 0 :slot-id] (random-uuid))
                     (assoc-in context [:versions edge 0 :change-revision] 4)
                     (assoc-in context [:list-uses item :event :created-at] #inst "2026-01-03")
                     (assoc-in context [:function-versions target 0 :deleted-at] #inst "2026-01-02")
                     (update-in context [:function-versions reader] conj event)]]
      (is (not (visible? changed))))))


(deftest malformed-history-does-not-hide-other-failures
  (let [probe (fn [ctx reason]
                (with-redefs-fn {#'callbacks/positional-route-scope
                                 (fn [_ _] (throw (ex-info "Invalid route" {:type reason})))}
                  #(#'callbacks/checked-route-scope ctx {})))]
    (is (nil? (probe {:historical? true} :compile/invalid-lambda-params)))
    (is (nil? (probe {:historical? true} :compile/ambiguous-lambda-params)))
    (is (thrown? clojure.lang.ExceptionInfo (probe {} :compile/invalid-lambda-params)))
    (is (thrown? clojure.lang.ExceptionInfo (probe {:historical? true} :unexpected)))))


(deftest historical-and-live-routes-must-agree
  (let [row {:id (random-uuid) :scope [(random-uuid)]}
        proof (fn [latest]
                (with-redefs-fn {#'callbacks/positional-route-scope (fn [_ binding] (:scope binding))}
                  #(#'callbacks/checked-route-scope
                    {:current-index (delay {:source-rows {(:id row) latest}})} row)))]
    (is (= (:scope row) (proof row)))
    (is (nil? (proof nil)))
    (is (nil? (proof (assoc row :scope [(random-uuid)]))))))


(deftest historical-handler-stays-at-declaration-until-operand-exists
  (let [[branch owner target reader edge item writer type-id] (repeatedly 8 random-uuid)
        field @#'callbacks/handler
        event {:id (random-uuid) :branch-id branch :created-at #inst "2026-01-01"}
        stamp (assoc event :id (random-uuid) :created-at #inst "2026-01-02" :binding-id writer)
        operand (assoc event :id (random-uuid) :created-at #inst "2026-01-03" :item-id item :binding-id edge)
        append {:id edge :fn-id owner :slot-id (random-uuid) :list-append true}
        context {:branch branch :source-rows {edge append writer {:id writer :fn-id owner :slot-id field :ref-fn-id target}}
                 :stored-fields {field {:type-fn-id type-id}}
                 :members {}
                 :versions {edge [(assoc (merge append event) :binding-id edge)] writer [stamp]}
                 :function-versions (into {} (map #(vector % [(assoc event :fn-id %)])) [owner target reader])
                 :list-uses {item {:event operand}}}
        delay-read #(#'callbacks/delayed-handler % stamp target {:fn-id reader :uses [item]} {:fn-id owner} [edge item])
        {:keys [address additions]} (delay-read context)
        [projection] (:input-binding additions)]
    (let [initial {:mapping {:binding-origins {[[owner []] [field]] writer}}}
          routed (#'callbacks/install-positional initial {writer {:shared (delay-read context)}} #{})]
      (is (= {[[owner []] (:projection-path projection)] writer
              [[owner [edge item]] [field]] (:id projection)}
             (get-in routed [:mapping :binding-origins]))))
    (is (= [[] (:projection-path projection)] address))
    (is (= [edge item] (:scope-path projection)))
    (is (= [field] (:target-path projection)))
    (is (= [type-id] (mapv :type-fn-id (:slot additions))))
    (is (= [(:created-at stamp)] (mapv :created-at (:fn-slot-version additions))))
    (is (= [(:created-at operand)] (mapv :created-at (:input-binding-version additions))))
    (let [builder (random-uuid)
          start (get-in context [:versions edge 0])
          close (assoc start :id (random-uuid) :list-closed true :created-at #inst "2026-01-04")
          receipt (fn [version]
                    (assoc (select-keys version [:id :branch-id :created-at :fn-id])
                           :input-binding-id edge :scope-path [] :target-path [(:slot-id append)]
                           :expression-kind "ref" :ref-fn-id builder))
          sealed (-> context
                     (assoc-in [:versions edge] [close start])
                     (assoc-in [:rows edge :ref-fn-id] builder)
                     (assoc-in [:list-versions edge] (mapv receipt [start close])))]
      (is (= (delay-read context) (delay-read sealed)))
      (is (nil? (delay-read (dissoc sealed :list-versions))))
      (is (nil? (delay-read (assoc-in sealed [:list-versions edge 1 :ref-fn-id] (random-uuid))))))
    (doseq [changed [(assoc-in context [:list-uses item :event :author-id] (random-uuid))
                     (assoc-in context [:list-uses item :event :created-at] (:created-at stamp))
                     (assoc-in context [:list-uses item :event :change-revision] 4)
                     (assoc-in context [:versions edge 0 :created-at] (:created-at operand))
                     (assoc context :stored-fields {})]]
      (is (nil? (delay-read changed))))))


(deftest historical-caller-policy-does-not-change-the-handler-address
  (let [[branch caller target] (repeatedly 3 random-uuid)
        birth {:id (random-uuid) :branch-id branch :fn-id caller
               :created-at #inst "2026-01-01" :expects-effects ["io"]}
        edit (assoc birth :id (random-uuid) :created-at #inst "2026-01-02" :expects-effects ["db"])
        proof (fn [id later]
                (#'callbacks/route-declaration branch {id [(assoc later :fn-id id) (assoc birth :fn-id id)]} id caller))]
    (is (= (:id birth) (:id (proof caller edit))))
    (is (nil? (proof target edit)))
    (doseq [changed [(assoc edit :lambda-params [])
                     (assoc edit :return-type-fn-id (random-uuid))
                     (assoc edit :branch-id (random-uuid))
                     (assoc edit :deleted-at (:created-at edit))]]
      (is (nil? (proof caller changed))))))


(deftest historical-inferred-handler-needs-an-unchanged-closed-target
  (let [target (random-uuid)
        stamp {:created-at #inst "2026-01-03"}
        fixed (delay (fn [id at] (and (= target id) (= at (:created-at stamp)))))
        abi {:parameters [] :positional {} :captured {}}
        prove #(#'callbacks/closed-handler? fixed target stamp %)]
    (is (prove abi))
    (is (not (#'callbacks/closed-handler? fixed (random-uuid) stamp abi)))
    (is (not (#'callbacks/closed-handler? fixed target {} abi)))
    (doseq [changed [(assoc abi :parameters [:request])
                     (assoc abi :positional {(random-uuid) :request})
                     (assoc abi :captured {(random-uuid) :environment})
                     (dissoc abi :parameters)]]
      (is (not (prove changed))))))


(deftest new-capture-must-be-absent-from-every-enclosing-frame
  (let [[owner target item binding parent caller old extra] (repeatedly 8 random-uuid)
        source {:fn [{:id caller :parent-ids [parent]}]
                :binding-version [{:binding-id binding :fn-id parent}]
                :binding-list-item-version [{:item-id item :binding-id binding :ref-fn-id owner}]}
        graph (#'callbacks/route-callers source)
        fields {owner #{:path} parent #{} caller #{:request}}
        original {:target target :scope [item] :abi {:parameters [:request] :captured {old :path}}}
        latest (assoc-in original [:abi :captured extra] :unbound)
        check (fn [m proof]
                (#'callbacks/same-route? {:caller-index (delay {:callers graph :fields m})}
                                         owner original proof))]
    (is (check fields latest))
    (is (check {} original))
    (doseq [id [owner parent caller]]
      (is (not (check (update fields id conj :unbound) latest)))
      (is (not (check (dissoc fields id) latest))))
    (doseq [bad [(assoc latest :scope [])
                 (assoc latest :target (random-uuid))
                 (assoc-in latest [:abi :parameters] [:other])
                 (assoc-in latest [:abi :positional] {extra :request})
                 (assoc-in latest [:abi :captured old] :renamed)
                 (update-in latest [:abi :captured] dissoc old)]]
      (is (not (check fields bad))))
    (is (not (#'callbacks/same-route? {} owner original latest)))))


(deftest public-reader-requires-its-own-reference-writer
  (let [[owner field edge target] (repeatedly 4 random-uuid)
        writer (ids/binding-id owner field)
        binding {:id writer :fn-id owner :scope-path [] :target-path [field]
                 :expression-kind "ref" :ref-fn-id (random-uuid) :value-present false}
        reader {:id (migration/derived-id :public-reader owner [edge] [target])
                :fn-id owner :scope-path [edge] :target-path [target] :value-present false
                :expression-kind "projection" :projection-scope-path [] :projection-path [field]}
        accepted? #(callback-map/ordinary-lexical-reader? {writer %1} %2)]
    (is (accepted? binding reader))
    (doseq [changed [(assoc binding :expression-kind "value" :ref-fn-id nil :value-present true :value 1)
                     (assoc binding :id (random-uuid))
                     (assoc binding :fn-id (random-uuid))]]
      (is (not (accepted? changed reader))))
    (doseq [changed [(assoc reader :public-root true)
                     (assoc reader :scope-path [(random-uuid)])
                     (assoc reader :projection-path [(random-uuid)])]]
      (is (not (accepted? binding changed))))))


(deftest error-response-forwards-only-the-declared-body-reason
  (let [owner (ids/fn-id "web.crud" :html-error-response)
        edge (ids/binding-id owner (ids/slot-id (ids/fn-id "core.collections" :assoc) :value))
        body (ids/slot-id (ids/fn-id "web.crud" :_html-error-body) :reason)
        reader {:id (migration/derived-id :html-error-input owner [edge] body)
                :fn-id owner :scope-path [edge] :target-path [body] :value-present false
                :expression-kind "projection" :projection-scope-path []
                :projection-path [(ids/slot-id owner :reason)]}]
    (is (callback-map/generated-forwarding? reader))
    (doseq [changed [(assoc reader :id (random-uuid))
                     (assoc reader :projection-path [(random-uuid)])
                     (assoc reader :scope-path [])
                     (assoc reader :target-path [(random-uuid)])
                     (assoc reader :public-root true)]]
      (is (not (callback-map/generated-forwarding? changed))))))


(deftest installed-callback-uses-the-last-physical-read
  (let [[branch owner edge item] (repeatedly 4 random-uuid)
        row {:id edge :fn-id owner :slot-id (random-uuid) :ref-fn-id (random-uuid)}
        early (assoc row :id (random-uuid) :binding-id edge :branch-id branch :created-at #inst "2026-01-01")
        later {:id (random-uuid) :item-id item :binding-id (random-uuid) :branch-id branch
               :created-at #inst "2026-02-01" :change-id (random-uuid) :change-revision 7}
        ctx {:branch branch :source-rows {edge row} :versions {edge [early]}
             :projected {edge [(assoc early :input-binding-id edge)]}
             :item-history {item [later]} :list-uses {item {:event later}}
             :installed-history {:reader-isolated? #{owner}}}
        reads [{:reader {:fn-id owner :uses [edge]} :fallback {:uses [item]}}]
        proof #(#'callbacks/installed-read-stamp % reads)]
    (is (= later (proof ctx)))
    (is (= later (proof (assoc-in ctx [:list-uses item] {:reader-event later}))))
    (doseq [changed [(assoc-in ctx [:installed-history :reader-isolated?] #{})
                     (assoc-in ctx [:versions edge] [early early])
                     (assoc-in ctx [:projected edge 0 :created-at] (:created-at later))
                     (assoc-in ctx [:source-rows edge :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:item-history item] [later later])
                     (assoc-in ctx [:list-uses item :event :branch-id] (random-uuid))]]
      (is (nil? (proof changed))))))


(deftest a-later-method-item-must-precede-callback-activation
  (let [[branch edge item target] (repeatedly 4 random-uuid)
        birth {:id (random-uuid) :branch-id branch :created-at #inst "2026-01-01"}
        active {:created-at #inst "2026-01-03"}
        version (assoc birth :id (random-uuid) :created-at #inst "2026-01-02"
                       :binding-id edge :item-id item :ref-fn-id target)
        projected (assoc (dissoc version :item-id :binding-id) :input-binding-id item :expression-kind "ref")
        append {:id edge :list-append true}
        context {:branch branch :source-rows {edge append}
                 :versions {edge [(assoc birth :binding-id edge :list-append true)]}
                 :projected {edge [(assoc birth :input-binding-id edge)] item [projected]}
                 :item-history {item [version]} :list-uses {item {:event version :path [edge item]}}}
        check #(#'callbacks/installed-scope? % [edge item] birth active)]
    (is (check context))
    (doseq [[path value] [[[:list-uses item :path] [item]]
                          [[:source-rows edge :list-append] false]
                          [[:projected item 0 :id] (random-uuid)]
                          [[:projected item 0 :ref-fn-id] (random-uuid)]
                          [[:projected item 0 :created-at] (:created-at birth)]
                          [[:item-history item] [version version]]]]
      (is (not (check (assoc-in context path value)))))
    (is (not (#'callbacks/installed-scope? context [edge item] birth version)))))


(deftest historical-reader-retains-both-reference-targets
  (let [[branch id target] (repeatedly 3 random-uuid)
        row {:id id :fn-id (random-uuid) :slot-id (random-uuid) :ref-fn-id target :value-present false}
        current (assoc row :branch-id branch :id (random-uuid) :binding-id id :created-at #inst "2026-03-01")
        prior (assoc current :id (random-uuid) :ref-fn-id (random-uuid) :created-at #inst "2026-01-01")
        ctx {:branch branch :source-rows {id row} :versions {id [current prior]}
             :projected {id (mapv #(migration/path-binding {} % true) [prior current])}}
        proof #(#'callbacks/retargeted-use % id)]
    (is (= current (proof ctx)))
    (doseq [changed [(assoc-in ctx [:projected id 0 :ref-fn-id] target)
                     (assoc-in ctx [:versions id 1 :branch-id] (random-uuid))
                     (assoc-in ctx [:source-rows id :ref-fn-id] (random-uuid))
                     (update-in ctx [:versions id] conj prior)
                     (update-in ctx [:projected id] pop)]]
      (is (nil? (proof changed))))))


(deftest missing-parameter-must-be-on-the-observed-activation-path
  (let [[root owner edge] (repeatedly 3 random-uuid)
        batch {:branch-id root :change-id (random-uuid) :change-revision 7 :created-at #inst "2026-02-01"}
        row {:id edge :fn-id owner :ref-fn-id (random-uuid) :slot-id (random-uuid)}
        event (merge row batch {:id (random-uuid) :binding-id edge})
        ctx {:branch root :functions {owner {:lambda-params ["input"]}}
             :source-rows {edge row} :versions {edge [event]}
             :projected {edge [(migration/path-binding {} event true)]}
             :installed-history {:reader-isolated? #{owner}}}
        failure {:fn-id owner :declared [:input] :unknown [:input]}
        check #(#'callbacks/activated-parameter? ctx %1 {{:uses [%2]} #{}} #inst "2026-01-01" %3)]
    (is (check batch edge failure))
    (let [later (assoc batch :created-at #inst "2026-02-02")]
      (is (check later edge failure))
      (is (not (check (assoc later :change-id (random-uuid)) edge failure)))
      (is (not (#'callbacks/activated-parameter? ctx later {{:uses [edge]} #{}} (:created-at batch) failure))))
    (is (not (check (assoc batch :change-revision 8) edge failure)))
    (is (not (check (assoc batch :created-at #inst "2026-01-01") edge failure)))
    (is (not (check batch (random-uuid) failure)))
    (is (not (check batch edge (assoc failure :unknown [:other]))))))


(deftest historical-envelope-starts-at-the-first-callable-type-event
  (let [branch (random-uuid)
        type-id (random-uuid)
        reader {:id (random-uuid) :branch-id branch :ref-fn-id (random-uuid) :created-at #inst "2026-01-01"}
        start {:id (random-uuid) :branch-id branch :fn-id type-id :created-at #inst "2026-01-02"}
        later (assoc start :id (random-uuid) :created-at #inst "2026-01-03")
        check (fn [event versions]
                (#'callbacks/handler-activation
                 {:branch branch :function-versions {type-id versions}
                  :graph {:slot-map {@#'callbacks/handler {:type-fn-id type-id}}}} event))]
    (is (= start (check reader [later start])))
    (is (nil? (check reader [])))
    (is (nil? (check reader [start (assoc start :id (random-uuid))])))
    (is (nil? (check (assoc reader :created-at (:created-at start)) [start])))
    (is (nil? (check reader [(assoc start :branch-id (random-uuid))])))
    (is (nil? (check (dissoc reader :ref-fn-id) [start])))
    (is (nil? (check reader [(assoc start :deleted-at (:created-at later))])))))


(deftest preinstalled-selector-must-be-visible-at-publication
  (let [branch (random-uuid)
        selector-id @#'callbacks/selector
        declaration {:id (random-uuid) :branch-id branch :fn-id selector-id :created-at #inst "2026-02-01"}
        proposal {:activation {:created-at #inst "2026-01-01"}}
        publish (fn [versions] (#'callbacks/after-selector {:input-events {selector-id versions} :root branch} proposal))]
    (is (= proposal (publish [])))
    (is (= declaration (:activation (publish [declaration]))))
    (is (nil? (publish [(assoc declaration :branch-id (random-uuid))])))
    (is (nil? (publish [declaration declaration])))))


(deftest extra-observations-must-preserve-the-earlier-callback-layout
  (let [early {:branch-id (random-uuid) :change-id (random-uuid) :change-revision 8 :created-at #inst "2026-03-01"}
        late (assoc early :created-at #inst "2026-03-02")
        prior {:rows [{:scope-path []}] :activation early :observations {:one #{:writer}}}
        final (assoc prior :activation late :observations {:one #{:writer} :two #{:writer}})
        check #(#'callbacks/earlier-layout final % (:created-at early))]
    (is (= early (check prior)))
    (is (nil? (check (assoc prior :activation late))))
    (is (nil? (check (assoc-in prior [:activation :change-revision] 7))))
    (is (nil? (check (assoc-in prior [:observations :one] #{:absent}))))
    (is (nil? (check (assoc prior :observations {}))))
    (is (nil? (check (assoc prior :rows []))))))


(deftest extending-a-callback-preserves-earlier-readers-and-their-stamps
  (let [[branch handler caller writer item first-id second-id] (repeatedly 7 random-uuid)
        first-event {:id (random-uuid) :branch-id branch :change-id (random-uuid) :change-revision 8
                     :created-at #inst "2026-03-01"}
        last-event (assoc first-event :id (random-uuid) :created-at #inst "2026-03-02")
        row {:id first-id :fn-id handler :scope-path [] :target-path [item]}
        later (assoc row :id second-id :scope-path [writer])
        prior {:source {:fn-id caller :id writer :ref-fn-id handler}
               :rows [row] :activation first-event :observations {:one #{:writer}} :constraint [:initial]}
        final (assoc prior :activation last-event :rows [row later] :constraint [:final]
                     :observations {:one #{:writer} :two #{:writer}})
        check #(#'callbacks/extended-layout final % (:created-at first-event))
        definition {:fn-id handler :id (random-uuid) :created-at #inst "2026-02-01"}
        binding {:id (random-uuid) :input-binding-id writer :scope-path [] :created-at #inst "2026-02-01"}
        ctx {:functions {callback-map/selector-id {}} :projected {writer [binding]}}
        plan {:changes {:fn [{:id handler}] :fn-version [definition]}
              :additions {:fn-version [] :input-binding [{:id writer}] :input-binding-version [binding]}}
        proposal (assoc final :prefix prior :scope [item] :relocated {})
        result (#'callbacks/install-at-activation plan ctx proposal)
        versions (get-in result [:additions :input-binding-version])]
    (is (= {:activation first-event :prefix prior} (check prior)))
    (is (= [definition] (get-in result [:changes :fn-version])))
    (is (= [[:initial] [:final]] (mapv :constraint (get-in result [:additions :fn-version]))))
    (is (= [binding] (filterv #(= (:created-at binding) (:created-at %)) versions)))
    (is (= [[first-id (:created-at first-event)] [second-id (:created-at last-event)] [writer (:created-at first-event)]]
           (mapv (juxt :input-binding-id :created-at) (rest versions))))
    (is (= [:final] (get-in result [:changes :fn 0 :constraint])))
    (is (nil? (check (assoc-in prior [:rows 0 :target-path] [(random-uuid)]))))
    (is (nil? (check (assoc-in prior [:activation :branch-id] (random-uuid)))))
    (is (nil? (check (assoc-in prior [:observations :one] #{:absent}))))
    (is (nil? (check (assoc prior :activation last-event))))
    (is (nil? (check (assoc prior :rows []))))))


(deftest lexical-forwarding-requires-the-declared-field-and-original-edge
  (let [[owner source target edge] (repeatedly 4 random-uuid)
        writer {:id edge :fn-id owner :scope-path [] :target-path [(migration/derived-id :lexical-field edge)]
                :expression-kind "ref" :ref-fn-id (random-uuid) :value-present false}
        ctx {:bindings {edge writer} :fields {source {:source-slot-id target}}}
        row {:id (migration/derived-id :forwarded-input (ids/fn-slot-id owner source) edge)
             :fn-id owner :scope-path [edge] :target-path [target] :value-present false
             :expression-kind "projection" :projection-scope-path [] :projection-path [source]}]
    (is (callback-map/lexical-reader? ctx row))
    (is (not (callback-map/lexical-reader? ctx (assoc row :scope-path [edge edge]))))
    (is (not (callback-map/lexical-reader? ctx (assoc row :id (random-uuid)))))
    (is (not (callback-map/lexical-reader? ctx (assoc row :target-path [(random-uuid)]))))
    (is (not (callback-map/lexical-reader? (assoc-in ctx [:bindings edge :fn-id] (random-uuid)) row)))))


(deftest declared-request-may-only-be-missing-before-activation
  (let [valid? (fn [states] (#'callbacks/request-history? (range (count states)) states))]
    (is (valid? [:waiting :waiting :ready :ready]))
    (is (valid? [:ready]))
    (is (not (valid? [])))
    (is (not (valid? [:waiting])))
    (is (not (valid? [:ready :waiting :ready])))
    (is (not (valid? [:waiting nil :ready])))
    (is (not (valid? [:ready nil])))))


(deftest branch-renderer-splits-only-on-its-original-fallback
  (let [[owner envelope edge via field] (repeatedly 5 random-uuid)
        renderer (ids/fn-id "app.branches" :as-json-branch)
        input (ids/slot-id renderer :branch-row)
        id (migration/derived-id :branch-row-reader renderer [via] field)
        projection {:id id :fn-id renderer :scope-path [via] :target-path [field]
                    :expression-kind "projection" :value-present false
                    :projection-scope-path [] :projection-path [input]}
        physical [[edge via] [field]]
        claim {:steps [[physical id]] :physical physical :address [[edge] [input]] :keys [field]
               :fallback {:expression-kind "projection" :value-present false
                          :projection-scope-path [edge] :projection-path [input]}}
        context {:installed-history {} :rows {id projection}}
        split #(#'callbacks/split-forwarded-selection %1 owner envelope #{} [%2])]
    (is (= 5 (count (:rows (split context claim)))))
    (is (nil? (split context (assoc-in claim [:fallback :projection-scope-path] []))))
    (is (nil? (split context (assoc-in claim [:fallback :projection-path] [(random-uuid)]))))
    (is (nil? (split (dissoc context :installed-history) claim)))
    (is (nil? (split (assoc-in context [:rows id :id] (random-uuid)) claim)))))


(deftest optional-writer-requires-the-actual-archived-alias
  (let [[slot source writer owner target input] (repeatedly 6 random-uuid)
        field {:id slot :source-slot-id source :required true :type-fn-id (ids/primitive-fn-id :any)}
        copy (defaults/optional-field-id slot)
        row {:id writer :target-path [copy] :fn-id owner :ref-fn-id target :expression-kind "ref"}
        context {:installed-history {} :functions {owner {:input-type-fn-id input}}
                 :source-rows {writer {:fn-id owner :slot-id slot :ref-fn-id target}}
                 :stored-fields {slot field copy (assoc field :id copy :required false)}
                 :members {input [{:slot-id copy :input-default {:value nil}}]}}
        valid? #(#'callbacks/optional-writer? % slot row)]
    (is (valid? context))
    (is (not (valid? (assoc-in context [:source-rows writer :ref-fn-id] (random-uuid)))))
    (is (not (valid? (assoc-in context [:stored-fields copy :required] true))))
    (is (not (valid? (update-in context [:members input] conj {:slot-id slot}))))
    (is (not (valid? (assoc-in context [:members input 0 :input-default] {:value false}))))))


(deftest mounted-selectors-must-cover-all-original-request-reads
  (let [[owner writer envelope edge one two field] (repeatedly 7 random-uuid)
        relay {:scope-path [edge] :public-root true :expression-kind "projection"}
        reads (mapv (fn [id] [{:uses [writer edge id] :slot-id field} #{{:kind :absent}}]) [one two])
        lookup (fn [id]
                 (#'callbacks/ordered-lookup owner envelope [[edge id] [field]] [:request field]
                                             {:expression-kind "value" :value-present true :value nil}))
        rows (into (lookup one) (lookup two))
        covered (fn [rs] (callbacks/covered-request? {} {:source {:id writer} :rows rs} reads relay))]
    (is (covered rows))
    (is (not (covered (lookup one))))
    (is (not (covered (into rows (lookup two)))))
    (is (not (covered (assoc-in rows [2 :value] :other))))
    (is (not (covered (assoc-in rows [4 :value] false))))))


(deftest physical-capture-keeps-both-keys-and-direct-anchor
  (let [[edge caller carrier selector-id anchor slot] (repeatedly 6 random-uuid)
        receipt {:constraint (callback-map/declaration edge caller carrier [selector-id] {})}
        item [(str selector-id) ["uuid" (str slot)] ["keyword" "limit"] nil (str anchor)]
        selected #{(str selector-id)}
        restore #(method-captures/capture-selectors (callback-map/pack receipt [%]) selected slot :limit slot)]
    (is (= [(assoc item 3 [0 (str slot)])] (get (restore item) 2)))
    (is (nil? (restore (assoc item 1 ["keyword" "limit"]))))
    (is (nil? (restore (assoc item 2 ["keyword" "offset"]))))
    (is (nil? (restore (assoc item 3 [1 (str slot)]))))
    (is (nil? (restore (pop item))))))


(deftest only-an-outer-physical-key-can-precede-the-callback-name
  (let [[owner edge slot] (repeatedly 3 random-uuid)
        at [[owner [edge]] [slot]]
        scope [owner [edge (random-uuid)]]
        source [[owner []] [slot]]
        paths {:preferred [(random-uuid)] :secondary [(random-uuid)] :fallback [(random-uuid)]}
        expressions {at {:scope scope} source {:op :supplied}
                     [scope (:preferred paths)] {:op :literal :value slot}
                     [scope (:secondary paths)] {:op :literal :value :limit}
                     [scope (:fallback paths)] {:op :read :source source}}
        closures {at {:raw-envelope-parameters [:request] :external-addresses #{source}}}
        index #(raw-ring/captured-keys {} %1 {scope {:argument-paths paths}} %2 #{at})]
    (is (= {scope source} (index expressions closures)))
    (is (empty? (index expressions {})))
    (is (empty? (index (assoc expressions source {:op :literal :value nil}) closures)))
    (is (empty? (index (assoc-in expressions [[scope (:preferred paths)] :value] (random-uuid)) closures)))))


(deftest callback-activation-copies-only-a-stable-declaration
  (let [branch (random-uuid)
        before {:fn-id (random-uuid) :branch-id branch :id (random-uuid)
                :created-at #inst "2026-02-01" :lambda-params ["default" "request"]}
        after (assoc before :id (random-uuid) :created-at #inst "2026-03-01" :description "Updated")
        select #(#'callbacks/callback-definition branch [% before])]
    (is (= after (select after)))
    (doseq [patch [{:branch-id (random-uuid)} {:lambda-params ["request"]}
                   {:created-at (:created-at before)} {:deleted-at #inst "2026-04-01"}]]
      (is (nil? (select (merge after patch)))))))


(deftest inherited-ring-reader-checks-the-declared-port-and-path
  (let [owner (random-uuid)
        path [(random-uuid)]
        target [(ids/slot-id (ids/fn-id "web.ring-adapter" :ring-request) :request)]
        row {:id (migration/derived-id :inherited-reader owner path target)
             :fn-id owner :scope-path path :target-path target
             :expression-kind "projection" :value-present false
             :projection-scope-path [] :projection-path [(ids/slot-id owner :request)]}]
    (is (callback-map/generated-forwarding? row))
    (doseq [changed [{:public-root true} {:projection-path [(random-uuid)]}
                     {:scope-path [(random-uuid)]} {:id (random-uuid)}]]
      (is (not (callback-map/generated-forwarding? (merge row changed)))))))


(deftest branch-selection-retains-its-own-fallback
  (let [[owner envelope step leaf field source] (repeatedly 6 random-uuid)
        renderer (ids/fn-id "app.branches" :as-json-branch)
        port (ids/slot-id renderer :branch-row)
        id (migration/derived-id :branch-row-reader renderer [leaf] field)
        reader {:id id :fn-id renderer :scope-path [leaf] :target-path [field]
                :expression-kind "projection" :value-present false
                :projection-scope-path [] :projection-path [port]}
        context {:stored-fields {port {:name "branch-row"}} :rows {id reader}}
        address [[step] [port]]
        physical [[step leaf] [field]]
        claim {:physical physical :steps [[physical id]] :keys [field :branch-row]
               :fallback {:expression-kind "projection" :value-present false
                          :projection-scope-path [] :projection-path [source]}}
        select (fn [claims protected]
                 (#'callbacks/branch-selections context owner envelope
                                                (fn [i a] (when (= [owner address] [i a]) [[] [source]]))
                                                protected address claims))
        result (select [claim] #{})
        [lookup _ preferred secondary fallback] (:rows result)]
    (is (= [field :branch-row] (mapv :value [preferred secondary])))
    (is (= {(:id lookup) id} (:forwarded result)))
    (is (= address (mapv fallback [:projection-scope-path :projection-path])))
    (is (nil? (select [claim] #{physical})))
    (is (nil? (select [claim claim] #{})))
    (is (nil? (select [(assoc claim :keys [:branch-row field])] #{})))
    (is (nil? (select [(assoc-in claim [:fallback :projection-path] [(random-uuid)])] #{})))))


(deftest comparison-selection-keeps-the-renderers-own-branch
  (let [[parent edge shaped use-id field source other operand] (repeatedly 8 random-uuid)
        renderer (ids/fn-id "app.branches" :as-json-branch)
        port (ids/slot-id renderer :branch-row)
        getter (ids/fn-id "core.collections" :get)
        path [(random-uuid)]
        target [(ids/slot-id getter :default)]
        link (ids/binding-id shaped port)
        call (migration/derived-id :branch-override parent [use-id] path)
        scope [use-id call]
        donor (migration/derived-id :branch-override parent scope target)
        reader {:id (migration/derived-id :branch-row-reader renderer [operand] field)
                :fn-id renderer :scope-path [operand] :target-path [field]
                :expression-kind "projection" :value-present false
                :projection-scope-path [] :projection-path [port]}
        fallback {:expression-kind "projection" :value-present false
                  :projection-scope-path [edge] :projection-path [source]}
        rows {edge {:id edge :fn-id other :ref-fn-id parent :expression-kind "ref" :scope-path [] :target-path path}
              use-id {:id use-id :fn-id parent :ref-fn-id shaped :expression-kind "ref" :scope-path [] :target-path path}
              link {:id link :fn-id shaped :value-present false :scope-path [] :target-path [port]
                    :projection-scope-path [] :projection-path path}
              call {:id call :fn-id parent :scope-path [use-id] :target-path path
                    :expression-kind "ref" :ref-fn-id getter}
              donor {:id donor :fn-id parent :scope-path scope :target-path target
                     :expression-kind "projection" :value-present false
                     :projection-scope-path [] :projection-path [source]}}
        matches? #(callback-map/branch-fallback-matches? %1 [edge use-id] reader %2)]
    (is (matches? rows fallback))
    (is (not (matches? rows (assoc fallback :projection-path [other]))))
    (is (not (matches? (dissoc rows donor) fallback)))
    (is (not (matches? (assoc-in rows [call :ref-fn-id] other) fallback)))
    (is (not (matches? (assoc-in rows [link :projection-path] [other]) fallback)))))


(deftest shared-execution-rejection-checks-all-physical-fallbacks
  (let [[edge body then validation slot] (repeatedly 5 random-uuid)
        site (fn [id]
               {:reader {:uses [edge body id] :slot-id slot}
                :fallback {:kind :writer :uses [edge body id]} :keys [:request slot]})
        left (site then)
        right (site validation)
        other {:reader {:uses [edge]}}
        collapse #(#'callbacks/shared-rejection % then validation)]
    (is (= [right other] (collapse [left right other])))
    (doseq [changed [[left] [left right right] [left (update right :keys reverse)]
                     [left (assoc-in right [:fallback :kind] :absent)]
                     [left (assoc-in right [:reader :slot-id] (random-uuid))]]]
      (is (nil? (collapse changed))))))


(deftest execution-envelope-only-reuses-generated-parser-reads
  (let [execution (partial ids/fn-id "app.execution")
        source (ids/slot-id (execution :_anon-8b04f6b9b342a24e) :parsed)
        path [(random-uuid)]
        target [(random-uuid)]]
    (doseq [[id kind] [[(execution :execute) :inherited-reader]
                       [(execution :_execute-validation-http) :archived-reference-reader]]]
      (let [row {:fn-id id :id (migration/derived-id kind id path target)
                 :scope-path path :target-path target :value-present false
                 :expression-kind "projection" :projection-path [source] :projection-scope-path []}]
        (is (callback-map/generated-forwarding? row))
        (doseq [change [{:id (random-uuid)} {:public-root true} {:projection-path [(random-uuid)]}
                        {:fn-id (random-uuid)} {:scope-path []}]]
          (is (not (callback-map/generated-forwarding? (merge row change)))))))))


(deftest branch-command-activates-on-one-complete-options-list
  (let [owner (ids/fn-id "app.branches" :_branch-create-entries)
        root (random-uuid)
        edge (random-uuid)
        stamp {:branch-id root :change-id (random-uuid) :change-revision 8 :created-at #inst "2026-01-02"}
        items (mapv (fn [n] {:id (random-uuid) :position n :binding-id edge :ref-fn-id (random-uuid)}) (range 5))
        events (into {} (map (fn [item]
                               [(:id item) [(merge stamp item {:id (random-uuid) :item-id (:id item)})]])) items)
        ctx {:graph {:bindings-by-fn {owner [{:id edge :list-append true}]}
                     :items-by-binding {edge (reverse items)}}
             :branch root :item-history events}
        path [:item-history (:id (second items)) 0]
        activate #'callbacks/branch-options-activation]
    (is (= (:id (first items)) (:item-id (activate ctx))))
    (is (nil? (activate (update-in ctx [:graph :items-by-binding edge] rest))))
    (doseq [patch [{:branch-id (random-uuid)} {:change-revision 9} {:ref-fn-id (random-uuid)}
                   {:created-at #inst "2026-01-03"} {:binding-id (random-uuid)}]]
      (is (nil? (activate (update-in ctx path merge patch)))))))


(deftest branch-command-only-forwards-known-http-readers
  (let [branch (partial ids/fn-id "app.branches")
        owner (branch :_create-branch-data-http)
        scope [(random-uuid)]
        target [(random-uuid)]
        row {:fn-id owner :id (migration/derived-id :inherited-reader owner scope target)
             :scope-path scope :target-path target :value-present false
             :expression-kind "projection" :projection-scope-path []}]
    (doseq [[reader field] [[:_create-branch-id-invalid? :parsed] [:_anon-fd8ceb3386f85c9e :resolved-parent]]]
      (let [reader-row (assoc row :projection-path [(ids/slot-id (branch reader) field)])]
        (is (callback-map/generated-forwarding? reader-row))
        (doseq [patch [{:id (random-uuid)} {:public-root true} {:projection-path [(random-uuid)]}
                       {:scope-path []} {:fn-id (random-uuid)}]]
          (is (not (callback-map/generated-forwarding? (merge reader-row patch)))))))))


(deftest installed-query-projections-require-the-original-source
  (let [query (ids/fn-id "web.crud" :query-param)
        request (ids/slot-id query :request)
        target (random-uuid)
        path [(random-uuid)]
        fields {target {:name "request"}}
        row {:id (migration/derived-id :inherited-reader query path [target])
             :fn-id query :scope-path path :target-path [target] :value-present false
             :expression-kind "projection" :projection-scope-path [] :projection-path [request]}]
    (is (= :request (callback-map/query-reader fields row)))
    (doseq [patch [{:id (random-uuid)} {:fn-id (random-uuid)} {:scope-path []}
                   {:projection-path [(random-uuid)]} {:public-root true}]]
      (is (nil? (callback-map/query-reader fields (merge row patch)))))))


(deftest execution-query-needs-three-independent-request-selectors
  (let [scope [(random-uuid)]
        address [scope [(random-uuid)]]
        claims (mapv (fn [_]
                       (let [id (random-uuid)]
                         {:physical [scope [id]] :keys [:request id]
                          :fallback {:expression-kind "value" :value-present true :value nil}})) (range 3))
        select-claims (fn [xs]
                        (with-redefs [callbacks/split-forwarded-selection (constantly {:query-parts #{:key}})]
                          (#'callbacks/query-selections {} nil nil #{} address xs)))]
    (is (= #{address} (:request-sites (select-claims claims))))
    (doseq [changed [(pop claims) (assoc claims 1 (first claims))
                     (assoc-in claims [1 :keys 1] (random-uuid))
                     (assoc-in claims [0 :fallback :value] false)]]
      (is (nil? (select-claims changed))))))


(deftest archived-query-items-keep-independent-event-identities
  (let [[branch owner parent list-id item child change] (repeatedly 7 random-uuid)
        before {:branch-id branch :created-at #inst "2026-01-01" :id (random-uuid) :binding-id parent :fn-id owner}
        after {:branch-id branch :created-at #inst "2026-01-02" :id (random-uuid) :change-id change
               :item-id item :binding-id parent :ref-fn-id child}
        context {:branch branch :versions {parent [before]} :item-history {item [after]}
                 :original-items {item {:binding-id parent :ref-fn-id child}}
                 :projected {item [(assoc after :input-binding-id item)]
                             parent [(assoc before :input-binding-id parent :ref-fn-id list-id)]}
                 :rows {item {:id item :fn-id list-id :ref-fn-id child}
                        parent {:id parent :fn-id owner :ref-fn-id list-id}}}
        read-item #(#'callbacks/archived-query-item % {:created-at #inst "2026-01-03"} item)]
    (is (= {:path [parent item] :reader-event after} (read-item context)))
    (doseq [changed [(update-in context [:versions parent] conj before)
                     (assoc-in context [:projected item 0 :id] (random-uuid))
                     (assoc-in context [:rows item :fn-id] (random-uuid))
                     (assoc-in context [:item-history item 0 :change-revision] 10)
                     (assoc context :branch (random-uuid))]]
      (is (nil? (read-item changed))))))


(deftest root-capture-relays-only-the-same-nested-field
  (let [field (random-uuid)
        reader {:id (random-uuid) :fn-id (random-uuid) :scope-path [(random-uuid)] :target-path [field]
                :expression-kind "projection" :projection-scope-path [] :projection-path [field]
                :public-root true :value-present false}]
    (is (= reader (rows/normalize reader)))
    (is (rows/normalize (assoc reader :scope-path [] :origin-fn-id (random-uuid))))
    (doseq [bad [(assoc reader :scope-path []) (assoc reader :projection-path [(random-uuid)])
                 (assoc reader :required true)]]
      (is (thrown? clojure.lang.ExceptionInfo (rows/normalize bad))))))


(deftest preview-title-only-replaces-the-mounted-page-fallback
  (let [owner (ids/fn-id "app.routes" :preview-page)
        field (ids/slot-id (ids/fn-id "web.html" :_html-title-children) :title)
        page (ids/fn-id "app.editor" :_pv-page-html)
        target (migration/derived-id :public-html-field (ids/slot-id (ids/fn-id "web.html" :html-page) :title))
        via [(random-uuid)]
        source [[owner via] [field]]
        site [owner (conj via (random-uuid))]
        at [site [target]]
        scope [owner (conj (second site) (random-uuid))]
        paths {:preferred [(random-uuid)] :secondary [(random-uuid)] :fallback [(random-uuid)]}
        expressions {at {:scope scope} source {:op :supplied}
                     [scope (:preferred paths)] {:op :literal :value field}
                     [scope (:secondary paths)] {:op :literal :value nil}
                     [scope (:fallback paths)] {:op :read :source [site [(ids/slot-id page :pv-title)]]}}
        closures {at {:scope [owner via] :raw-envelope-parameters [:storage-query :request] :external-addresses #{source}}}
        analysis {:public-input {:routes {[:title] {:address source}}}
                  :scopes {via {:fn-id (ids/fn-id "app.editor" :_pv-handler)}}}
        index #(raw-ring/preview-title-fallbacks analysis %1 {scope {:argument-paths paths}} %2 #{at})]
    (is (= {scope source} (index expressions closures)))
    (is (empty? (index expressions {})))
    (is (empty? (index (assoc-in expressions [[scope (:fallback paths)] :source] source) closures)))
    (is (empty? (index (assoc-in expressions [[scope (:secondary paths)] :value] :title) closures)))))


(deftest mcp-readers-require-the-original-producer-and-path
  (let [owner (ids/fn-id "app.mcp" :_mcp-exec-validation)
        producer (ids/fn-id "app.mcp" :_mcp-exec-parsed)
        field (random-uuid)
        writer (ids/binding-id owner field)
        via [(random-uuid)]
        target [(random-uuid)]
        bindings {writer {:id writer :fn-id owner :scope-path [] :target-path [field]
                          :expression-kind "ref" :ref-fn-id producer :value-present false}}
        reader {:id (migration/derived-id :archived-reference-reader owner via target)
                :fn-id owner :scope-path via :target-path target :expression-kind "projection"
                :value-present false :projection-path [field] :projection-scope-path []}]
    (is (callback-map/ordinary-lexical-reader? bindings reader))
    (is (not (callback-map/ordinary-lexical-reader? bindings (assoc reader :scope-path [(random-uuid)]))))
    (is (not (callback-map/ordinary-lexical-reader? bindings (assoc reader :public-root true))))
    (is (not (callback-map/ordinary-lexical-reader? (assoc-in bindings [writer :ref-fn-id] (random-uuid)) reader)))))
