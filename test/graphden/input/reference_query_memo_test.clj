(ns graphden.input.reference-query-memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.hof-memo :as hof]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.reference-query-memo :as memo]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(deftest only-transparent-reads-share-the-invocation-cell
  (let [anchor [[:root []] [:target]]
        via [[:root [:call]] [:target]]
        leaf [[:root [:call :nested]] [:target]]
        plan {:expressions {anchor {:op :supplied :type :any :default nil}
                            via {:op :read :type :any :source anchor}
                            leaf {:op :read :type :any :source via :enclosing-projection (first via)}}
              :value-obligations {via [:any]}
              :frame-layouts {:nested {:presence-program [{:kind :any-present :sources [via]}]}}}
        normalized (#'memo/comparable plan anchor)]
    (is (= #{anchor via leaf} (#'memo/relays plan anchor)))
    (is (= anchor (get-in normalized [:expressions leaf :source])))
    (is (= [anchor] (get-in normalized [:frame-layouts :nested :presence-program 0 :sources])))
    (is (= via (get-in plan [:expressions leaf :source])))
    (doseq [changed [(assoc-in plan [:value-obligations via] [:uuid])
                     (assoc-in plan [:container-obligations via] [:record])
                     (assoc-in plan [:expressions via :nil-when-absent?] true)
                     (assoc-in plan [:expressions via :default] nil)
                     (assoc-in plan [:expressions via :type] :text)
                     (assoc-in plan [:expressions via :enclosing-projection] [:other []])]]
      (is (= #{anchor} (#'memo/relays changed anchor))))))


(deftest mutation-or-unknown-native-does-not-share
  (let [scope [:root []]
        check (fn [effects]
                (#'memo/read-only? {} {scope {:target-id (random-uuid) :base-fn-id (random-uuid)
                                              :root-entry {:effects effects}}}))]
    (is (check #{}))
    (is (not (check #{:db})))
    (is (not (check #{:http :db})))))


(deftest nullable-reference-projections-require-the-same-typed-anchor
  (let [anchor [[:root []] [:target]]
        via [[:root [:call]] [:target]]
        domain [:union :null :uuid]
        plan {:expressions {anchor {:op :supplied :type domain :default nil}
                            via {:op :read :type domain :source anchor}}}]
    (is (= #{anchor via} (#'memo/relays plan anchor)))
    (doseq [changed [(assoc-in plan [:expressions anchor :type] :any)
                     (assoc-in plan [:expressions via :type] :uuid)
                     (assoc-in plan [:value-obligations via] [domain])
                     (assoc-in plan [:expressions via :nil-when-absent?] true)]]
      (is (= #{anchor} (#'memo/relays changed anchor))))))


(deftest only-an-authenticated-inherited-filter-uses-the-parent-target
  (let [base (ids/fn-id "core.hof" :filter)
        parent (ids/fn-id "web.crud" :ref-owner-bindings)
        id (random-uuid)
        field (ids/slot-id (ids/fn-id "web.crud" :_ref-owner-eq?) :target-fn-id)
        port {:kind :input-field :address [[id []] [field]] :required false :type [:union :null :uuid]}
        analysis {:scopes {[] {:declaration-order [base parent id]}}
                  :public-input {:root {:fields [port]}}}]
    (with-redefs [package-identity/known? #{parent}]
      (is (= field (#'memo/inherited-target analysis id)))
      (is (nil? (#'memo/inherited-target analysis (random-uuid))))
      (doseq [ports [[port port] [(assoc port :required true)] [(assoc port :type :any)]
                     [(assoc port :address [[id []] [(random-uuid)]])]]]
        (is (nil? (#'memo/inherited-target (assoc-in analysis [:public-input :root :fields] ports) id)))))
    (with-redefs [package-identity/known? (constantly false)]
      (is (nil? (#'memo/inherited-target analysis id))))))


(deftest collection-and-callback-reasons-have-distinct-lifetimes
  (let [root [@#'memo/rows []]
        scope (fn [& path] [(first root) (vec path)])
        call (fn [parent child] (first {[parent [:port]] {:op :invoke :scope child}}))
        names (scope :names)
        coll (scope :coll)
        direct (scope :reasons)
        first-name (scope :names :a)
        second-name (scope :names :b)
        reasons @#'memo/reasons
        groups {@#'memo/names-index [(call root names)]
                @#'memo/row-ids [(call root coll)]
                reasons [(call root direct) (call coll (scope :coll :reader))
                         (call names first-name) (call names second-name)]}
        shared #(#'memo/reason-scopes root %)]
    (is (= #{direct first-name second-name} (set (shared groups))))
    (is (nil? (shared (update groups reasons pop))))
    (is (nil? (shared (assoc-in groups [reasons 3] (call names first-name)))))
    (is (nil? (shared (assoc-in groups [reasons 1] (call names (scope :names :c))))))
    (is (nil? (shared (update groups @#'memo/row-ids conj (call root (scope :other))))))))


(deftest shared-service-reads-require-the-original-query-and-decoder
  (let [anchor [[:root []] [:storage]]
        scopes {:map {:target-id @#'memo/service-rows}
                :call {:target-id @#'memo/raw-rows :argument-paths {:arg [:arg] :func [:func]}}
                :decode {:target-id @#'memo/decode-service :argument-paths {:entity-type [:entity]}}}
        plan {:scopes scopes
              :expressions {[:call [:arg]] {:op :literal :value {:select [:*] :from :service}}
                            [:decode [:entity]] {:op :literal :value "service"}}}
        check #(#'memo/service-program? % {} anchor (keys (:scopes %)))]
    (with-redefs [domain/native? (constantly true)
                  domain/direct-query? (fn [_ _ source at] (= [anchor [:call [:func]]] [source at]))]
      (is (check plan))
      (doseq [changed [(assoc-in plan [:scopes :call :argument-paths :func] [:different])
                       (assoc-in plan [:expressions [:call [:arg]] :value :from] :fn)
                       (assoc-in plan [:expressions [:decode [:entity]] :value] "other")
                       (assoc-in plan [:expressions [:call [:arg]] :op] :read)
                       (assoc-in plan [:scopes :extra] {:target-id (random-uuid)})
                       (update plan :scopes dissoc :decode)]]
        (is (not (check changed)))))))


(deftest service-menu-shares-only-three-equivalent-reads
  (let [body (ids/fn-id "app.execution" :_partial-service-popover-body)
        scopes [:display :identities :versions]
        calls (into {} (for [scope scopes]
                         [scope {:op :invoke :scope scope :target-id @#'memo/service-rows}]))
        reads #(memo/reads {:root-scope :body :expressions %} {:fn-id body})]
    (with-redefs [package-identity/known? (constantly true)
                  scoped/program (constantly [:service])]
      (is (= (zipmap scopes (repeat [:body [@#'memo/storage]])) (reads calls)))
      (let [resolver #(memo/reads {:root-scope :body :expressions %} {:fn-id @#'memo/service-resolver})]
        (is (= (zipmap [:identities :versions] (repeat [:body [@#'memo/storage]])) (resolver (dissoc calls :display))))
        (is (nil? (resolver calls))))
      (is (nil? (reads (dissoc calls :versions))))
      (is (nil? (reads (assoc-in calls [:display :scope] :versions))))
      (with-redefs [scoped/program (fn [_ _ scope & _] (if (= :display scope) [:filtered] [:service]))]
        (is (nil? (reads calls))))
      (with-redefs [package-identity/known? #(not= body %)]
        (is (nil? (reads calls)))))))


(deftest mounted-service-reads-must-belong-to-the-invocation
  (let [route @#'memo/service-route
        body @#'memo/service-body
        reads [:display :identities :versions]
        plan {:scopes {:body {:target-id body} :handler {:target-id @#'memo/service-handler}}
              :closures {:entry {:scope :handler :raw-envelope-parameters [:storage-query :request]}}
              :frame-layouts {:handler {:scopes (conj reads :body)}}}
        anchor #(#'memo/service-anchor % route reads)]
    (with-redefs [package-identity/known? (constantly true)]
      (is (= [:body [@#'memo/storage]] (anchor plan)))
      (is (nil? (anchor (update-in plan [:frame-layouts :handler :scopes] pop))))
      (is (nil? (anchor (assoc-in plan [:frame-layouts :handler :scopes] [:body :identities :versions]))))
      (is (nil? (anchor (assoc-in plan [:closures :entry :raw-envelope-parameters] [:request]))))
      (is (nil? (anchor (assoc-in plan [:scopes :other] {:target-id body})))))))


(deftest storage-selector-requires-the-checked-callable-and-exact-key
  (let [id (random-uuid)
        anchor [[:route [:handler]] [:query]]
        selector-id (ids/fn-id "core.collections" :_callback-envelope-value)
        type [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]
        plan {:scopes {:lookup {:base-fn-id selector-id :argument-paths {:preferred [:key]}}}
              :expressions {anchor {:op :invoke :type type :target-id selector-id :scope :lookup :binding-id id}
                            [:lookup [:key]] {:op :literal :value :storage-query}}
              :container-obligations {} :value-obligations {anchor [type]}}
        analysis {:scopes {[:handler] {:bindings {anchor {:host-selector? true :binding-id id}}}}}
        check #(domain/selected-query? analysis % anchor anchor)]
    (is (check plan))
    (is (not (domain/direct-query? analysis plan anchor anchor)))
    (is (not (check (assoc-in plan [:expressions [:lookup [:key]] :value] :request))))
    (is (not (check (assoc-in plan [:expressions anchor :binding-id] (random-uuid)))))
    (is (not (check (assoc-in plan [:value-obligations anchor] [:any]))))))


(deftest record-validation-shares-only-equivalent-row-and-guard-reads
  (let [crud (partial ids/fn-id "web.crud")
        owner (crud :_update-record-type-validation)
        root [owner []]
        anchor [root [(ids/slot-id (crud :_update-record-type-parsed-fn-id) :parsed)]]
        fallback [root [(random-uuid)]]
        row (crud :_update-record-type-fn-row)
        guard (crud :_update-record-type-pkg-reason)
        targets [row row row row guard guard]
        scopes (mapv (fn [_] [owner [(random-uuid)]]) targets)
        edges (mapv (fn [_] [root [(random-uuid)]]) targets)
        analysis {:fn-id owner :public-input {:routes {[:default] {:address fallback}}}}
        calls (mapv (fn [id scope] {:op :invoke :target-id id :scope scope}) targets scopes)
        plan {:root-scope root :frame-layouts {root {:scopes scopes}}
              :expressions (assoc (zipmap edges calls)
                                  anchor {:op :invoke :target-id (crud :_update-record-type-parsed)}
                                  fallback {:op :supplied})}
        test-plan (fn [p different]
                    (with-redefs [package-identity/known? (constantly true)
                                  scoped/program (fn [_ _ scope inputs _ _]
                                                   (when (= #{anchor fallback} inputs)
                                                     (if (= different scope) :changed :same)))]
                      (memo/reads p analysis)))]
    (is (= (zipmap scopes (repeat anchor)) (test-plan plan nil)))
    (doseq [scope [(first scopes) (last scopes)]]
      (is (nil? (test-plan plan scope))))
    (doseq [invalid [(update plan :expressions dissoc (first edges))
                     (assoc-in plan [:expressions anchor :target-id] (random-uuid))
                     (assoc-in plan [:expressions fallback :op] :read)
                     (assoc-in plan [:frame-layouts root :scopes] (pop scopes))
                     (assoc-in plan [:scopes root :root-entry :effects] #{:db :write})]]
      (is (nil? (test-plan invalid nil))))))


(deftest record-rejection-preserves-separate-validation-invocations
  (let [crud (partial ids/fn-id "web.crud")
        owner (crud :process-update-record-type)
        root [owner []]
        fallback [root [:fallback]]
        analysis {:fn-id owner :public-input {:routes {[:default] {:address fallback}}}}
        scope (fn [& path] [owner (vec path)])
        anchor (fn [k] [(scope k) [(ids/slot-id (crud :_update-record-type-parsed-fn-id) :parsed)]])
        call (fn [id s] {:op :invoke :target-id id :scope s})
        validation (crud :_update-record-type-validation)
        targets (concat (repeat 4 (crud :_update-record-type-fn-row))
                        (repeat 2 (crud :_update-record-type-pkg-reason))
                        (repeat 4 (ids/fn-id "storage.branches" :current-branch-chain)))
        expressions (merge {[root [:test]] (call (crud :rejected?) (scope :test))
                            [root [:then]] (call validation (scope :then))
                            [root [:else]] (call (crud :_update-record-type-apply) (scope :else))
                            [root [:validation]] (call validation (scope :validation))
                            fallback {:op :supplied}}
                           (into {} (for [k [:then :validation]]
                                      [(anchor k) (call (crud :_update-record-type-parsed) (scope k :parsed))]))
                           (into {} (for [k [:then :validation] [n target] (map-indexed vector targets)]
                                      [[(scope k) [n]] (call target (scope k n))])))
        plan {:root-scope root :expressions expressions
              :scopes {root {:argument-paths {:test [:test] :then [:then] :else [:else]}}}
              :frame-layouts {root {:scopes (keep :scope (vals expressions))}}}
        check (fn [p different]
                (with-redefs [package-identity/known? (constantly true)
                              scoped/program (fn [_ _ s _ _ _] (if (= different s) :changed :same))]
                  (memo/reads p analysis)))]
    (is (= (into {} (for [k [:then :validation] n (range 10)]
                      [(scope k n) (if (< n 6) (anchor k) fallback)]))
           (check plan nil)))
    (doseq [n [0 5 9]]
      (is (nil? (check plan (scope :then n)))))
    (doseq [invalid [(assoc-in plan [:expressions [root [:test]] :target-id] (random-uuid))
                     (assoc-in plan [:scopes (scope :then) :root-entry :effects] #{:write})
                     (update plan :expressions dissoc (anchor :validation))]]
      (is (nil? (check invalid nil))))))


(deftest update-route-reads-belong-to-the-current-handler
  (let [owner (ids/fn-id "app.routes" :api-types-record-update)
        handler (ids/fn-id "web.crud" :types-update-record-handler)
        process (ids/fn-id "web.crud" :process-update-record-type)
        frame [owner [:handler]]
        call [owner [:handler :process]]
        field (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        fallback [[owner [:handler :process :lookup]] [field]]
        plan {:root-scope [owner []]
              :scopes {frame {:target-id handler} call {:target-id process}}
              :closures {:put {:scope frame :raw-envelope-parameters [:default :request]}}
              :frame-layouts {frame {:scopes [call (first fallback)]}}
              :expressions {fallback {:op :invoke :target-id (ids/fn-id "core.collections" :_callback-envelope-value)}}}
        scope (fn [p]
                (with-redefs [package-identity/known? (constantly true)]
                  (#'memo/update-scope p {:fn-id owner})))]
    (is (= [call frame fallback] (scope plan)))
    (doseq [changed [(assoc-in plan [:closures :put :raw-envelope-parameters] [:request :default])
                     (assoc-in plan [:expressions fallback :target-id] (random-uuid))
                     (assoc-in plan [:frame-layouts frame :scopes] [])
                     (assoc-in plan [:scopes [owner [:second]]] {:target-id process})]]
      (is (nil? (scope changed))))))


(deftest inspector-reads-share-only-the-enclosing-request
  (let [editor (partial ids/fn-id "app.editor")
        owner (editor :_insp-arg-rows)
        root [owner []]
        anchor [root [:request]]
        analysis {:fn-id owner :public-input {:routes {[:request] {:address anchor}}}}
        calls (concat (repeat 4 (editor :_insp-entry)) (repeat 4 (editor :_insp-visible?))
                      (repeat 2 (editor :_insp-seals)) [(editor :_tdl-flat)]
                      (repeat 2 (ids/fn-id "app.layout" :_fn-slot-seal-facts)))
        addresses (mapv (fn [n] [root [n]]) (range (count calls)))
        scopes (mapv (fn [n] [owner [n]]) (range (count calls)))
        plan {:expressions (assoc (zipmap addresses (map (fn [id s] {:op :invoke :scope s :target-id id}) calls scopes))
                                  anchor {:op :supplied :type :request})
              :scopes (zipmap scopes (map (fn [id] {:target-id id}) calls))}
        check (fn [p different]
                (with-redefs [domain/native? (constantly true)
                              package-identity/known? (constantly true)
                              scoped/program (fn [_ _ s inputs _ _]
                                               (when (= inputs (if (= s (nth scopes 10)) #{} #{anchor}))
                                                 (if (= s different) :item :request)))]
                  (memo/reads p analysis)))]
    (is (= (zipmap (take 11 scopes) (repeat anchor)) (check plan nil)))
    (doseq [n [0 5 9]]
      (is (nil? (check plan (nth scopes n)))))
    (doseq [changed [(update plan :expressions dissoc (first addresses))
                     (assoc-in plan [:expressions anchor :op] :invoke)
                     (assoc-in plan [:scopes root :root-entry :effects] #{:write})]]
      (is (nil? (check changed nil))))))


(deftest inspector-relays-keep-validation-and-presence-semantics
  (let [anchor [:root [:request]]
        child [:child [:request]]
        plan {:expressions {anchor {:op :supplied :type :request}
                            child {:op :read :source anchor :type :request}}
              :value-obligations {child [:request]}}]
    (is (= #{anchor child} (#'memo/request-relays plan anchor)))
    (doseq [changed [(assoc-in plan [:expressions child :nil-when-absent?] true)
                     (assoc-in plan [:value-obligations child] [:request :text])
                     (assoc-in plan [:container-obligations child] [:other])]]
      (is (= #{anchor} (#'memo/request-relays changed anchor))))))


(deftest lint-guard-shares-only-the-same-read-only-program
  (let [editor (partial ids/fn-id "app.editor")
        owner (random-uuid)
        root [owner []]
        anchor [root [(ids/slot-id (editor :_lint-suppression-keys) :suppressed)]]
        raw (editor :branch-lint-raw-findings)
        warnings (editor :branch-lint-warnings)
        analysis {:fn-id owner :scopes {[] {:declaration-order [(editor :_insp-lint-opt) owner]}
                                        [1] {:declaration-order [warnings]} [2] {:declaration-order [warnings]}}}
        read-scope {:target-id warnings :base-fn-id raw :root-entry {:fn-id raw :effects #{:db}}}
        plan {:scopes {[owner [1]] read-scope [owner [2]] read-scope}
              :expressions {anchor {:op :invoke}
                            [root [1]] {:op :invoke :scope [owner [1]]}
                            [root [2]] {:op :invoke :scope [owner [2]]}}}
        check (fn [p different?]
                (with-redefs [domain/native? (constantly true)
                              package-identity/known? (constantly true)
                              scoped/program (fn [_ _ s inputs _ allowed?]
                                               (when (and (= inputs #{anchor}) (allowed? [s]))
                                                 (if different? s :same)))]
                  (memo/reads p analysis)))]
    (is (= {[owner [1]] anchor [owner [2]] anchor} (check plan false)))
    (is (nil? (check plan true)))
    (is (nil? (check (update plan :expressions dissoc anchor) false)))
    (is (nil? (check (assoc-in plan [:scopes root :root-entry :effects] #{:db}) false)))
    (is (nil? (check (assoc-in plan [:scopes [owner [2]] :target-id] (random-uuid)) false)))))


(deftest deletion-snapshot-needs-identical-reads-of-one-request
  (let [crud (partial ids/fn-id "web.crud")
        owner (crud :process-delete-entity)
        parsed (crud :_delete-parsed)
        existing (crud :_delete-apply-existing)
        root [owner []]
        anchor [root [:parsed]]
        left [owner [:guard]]
        right [owner [:apply]]
        analysis {:fn-id owner}
        plan {:root-scope root
              :expressions {anchor {:op :invoke :target-id parsed :scope [owner [:parse]]}
                            [root [:left]] {:op :invoke :target-id existing :scope left}
                            [root [:right]] {:op :invoke :target-id existing :scope right}}}
        compare-reads (fn [right-key]
                        (fn [_ _ scope inputs _ approved?]
                          (when (and (= inputs #{anchor}) (approved? [scope]))
                            (if (= left scope) [:read :target] right-key))))]
    (with-redefs [package-identity/known? #{owner parsed existing}
                  domain/native? (constantly true)
                  scoped/program (compare-reads [:read :target])]
      (is (= {left anchor right anchor} (memo/reads plan analysis)))
      (is (nil? (memo/reads (update plan :expressions dissoc anchor) analysis)))
      (is (nil? (memo/reads (assoc-in plan [:expressions [root [:other]]] (get-in plan [:expressions anchor])) analysis)))
      (with-redefs [scoped/program (compare-reads [:read :other])]
        (is (nil? (memo/reads plan analysis))))
      (with-redefs [domain/native? (constantly false)]
        (is (nil? (memo/reads plan analysis)))))))


(deftest gallery-snapshot-is-shared-only-inside-the-same-request
  (let [owner (ids/fn-id "app.editor" :_anon-24960ac77e7ca3c7)
        sorted-rows (ids/fn-id "app.editor" :_pvg-sorted)
        root [owner []]
        anchor [root [:request]]
        fallback [root [:default]]
        analysis {:fn-id owner :public-input {:routes {[:request] {:address anchor :required true :required-now? true}
                                                       [:default] {:address fallback}}}}
        sites (mapv #(vector owner [%]) [:test :count :cards])
        plan {:root-scope root
              :expressions (into {anchor {:op :record} fallback {:op :supplied}}
                                 (map (fn [scope] [[root (second scope)] {:op :invoke :target-id sorted-rows :scope scope}]) sites))
              :scopes (zipmap sites (repeat {:root-entry {:effects #{}}}))}
        compare-rows (fn [_ p scope inputs _ approved?]
                       (when (and (= inputs #{anchor fallback}) (approved? [scope]))
                         [:sort (get-in p [:scopes scope :order])]))]
    (with-redefs [package-identity/known? #{owner sorted-rows}
                  scoped/program compare-rows]
      (is (= (zipmap sites (repeat anchor)) (memo/reads plan analysis)))
      (is (nil? (memo/reads (update plan :expressions dissoc fallback) analysis)))
      (is (nil? (memo/reads (assoc-in plan [:scopes (first sites) :order] :reverse) analysis)))
      (is (nil? (memo/reads (assoc-in plan [:scopes (last sites) :root-entry :effects] #{:db :time}) analysis)))
      (is (nil? (memo/reads plan (assoc-in analysis [:public-input :routes [:request] :required] false)))))))


(deftest gallery-namespace-key-includes-the-id-read-by-the-card
  (let [owner (ids/fn-id "app.editor" :_anon-24960ac77e7ca3c7)
        anchor [[owner []] [:request]]
        shared (zipmap (map #(vector owner [%]) [:test :count :cards]) (repeat anchor))
        analysis {:fn-id owner :public-input {:routes {[:request] {:address anchor}}}}
        scope [owner [:cards :row]]
        entity [scope [:entity]]
        plan {:scopes {scope {:target-id (ids/fn-id "app.lookups" :_nsp-row)
                              :argument-paths {:entity-type [:entity] :id [:id]}}}
              :expressions {entity {:op :literal :value "ns"}}}]
    (with-redefs [domain/native? (constantly true)]
      (is (= {scope {:anchor anchor :arguments [[scope [:id]]]}} (memo/gallery-lookups plan analysis shared)))
      (is (empty? (memo/gallery-lookups (assoc-in plan [:expressions entity :value] "fn") analysis shared)))
      (is (empty? (memo/gallery-lookups plan analysis {}))))
    (with-redefs [domain/native? (constantly false)]
      (is (empty? (memo/gallery-lookups plan analysis shared))))))


(deftest lint-json-is-shared-only-for-equivalent-closed-reads
  (let [editor (partial ids/fn-id "app.editor")
        owner (editor :_api-lint-ok)
        json (editor :_api-lint-json)
        findings (editor :branch-lint-raw-findings)
        root [owner []]
        left [owner [:body]]
        right [owner [:headers :etag]]
        anchor [root [:body]]
        etag [[owner [:headers]] [:etag]]
        read-json {:target-id json :root-entry {:effects #{:db}}}
        plan {:root-scope root :scopes {left read-json right read-json}
              :expressions {anchor {:op :invoke :scope left} etag {:op :invoke :scope right}}}
        check (fn [p different?]
                (with-redefs [package-identity/known? (constantly true)
                              domain/native? (fn [_ _ _ id & _] (= id findings))
                              scoped/program (fn [_ _ scope inputs _ approved?]
                                               (when (and (empty? inputs) (approved? [scope]))
                                                 (if (and different? (= right scope)) :other :program)))]
                  (memo/reads p {:fn-id owner})))]
    (is (= {left anchor right anchor} (check plan false)))
    (is (nil? (check plan true)))
    (is (nil? (check (assoc-in plan [:expressions etag :op] :closure) false)))
    (is (nil? (check (assoc-in plan [:scopes root :root-entry :effects] #{:db}) false)))
    (is (nil? (check (assoc-in plan [:scopes left :target-id] (random-uuid)) false)))))


(deftest lint-handler-compares-all-four-json-computations
  (let [editor (partial ids/fn-id "app.editor")
        owner (editor :api-lint-handler)
        json (editor :_api-lint-json)
        root [owner []]
        anchor [root [:test]]
        uses (mapv #(vector owner [%]) (range 4))
        calls (into {anchor {:op :invoke :target-id (editor :_api-lint-fresh?) :scope [owner [:test]]}}
                    (map (fn [s] [[root (second s)] {:op :invoke :scope s :target-id json}])) uses)
        plan {:root-scope root :expressions calls
              :scopes (assoc (zipmap uses (repeat {:target-id json})) root {:target-id owner})}
        check (fn [p different]
                (with-redefs [package-identity/known? (constantly true)
                              scoped/program (fn [_ _ scope _ _ _] (if (= different scope) :other :json))]
                  (memo/reads p {:fn-id owner})))]
    (is (= (zipmap uses (repeat anchor)) (check plan nil)))
    (is (nil? (check plan (last uses))))
    (is (nil? (check (update plan :expressions dissoc anchor) nil)))
    (is (nil? (check (assoc-in plan [:scopes root :target-id] json) nil)))))


(deftest preview-status-and-response-must-read-one-checked-export
  (let [owner (ids/fn-id "app.ui-preview" :_ui-preview-plan-handler)
        data (ids/fn-id "app.ui-preview" :_ui-preview-data)
        root [owner []]
        anchor [root [:request]]
        left [owner [:status]]
        right [owner [:body]]
        child {:target-id data :root-entry {:effects #{:db}}}
        plan {:scopes {root {:target-id owner} left child right child}
              :expressions {anchor {:op :record}
                            [root [:status]] {:op :invoke :scope left}
                            [root [:body]] {:op :invoke :scope right}}}
        check (fn [p different?]
                (with-redefs [package-identity/known? (constantly true)
                              domain/native? (constantly true)
                              scoped/program (fn [_ _ scope inputs _ approved?]
                                               (when (and (= inputs #{anchor}) (approved? [scope]))
                                                 (if (and different? (= right scope)) :other :export)))]
                  (memo/reads p {:fn-id owner})))]
    (is (= {left anchor right anchor} (check plan false)))
    (is (nil? (check plan true)))
    (is (nil? (check (update plan :expressions dissoc anchor) false)))
    (is (nil? (check (assoc-in plan [:scopes root :root-entry :effects] #{:db}) false)))
    (is (nil? (check (assoc-in plan [:expressions [root [:body]] :op] :closure) false)))))


(deftest description-fields-must-use-the-same-function-lookup
  (let [owner (ids/fn-id "app.mcp" :_mcp-tool-describe-fn-found)
        rich (ids/fn-id "app.mcp" :_mcp-describe-rich)
        root [owner []]
        anchor [root [:request]]
        uses (mapv #(vector owner [%]) (range 4))
        analysis {:fn-id owner :public-input {:routes {[:request] {:address anchor}}}}
        calls (into {anchor {:op :supplied :type :any}}
                    (map (fn [s] [[root (second s)] {:op :invoke :scope s :target-id rich}])) uses)
        plan {:root-scope root :expressions calls :scopes (zipmap uses (repeat {:target-id rich}))}
        check (fn [p different]
                (with-redefs [package-identity/known? (constantly true)
                              domain/native? (constantly true)
                              scoped/program (fn [_ _ scope inputs _ _]
                                               (when (= inputs #{anchor}) (if (= different scope) :other :type)))]
                  (memo/reads p analysis)))]
    (is (= (zipmap uses (repeat anchor)) (check plan nil)))
    (is (nil? (check plan (last uses))))
    (is (nil? (check (update plan :expressions dissoc anchor) nil)))
    (is (nil? (check (assoc-in plan [:expressions [root [1]] :op] :closure) nil)))))


(deftest usage-table-needs-two-unambiguous-checked-projections
  (let [owner (ids/fn-id "app.secrets" :_delete-secret-data)
        root [owner [(random-uuid)]]
        child [owner (conj (second root) (random-uuid))]
        addr (fn [scope] [scope [(random-uuid)]])
        [call target id] (repeatedly 3 #(addr root))
        [a b] (repeatedly 2 #(addr child))
        plan {:expressions {call {:op :invoke :target-id (ids/fn-id "app.secrets" :_find-fn-usages-rows) :scope child}
                            a {:op :read :source target :type :any}
                            b {:op :read :source id :type :uuid}}
              :value-obligations {a [:any] b [:uuid]}}
        inputs #(#'memo/projected-row-inputs % root target id)]
    (is (= [child a b] (inputs plan)))
    (is (nil? (inputs (assoc-in plan [:value-obligations b] [:any]))))
    (is (nil? (inputs (assoc-in plan [:expressions b :source] target))))
    (is (nil? (inputs (assoc-in plan [:expressions (addr root)] (get-in plan [:expressions call])))))))


(deftest mounted-usage-query-includes-both-envelope-and-parsed-id
  (let [owner (ids/fn-id "app.routes" :api-secret-delete)
        scope [owner [(random-uuid)]]
        child [owner (conj (second scope) (random-uuid))]
        target [scope [(ids/slot-id (ids/fn-id "web.crud" :_ref-owner-eq?) :target-fn-id)]]
        alternate (ids/slot-id (ids/fn-id "web.crud" :_ref-owner-where) :target-fn-id)
        selector-id (ids/fn-id "core.collections" :_callback-envelope-value)
        operand (fn [port] [child [(ids/slot-id selector-id port)]])
        envelope [[owner []] [(random-uuid)]]
        parsed [scope [(random-uuid)]]
        analysis {:scopes {(second scope) {:bindings {target {:callback-selector? true}}}}}
        plan {:expressions {target {:op :invoke :target-id selector-id :scope child :type :any}
                            envelope {:op :supplied :type [:map :any :any]}
                            (operand :envelope) {:op :read :source envelope}
                            (operand :preferred) {:op :literal :value :target-fn-id}
                            (operand :secondary) {:op :literal :value alternate}
                            (operand :fallback) {:op :read :source parsed}}}
        inputs #(#'memo/selected-target % analysis scope)]
    (is (= [target parsed [envelope parsed]] (inputs plan)))
    (is (nil? (#'memo/selected-target plan {} scope)))
    (is (nil? (inputs (assoc-in plan [:expressions (operand :preferred) :value] alternate))))
    (is (nil? (inputs (assoc-in plan [:expressions (operand :secondary) :value] (random-uuid)))))
    (is (nil? (inputs (assoc-in plan [:expressions envelope :op] :invoke))))
    (is (nil? (inputs (update plan :expressions dissoc (operand :fallback)))))))


(deftest version-panel-relays-preserve-the-supplied-domain
  (let [source [[:handler [:first]] [:request]]
        root [:handler [:next]]
        at [root [:request]]
        fields [{:address source :type :text}]
        plan {:expressions {at {:op :read :source source :type :text}}
              :value-obligations {at [:text]}}
        compare-inputs #(#'hof/panel-inputs % root fields)]
    (is (= {:op :supplied :type :text} (get-in (compare-inputs plan) [:expressions at])))
    (doseq [changed [(assoc-in plan [:expressions at :default] nil)
                     (assoc-in plan [:expressions at :source] [root [:other]])
                     (assoc-in plan [:value-obligations at] [:text :uuid])]]
      (is (nil? (compare-inputs changed))))))


(deftest supplied-map-binders-respect-repeated-type-variables
  (let [code (fn [x y]
               (#'scoped/supplied-value-binders
                {:a {:op :supplied :type [:union :null [:map x :any]]}
                 :b {:op :supplied :type [:map y :text]}}))]
    (is (= (code 'a 'a) (code 'b 'b)))
    (is (not= (code 'a 'a) (code 'a 'b)))))


(deftest mounted-deletion-snapshots-cannot-cross-requests
  (let [handler (ids/fn-id "web.crud" :delete-entity-handler)
        owner (ids/fn-id "app.routes" :entity-delete)
        frame [owner [:handler]]
        process [owner [:handler :process]]
        anchor [process [:parsed]]
        arg [frame [:arg]]
        uses [[owner [:handler :process :guard]] [owner [:handler :process :apply]]]
        plan {:root-scope [owner []]
              :scopes {frame {:target-id handler} process {:target-id (ids/fn-id "web.crud" :process-delete-entity)}}
              :closures {:callback {:scope frame :parameters [:arg] :raw-envelope-parameters [:storage-query :request]}}
              :expressions {arg {:op :supplied :type [:map :any :any]}}
              :frame-layouts {frame {:scopes (conj uses process)}}}
        inputs #(#'memo/delete-handler-inputs % anchor uses)]
    (with-redefs [package-identity/known? #{owner handler}]
      (is (= #{anchor arg} (inputs plan)))
      (is (nil? (inputs (update-in plan [:frame-layouts frame :scopes] subvec 1))))
      (is (nil? (inputs (assoc-in plan [:closures :callback :raw-envelope-parameters] [:request]))))
      (is (nil? (inputs (assoc-in plan [:expressions [frame [:extra]]] (get-in plan [:expressions arg]))))))))


(deftest mismatch-label-and-reason-share-only-identical-candidate-lookups
  (let [handler (ids/fn-id "app.editor" :_partial-fn-picker-incompat-handler)
        candidate (ids/fn-id "app.editor" :_partial-fpi-candidate)
        root [handler []]
        request [root [:request]]
        flag [root [:keywordize]]
        [a b] (mapv #(vector handler [%]) [:label :reason])
        plan {:root-scope root :frame-layouts {root {:scopes [root a b]}}
              :expressions {request {:op :supplied} flag {:op :supplied}
                            [root [:label]] {:op :invoke :scope a :target-id candidate}
                            [root [:reason]] {:op :invoke :scope b :target-id candidate}}}
        analysis {:fn-id handler :public-input {:routes {[:request] {:address request} [:keywordize] {:address flag}}}}]
    (with-redefs [package-identity/known? (constantly true)
                  scoped/program (constantly :same)]
      (is (= {a request b request} (memo/reads plan analysis)))
      (is (nil? (memo/reads (assoc-in plan [:frame-layouts root :scopes] [root a]) analysis)))
      (is (nil? (memo/reads (assoc-in plan [:expressions flag :op] :invoke) analysis))))
    (with-redefs [package-identity/known? (constantly true)
                  scoped/program (fn [_ _ scope & _] scope)]
      (is (nil? (memo/reads plan analysis))))))
