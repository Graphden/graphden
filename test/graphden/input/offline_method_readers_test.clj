(ns graphden.input.offline-method-readers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.ambient-method :as method]
    [graphden.input.archived-alias-reads :as alias-reads]
    [graphden.input.migration :as migration]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-method-captures :as captures]
    [graphden.input.offline-method-queries :as queries]
    [graphden.input.offline-method-readers :as readers]
    [graphden.input.offline-registry-forks :as forks]
    [graphden.input.offline-registry-panels :as panels]
    [graphden.input.source-env-routes :as routes]))


(deftest activation-follows-the-last-required-reader
  (let [[owner handler root binding step request] (repeatedly 6 random-uuid)
        row {:id binding :fn-id owner :expression-kind "ref" :scope-path []
             :target-path [method/method-port] :ref-fn-id handler}
        edge (assoc row :id step)
        reader (assoc row :id request :fn-id handler :ref-fn-id (random-uuid))
        event (fn [r t] (assoc r :id (random-uuid) :branch-id root :created-at (java.util.Date. t)))
        ctx {:root root :target {:by-id {binding row step edge request reader}}
             :origins {[[owner []] [method/method-port]] binding}
             :projected {binding [(event row 2)] step [(event edge 3) (event edge 1)] request [(event reader 4)]}}
        place (fn [context uses] (#'readers/placement context row [step] uses))
        uses #{[[request] (random-uuid)]}
        version (:transition (place ctx uses))]
    (is (nil? (:transition (place ctx nil))))
    (is (= [[step] binding (java.util.Date. 4)] ((juxt :scope-path :input-binding-id :created-at) version)))
    (doseq [[k v] [[:deleted-at (java.util.Date. 1)] [:ref-fn-id (random-uuid)] [:branch-id (random-uuid)]]]
      (is (nil? (place (assoc-in ctx [:projected step 0 k] v) uses))))
    (is (nil? (place (assoc-in ctx [:origins [[owner [step]] [method/method-port]]] step) uses)))))


(deftest only-one-complete-method-reader-owns-the-handler
  (let [[owner edge handler item step] (repeatedly 5 random-uuid)
        graph {:binding-by-fn-slot {[owner method/method-port] {:id edge :ref-fn-id handler}}}
        site {:origin {:binding-id edge} :reader {:slot-id method/method-port :uses [item]}}
        scope (fn [complete? sites]
                (with-redefs [routes/reference-reader-index (constantly {:complete? complete? :reads sites})]
                  (#'readers/method-scope graph {item {:path [step item]}} owner edge handler)))]
    (is (= [step item] (scope true [site])))
    (is (nil? (scope false [site])))
    (is (nil? (scope true [site site])))
    (is (nil? (scope true [(assoc-in site [:reader :callbacks] [step])])))))


(deftest callable-keeps-its-arguments-inside-the-factory
  (let [owner (random-uuid)
        scope [(random-uuid)]
        ref-path [:scopes scope :bindings [[owner scope] [method/method-port]] :reference]
        analysis (assoc-in {:status :checked} ref-path
                           {:mode :graph-callable :capture-resolved? true :callable-type [:fn {:request :any}]})
        valid? (fn [a args] (#'readers/same-call? a owner scope args))]
    (is (valid? analysis [:request]))
    (is (not (valid? analysis [])))
    (is (not (valid? (assoc-in analysis [:public-input :root :fields] [:request]) [:request])))
    (is (not (valid? (assoc-in analysis (conj ref-path :capture-resolved?) false) [:request])))))


(deftest method-literal-must-have-one-unambiguous-reader
  (let [[owner slot edge step] (repeatedly 4 random-uuid)
        graph {:binding-by-fn-slot {[owner slot] {:id edge}}}
        site {:uses [step] :slot-id slot :callbacks []}
        proof (fn [complete? sites]
                (with-redefs [routes/literal-reader-index
                              (constantly {:complete? complete? :readers-by-origin {{:binding-id edge} sites}})]
                  (#'readers/literal-reader? graph owner edge slot [step])))]
    (is (proof true [site]))
    (is (not (proof false [site])))
    (is (not (proof true [site site])))
    (is (not (proof true [(assoc site :uses [])])))
    (is (not (proof true [(assoc site :callbacks [step])])))))


(deftest detached-handler-keeps-its-optional-default-on-the-reader
  (let [[owner step slot] (repeatedly 3 random-uuid)
        scope [step]
        field {:kind :input-field :address [[owner scope] [slot]] :origin-field-id slot
               :name :default :whole-bindable? true :required false :required-now? false}
        ref {:mode :graph-callable :capture-resolved? true :callable-type [:fn {:request :any}]}
        port (fn [fields callback]
               (#'readers/default-port
                (assoc-in {:status :checked :public-input {:root {:fields fields}}}
                          [:scopes scope :bindings [[owner scope] [method/method-port]] :reference] callback)
                owner scope))]
    (is (= [scope slot] (port [field] ref)))
    (is (nil? (port [] ref)))
    (is (nil? (port [field field] ref)))
    (is (nil? (port [field] (assoc ref :capture-resolved? false))))
    (doseq [[k v] [[:name :attrs] [:required true] [:required-now? true]
                   [:whole-bindable? false] [:origin-field-id (random-uuid)]]]
      (is (nil? (port [(assoc field k v)] ref))))))


(deftest lexical-omission-stays-at-the-initializer
  (let [[owner id slot scope field] (repeatedly 5 random-uuid)
        row {:id id :fn-id owner :scope-path [] :target-path [slot]}
        link {:id (random-uuid) :fn-id owner :scope-path [scope] :target-path [method/method-port]
              :expression-kind "projection" :projection-scope-path [] :projection-path [slot]}
        placement {:edits {id {:scope-path [scope]}} :transition {:id id}
                   :routes [{:scope-path [scope id] :target-path [field]}]}
        ctx {:origins {} :target {:bindings {owner [row link]} :fields {slot {:name (str "$lexical-" id)}}}}
        omit #(readers/omit-lexical-argument % [] row field {})]
    (with-redefs [readers/omit-argument (constantly placement)]
      (is (= {:routes [{:scope-path [id] :target-path [field]}]} (omit ctx)))
      (is (nil? (omit (assoc-in ctx [:origins [[owner [id]] [field]]] (random-uuid)))))
      (is (nil? (omit (assoc-in ctx [:target :fields slot :name] "other"))))
      (is (nil? (omit (update-in ctx [:target :bindings owner] conj (assoc link :id (random-uuid))))))
      (is (nil? (omit (assoc-in ctx [:target :bindings owner 1 :projection-path] [(random-uuid)])))))))


(deftest mounted-literal-needs-an-already-visible-handler
  (let [[owner handler edge root literal step] (repeatedly 6 random-uuid)
        row {:id edge :fn-id owner :scope-path [step] :ref-fn-id handler
             :expression-kind "ref" :target-path [method/method-port]}
        event {:id (random-uuid) :branch-id root :scope-path [step] :created-at (java.util.Date. 2)}
        ctx {:root root :target {:bindings {owner [row]}} :list-paths (delay {}) :projected {edge [event]}}
        mount (fn [c cut] (readers/mounted-literal c owner literal {:created-at (java.util.Date. cut)}))]
    (with-redefs [readers/method-scope (constantly [step])
                  readers/literal-frame (fn [_ _ id {:keys [scope]}] [id scope])]
      (is (= [literal [step]] (mount ctx 2)))
      (is (nil? (mount ctx 1)))
      (is (nil? (mount (assoc-in ctx [:projected edge 0 :scope-path] []) 3)))
      (is (nil? (mount (update-in ctx [:target :bindings owner] conj row) 3))))))


(deftest method-query-must-belong-to-the-same-handler-use
  (let [[owner handler edge step] (repeatedly 4 random-uuid)
        query @#'queries/query
        field {:slot-id query :ext-name :storage-query}
        site {:uses [step] :slot-id query :callbacks []}
        captured (assoc site :uses [edge step] :callbacks [[owner method/method-port handler edge]])
        row {:id edge :scope-path [step] :fn-id owner :ref-fn-id handler}
        check (fn [sites params]
                (with-redefs [surface/public-free-entries (fn [id _] (if (= id owner) [(assoc field :captured? true)] [field]))
                              readers/method-scope (constantly [step])
                              routes/supplied-reader-ownership (constantly {:readers [site]})
                              routes/captured-readers (constantly sites)
                              actions/public-reads (constantly [query [:projection]])]
                  (#'queries/query-reads {} {} row {:fn-map {handler {:lambda-params params}}})))]
    (is (= [:projection] (check [captured] [])))
    (is (thrown? clojure.lang.ExceptionInfo (check [captured captured] [])))
    (is (thrown? clojure.lang.ExceptionInfo (check [(assoc captured :callbacks [])] [])))
    (is (thrown? clojure.lang.ExceptionInfo (check [captured] ["request"])))))


(deftest renderer-activation-keeps-the-list-batch-and-all-later-cuts
  (let [[owner root writer change] (repeatedly 4 random-uuid)
        event {:branch-id root :change-id change :change-revision 7 :binding-id writer}
        edge (assoc event :fn-id owner :id (random-uuid) :created-at (java.util.Date. 1))
        item (assoc event :id (random-uuid) :created-at (java.util.Date. 2))
        later (assoc edge :id (random-uuid) :created-at (java.util.Date. 3))
        stamp (fn [items]
                (#'readers/renderer-stamp
                 {:root root :source {:binding-version [edge later] :binding-list-item-version items}} #{owner}))
        [activation cuts] (stamp [item])]
    (is (= item activation))
    (is (= (set (map :created-at [item later])) (set cuts)))
    (is (nil? (stamp [])))
    (is (nil? (stamp [(assoc item :deleted-at (:created-at item))])))
    (is (nil? (stamp [item (assoc item :id (random-uuid) :change-id (random-uuid))])))))


(deftest omitted-children-need-an-empty-value-at-the-exact-tag
  (let [[owner parent edge item field] (repeatedly 5 random-uuid)
        port {:address [[owner [edge item]] [field]] :whole-bindable? true :required false}
        stamp {:created-at (java.util.Date. 1)}
        child {:scope-path [edge item] :target-path [field] :expression-kind "value" :value-present true :value []}
        emit (fn [p proof]
               (#'readers/renderer-port {:target {:by-id {edge {:fn-id parent}}} :projected {} :origins {}}
                                        {parent {:routes [proof]}} owner [edge] stamp [[:children] p]))]
    (with-redefs-fn {#'readers/stable-step (constantly stamp)}
      (fn []
        (is (= [] (:value (emit port child))))
        (is (nil? (emit (assoc port :required true) child)))
        (is (nil? (emit port (assoc child :scope-path [edge (random-uuid)]))))
        (is (nil? (emit port (assoc child :value nil))))))))


(deftest only-an-explicit-root-capture-replaces-a-generated-omission
  (let [[owner target outer inner edge item slot] (repeatedly 7 random-uuid)
        source [outer]
        path [outer inner edge item]
        field [slot]
        id (migration/derived-id :archived-child-code-attrs item)
        label (migration/derived-id :method-option owner source field)
        projection (migration/derived-id :method-capture owner path field id)
        stored {:id id :fn-id target :scope-path [edge item] :target-path field
                :expression-kind "value" :value-present true :value nil}
        ctx {:bindings {id stored label {:id label :fn-id owner :scope-path source :target-path field
                                         :public-root true :public-name "attrs"}}}
        omitted (assoc stored :scope-path [] :origin-fn-id target :origin-use-path [outer inner])
        forwarded {:id projection :origin-fn-id owner :origin-use-path [] :scope-path [] :target-path field
                   :projection-scope-path source :projection-path field :expression-kind "projection"
                   :value-present false :public-root true}
        local [omitted forwarded]
        resolve-rows #(alias-reads/with-precedence %1 [owner path] %2)]
    (is (= [forwarded] (resolve-rows ctx local)))
    (is (= [omitted] (resolve-rows ctx [omitted])))
    (doseq [changed [(assoc-in ctx [:bindings id :value] {:class "explicit"})
                     (assoc-in ctx [:bindings label :public-name] "other")
                     (update ctx :bindings dissoc label)]]
      (is (= local (resolve-rows changed local))))
    (doseq [changed [(conj local (assoc forwarded :id (random-uuid)))
                     (assoc-in local [1 :id] (random-uuid))
                     (assoc-in local [1 :public-root] false)]]
      (is (= changed (resolve-rows ctx changed))))))


(deftest public-default-only-replaces-the-inherited-namespace-omission
  (let [[owner parent step slot] (repeatedly 4 random-uuid)
        path [step]
        id (migration/derived-id :archived-ns-path-default parent [] slot)
        raw {:id id :fn-id parent :scope-path [] :target-path [slot]
             :expression-kind "value" :value-present true :value nil}
        omission (assoc raw :origin-fn-id parent :origin-use-path path)
        forward {:id (migration/derived-id :exposed-lookup-default owner path slot id)
                 :origin-fn-id owner :origin-use-path [] :target-path [slot]
                 :public-root true :public-name "default"}
        apply-rows #(alias-reads/with-precedence {:bindings {id raw}} [owner path] %)]
    (is (= [forward] (apply-rows [omission forward])))
    (doseq [rows [[omission]
                  [(assoc omission :value false) forward]
                  [(assoc omission :origin-fn-id (random-uuid)) forward]
                  [omission (dissoc forward :public-root)]
                  [omission forward forward]]]
      (is (= rows (apply-rows rows))))))


(deftest nested-namespace-default-requires-the-declaring-call-path
  (let [[root owner parent slot step via] (repeatedly 6 random-uuid)
        path [step via]
        id (migration/derived-id :archived-ns-path-default parent [] slot)
        raw {:id id :fn-id parent :scope-path [] :target-path [slot]
             :expression-kind "value" :value-present true :value nil}
        omission (assoc raw :origin-fn-id parent :origin-use-path path)
        key (migration/derived-id :forwarded-lookup-default owner [via] slot id)
        stored {:id key :fn-id owner :scope-path [via] :target-path [slot]
                :expression-kind "projection" :projection-scope-path [] :projection-path [slot]}
        forward (assoc stored :scope-path [] :origin-fn-id owner :origin-use-path [step])
        local [omission forward]
        apply-rows #(alias-reads/with-precedence {:bindings {id raw key %}} [root path] local)]
    (is (= [forward] (apply-rows stored)))
    (doseq [changed [(assoc stored :scope-path path)
                     (assoc stored :fn-id root)
                     (assoc stored :projection-path [(random-uuid)])
                     (assoc stored :projection-scope-path [step])
                     nil]]
      (is (= local (apply-rows changed))))))


(deftest restored-rename-requires-the-complete-ordered-handler-input
  (let [handler (random-uuid)
        caller (random-uuid)
        declarations {caller :route handler :callback}
        ctx {:original declarations :installed declarations
             :target {:fns {handler {:lambda-params ["request" "default"]}}}}
        entry {:ext-name :limit :optional? true :captured? true :via handler}
        check (fn [context fields names]
                (with-redefs [surface/public-free-entries
                              (fn [id _] (if (= id caller) fields (mapv #(hash-map :ext-name %) names)))]
                  (#'captures/restored-rename context {:owner handler :caller caller})))
        names [:request :default :limit]]
    (is (= {:code :rename-projection-required :entity :fn :id handler} (check ctx [entry] names)))
    (doseq [invalid [[] [entry entry] [(assoc entry :via caller)] [(assoc entry :captured? false)]
                     [(assoc entry :optional? false)] [(assoc entry :ext-name :other)]]]
      (is (nil? (check ctx invalid names))))
    (is (nil? (check ctx [entry] [:default :request :limit])))
    (is (nil? (check ctx [entry] [:request :default :limit :extra])))
    (is (nil? (check (assoc-in ctx [:installed handler] :edited) [entry] names)))))


(deftest fork-fallback-must-reach-the-owned-name-lookup
  (let [[edge helper getter field] (repeatedly 4 random-uuid)
        target {:by-id {edge {:ref-fn-id @#'forks/owned}}}
        project (fn [t via suffix] (#'forks/default-link t via suffix field))
        via [edge helper getter]
        suffix [helper getter]
        reader (project target via suffix)]
    (is (= [[edge] [field] [] [field]]
           (mapv reader [:scope-path :target-path :projection-scope-path :projection-path])))
    (is (thrown? clojure.lang.ExceptionInfo (project target via [])))
    (is (thrown? clojure.lang.ExceptionInfo (project target via [getter helper])))
    (is (thrown? clojure.lang.ExceptionInfo (project {} via suffix)))))


(deftest only-an-older-generated-panel-adapter-can-be-retired
  (let [[root owner field edge id] (repeatedly 5 random-uuid)
        row {:id id :fn-id owner :scope-path [edge] :target-path [field] :expression-kind "value"
             :value-present true :value nil}
        address [[owner [edge]] [field]]
        birth {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        stamp {:id (random-uuid) :branch-id root :created-at #inst "2026-02-01"
               :change-id (random-uuid) :change-revision 7}
        ctx {:root root :projected {id [birth]} :origins {address id}}
        plan {:mapping {:binding-origins {address id}} :additions {:input-binding-version []}}
        retire #(#'panels/retire % plan stamp [row])
        result (retire ctx)
        [version] (get-in result [:additions :input-binding-version])]
    (is (empty? (get-in result [:mapping :binding-origins])))
    (is (= [id 7 (:created-at stamp)] (mapv version [:input-binding-id :change-revision :deleted-at])))
    (doseq [changed [(assoc-in ctx [:histories :binding id] [birth])
                     (assoc-in ctx [:projected id] [stamp])
                     (assoc-in ctx [:projected id] [birth stamp])
                     (assoc-in ctx [:origins address] (random-uuid))]]
      (is (thrown? clojure.lang.ExceptionInfo (retire changed))))))
