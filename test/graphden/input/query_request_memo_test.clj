(ns graphden.input.query-request-memo-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.crud.entities :as entities]
    [graphden.executor.compile-runtime :as executor]
    [graphden.input.ambient-method :as method]
    [graphden.input.execution-history-memo :as execution-history]
    [graphden.input.execution-lookup-memo :as execution-lookup]
    [graphden.input.history-method-memo :as history-method]
    [graphden.input.hof-memo :as hof-memo]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.memo :as memo]
    [graphden.input.package-identity :as package-identity]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.input.secret-list-memo :as secrets]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.native-packages :as native-packages]))


(deftest ^:serial install-version-reads-require-the-owned-recursive-scope
  (let [root (ids/fn-id "app.registry" :api-packages-install)
        step (ids/fn-id "app.registry" :_inst-step)
        query (ids/fn-id "web.crud" :query-entities)
        [invoke-step invoke-query outside-query field] (repeatedly 4 random-uuid)
        callback [[root []] [field]]
        frame [root [invoke-step]]
        eligible [root [invoke-step invoke-query]]
        other [root [outside-query]]
        args {:entity-type :text :where [:map :keyword :any]}
        paths (into {} (map #(vector % [(ids/slot-id query %)])) (keys args))
        native {:base-fn-id query :argument-paths paths
                :root-entry {:fn-id query :namespace "web.crud" :name :query-entities :args args
                             :return [:list [:map :keyword :any]] :effects #{:db}}}
        plan {:scopes {eligible native other native}
              :closures {callback {:scope frame :fix-step? true}}
              :expressions {callback {:target-id step}
                            [eligible (:entity-type paths)] {:op :literal :value "package-version"}
                            [other (:entity-type paths)] {:op :literal :value "package-version"}}}
        analysis {:fn-id root :scopes {(second eligible) {:signature-source native}
                                       (second other) {:signature-source native}}}
        selected (fn [body] (::memo/registry-reads (memo/with-query-read-keys body analysis)))]
    (doseq [id (map #(ids/fn-id "app.registry" %) [:install-package-handler :_pkg-install-panel-handler])]
      (let [direct (fn [] (::memo/registry-reads (memo/with-query-read-keys plan (assoc analysis :fn-id id))))]
        (with-redefs [package-identity/known? #{id step}]
          (is (= #{eligible} (direct))))
        (with-redefs [package-identity/known? #{id}]
          (is (nil? (direct))))))
    (with-redefs [owned/owned-fn-id? #{root step}]
      (is (= #{eligible} (selected plan)))
      (is (nil? (selected (assoc-in plan [:closures callback :fix-step?] false))))
      (is (nil? (selected (assoc-in plan [:expressions [eligible (:entity-type paths)] :value] "package-install")))))
    (with-redefs [owned/owned-fn-id? #{root}]
      (is (nil? (selected plan))))))


(deftest ^:serial publish-version-reads-stay-inside-the-compatibility-check
  (doseq [root [(ids/fn-id "app.registry" :api-packages-panel-publish) (ids/fn-id "app.registry" :_pkg-publish-result)]]
    (let [compatibility (ids/fn-id "app.registry" :_pub-compat-checked)
          branch (ids/fn-id "core.logic" :if)
          query (ids/fn-id "web.crud" :query-entities)
          [invoke-check invoke-test invoke-then invoke-else] (repeatedly 4 random-uuid)
          check [root [invoke-check]]
          native (fn [id module name args returned effects]
                   {:base-fn-id id
                    :root-entry {:fn-id id :namespace module :name name :args args :return returned :effects effects}
                    :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]])) (keys args))})
          branch-entry (assoc (native branch "core.logic" :if '{:test :any :then a :else b} '[:union a b] #{})
                              :target-id compatibility)
          query-entry (native query "web.crud" :query-entities {:entity-type :text :where [:map :keyword :any]}
                              [:list [:map :keyword :any]] #{:db})
          cases {:test invoke-test :then invoke-then :else invoke-else}
          location (fn [id] [root [invoke-check id]])
          branches (mapv location (vals cases))
          entity-path (get-in query-entry [:argument-paths :entity-type])
          input (fn [key] [check (get-in branch-entry [:argument-paths key])])
          expr (into (zipmap (for [item branches] [item entity-path]) (repeat {:op :literal :value "package-version"}))
                     (map (fn [[key id]] [(input key) {:op :invoke :scope (location id) :binding-id id :target-id query}])) cases)
          scopes (assoc (zipmap branches (repeat query-entry)) check branch-entry)
          bindings (into {} (map (fn [[key id]]
                                   [(input key) {:binding-id id :expression {:kind :ref :fn-id query}
                                                 :reference {:mode :value}}])) cases)
          analysis {:fn-id root :scopes (assoc (into {} (map (fn [[_ uses]] [uses {:fn-id query :signature-source query-entry}])) branches)
                                               (second check) {:signature-source branch-entry :bindings bindings})}
          selected (fn [plan] (::memo/registry-reads (memo/with-query-read-keys plan analysis)))
          plan {:scopes scopes :expressions expr}]
      (when (= root (ids/fn-id "app.registry" :api-packages-panel-publish))
        (with-redefs [owned/owned-fn-id? #{root compatibility}]
          (is (= #{(location invoke-test) (location invoke-then)} (selected plan)))
          (is (nil? (selected (assoc-in plan [:scopes check :target-id] (random-uuid)))))
          (is (= #{(location invoke-then)} (selected (assoc-in plan [:expressions (input :test) :binding-id] (random-uuid))))))
        (with-redefs [owned/owned-fn-id? #{root}]
          (is (nil? (selected plan)))))
      (when (= root (ids/fn-id "app.registry" :_pkg-publish-result))
        (let [address [[root []] (get-in branch-entry [:argument-paths :else])]
              edge {:op :invoke :scope check :binding-id invoke-check :target-id compatibility}
              bound {:binding-id invoke-check :reference {:mode :value} :expression {:kind :ref :fn-id compatibility}}
              checked (-> analysis
                          (assoc-in [:scopes []] {:signature-source branch-entry :bindings {address bound}})
                          (assoc-in [:scopes (second check) :fn-id] compatibility))
              direct-plan (-> plan
                              (assoc-in [:scopes [root []]] (assoc branch-entry :target-id root))
                              (assoc-in [:expressions address] edge))
              reads (fn [p] (::memo/registry-reads (memo/with-query-read-keys p checked)))]
          (with-redefs [owned/owned-fn-id? (constantly false) package-identity/known? #{root compatibility}]
            (is (= #{(location invoke-test) (location invoke-then)} (reads direct-plan)))
            (is (nil? (reads (assoc-in direct-plan [:expressions address :binding-id] (random-uuid))))))
          (with-redefs [owned/owned-fn-id? (constantly false) package-identity/known? #{compatibility}]
            (is (nil? (reads direct-plan)))))))))


(deftest ^:serial repeated-version-lookups-keep-the-effect-check-and-frame-boundary
  (let [query (get-in (native-packages/load-native ["web"]) [:base-fn-defs :query-entities :impl])
        input-read {:entity-type "package-version" :where {:name "example" :version "1.0.0"}}
        calls (atom [])
        effects (atom [])
        one {::executor/registry-version-reads (volatile! {})}
        two {::executor/registry-version-reads (volatile! {})}]
    (with-redefs [entities/list-entities (fn [type where _]
                                           (swap! calls conj [type where])
                                           [{:version (:version where)}])]
      (binding [executor/*allowed-effects* #{:db} executor/*effect-trace* effects]
        (is (= [{:version "1.0.0"}] (query input-read one) (query input-read one)))
        (is (= [[:db] [["package-version" (:where input-read)]]] [@effects @calls]))
        (is (= [{:version "1.0.0"}] (query input-read two)))
        (is (= [:db :db] @effects))
        (is (= [{:version "1.1.0"}] (query (assoc-in input-read [:where :version] "1.1.0") one)))
        (is (= [:db :db :db] @effects)))
      (binding [executor/*allowed-effects* #{} executor/*effect-trace* effects]
        (is (= :execution/forbidden-effect
               (try (query input-read one) (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))
        (is (= [:db :db :db] @effects)))
      (is (= 3 (count @calls))))))


(deftest ^:serial owned-download-closures-are-keyed-by-program-and-captures
  (let [root (ids/fn-id "app.registry" :api-packages-install)
        download (ids/fn-id "app.registry" :_mrp-response)
        try-id (ids/fn-id "core.system" :try)
        request (ids/fn-id "web.http-client" :http-request)
        try-scope [root [(random-uuid)]]
        body [try-scope [(ids/slot-id try-id :body)]]
        child [root (conj (second try-scope) (random-uuid))]
        url [child [(ids/slot-id request :url)]]
        method [child [(ids/slot-id request :method)]]
        source [[root []] [(random-uuid)]]
        try-args '{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]}
        try-abi {:base-fn-id try-id :target-id download
                 :argument-paths (into {} (map #(vector % [(ids/slot-id try-id %)])) (keys try-args))
                 :root-entry {:fn-id try-id :namespace "core.system" :name :try :args try-args :return '[:union a b] :effects #{}}}
        plan {:scopes {try-scope try-abi
                       child {:base-fn-id request :argument-paths {:method (second method)}
                              :root-entry {:fn-id request :effects #{:network}}}}
              :expressions {body {:op :closure :scope child :target-id request}
                            url {:op :read :type :text :source source}
                            method {:op :literal :type :text :value "get"}}
              :closures {body {:scope child :parameters [] :call-sites []}}
              :value-obligations {} :container-obligations {}
              :frame-layouts {child {:scopes #{child} :required-addresses #{}}}}
        analysis {:fn-id root :scopes {(second try-scope) {:signature-source try-abi}}}
        profiles (fn [ir] (hof-memo/profiles ir analysis))]
    (with-redefs [owned/owned-fn-id? #{root download}]
      (is (= [source] (get-in (profiles plan) [body :external])))
      (is (empty? (profiles (assoc-in plan [:scopes child :root-entry :effects] #{:io}))))
      (is (empty? (profiles (assoc-in plan [:expressions method :value] "post"))))
      (is (empty? (profiles (assoc-in plan [:scopes try-scope :target-id] (random-uuid))))))
    (with-redefs [owned/owned-fn-id? #{root}]
      (is (empty? (profiles plan))))
    (let [mirror (ids/fn-id "app.registry" :mirror-remote-package!)
          checked (assoc analysis :fn-id mirror)
          other (ids/fn-id "app.registry" :_rrv-list-response)]
      (with-redefs [owned/owned-fn-id? #{mirror download other}]
        (is (= [source] (get-in (hof-memo/profiles plan checked) [body :external])))
        (is (empty? (hof-memo/profiles (assoc-in plan [:expressions method :value] "post") checked)))
        (is (empty? (hof-memo/profiles (assoc-in plan [:scopes try-scope :target-id] other) checked)))))
    (doseq [name [:_anon-3ca3d6de1abba2be :resolve-remote-version :_inst-remote-version]]
      (let [resolver-id (ids/fn-id "app.registry" name)
            response (ids/fn-id "app.registry" :_rrv-list-response)
            request (assoc-in plan [:scopes try-scope :target-id] response)
            checked (assoc analysis :fn-id resolver-id)]
        (with-redefs [owned/owned-fn-id? #{resolver-id response download}]
          (is (= [source] (get-in (hof-memo/profiles request checked) [body :external])))
          (is (empty? (hof-memo/profiles plan checked)))
          (is (empty? (hof-memo/profiles (assoc-in request [:expressions method :value] "post") checked))))))
    (doseq [[verb response-name names] [["get" :_hub-fetch-response [:hub-fetch-bundle :_sync-pull-fetched :_sync-pull-applied :_sync-pull-handler :api-sync-pull]]
                                        ["post" :_hub-push-response [:hub-push-bundle! :_sync-push-sent :_sync-push-ok-body :_sync-push-handler :api-sync-push]]]
            name names
            :let [response (ids/fn-id "app.registry" response-name)
                  request (-> plan (assoc-in [:scopes try-scope :target-id] response)
                              (assoc-in [:expressions method :value] verb))
                  synchronize (ids/fn-id "app.registry" name)
                  checked (assoc analysis :fn-id synchronize)]]
      (let [profiles #(package-identity/verify-with-packages
                        {:declarations (mapv (fn [id] {:fn-id id}) %)}
                        (fn [] (hof-memo/profiles request checked)))]
        (is (= [source] (get-in (profiles [synchronize response]) [body :external])))
        (is (empty? (profiles [synchronize])))
        (is (empty? (profiles [response]))))
      (with-redefs [owned/owned-fn-id? #{synchronize response root}]
        (is (= [source] (get-in (hof-memo/profiles request checked) [body :external])))
        (is (empty? (hof-memo/profiles (assoc-in request [:expressions method :value] "delete") checked)))
        (is (empty? (hof-memo/profiles request (assoc checked :fn-id root))))))))


(deftest hub-request-keys-share-only-their-own-root-invocation
  (let [owner (random-uuid)
        request [owner [(random-uuid)]]
        ordinary [owner [(random-uuid)]]
        scopes (zipmap [request ordinary] (repeat {:argument-paths {}}))
        plan {:scopes scopes ::memo/request-scopes #{request}}
        root-key (Object.)
        main (memo/scope-key-reader {:ir plan :root-request-key root-key})
        callback (memo/scope-key-reader {:ir plan :root-request-key root-key :invocation-key (Object.)})
        next-root (memo/scope-key-reader {:ir plan :root-request-key (Object.)})]
    (is (= (main request) (callback request)))
    (is (not= (main request) (next-root request)))
    (is (not= (main ordinary) (callback ordinary)))))


(deftest request-entity-lookup-keys-use-the-owning-invocation
  (let [[owner handler callback producer parse request-slot item-slot] (repeatedly 7 random-uuid)
        frame [owner [handler]]
        inner [owner [handler callback]]
        lookup [owner [handler callback producer]]
        parser [owner [handler callback producer parse]]
        field [request-slot]
        direct [frame field]
        nested [parser field]
        item [inner [item-slot]]
        get-entity (ids/fn-id "web.crud" :get-entity)
        paths (into {} (map #(vector % [(ids/slot-id get-entity %)])) [:entity-type :id])
        id [lookup (:id paths)]
        seed {:base-fn-id get-entity :argument-paths paths
              :root-entry {:fn-id get-entity :namespace "web.crud" :name :get-entity :effects #{:db}
                           :return [:union :null [:map :keyword :any]] :args {:entity-type :text :id :uuid}}}
        analysis {:scopes {(second lookup) {:signature-source seed}}}
        plan {:closures {frame {:scope frame :call-sites [{:address direct :name :request} {:address nested :name :request}]}
                         inner {:scope inner :enclosing-requests {nested frame}}}
              :scopes {lookup seed parser {:argument-paths {:request field} :root-entry {:effects #{}}}}
              :expressions {id {:op :invoke :scope parser}
                            [lookup (:entity-type paths)] {:op :literal :value "fn"}
                            direct {:op :supplied}
                            nested {:op :supplied}
                            item {:op :supplied}}}
        compiled (memo/with-query-read-keys plan analysis)
        anchor (get-in compiled [:query-read-keys lookup :anchor])
        requested-id (random-uuid)
        request-cell (delay (throw (ex-info "The request cell supplies identity only" {})))
        invocation (fn [request resolved-id]
                     {:ir compiled :input-keys {lookup :ordinary}
                      :cells {anchor request id (delay resolved-id)}})
        key-for #(memo/invocation-input-key % lookup)
        first-key (key-for (invocation request-cell requested-id))]
    (is (contains? #{direct nested} anchor))
    (is (= first-key (key-for (invocation request-cell requested-id))))
    (is (not= first-key (key-for (invocation request-cell (random-uuid)))))
    (is (not= first-key (key-for (invocation (delay nil) requested-id))))
    (testing "A positional input or an effect in the ID expression retains the ordinary invocation key"
      (doseq [changed [(assoc-in plan [:expressions nested] {:op :read :source item})
                       (assoc-in plan [:scopes parser :root-entry :effects] #{:time})
                       (assoc-in plan [:expressions id :resolver-call?] true)]]
        (let [ir (memo/with-query-read-keys changed analysis)]
          (is (= :ordinary (key-for {:ir ir :input-keys {lookup :ordinary}}))))))))


(deftest execute-lookups-share-a-fallback-only-when-the-selected-key-is-absent
  (let [[first-lookup second-lookup anchor envelope selected] (repeatedly 5 random-uuid)
        receipt {:anchor anchor :envelope envelope :selected-key selected}
        untouched (fn [] (delay (throw (ex-info "Memo keys do not force request values" {}))))
        frame {:ir {::execution-lookup/reads {first-lookup receipt second-lookup receipt}}
               :cells {anchor (untouched) envelope (untouched)}
               :supplied {envelope {}}
               :input-keys {first-lookup :ordinary}}
        key (memo/invocation-input-key frame first-lookup)]
    (is (= key (memo/invocation-input-key frame second-lookup)))
    (doseq [value [nil false]]
      (is (= :ordinary (memo/invocation-input-key (assoc-in frame [:supplied envelope selected] value) first-lookup))))
    (doseq [cell [anchor envelope]]
      (is (not= key (memo/invocation-input-key (assoc-in frame [:cells cell] (untouched)) first-lookup))))
    (is (not= key (memo/invocation-input-key
                    (assoc-in frame [:ir ::execution-lookup/reads first-lookup :checks] [:jsonb]) first-lookup)))
    (is (= :ordinary (memo/invocation-input-key (update frame :cells dissoc envelope) first-lookup)))))


(deftest history-rollups-share-only-the-same-request-function-and-window
  (let [root (ids/fn-id "app.routes" :partial-execute-history)
        handler (ids/fn-id "app.editor" :_partial-execute-history-handler)
        stats (ids/fn-id "app.execution" :fn-stats-raw)
        callback [root [(random-uuid)]]
        reader [root (conj (second callback) (random-uuid))]
        creator [[root []] [(random-uuid)]]
        request [callback [(random-uuid)]]
        args {:fn-id [(ids/slot-id stats :fn-id)] :days [(ids/slot-id stats :days)]}
        fn-id [reader (:fn-id args)]
        days [reader (:days args)]
        native {:base-fn-id stats :argument-paths args
                :root-entry {:fn-id stats :namespace "app.execution" :name :fn-stats-raw :effects #{:db}
                             :args {:fn-id [:union :null :uuid] :days :int}
                             :return {:runs :int :failed :int :cancelled :int :duration-ms-sum :int}}}
        analysis {:fn-id root :scopes {(second reader) {:signature-source native}}}
        plan {:closures {creator {:scope callback :parameters [:arg] :raw-envelope-parameters [:storage-query :fn-id :request]
                                  :call-sites [{:address request :name :arg :value-path []}]}}
              :scopes {reader native}
              :expressions {creator {:op :closure :scope callback :target-id handler}
                            request {:op :supplied :type [:map :any :any]}
                            fn-id {:op :read :source request}
                            days {:op :literal :value 7}}}
        ir (memo/with-query-read-keys plan analysis)
        requested (random-uuid)
        request-cell (delay (throw (ex-info "Do not force the request" {})))
        frame {:ir ir :input-keys {reader :ordinary}
               :cells {request request-cell fn-id (delay requested) days (delay 7)}}
        key-for #(memo/invocation-input-key % reader)
        expected (key-for frame)]
    (is (not= :ordinary expected))
    (is (= expected (key-for (assoc-in frame [:cells fn-id] (delay requested)))))
    (is (not= expected (key-for (assoc-in frame [:cells fn-id] (delay nil)))))
    (is (not= expected (key-for (assoc-in frame [:cells days] (delay 8)))))
    (is (not= expected (key-for (assoc-in frame [:cells request] (delay nil)))))
    (let [dynamic-days (assoc-in plan [:expressions days] {:op :read :source request})]
      (is (= :ordinary (key-for (assoc frame :ir (memo/with-query-read-keys dynamic-days analysis))))))))


(deftest branch-comparison-shares-identical-reads-within-one-request
  (let [root (ids/fn-id "app.routes" :api-branch-diff-view)
        handler (ids/fn-id "app.branches" :diff-view-handler)
        query (ids/fn-id "app.branches" :_diff-view-input)
        callback [root [(random-uuid)]]
        creator [[root []] [(random-uuid)]]
        request [callback [(random-uuid)]]
        scopes (mapv (fn [_] [root (into (second callback) (repeatedly 2 random-uuid))]) (range 2))
        [left right] scopes
        types {:source-branch-id :uuid :target-branch-id :uuid}
        paths (into {} (map (fn [key] [key [(ids/slot-id query key)]])) (keys types))
        uuid-args (update-vals types (fn [_] (random-uuid)))
        native {:base-fn-id query :argument-paths paths
                :root-entry {:fn-id query :namespace "app.branches" :name :_diff-view-input
                             :effects #{:db} :args types :return {:count :int}}}
        analysis {:fn-id root :scopes (into {} (map (fn [[_ path]] [path {:signature-source native}])) scopes)}
        arguments (into {} (for [scope scopes [name path] paths]
                             [[scope path] {:op :literal :type :uuid :value (uuid-args name)}]))
        plan {:scopes (zipmap scopes (repeat native))
              :closures {creator {:scope callback :parameters [:arg] :raw-envelope-parameters [:branch-row :request :default]
                                  :call-sites [{:address request :name :arg :value-path []}]}}
              :expressions (assoc arguments creator {:op :closure :scope callback :target-id handler}
                                  request {:op :supplied :type [:map :any :any]})}
        request-cell (delay (throw (ex-info "Must not force the request" {})))
        frame {:cells {request request-cell} :input-keys {left :ordinary-left right :ordinary-right}}
        key-for #(memo/invocation-input-key %1 %2)]
    (with-redefs [owned/owned-fn-id? #{root handler}]
      (let [frame (assoc frame :ir (memo/with-query-read-keys plan analysis))
            key (key-for frame left)]
        (is (not= :ordinary-left key))
        (is (= key (key-for frame right)))
        (is (not= key (key-for (assoc-in frame [:cells request] (delay nil)) right))))
      (doseq [changed [(assoc-in plan [:expressions [right (:target-branch-id paths)] :value] (random-uuid))
                       (assoc-in plan [:value-obligations [right (:source-branch-id paths)]] [:uuid])
                       (assoc-in plan [:scopes right :root-entry :effects] #{:db :time})]]
        (let [frame (assoc frame :ir (memo/with-query-read-keys changed analysis))]
          (is (= :ordinary-left (key-for frame left)))
          (is (= :ordinary-right (key-for frame right))))))))


(deftest repeated-history-reads-require-the-same-checked-program-and-request-cell
  (let [[root left-id right-id arg value first-port second-port request-port other-port] (repeatedly 9 random-uuid)
        history (ids/fn-id "app.editor" :_partial-exec-hist-rows)
        top [root []]
        left [root [left-id]]
        right [root [right-id]]
        first-arg [left [arg]]
        second-arg [right [arg]]
        second-value [right [value]]
        request [top [request-port]]
        native {:root-entry {:effects #{}} :base-fn-id history :argument-paths {:arg [arg] :value [value]}}
        plan {:scopes {left native right native}
              :expressions {[top [first-port]] {:op :invoke :target-id history :scope left}
                            [top [second-port]] {:op :invoke :target-id history :scope right}
                            first-arg {:op :read :source request}
                            second-arg {:op :read :source request}
                            [left [value]] {:op :literal :value 1}
                            second-value {:op :literal :value 1}}}
        reads #(execution-history/reads % {} request)]
    (is (= {left request right request} (reads plan)))
    (is (nil? (reads (assoc-in plan [:expressions second-arg :source] [top [other-port]]))))
    (is (nil? (reads (assoc-in plan [:expressions second-value :value] 2))))
    (is (nil? (reads (assoc-in plan [:value-obligations second-value] [:int]))))
    (is (nil? (reads (assoc-in plan [:scopes right :root-entry :effects] #{:db}))))))


(deftest history-comparison-normalizes-only-omitted-get-defaults
  (let [[owner invocation] (repeatedly 2 random-uuid)
        default [(ids/slot-id (ids/fn-id "core.collections" :get) :default)]
        outer [owner []]
        inner [owner [invocation]]
        source [outer default]
        reader [inner default]
        literal {:op :literal :type :any :value nil}
        plan {:scopes {outer {:root-entry {:effects #{}}} inner {:root-entry {:effects #{}}}}
              :expressions {source literal reader {:op :read :type :any :source source}}
              :value-obligations {reader [:any]}}
        comparable #(#'history-method/comparable-program % inner)]
    (is (= literal (get-in (comparable plan) [:expressions reader])))
    (is (empty? (:value-obligations (comparable plan))))
    (doseq [changed [(assoc-in plan [:expressions source :value] false)
                     (assoc-in plan [:scopes outer :root-entry :effects] #{:db})
                     (assoc-in plan [:value-obligations reader] [:text])
                     (assoc-in plan [:expressions reader :source] reader)]]
      (is (= changed (comparable changed))))))


(deftest configure-input-reads-one-outcome-per-request
  (let [carrier (random-uuid)
        scopes (repeatedly 3 random-uuid)
        ports (vec (repeatedly 3 random-uuid))
        operation [carrier (Object.) nil ports]
        frame {:ir {::memo/branch-operations (zipmap scopes (repeat operation))}
               :cells {carrier (delay :request)}}
        keys-for (fn [invocation] (mapv #(memo/invocation-input-key invocation %) scopes))
        outcome-keys (keys-for frame)]
    (is (every? some? outcome-keys))
    (is (apply = outcome-keys))
    (is (not= outcome-keys (keys-for (assoc-in frame [:cells carrier] (delay :request)))))
    (doseq [changed (cons (assoc frame :cells {})
                          (for [port ports
                                [source value] [[:supplied nil] [:input-sources (delay nil)]]]
                            (assoc-in frame [source port] value)))]
      (is (= :configure-input-request-override
             (try (keys-for changed)
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest history-copies-share-only-their-own-request-frame
  (let [owner (random-uuid)
        scope [owner []]
        records (mapv (fn [id] [[owner [id]] [(random-uuid)]]) (repeatedly 2 random-uuid))
        fields (mapv (fn [[local path :as address]]
                       {:name :request :address address
                        :fields (mapv #(hash-map :name % :address [local (conj path %)]) method/request-keys)})
                     records)
        leaves (mapcat :fields fields)
        parameters (set (map :address leaves))
        closure {:scope scope :raw-ring-method? true :record-addresses (set records)
                 :parameter-surface {:root {:fields fields}} :call-sites (vec leaves)}
        layout {:record-inputs (set records) :parameters parameters :presence-program fields}
        expressions (into (zipmap parameters (repeat {:op :supplied}))
                          (map (fn [{:keys [address fields]}]
                                 [address {:op :record :type (zipmap method/request-keys (repeat :any))
                                           :fields (mapv (juxt :name :address) fields)}])) fields)
        plan {:frame-layouts {scope layout} :expressions expressions}
        check (fn [plan closure] (#'history-method/local-requests plan closure))
        [frame anchor inputs comparison] (check plan closure)
        scopes (mapv first records)
        ir {::memo/branch-operations (zipmap scopes (repeat [anchor (Object.)]))}
        keys-for (fn [cell] (mapv #(memo/invocation-input-key {:ir ir :cells {anchor cell}} %) scopes))
        calls (keys-for (delay :request))]
    (is (= [scope (first records) #{}] [frame anchor inputs]))
    (is (every? (fn [{:keys [name address]}]
                  (= name (get-in comparison [:expressions address ::history-method/parameter]))) leaves))
    (is (and (every? some? calls) (apply = calls)))
    (is (not= calls (keys-for (delay :request))))
    (is (nil? (check (assoc-in plan [:frame-layouts scope :presence-program] []) closure)))
    (is (nil? (check plan (assoc-in closure [:call-sites 0 :name] :other))))
    (is (nil? (check plan (assoc closure :raw-ring-method? false))))
    (let [method-address [[owner []] [method/method-port]]
          invalid (-> plan
                      (assoc-in [:closures method-address] (assoc closure :scope scope :parameters [:request]))
                      (assoc-in [:expressions method-address] {:op :closure :scope scope :target-id owner})
                      (assoc-in [:frame-layouts scope :parameters] #{}))]
      (is (= :history-operation-sharing-required
             (try (#'history-method/request-closure invalid owner)
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))
    (is (nil? (check (assoc-in plan [:expressions (first parameters) :op] :literal) closure)))))


(deftest ^:serial creation-shares-only-equivalent-branch-reads
  (let [secret (partial ids/fn-id "app.secrets")
        data (secret :_create-secret-data)
        query (ids/fn-id "storage.branches" :current-branch-chain)
        [a b c d] (repeatedly 4 random-uuid)
        root [data []]
        anchor [root [a]]
        first-call [data [a c]]
        second-call [data [b d]]
        expr (fn [id scope] {:target-id id :scope scope :op :invoke})
        plan {:root-scope root
              :expressions {anchor (expr (secret :_create-secret-parsed) [data [a]])
                            [[data [a]] [c]] (expr query first-call)
                            [[data [b]] [d]] (expr query second-call)}
              :scopes {root {:target-id data}
                       [data [a]] {:target-id (secret :_secret-leaf-rows-resolved)}
                       [data [b]] {:target-id (secret :_create-secret-name-taken-resolved)}}}
        run (fn [p programs]
              (with-redefs [domain/value-scope (fn [_ exprs addr] (:scope (exprs addr)))
                            scoped/program (fn [_ _ scope & _] (programs scope))]
                (secrets/reads p {})))
        programs {first-call :same second-call :same}]
    (with-redefs [owned/owned-fn-id? (constantly true)]
      (is (= {first-call anchor second-call anchor} (run plan programs)))
      (is (nil? (run plan (assoc programs first-call :other))))
      (is (nil? (run plan {})))
      (is (nil? (run (update plan :expressions dissoc anchor) programs)))
      (is (nil? (run (assoc-in plan [:scopes [data [b]] :target-id] (random-uuid)) programs))))
    (with-redefs [owned/owned-fn-id? (constantly false)]
      (is (nil? (run plan programs)))
      (let [declared [data query (secret :_create-secret-parsed) (secret :_secret-leaf-rows-resolved)
                      (secret :_create-secret-name-taken-resolved)]
            verify (fn [ids]
                     (package-identity/verify-with-packages {:declarations (map #(hash-map :fn-id %) ids)}
                                                            #(run plan programs)))]
        (is (= {first-call anchor second-call anchor} (verify declared)))
        (is (nil? (verify (rest declared))))
        (is (nil? (verify (remove #{query} declared))))))))


(deftest version-reads-require-the-original-storage-callable
  (let [root (ids/fn-id "app.branches" :list-fn-versions)
        versions (ids/fn-id "app.branches" :_lfv-versions)
        raw (ids/fn-id "app.branches" :_lfv-versions-raw)
        call (ids/fn-id "core.system" :call)
        parent [root [(random-uuid)]]
        scope [root (conj (second parent) (random-uuid))]
        query [[root []] [(random-uuid)]]
        func [scope [(ids/slot-id call :func)]]
        signature {:base-fn-id call :argument-paths {:func (second func) :arg [(ids/slot-id call :arg)]}
                   :root-entry {:fn-id call :namespace "core.system" :name :call :effects #{}
                                :args '{:func [:fn {:arg a} b :any :unknown] :arg a} :return 'b}}
        plan {:scopes {parent {:target-id versions :base-fn-id (ids/fn-id "core.logic" :if) :root-entry {:effects #{}}}
                       scope (assoc signature :target-id raw)}
              :expressions {query {:op :supplied} func {:op :read :source query}}}
        field {:kind :input-field :address query :name :storage-query :type [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]}
        analysis {:fn-id root :scopes {(second scope) {:signature-source signature}} :public-input {:root {:fields [field]}}}
        selected #(hof-memo/version-scopes % analysis)]
    (with-redefs [owned/owned-fn-id? #{root versions raw}]
      (is (= #{parent} (selected plan)))
      (doseq [changed [(assoc-in plan [:expressions query :op] :literal)
                       (assoc-in plan [:expressions func :source] func)
                       (assoc-in plan [:expressions query :default-source] func)
                       (assoc-in plan [:expressions func :resolver-call?] true)
                       (assoc-in plan [:scopes parent :root-entry :effects] #{:db})
                       (assoc-in plan [:scopes scope :target-id] (random-uuid))
                       (assoc-in plan [:scopes scope :root-entry :effects] #{:network})]]
        (is (nil? (selected changed)))))))


(deftest mounted-version-queries-use-the-current-handler-cell
  (let [root (ids/fn-id "app.routes" :api-fn-versions)
        handler (ids/fn-id "app.branches" :list-fn-versions-handler)
        selector-id (ids/fn-id "core.collections" :_callback-envelope-value)
        method [root [(random-uuid)]]
        call [root (conj (second method) (random-uuid))]
        port [(ids/slot-id selector-id :preferred)]
        edge (random-uuid)
        query [method [(random-uuid)]]
        type [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]
        plan {:scopes {method {:target-id handler :argument-paths {}}
                       call {:base-fn-id selector-id :argument-paths {:preferred port}}}
              :closures {:entry {:scope method :raw-envelope-parameters [:storage-query :request :default]}}
              :frame-layouts {method {:scopes [method]}}
              :expressions {query {:op :invoke :type type :binding-id edge :scope call :target-id selector-id}
                            [call port] {:op :literal :value :storage-query}}}
        binding {:host-selector? true :binding-id edge :expected-type type}
        analysis {:fn-id root :scopes {(second method) {:bindings {query binding}}}}
        reader (fn [cell]
                 (memo/scope-key-reader {:ir (assoc plan ::memo/mounted-queries {method query})
                                         :cells {query cell} :invocation-key (Object.)}))
        cell (Object.)]
    (with-redefs [owned/owned-fn-id? #{root handler}]
      (is (= {:address query :scope method} (hof-memo/mounted-query plan analysis)))
      (is (nil? (hof-memo/mounted-query (assoc-in plan [:expressions [call port] :value] :request) analysis)))
      (is (nil? (hof-memo/mounted-query (assoc-in plan [:frame-layouts method :scopes] []) analysis)))
      (is (nil? (hof-memo/mounted-query plan (assoc-in analysis [:scopes (second method) :bindings query :host-selector?] false)))))
    (is (= ((reader cell) method) ((reader cell) method)))
    (is (not= ((reader cell) method) ((reader (Object.)) method)))))


(deftest direct-install-shares-only-version-lookups-within-one-step
  (let [registry #(ids/fn-id "app.registry" %)
        root (registry :_inst-write-then-continue)
        query (ids/fn-id "web.crud" :query-entities)
        run (ids/fn-id "core.concurrency" :do)
        scope [root [(random-uuid)]]
        paths {:entity-type [(ids/slot-id query :entity-type)] :where [(ids/slot-id query :where)]}
        caller {:base-fn-id run :argument-paths {:steps [(ids/slot-id run :steps)]}
                :root-entry {:fn-id run :namespace "core.concurrency" :name :do
                             :args {:steps [:list :any]} :return :any :effects #{}}}
        lookup {:base-fn-id query :argument-paths paths :target-id (registry :_pvr-rows)
                :root-entry {:fn-id query :namespace "web.crud" :name :query-entities
                             :args {:entity-type :text :where [:map :keyword :any]}
                             :return [:list [:map :keyword :any]] :effects #{:db}}}
        plan {:scopes {[root []] caller scope lookup}
              :expressions {[scope (:entity-type paths)] {:op :literal :value "package-version"}}}
        analysis {:fn-id root :scopes {[] {:signature-source caller} (second scope) {:signature-source lookup}}}
        select-for (fn [roots body]
                     (package-identity/verify-with-packages
                       {:native-ids roots}
                       #(::memo/registry-reads (memo/with-query-read-keys body analysis))))
        selected (partial select-for #{root})]
    (is (= #{scope} (selected plan)))
    (is (empty? (selected (assoc-in plan [:scopes scope :target-id] (random-uuid)))))
    (is (empty? (selected (assoc-in plan [:scopes [root [(random-uuid)]]]
                                    {:base-fn-id (random-uuid) :root-entry {:effects #{:db}}}))))
    (is (empty? (select-for #{} plan)))))


(deftest ^:serial fork-reads-require-a-package-owned-definition-only-writer
  (let [registry (partial ids/fn-id "app.registry")
        root (registry :_fork-result)
        branch (ids/fn-id "core.logic" :cond)
        writer (registry :fork-package-fns)
        read-id (ids/fn-id "web.crud" :query-entities)
        entry (fn [id module name args result effects]
                {:base-fn-id id :root-entry {:fn-id id :namespace module :name name
                                             :args args :return result :effects effects}
                 :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]])) (keys args))})
        read-entry (entry read-id "web.crud" :query-entities {:entity-type :text :where [:map :keyword :any]}
                          [:list [:map :keyword :any]] #{:db})
        parent (entry branch "core.logic" :cond {:clauses [:list :any]} :any #{})
        lookup [root [(random-uuid)]]
        write [root [(random-uuid)]]
        analysis {:fn-id root :scopes {[] {:signature-source parent} (second lookup) {:signature-source read-entry}}}
        entity [lookup (get-in read-entry [:argument-paths :entity-type])]
        plan {:scopes {[root []] parent lookup read-entry write {:base-fn-id writer :root-entry {:effects #{:db}}}}
              :expressions {entity {:op :literal :value "package-version"}}}
        reads #(::memo/registry-reads (memo/with-query-read-keys % analysis))]
    (with-redefs [package-identity/known? #{root}]
      (is (= #{lookup} (reads plan)))
      (is (nil? (reads (assoc-in plan [:scopes write :base-fn-id] (registry :publish-package-apply)))))
      (is (nil? (reads (assoc-in plan [:expressions entity :value] "other")))))
    (with-redefs [package-identity/known? #{}]
      (is (nil? (reads plan))))))


(deftest asset-override-reads-share-only-the-same-request-and-filter
  (let [owner (ids/fn-id "app.routes" :partial-asset-edit)
        handler (ids/fn-id "app.editor" :_partial-asset-edit-handler)
        query (ids/fn-id "web.crud" :query-entities)
        callback [owner [(random-uuid)]]
        request [callback [(random-uuid)]]
        fields (mapv #(vector % [callback [(random-uuid)]]) method/request-keys)
        [left right :as reads] (repeatedly 2 #(vector owner [(random-uuid)]))
        paths (into {} (map #(vector % [(ids/slot-id query %)])) [:entity-type :where])
        native {:target-id query :base-fn-id query :argument-paths paths
                :root-entry {:fn-id query :namespace "web.crud" :name :query-entities :effects #{:db}
                             :return [:list [:map :keyword :any]] :args {:entity-type :text :where [:map :keyword :any]}}}
        analysis {:fn-id owner :scopes (zipmap (map second reads) (repeat {:signature-source native}))}
        plan {:closures {callback {:returned-route-method? true :parameters [:request]
                                   :call-sites (conj (mapv (fn [[k a]] {:address a :name k}) fields)
                                                     {:name :request :address request})}}
              :scopes (zipmap reads (repeat native))
              :expressions (reduce (fn [m s]
                                     (assoc m [s (:entity-type paths)] {:op :literal :value "resource-override"}
                                            [s (:where paths)] {:op :record :fields fields}))
                                   (assoc (zipmap (map second fields) (repeat {:op :supplied}))
                                          callback {:target-id handler} request {:op :supplied}) reads)}
        compile-reads #(memo/with-query-read-keys % analysis)]
    (with-redefs [package-identity/known? #{query}]
      (let [ir (compile-reads plan)
            cell (delay nil)
            read-key (fn [s anchor path]
                       (memo/invocation-input-key
                         {:ir ir :input-keys {s :ordinary}
                          :cells {request anchor [s (:entity-type paths)] (delay "resource-override")
                                  [s (:where paths)] (delay {:path path})}} s))]
        (is (= request (get-in ir [:query-read-keys left :anchor])))
        (is (= (:query-read-keys ir)
               (:query-read-keys (compile-reads (update-in plan [:closures callback]
                                                           #(-> % (dissoc :returned-route-method?)
                                                                (assoc :raw-ring-method? true)))))))
        (is (= (read-key left cell "a") (read-key right cell "a")))
        (is (not= (read-key left cell "a") (read-key right cell "b")))
        (is (not= (read-key left cell "a") (read-key right (delay nil) "a"))))
      (doseq [changed [(assoc-in plan [:expressions [left (:where paths)] :fields] (pop fields))
                       (assoc-in plan [:scopes callback :root-entry :effects] #{:db})
                       (assoc-in plan [:expressions [left (:entity-type paths)] :value] "other")]]
        (is (empty? (:query-read-keys (compile-reads changed))))))))


(deftest preview-title-and-banner-use-the-public-request
  (let [page (ids/fn-id "app.editor" :_pv-page-html)
        site [(random-uuid) [(random-uuid)]]
        call {:base-fn-id (ids/fn-id "web.crud" :get-entity) :target-id (ids/fn-id "app.lookups" :_frbi-row)}
        plan {:expressions {site {:op :supplied}} :scopes {:title call :banner call}}
        analysis {:scopes {[] {:declaration-order [page]}}
                  :public-input {:routes {[:request] {:address site :required true :required-now? true}}}}
        anchors #'memo/preview-request]
    (is (= {site site} (anchors plan analysis)))
    (is (nil? (anchors plan (assoc-in analysis [:scopes [] :declaration-order] []))))
    (is (nil? (anchors plan (assoc-in analysis [:public-input :routes [:request] :required-now?] false))))
    (is (nil? (anchors (assoc-in plan [:scopes :banner :target-id] (random-uuid)) analysis)))
    (is (nil? (anchors (assoc-in plan [:expressions site :op] :invoke) analysis)))))


(deftest whole-preview-record-uses-a-cell-from-this-invocation
  (let [page (ids/fn-id "app.editor" :_pv-page-html)
        site [(random-uuid) [(random-uuid)]]
        fields (mapv #(vector % [site [(random-uuid)]]) method/request-keys)
        call {:base-fn-id (ids/fn-id "web.crud" :get-entity) :target-id (ids/fn-id "app.lookups" :_frbi-row)}
        plan {:expressions (assoc (zipmap (map second fields) (repeat {:op :supplied}))
                                  site {:op :record :fields fields})
              :scopes {:title call :banner call}}
        analysis {:scopes {[] {:declaration-order [page]}}
                  :public-input {:routes {[:request] {:address site :required true :required-now? true}}}}
        uri (:uri (into {} fields))
        anchors #'memo/preview-request]
    (is (= {site uri} (anchors plan analysis)))
    (is (nil? (anchors (assoc-in plan [:expressions uri :op] :invoke) analysis)))
    (is (nil? (anchors (assoc-in plan [:expressions site :fields] (pop fields)) analysis)))))


(deftest ^:serial rotation-shares-reads-only-inside-the-same-command
  (let [secret (partial ids/fn-id "app.secrets")
        data (secret :_rotate-secret-data)
        query (ids/fn-id "storage.branches" :current-branch-chain)
        root [data []]
        anchor [root [(random-uuid)]]
        fallback [root [(random-uuid)]]
        calls (vec (repeatedly 5 #(vector root [(random-uuid)])))
        scope (fn [[_ path]] [data path])
        expressions (into {anchor {:op :invoke :target-id (secret :_rotate-secret-parsed) :scope (scope anchor)}
                           fallback {:op :supplied :type :any}}
                          (map #(vector % {:op :invoke :target-id query :scope (scope %)})) calls)
        run (fn [exprs changed]
              (with-redefs [owned/owned-fn-id? (constantly true)
                            domain/value-scope (fn [_ exprs addr] (:scope (exprs addr)))
                            scoped/program (fn [_ _ entry external & _]
                                             (when (= #{fallback} external) (if (= entry changed) :different :same)))]
                (secrets/reads {:root-scope root :expressions exprs}
                               {:public-input {:routes {[:default] {:address fallback}}}})))]
    (is (= (zipmap (map scope calls) (repeat anchor)) (run expressions nil)))
    (is (empty? (run expressions (scope (last calls)))))
    (is (empty? (run (dissoc expressions (first calls)) nil)))
    (is (empty? (run (dissoc expressions anchor) nil)))
    (is (empty? (run (assoc-in expressions [fallback :op] :invoke) nil)))))


(deftest ^:serial cleanup-shares-only-equivalent-slot-reads-with-the-same-query
  (let [secret (partial ids/fn-id "app.secrets")
        data (secret :_delete-secret-apply-do-storage-cleanup)
        root [data []]
        anchor [root [(random-uuid)]]
        query [root [(random-uuid)]]
        calls (vec (repeatedly 2 #(vector [data [(random-uuid)]] [(random-uuid)])))
        scope (fn [[_ path]] [data path])
        expressions (into {anchor {:op :invoke :scope (scope anchor)}
                           query {:op :supplied :type [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]}}
                          (map #(vector % {:op :invoke :target-id (secret :_list-secrets-leaf-slots) :scope (scope %)})) calls)
        run (fn [exprs changed]
              (with-redefs [owned/owned-fn-id? (constantly true)
                            domain/value-scope (fn [_ exprs addr] (:scope (exprs addr)))
                            scoped/program (fn [_ _ entry external & _]
                                             (when (= #{query} external) (if (= entry changed) :different :same)))]
                (secrets/reads {:root-scope root :expressions exprs}
                               {:public-input {:routes {[:storage-query] {:address query}}}})))]
    (is (= (zipmap (map scope calls) (repeat anchor)) (run expressions nil)))
    (is (empty? (run expressions (scope (last calls)))))
    (is (empty? (run (dissoc expressions (first calls)) nil)))
    (is (empty? (run (dissoc expressions anchor) nil)))
    (is (empty? (run (assoc-in expressions [query :type] :any) nil)))))


(deftest ^:serial deletion-keeps-distinct-branch-programs-separate
  (let [secret (partial ids/fn-id "app.secrets")
        data (secret :_delete-secret-data)
        query (ids/fn-id "storage.branches" :current-branch-chain)
        root [data []]
        anchor [root [(random-uuid)]]
        arg [root [(random-uuid)]]
        calls (vec (repeatedly 100 #(vector root [(random-uuid)])))
        scope (fn [[_ path]] [data path])
        expressions (into {anchor {:op :invoke :target-id (secret :_delete-secret-parsed) :scope (scope anchor)}
                           arg {:op :supplied :type [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]}}
                          (map #(vector % {:op :invoke :target-id query :scope (scope %)})) calls)
        run (fn [exprs changed]
              (with-redefs [owned/owned-fn-id? (constantly true)
                            domain/value-scope (fn [_ exprs addr] (:scope (exprs addr)))
                            scoped/program (fn [_ _ entry external & _]
                                             (when (empty? external) (if (= entry changed) :different :same)))]
                (secrets/reads {:root-scope root :expressions exprs
                                :container-obligations {} :value-obligations {} :frame-layouts {}}
                               {:public-input {:routes {[:storage-query] {:address arg}}}})))]
    (is (= (zipmap (map scope calls) (repeat anchor)) (run expressions nil)))
    (is (empty? (run expressions (scope (last calls)))))
    (is (empty? (run (dissoc expressions (first calls)) nil)))
    (is (empty? (run (dissoc expressions anchor) nil)))
    (is (empty? (run (assoc-in expressions [arg :type] :any) nil)))))
