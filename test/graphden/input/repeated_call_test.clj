(ns ^:serial graphden.input.repeated-call-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.guarded-lookup :as guarded]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.memo :as memo]
    [graphden.input.repeated-call :as repeated]
    [graphden.input.scoped-program-memo :as scoped]))


(deftest frame-comparison-preserves-presence-instructions-and-multiplicity
  (let [scope [(random-uuid) []]
        left {:address [scope [(random-uuid)]] :kind :supplied}
        right {:address [scope [(random-uuid)]] :kind :always}
        program (fn [instructions]
                  (scoped/program {} {:scopes {scope {}}
                                      :frame-layouts {scope {:scopes [scope] :presence-program instructions}}}
                                  scope #{} {} (constantly true)))
        expected (program [left right])]
    (is (some? expected))
    (is (= expected (program [right left])))
    (is (not= expected (program [left right left])))
    (is (not= expected (program [left (assoc right :kind :supplied)])))))


(deftest direct-query-needs-the-same-typed-storage-cell
  (let [[owner first-edge second-edge port] (repeatedly 4 random-uuid)
        anchor [[owner []] [port]]
        mid [[owner [first-edge]] [port]]
        call [[owner [first-edge second-edge]] [port]]
        domain [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]
        read-cell (fn [from] {:op :read :type domain :source from})
        binding (fn [source]
                  {:reference {:mode :projection :source source}
                   :expression {:kind :projection :scope (first source) :path (second source)}})
        analysis {:scopes {[first-edge] {:bindings {mid (binding anchor)}}
                           [first-edge second-edge] {:bindings {call (binding mid)}}}}
        plan {:expressions {anchor {:op :supplied :type domain} mid (read-cell anchor) call (read-cell mid)}
              :value-obligations {mid [domain]} :container-obligations {}}
        check #(domain/direct-query? %1 %2 anchor call)]
    (is (check analysis plan))
    (is (not (check (assoc-in analysis [:scopes [first-edge] :bindings mid :reference :source] call) plan)))
    (doseq [changed [(assoc-in plan [:expressions anchor :op] :literal)
                     (assoc-in plan [:expressions mid :source] call)
                     (assoc-in plan [:expressions mid :presence-source] anchor)
                     (assoc-in plan [:expressions call :type] :any)
                     (assoc-in plan [:value-obligations mid] [:text])
                     (assoc-in plan [:container-obligations call] [:jsonb])]]
      (is (not (check analysis changed))))))


(defn- scenario
  []
  (let [[owner first-edge second-edge target native field optional] (repeatedly 7 random-uuid)
        root [owner []]
        left [owner [first-edge]]
        right [owner [second-edge]]
        anchor [root [field]]
        redirect [root [optional]]
        entry {:target-id target :base-fn-id native :root-entry {:effects #{:db} :share-read? true}}
        plan {:scopes {left entry right entry}
              :frame-layouts {root {:scopes [root left right]}}
              :expressions {[root [first-edge]] {:op :invoke :scope left :target-id target}
                            [root [second-edge]] {:op :invoke :scope right :target-id target}
                            anchor {:op :supplied :type :any}
                            redirect {:op :read :source anchor :type :any}
                            [left [field]] {:op :read :source anchor}
                            [right [field]] {:op :read :source redirect}}}
        analysis {:scopes {[] {:bindings {redirect {:expression {:kind :projection :scope root :path [field]}
                                                    :reference {:mode :projection :source anchor}}}}}}]
    {:left left :right right :anchor anchor :redirect redirect :optional optional :plan plan :analysis analysis}))


(deftest guards-share-only-identical-captured-programs
  (let [{:keys [left right anchor redirect plan analysis]} (scenario)
        guarded #(repeated/guarded-groups % analysis {anchor [left right]})
        groups (guarded plan)
        cell (Object.)
        key-for #(memo/invocation-input-key {:ir {::memo/guarded groups} :cells {anchor %1}} %2)]
    (is (= (key-for cell left) (key-for cell right)))
    (is (not= (key-for cell left) (key-for (Object.) right)))
    (doseq [changed [(assoc-in plan [:expressions redirect :nil-when-absent?] true)
                     (assoc-in plan [:value-obligations redirect] [:text])
                     (assoc-in plan [:expressions redirect :source] redirect)
                     (assoc-in plan [:scopes right :target-id] (random-uuid))
                     (assoc-in plan [:scopes right :root-entry :effects] #{:time})
                     (update plan :scopes dissoc right)]]
      (is (= :guarded-branch-sharing-required
             (try (guarded changed)
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest guard-comparison-keeps-all-local-checks-even-without-expression-rows
  (let [{:keys [left right anchor plan analysis]} (scenario)
        guarded #(repeated/guarded-groups % analysis {anchor [left right]})
        field [(random-uuid)]]
    (doseq [table [:value-obligations :container-obligations :whole-record-inputs :host-input-domains]]
      (let [one (assoc-in plan [table [left field]] [:text])
            both (assoc-in one [table [right field]] [:text])]
        (is (thrown? clojure.lang.ExceptionInfo (guarded one)))
        (is (seq (guarded both)))))))


(deftest independently-supplied-command-inputs-do-not-share-a-memo
  (let [{:keys [left right optional plan analysis]} (scenario)
        calls [left right]
        addresses (mapv #(vector % [optional]) calls)
        routes (zipmap [[:first] [:second]]
                       (for [a addresses] {:address a :kind :input-field :required false}))
        nodes (zipmap addresses (repeat {:op :supplied :type :any}))
        groups (repeated/groups (update plan :expressions merge nodes) (assoc-in analysis [:public-input :routes] routes))
        model {:ir {::memo/repeated groups} ::memo/frame-key (Object.) :input-keys identity}
        keys-for (fn [frame] (mapv (partial memo/invocation-input-key frame) calls))]
    (is (empty? (repeated/groups (update plan :expressions merge nodes)
                                 (assoc-in analysis [:public-input :routes] (update-vals routes #(assoc % :required true))))))
    (is (= (set calls) (set (keys groups))))
    (is (apply = (keys-for model)))
    (doseq [source [:supplied :input-sources]
            address addresses]
      (is (= calls (keys-for (assoc model source {address nil})))))))


(deftest forwarded-nil-keeps-the-same-program-without-forcing-a-cell
  (let [{:keys [left right plan analysis]} (scenario)
        field [(random-uuid)]
        outer [(first left) []]
        source [outer field]
        reader [right field]
        literal {:op :literal :type :any :value nil}
        p (-> plan
              (assoc-in [:scopes outer :root-entry :effects] #{})
              (assoc-in [:expressions source] literal)
              (assoc-in [:expressions reader] {:op :read :type :any :source source})
              (assoc-in [:expressions [left field]] literal)
              (assoc-in [:value-obligations reader] [:any]))
        child (random-uuid)
        entry (get-in p [:scopes left])
        nested (fn [model [owner path :as scope]]
                 (let [db [owner (conj path child)]]
                   (-> model
                       (assoc-in [:scopes scope :root-entry :effects] #{})
                       (assoc-in [:scopes db] entry)
                       (assoc-in [:expressions [scope [child]]] {:op :invoke :scope db :target-id (:target-id entry)}))))
        pure (reduce nested p [left right])
        groups #(repeated/groups % analysis)]
    (is (= #{left right} (set (keys (groups pure)))))
    (doseq [changed [p (assoc-in pure [:expressions source :value] false)
                     (assoc-in pure [:scopes outer :root-entry :effects] #{:db})
                     (assoc-in pure [:value-obligations reader] [:text])
                     (assoc-in pure [:expressions reader :presence-source] source)
                     (assoc-in pure [:expressions reader :source] reader)]]
      (is (empty? (groups changed))))))


(deftest native-reads-of-the-same-projected-arguments-share-only-within-one-invocation
  (let [{:keys [left right anchor plan]} (scenario)
        field (second anchor)
        ir (reduce (fn [model scope]
                     (-> model
                         (assoc-in [:scopes scope :argument-paths] {:arg field})
                         (assoc-in [:expressions [scope field]] {:op :read :type :any :source anchor})))
                   plan [left right])
        cell (delay (throw (ex-info "Unexpected read" {})))
        key-for (fn [model]
                  (memo/scope-key-reader {:ir model :cells {anchor cell} :invocation-key (Object.)
                                          :present (zipmap (keys (:expressions model)) (repeat true))}))
        k (key-for ir)
        changed (key-for (assoc-in ir [:expressions [right field]] {:op :literal :type :any :value false}))]
    (is (= (k left) (k right)))
    (is (not= (k left) ((key-for ir) right)))
    (is (not= (changed left) (changed right)))
    (is (not (realized? cell)))))


(deftest closed-lookups-share-across-callbacks-only-for-identical-captures
  (let [{:keys [left right anchor plan analysis]} (scenario)
        frames (zipmap [left right] [{:scopes [left]} {:scopes [right]}])
        p (assoc plan :frame-layouts frames)
        groups (repeated/groups p analysis)
        cell (delay (throw (ex-info "Memo keys cannot force a capture" {})))
        key-for (fn [scope cells]
                  (memo/invocation-input-key {:ir {::memo/repeated groups}
                                              :cells cells ::memo/frame-key (Object.)
                                              :input-keys identity} scope))]
    (is (= #{left right} (set (keys groups))))
    (is (= (key-for left {anchor cell}) (key-for right {anchor cell})))
    (is (not= (key-for left {anchor cell}) (key-for right {anchor (delay nil)})))
    (is (not= (key-for left {}) (key-for right {})))
    (is (not (realized? cell)))
    (doseq [extra [{:op :supplied :type :any} {:op :read :source anchor :presence-source anchor}
                   {:op :read :source anchor :default-source anchor} {:op :closure}]]
      (let [field [(random-uuid)]
            q (update p :expressions merge {[left field] extra [right field] extra})]
        (is (empty? (repeated/groups q analysis)))))))


(deftest a-concrete-sibling-does-not-narrow-a-polymorphic-operand
  (let [address [[(random-uuid) []] [(random-uuid)]]
        graph {:scopes {[] {:bindings {address {:expected-type :text :dispatch-type 'a
                                                :reference {:mode :value :actual-type [:union :null :text]}}}}}}
        pair [[(random-uuid) []] [(random-uuid) []]]]
    (with-redefs-fn {#'guarded/selected-read (constantly pair)}
      (fn []
        (is (= graph (guarded/install graph [] {})))
        (is (= pair (get-in (guarded/install (assoc-in graph [:scopes [] :bindings address :dispatch-type] :text) [] {})
                            [::guarded/required address])))))))


(deftest database-effects-alone-never-authorize-sharing
  (let [{:keys [left right anchor plan analysis]} (scenario)]
    (doseq [signature [{:effects #{:db}} {:effects #{:db} :share-read? false}
                       {:effects #{:db :raw-sql} :share-read? true}]]
      (let [p (reduce #(assoc-in %1 [:scopes %2 :root-entry] signature) plan [left right])]
        (is (empty? (repeated/groups p analysis)))
        (is (thrown? clojure.lang.ExceptionInfo
              (repeated/guarded-groups p analysis {anchor [left right]})))))))


(deftest direct-native-reads-require-the-same-program-and-captured-cell
  (let [{:keys [left right anchor plan analysis]} (scenario)
        native (get-in plan [:scopes left :base-fn-id])
        direct (-> plan
                   (update :scopes update-vals #(assoc % :target-id native))
                   (update :expressions update-vals #(cond-> % (= :invoke (:op %)) (assoc :target-id native))))
        groups (repeated/groups direct analysis)
        cell (delay (throw (ex-info "Unexpected read" {})))
        key-for #(memo/invocation-input-key {:ir {::memo/repeated groups} :cells {anchor %1}
                                             ::memo/frame-key (Object.) :input-keys identity} %2)]
    (is (= #{left right} (set (keys groups))))
    (is (= (key-for cell left) (key-for cell right)))
    (is (not= (key-for cell left) (key-for (delay :other) right)))
    (is (not (realized? cell)))
    (is (empty? (repeated/groups (update-in direct [:scopes left :root-entry] dissoc :share-read?) analysis)))
    (is (empty? (repeated/groups (assoc-in direct [:scopes right :root-entry :effects] #{:db :time}) analysis)))))


(deftest shared-operations-are-local-to-one-frame
  (let [{:keys [left right anchor redirect plan analysis]} (scenario)
        plan (update plan :scopes update-vals #(assoc % :root-entry {:effects #{:db} :once-per-input? true}))
        groups (repeated/groups plan analysis)
        frame {:ir {::memo/repeated groups} ::memo/frame-key (Object.) :cells {anchor (Object.)}}
        key-for memo/invocation-input-key]
    (is (= #{left right} (set (keys groups))))
    (is (= (key-for frame left) (key-for frame right)))
    (is (not= (key-for frame left) (key-for (assoc frame ::memo/frame-key (Object.)) right)))
    (doseq [changed [(update-in plan [:scopes right :root-entry] dissoc :once-per-input?)
                     (assoc-in plan [:scopes right :root-entry :effects] #{:http})
                     (assoc-in plan [:expressions redirect :source] redirect)
                     (assoc-in plan [:value-obligations redirect] [:text])
                     (assoc plan :frame-layouts {left {:scopes [left]} right {:scopes [right]}})]]
      (is (empty? (repeated/groups changed analysis))))))
