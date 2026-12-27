(ns graphden.input.offline-callback-item-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.list-builder :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as maps]
    [graphden.packages.records.ids :as ids]))


(deftest dictionary-lookup-retains-the-original-positional-fallback
  (let [[writer owner parameter-port target edge leaf field reader duplicate] (repeatedly 9 random-uuid)
        context {:graph {:fn-map {target {:id target :parent-ids []}}}
                 :functions {target {:input-type-fn-id target}}
                 :fields {target #{field}}
                 :stored-fields {field {:name "item"} duplicate {:name "item"}}
                 :by-port {}
                 :rows {edge {:id edge :ref-fn-id target}}}
        fallback {:kind :positional :edge [owner parameter-port target edge] :uses [writer]
                  :parameter :item}
        address [[edge leaf] [reader]]
        prove #'maps/dictionary-fallback]
    (is (= {:expression-kind "projection" :value-present false
            :projection-scope-path [edge] :projection-path [field]}
           (prove context writer owner address fallback)))
    (is (nil? (prove context writer owner [[leaf] [reader]] fallback)))
    (is (nil? (prove context writer owner address (assoc fallback :uses [leaf]))))
    (is (nil? (prove (update-in context [:fields target] conj duplicate)
                     writer owner address fallback)))))


(deftest repeated-callback-reads-borrow-one-input-membership
  (let [[owner input slot writer referent branch change first-use second-use] (repeatedly 9 random-uuid)
        original {:id writer :fn-id owner :slot-id slot :ref-fn-id referent}
        version (assoc original :branch-id branch :change-id change :change-revision 1
                       :created-at java.time.Instant/EPOCH)
        stored {:id writer :fn-id owner :scope-path [] :target-path [slot]
                :expression-kind "ref" :ref-fn-id referent}
        snapshot {:graph {:fn-map {owner {:parent-ids []}}}
                  :functions {owner {:input-type-fn-id input} input {:id input}}
                  :fields {}
                  :source-rows {writer original} :stored-fields {slot {:name "value"}}
                  :branch branch :versions {writer [version]} :members {input [{:position 4}]}
                  :rows {writer stored}}
        reads (mapv (fn [usage]
                      {:reader {:item-id usage}
                       :fallback {:kind :writer :binding-id writer :fn-id owner :slot-id slot :uses [usage]}})
                    [first-use second-use])
        {:keys [context borrowed]} (#'maps/restore-writer-slots snapshot writer owner reads)]
    (is (= [{:origin writer
             :member {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position 5}}]
           borrowed))
    (is (= #{slot} (get-in context [:fields input])))))


(deftest only-an-isolated-empty-item-source-can-borrow-an-ancestor-writer
  (let [[owner target usage writer source field inherited] (repeatedly 7 random-uuid)
        root {:id source :fn-id owner :scope-path [] :target-path [inherited]
              :expression-kind "value" :value-present true :value false}
        edge {:id usage :fn-id owner :scope-path [] :target-path [(random-uuid)]
              :expression-kind "ref" :ref-fn-id target}
        context (#'maps/index-rows {:graph {:fn-map {}} :list-uses {} :relocated {}} {source root usage edge})
        address [[usage] [field]]
        fallback {:kind :writer :binding-id source :fn-id owner :uses [writer] :slot-id inherited}
        proposal (#'maps/writer-capture context writer owner address fallback)
        accepted? (fn [view total original rows]
                    (#'maps/isolated-item-copy? view writer owner {address total} address original rows))]
    (is (accepted? context 1 fallback proposal))
    (is (not (accepted? context 2 fallback proposal)))
    (is (not (accepted? context 1 (assoc fallback :binding-id (random-uuid)) proposal)))
    (is (not (accepted? context 1 fallback [(assoc (first proposal) :projection-path [field])])))
    (let [occupied {:id (random-uuid) :fn-id owner :scope-path [usage] :target-path [field]
                    :expression-kind "value" :value-present true :value nil}
          view (#'maps/index-rows context (assoc (:rows context) (:id occupied) occupied))]
      (is (not (accepted? view 1 fallback proposal))))))


(deftest physical-list-operand-and-source-writer-must-exist-at-the-callback-revision
  (let [[owner target slot source-slot writer-id branch] (repeatedly 6 random-uuid)
        fragment (ids/binding-id owner target)
        item-id (ids/binding-list-item-id fragment 0)
        builder (:builder-id (lists/origin owner target fragment))
        operand (ids/slot-id builder "item-0")
        original {:id item-id :binding-id fragment :position 0 :value {:as :part}}
        list-row {:id fragment :fn-id owner :slot-id target :list-append true}
        writer {:id writer-id :fn-id owner :slot-id source-slot :value-present true :value false}
        link {:id fragment :fn-id owner :scope-path [] :target-path [target] :ref-fn-id builder :expression-kind "ref"}
        row {:id item-id :fn-id owner :scope-path [fragment] :target-path [operand] :value-present false
             :expression-kind "projection" :projection-scope-path [] :projection-path [slot]}
        stamp {:branch-id branch :change-id (random-uuid) :created-at (java.time.Instant/now) :change-revision 5}
        context (#'maps/index-rows
                 {:graph {:fn-map {} :slot-by-fn-name {[owner :part] {:id slot}}}
                  :source-rows {fragment list-row writer-id writer} :original-items {item-id original}
                  :branch branch :item-history {item-id [(merge original stamp)]}
                  :versions {fragment [(merge list-row stamp)] writer-id [(merge writer stamp)]}
                  :list-uses {} :function-versions {owner [stamp]}}
                 {fragment link item-id row})
        reader {:fn-id owner :item-id item-id :item-owner owner :item-position 0 :slot-id slot :list-slot-id target}
        input-read {:reader reader :fallback {:kind :writer :binding-id writer-id :fn-id owner}}]
    (with-redefs [bindings/collect-bindings (fn [_ _] [{:kind :seq :slot-id target :items [original]}])]
      (is (= [[fragment] [operand]] (#'maps/item-address context owner [] reader)))
      (is (nil? (#'maps/item-address (assoc-in context [:rows item-id :projection-path] [source-slot]) owner [] reader))))
    (is (#'maps/read-existed? context 5 input-read))
    (is (not (#'maps/read-existed? (assoc-in context [:item-history item-id 0 :change-revision] 6) 5 input-read)))
    (is (not (#'maps/read-existed? (assoc-in context [:versions writer-id 0 :change-revision] 6) 5 input-read)))))


(deftest callback-selector-replaces-only-its-certified-forwarding-row
  (let [[parent callback parser leaf edge reader usage field carrier extra] (repeatedly 10 random-uuid)
        path [edge reader usage]
        input (migration/derived-id :json-request-field parser)
        previous-id (migration/derived-id :json-request-reader parser [usage] field)
        selector-id (migration/derived-id :callback-envelope-lookup callback [reader usage] [field])
        inherited {:id previous-id :fn-id parser :scope-path [usage] :target-path [field]
                   :expression-kind "projection" :value-present false
                   :projection-scope-path [] :projection-path [input]}
        selection {:id selector-id :fn-id callback :scope-path [reader usage] :target-path [field]
                   :expression-kind "ref" :ref-fn-id callback-map/selector-id :value-present false}
        handler {:id edge :fn-id parent :scope-path [] :ref-fn-id callback :expression-kind "ref"
                 :target-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)]}
        constraint (callback-map/declaration edge parent carrier #{selector-id} {selector-id previous-id})
        ctx {:bindings {edge handler previous-id inherited selector-id selection}
             :fns {callback {:constraint constraint}}}
        as-overlay (fn [row origin-use-path]
                     (assoc row :fn-id leaf :scope-path [] :origin-fn-id (:fn-id row) :origin-use-path origin-use-path))
        original (as-overlay inherited [edge reader])
        replacement (as-overlay selection [edge])
        both [original replacement]
        select-input #(callback-map/with-forwarding %1 [parent path] %2)]
    (is (= [replacement] (select-input ctx both)))
    (is (= [original] (select-input ctx [original])))
    (is (= both (select-input (update-in ctx [:fns callback] dissoc :constraint) both)))
    (is (= both (select-input (assoc-in ctx [:bindings previous-id :required] true) both)))
    (let [occupied (conj both {:id extra :scope-path [] :target-path [field] :expression-kind "value"})]
      (is (= occupied (select-input ctx occupied))))))


(deftest stored-callback-selector-evaluates-before-host-invocation
  (let [[parent callback edge usage field carrier envelope] (repeatedly 7 random-uuid)
        selection (#'maps/ordered-lookup callback envelope [[usage] [field]] [:storage-query field]
                                         {:expression-kind "value" :value-present true :value nil})
        id (:id (first selection))
        fallback (:id (peek selection))
        handler {:id edge :fn-id parent :scope-path [] :ref-fn-id callback :expression-kind "ref"
                 :target-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)]}
        ctx {:bindings (into {edge handler} (map (juxt :id identity)) selection)
             :fns {callback {:constraint (callback-map/declaration edge parent carrier (set (map :id selection)) {})}}
             :members {carrier [{:slot-id envelope}]}
             :fields {envelope {:name "arg"} field {:name "storage-query"}}}
        reader (assoc (first selection) :origin-fn-id callback :origin-use-path [edge] :scope-path [])
        scope [parent [edge usage]]
        expected [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]
        native {:return :any :effects #{}}
        selected (callback-map/host-selector? ctx scope reader)]
    (is (true? selected))
    (is (= {:mode :callable-producer :actual-type :any}
           (callback-map/classify-reference selected expected native)))
    (is (= :graph-callable (:mode (callback-map/classify-reference false expected native))))
    (is (= :graph-callable
           (:mode (callback-map/classify-reference selected [:fn {:hsql :jsonb} :any #{} :unknown] native))))
    (is (not (callback-map/host-selector? ctx [parent [usage]] reader)))
    (is (not (callback-map/host-selector? (assoc-in ctx [:bindings fallback :value] false) scope reader)))
    (let [rows (#'maps/ordered-lookup callback envelope [[] [field]] [:storage-query field]
                                      {:expression-kind "value" :value-present true :value nil})
          root (-> ctx
                   (assoc :bindings (into {edge handler} (map (juxt :id identity)) rows))
                   (assoc-in [:fns callback :constraint]
                             (callback-map/declaration edge parent carrier (set (map :id rows)) {})))
          root-row (assoc (first rows) :origin-fn-id callback :origin-use-path [edge])
          lookup #(callback-map/host-selector? % [parent [edge]] root-row)
          operand #(migration/derived-id :callback-envelope-operand (:id root-row) %)]
      (is (true? (lookup root)))
      (is (not (lookup (assoc-in root [:fields field :name] "other"))))
      (is (not (lookup (assoc-in root [:bindings (operand :preferred) :value] :other))))
      (is (not (lookup (assoc-in root [:bindings (operand :secondary) :value] (random-uuid)))))
      (is (not (lookup (assoc-in root [:bindings (operand :fallback) :value] false)))))
    (let [preferred (migration/derived-id :callback-envelope-operand id :preferred)
          secondary (migration/derived-id :callback-envelope-operand id :secondary)
          physical-first (-> ctx
                             (assoc-in [:bindings preferred :value] field)
                             (assoc-in [:bindings secondary :value] :storage-query))]
      (is (true? (callback-map/host-selector? physical-first scope reader)))
      (is (not (callback-map/host-selector? (assoc-in physical-first [:bindings secondary :value] :other) scope reader)))
      (is (not (callback-map/host-selector? (assoc-in physical-first [:bindings preferred :value] (random-uuid)) scope reader))))
    (let [projected (update-in ctx [:bindings fallback] assoc :expression-kind "projection" :value-present false
                               :projection-scope-path [] :projection-path [field])
          secondary (migration/derived-id :callback-envelope-operand id :secondary)]
      (is (= {:host? false :scoped-fallback? true} (callback-map/selector-lookup projected scope reader)))
      (is (= {:host? false :scoped-fallback? true}
             (callback-map/selector-lookup (assoc-in projected [:bindings secondary :value] :m) scope reader)))
      (is (nil? (callback-map/selector-lookup (assoc-in projected [:bindings fallback :scope-path] [usage]) scope reader))))
    (is (not (callback-map/host-selector? (update ctx :bindings dissoc id) scope reader)))))


(deftest callback-selector-covers-an-action-result-reader-of-its-own-ancestor
  (let [[parent callback edge step carrier] (repeatedly 5 random-uuid)
        action (ids/fn-id "web.crud" :html-action-response)
        result (ids/slot-id action :result)
        field (ids/slot-id (ids/fn-id "web.crud" :_action-body) :result)
        path [edge step]
        old (migration/derived-id :action-result-reader action [step] field)
        id (migration/derived-id :callback-envelope-lookup callback [step] [field])
        projection {:id old :fn-id action :scope-path [step] :target-path [field] :value-present false
                    :expression-kind "projection" :projection-scope-path [] :projection-path [result]}
        selection {:id id :fn-id callback :scope-path [step] :target-path [field] :value-present false
                   :expression-kind "ref" :ref-fn-id callback-map/selector-id}
        handler {:id edge :fn-id parent :scope-path [] :ref-fn-id callback :expression-kind "ref"
                 :target-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)]}
        ctx {:bindings {edge handler old projection id selection}
             :fns {action {:parent-ids []}
                   callback {:parent-ids [action]
                             :constraint (callback-map/declaration edge parent carrier #{id} {id old})}}}
        overlay (fn [row] (assoc row :scope-path [] :origin-fn-id (:fn-id row) :origin-use-path [edge]))
        original (overlay projection)
        replacement (overlay selection)
        both [original replacement]
        structural #(callback-map/effective-action-rows % callback [projection] [selection])]
    (let [writer (callback-map/route-writer-id parent)
          envelope (migration/derived-id :callback-envelope-input callback writer)
          inactive (-> ctx
                       (update :bindings dissoc edge)
                       (assoc-in [:fns callback :constraint]
                                 (callback-map/declaration writer parent envelope #{id} {id old})))
          local (mapv #(assoc % :origin-use-path [writer]) both)]
      (is (= [selection] (structural inactive)))
      (is (= local (callback-map/with-forwarding inactive [parent [writer step]] local)))
      (is (= [projection selection] (structural (assoc-in inactive [:fns parent] {:parent-ids []}))))
      (is (= [projection selection] (structural (assoc-in inactive [:bindings writer] handler))))
      (is (= [projection selection]
             (structural (assoc-in inactive [:fns callback :constraint]
                                   (callback-map/declaration writer parent carrier #{id} {id old}))))))
    (is (= [selection] (structural ctx)))
    (is (= [projection selection] (structural (update ctx :bindings dissoc edge))))
    (is (= [projection selection] (structural (assoc-in ctx [:bindings old :required] true))))
    (is (= [projection selection selection] (callback-map/effective-action-rows ctx callback [projection] [selection selection])))
    (is (= [replacement] (callback-map/with-forwarding ctx [parent path] both)))
    (is (= [original] (callback-map/with-forwarding ctx [parent path] [original])))
    (is (= both (callback-map/with-forwarding (assoc-in ctx [:fns callback :parent-ids] []) [parent path] both)))
    (is (= both (callback-map/with-forwarding (assoc-in ctx [:bindings old :required] true) [parent path] both)))))


(deftest a-late-form-reader-is-added-to-the-matching-callback-versions
  (let [[parent callback edge step carrier field selection prior-selector prior-projection] (repeatedly 9 random-uuid)
        parser (ids/fn-id "web.crud" :parse-ns-from-form)
        old (migration/derived-id :form-data-reader parser [step] field)
        row {:id old :fn-id parser :scope-path [step] :target-path [field] :value-present false
             :expression-kind "projection" :projection-scope-path [] :projection-path [(ids/slot-id parser :form-data)]}
        lookup {:id selection :fn-id callback :scope-path [step] :target-path [field]
                :expression-kind "ref" :ref-fn-id callback-map/selector-id :value-present false}
        locals #{selection prior-selector}
        constraint (callback-map/declaration edge parent carrier locals {prior-selector prior-projection})
        expected (callback-map/declaration edge parent carrier locals {prior-selector prior-projection selection old})
        changes {:fn [{:id callback :constraint constraint}]
                 :fn-version [{:id (random-uuid) :fn-id callback :constraint constraint}]}
        plan {:changes changes :additions {:input-binding [lookup row]}}]
    (with-redefs-fn {#'maps/source-context (fn [_ _ _] {})
                     #'maps/late-form-selection (fn [_ forms candidate]
                                                  (when (and (forms old) (= selection (:id candidate)))
                                                    [selection old]))}
      (fn []
        (let [result (maps/replay-form-forwarding {} {:additions {:input-binding [lookup]}} plan)]
          (is (= expected (get-in result [:changes :fn 0 :constraint])))
          (is (= expected (get-in result [:changes :fn-version 0 :constraint]))))
        (is (= plan (maps/replay-form-forwarding {} plan plan)))))))


(deftest a-fixed-callback-capture-covers-its-authenticated-lexical-relay
  (let [[parent callback edge step writer owner field carrier] (repeatedly 8 random-uuid)
        hidden (migration/derived-id :lexical-field writer)
        old (migration/derived-id :lexical-read writer [step] [field])
        id (migration/derived-id :callback-envelope-original-read callback [writer step] [field])
        value {:id writer :fn-id owner :scope-path [] :target-path [hidden]
               :expression-kind "value" :value-present true :value false}
        projection {:id old :fn-id owner :scope-path [step] :target-path [field]
                    :value-present false :expression-kind "projection"
                    :projection-scope-path [] :projection-path [hidden]}
        capture (assoc projection :id id :fn-id callback :scope-path [writer step]
                       :projection-scope-path [writer])
        handler {:id edge :fn-id parent :scope-path [] :ref-fn-id callback :expression-kind "ref"
                 :target-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)]}
        ctx {:bindings {edge handler old projection id capture writer value}
             :fields {hidden {:name (str "$lexical-" writer)}}
             :fns {callback {:constraint (callback-map/declaration edge parent carrier #{id} {id old})}}}
        overlay (fn [row uses] (assoc row :scope-path [] :origin-fn-id (:fn-id row) :origin-use-path uses))
        replacement (overlay capture [edge])
        both [(overlay projection [edge writer]) replacement]
        select-input #(callback-map/with-forwarding % [parent [edge writer step]] both)]
    (is (= [replacement] (select-input ctx)))
    (is (= capture (#'maps/late-physical-fallback (:bindings ctx) (assoc capture :projection-path [field]))))
    (is (= both (select-input (update ctx :bindings dissoc writer))))
    (is (= both (select-input (assoc-in ctx [:bindings writer :target-path] [field]))))
    (is (= both (select-input (assoc-in ctx [:bindings old :required] true))))))


(deftest a-fixed-callback-capture-covers-an-archived-writer-at-its-declared-port
  (let [[parent callback edge step anchor owner field carrier] (repeatedly 8 random-uuid)
        writer (ids/binding-id owner field)
        old (migration/derived-id :archived-ordinary-lexical-reader writer [step] [field])
        id (migration/derived-id :callback-envelope-original-read callback [anchor step] [field])
        value {:id writer :fn-id owner :scope-path [] :target-path [field]
               :expression-kind "value" :value-present true :value false}
        projection {:id old :fn-id owner :scope-path [step] :target-path [field]
                    :value-present false :expression-kind "projection"
                    :projection-scope-path [] :projection-path [field]}
        capture (assoc projection :id id :fn-id callback :scope-path [anchor step]
                       :projection-scope-path [anchor])
        handler {:id edge :fn-id parent :scope-path [] :ref-fn-id callback :expression-kind "ref"
                 :target-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)]}
        ctx {:bindings {edge handler old projection id capture writer value}
             :fns {callback {:constraint (callback-map/declaration edge parent carrier #{id} {id old})}}}
        overlay (fn [row uses] (assoc row :scope-path [] :origin-fn-id (:fn-id row) :origin-use-path uses))
        replacement (overlay capture [edge])
        both [(overlay projection [edge anchor]) replacement]
        select-input #(callback-map/with-forwarding % [parent [edge anchor step]] both)]
    (is (= [replacement] (select-input ctx)))
    (is (= both (select-input (update ctx :bindings dissoc writer))))
    (is (= both (select-input (assoc-in ctx [:bindings writer :target-path] [anchor]))))
    (is (= both (select-input (assoc-in ctx [:bindings id :projection-scope-path] []))))
    (is (= both (select-input (assoc-in ctx [:bindings old :required] true))))))


(deftest a-late-form-reader-can-follow-one-proven-relay-to-an-open-port
  (let [[owner outer inner field writer] (repeatedly 5 random-uuid)
        parser (ids/fn-id "web.crud" :parse-service-create-from-form)
        output [(ids/slot-id parser :form-data)]
        source [[outer inner] [field]]
        open {:address [[outer] output]}
        relay {:id (migration/derived-id :form-data-reader parser [inner] field)
               :fn-id parser :scope-path [inner] :target-path [field] :value-present false
               :expression-kind "projection" :projection-scope-path [] :projection-path output}
        check (fn [rows origin]
                (with-redefs-fn {#'maps/local-writers (fn [_ _ _] rows)}
                  #(#'maps/open-form-origin? {} owner source origin)))
        claim [[outer] relay]]
    (is (check [claim] open))
    (is (not (check [claim] (assoc open :writer writer))))
    (is (not (check [[[outer] (assoc relay :id writer)]] open)))
    (is (not (check [claim claim] open)))))


(deftest shared-reference-overlay-removal-requires-a-matching-copy
  (let [[owner duplicate retained left right left-port right-port field inner-field] (repeatedly 9 random-uuid)
        overlays [{:id left :fn-id owner :scope-path [duplicate] :target-path [field] :expression-kind "ref"}
                  {:id right :fn-id owner :scope-path [retained] :target-path [field] :expression-kind "ref"}
                  {:id left-port :fn-id owner :scope-path [duplicate left] :target-path [inner-field]
                   :expression-kind "projection" :projection-scope-path [duplicate] :projection-path [field]}
                  {:id right-port :fn-id owner :scope-path [retained right] :target-path [inner-field]
                   :expression-kind "projection" :projection-scope-path [retained] :projection-path [field]}]
        removable (fn [rows stored]
                    (#'maps/duplicate-reference-overlays rows stored duplicate retained))]
    (is (= #{left left-port} (removable overlays #{})))
    (is (nil? (removable overlays #{left-port})))
    (is (nil? (removable (pop overlays) #{})))
    (is (nil? (removable (assoc-in overlays [3 :projection-path] [inner-field]) #{})))
    (is (nil? (removable (conj overlays {:id (random-uuid) :scope-path [] :projection-scope-path [duplicate left]}) #{})))))


(deftest discarded-overlay-rows-leave-no-callback-forwarding-claims
  (let [[edge owner carrier old-reader new-reader old-source new-source] (repeatedly 7 random-uuid)
        row {:constraint (callback-map/declaration edge owner carrier #{old-reader new-reader}
                                                   {old-reader old-source new-reader new-source})}]
    (let [selectors [[(str new-reader) "operand"]]
          packed (callback-map/pack row selectors)]
      (is (= (callback-map/pack (callback-map/without-local-bindings row #{old-reader}) selectors)
             (callback-map/without-local-bindings packed #{old-reader}))))
    (is (= {:constraint (callback-map/declaration edge owner carrier #{new-reader} {})}
           (callback-map/without-local-bindings row #{old-reader new-source})))
    (is (= {:constraint (callback-map/declaration edge owner carrier #{old-reader new-reader}
                                                  {old-reader old-source})}
           (callback-map/without-local-bindings row #{new-source})))))


(deftest refreshed-target-retains-only-the-source-index-and-replay-options
  (let [[owner target slot] (repeatedly 3 random-uuid)
        source {:branch [{:id (random-uuid)}] :fn [{:id owner :parent-ids []} {:id target :parent-ids []}]}
        first-view (assoc (#'maps/planned-source-context source {}) :stable-targets #{target})
        row {:id (random-uuid) :fn-id owner :scope-path [] :target-path [slot]
             :expression-kind "ref" :ref-fn-id target}
        plan {:additions {:input-binding [row]}}
        after (#'maps/refresh-target first-view source plan)]
    (is (identical? (:graph first-view) (:graph after)))
    (is (= #{target} (:stable-targets after)))
    (is (empty? (:rows first-view)))
    (is (= [row] (get-in after [:by-port [owner [] [slot]]])))
    (is (= [row] (get-in after [:ref-scopes [owner []]])))
    (is (= (dissoc (#'maps/planned-source-context source plan) :graph :relocated)
           (dissoc after :graph :stable-targets :relocated)))))
