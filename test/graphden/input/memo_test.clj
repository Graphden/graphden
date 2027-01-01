(ns ^:serial graphden.input.memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.runtime :as runtime]
    [graphden.input.capture :as capture]
    [graphden.input.frame :as frames]
    [graphden.input.list-read-domain :as list-domain]
    [graphden.input.memo :as memo]
    [graphden.input.repeated-call :as repeated]
    [graphden.input.runtime :as input]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids])
  (:import
    (java.io
      ByteArrayInputStream)
    (org.postgresql.util
      PGobject)))


(defn- frame
  [expressions arguments]
  {:ir {:expressions expressions
        :scopes (update-vals arguments #(hash-map :argument-paths %))}
   :supplied {}
   :present (zipmap (keys expressions) (repeat true))
   ;; Memo construction must never dereference even one of these sentinels.
   :cells (into {} (map (fn [address] [address (delay (throw (Exception. "forced")))]))
                (keys expressions))})


(deftest native-lookups-share-a-concrete-map-across-type-binders
  (let [id (ids/fn-id "core.collections" :get)
        [left right different] (repeatedly 3 #(vector (random-uuid) []))
        args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
        paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
        primitive {:base-fn-id id :root-entry {:fn-id id :namespace "core.collections" :name :get :lookup-mode :key
                                               :args args :return :any :effects #{}} :argument-paths paths}
        scopes [left right different]
        expressions (into {}
                          (mapcat (fn [[scope key-type]]
                                    [[[scope (:coll paths)] {:op :literal :value {:name "pkg"} :type [:map key-type :any]}]
                                     [[scope (:key paths)] {:op :literal :value :name :type :keyword}]
                                     [[scope (:default paths)] {:op :literal :value nil :type :null}]]))
                          (map vector scopes '[a$first a$second :text]))
        fixture (-> (frame expressions {})
                    (assoc-in [:ir :scopes] (zipmap scopes (repeat primitive)))
                    (update :ir memo/with-lookup-types))
        field-keys (with-redefs [variables/canonical-value-binders
                                 (fn [_] (throw (AssertionError. "Lookup type recomputed during invocation")))]
                     (memo/scope-keys fixture))]
    (is (= (field-keys left) (field-keys right)))
    (is (not= (field-keys left) (field-keys different)))))


(deftest projected-empty-lookups-share-the-proved-fallback-without-forcing-it
  (let [id (ids/fn-id "core.collections" :get)
        root (random-uuid)
        owner [root []]
        left [root [:left]] right [root [:right]]
        source [owner [:source]] other [owner [:other]]
        writer (random-uuid)
        args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}
        paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
        get-abi {:base-fn-id id :root-entry {:fn-id id :namespace "core.collections" :name :get :lookup-mode :key
                                             :args args :return :any :effects #{}} :argument-paths paths}
        get-scope (fn [[owner path]] [owner (conj path :fallback)])
        expressions (into {source {:op :supplied :type :text} other {:op :supplied :type :text}}
                          (mapcat (fn [reader]
                                    (let [scope (get-scope reader)]
                                      [[[reader [:x]] {:op :read :type :any :source [reader [:value]]}]
                                       [[reader [:value]] {:op :invoke :type :any :scope scope :target-id id :binding-id writer
                                                           :memo-value-owner owner}]
                                       [[scope (:coll paths)] {:op :literal :value {} :type (get args :coll)}]
                                       [[scope (:key paths)] {:op :literal :value :missing :type :any}]
                                       [[scope (:default paths)] {:op :read :type :any :source source}]]))) [left right])
        f (-> (frame expressions {left {:x [:x]} right {:x [:x]}})
              (assoc :supplied {source "same" other "other"})
              (update-in [:ir :scopes] assoc (get-scope left) get-abi (get-scope right) get-abi))
        matches? (fn [fixture] (let [field-keys (memo/scope-keys fixture)] (= (field-keys left) (field-keys right))))
        fallback [(get-scope right) (:default paths)]]
    (is (matches? f))
    (is (not (matches? (assoc-in f [:ir :expressions fallback :source] other))))
    (is (not (matches? (assoc-in f [:ir :expressions fallback :nil-when-absent?] true))))
    (is (not (matches? (assoc-in f [:ir :value-obligations fallback] [:text]))))
    (is (not (matches? (assoc-in f [:ir :expressions [(get-scope right) (:coll paths)] :value] {:missing "override"}))))))


(deftest returned-ring-method-keys-opaque-requests-by-invocation-cell
  (let [root [(random-uuid) []]
        target (random-uuid)
        method [(first root) [(random-uuid)]]
        handler [root [:handler]]
        request-field [method [:default]]
        request {:request-method :get :uri "/demo" :headers {}
                 :body (lazy-seq (throw (ex-info "The request body was forced" {})))}
        read-argument (fn [key] (fn [args _] (runtime/resolve-arg args key)))
        plan {:root-scope root
              :expressions {handler {:op :closure :scope method :target-id target}
                            request-field {:op :supplied :type :any}}
              :scopes {root {:argument-paths {:handler [:handler]} :impl (read-argument :handler)}
                       method {:argument-paths {:default [:default]} :impl (read-argument :default)}}
              :closures {handler {:scope method :parameters [:default] :detachable? true
                                  :raw-ring-method? true
                                  :call-sites [{:address request-field :name :default}]}}
              :frame-layouts {root {:scopes [root] :presence-program [{:address handler :kind :always}]}
                              method {:scopes [method] :parameters #{request-field}
                                      :presence-program [{:address request-field :kind :supplied}]}}}
        returned-handler (fn [ir] (frames/invoke-root (frames/instantiate ir {} {} {}) {}))
        rejection (fn [handler value]
                    (try (handler value)
                         (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (is (identical? request ((returned-handler plan) request)))
    (is (= :opaque-input-key-required
           (rejection (returned-handler (assoc-in plan [:closures handler :raw-ring-method?] false)) request)))
    (is (= :opaque-input-key-required
           (rejection (returned-handler plan) (dissoc request :headers))))))


(deftest authored-local-computations-share-across-named-use-scopes
  (let [a [:root [:a]] b [:root [:b]]
        source-a [:root [:a :source]] source-b [:root [:b :source]]
        f (frame {[a [:x]] {:op :invoke :binding-id :local :target-id :producer :type :text :scope source-a}
                  [b [:x]] {:op :invoke :binding-id :local :target-id :producer :type :text :scope source-b}}
                 {a {:x [:x]} b {:x [:x]} source-a {} source-b {}})
        scope-keys (memo/scope-keys f)]
    (is (= (get scope-keys a) (get scope-keys b)))
    (is (number? (hash scope-keys)))
    (is (not-any? realized? (vals (:cells f))))))


(deftest deferred-callback-keys-compute-only-the-invoked-scope
  (let [left [:root [:left]] right [:root [:right]]
        computed (atom [])
        model (frame {[left [:value]] {:op :literal :type :text :value "left"}
                      [right [:value]] {:op :literal :type :text :value "right"}}
                     {left {:value [:value]} right {:value [:value]}})
        callback (assoc model :input-keys (memo/scope-key-reader model))]
    (with-redefs [capture/value-shape (fn [value _] (swap! computed conj value) :bounded)]
      (is (= {:value [:value :text "left"]} (memo/invocation-input-key callback left)))
      (is (= {:value [:value :text "left"]} (memo/invocation-input-key callback left)))
      (is (= ["left"] @computed))
      (is (= {:value [:value :text "right"]} (memo/invocation-input-key callback right)))
      (is (= ["left" "right"] @computed)))
    (is (not-any? realized? (vals (:cells model))))))


(deftest raw-postgres-json-columns-have-immutable-keys
  (let [scope [:root []]
        address [scope [:row]]
        model (frame {address {:op :supplied :type :any}} {scope {:row [:row]}})
        json (fn [type value] (doto (PGobject.) (PGobject/.setType type) (PGobject/.setValue value)))
        key (fn [row] ((memo/scope-key-reader (assoc model :supplied {address row})) scope))
        value (json "jsonb" "{}")
        original (key {:result value})]
    (PGobject/.setValue value "[]")
    (is (= original (key {:result (json "jsonb" "{}")})))
    (is (not= original (key {:result value})))
    (is (not= original (key {:result (json "json" "{}")})))
    (is (thrown? clojure.lang.ExceptionInfo (key {:result [(json "jsonb" "{}")]})))
    (is (thrown? clojure.lang.ExceptionInfo (key {:result (json "other" "{}")})))
    (is (not-any? realized? (vals (:cells model))))))


(deftest prepared-dictionary-uses-its-cell-for-an-opaque-host-value
  (let [scope [:root []]
        address [scope [:arg]]
        domain [:map :any :any]
        model (assoc (frame {address {:op :supplied :type domain}} {scope {:arg [:arg]}})
                     :supplied {address {:storage-query (constantly [])}})
        checked (assoc-in model [:ir :graphden.input.raw-ring-lookup/dictionary-carriers] #{address})
        cell (get-in model [:cells address])]
    (is (= {:arg [:cell domain cell]} ((memo/scope-key-reader checked) scope)))
    (is (thrown? clojure.lang.ExceptionInfo ((memo/scope-key-reader model) scope)))
    (is (not (realized? cell)))))


(deftest computed-captures-share-within-an-invocation-but-not-across-it
  (let [root [:root []] a [:root [:a]] b [:root [:b]] source [:root [:source]]
        expressions {[root [:source]] {:op :invoke :binding-id :source :target-id :producer :type :text :scope source}
                     [a [:x]] {:op :read :source [root [:source]] :type :text}
                     [b [:x]] {:op :read :source [root [:source]] :type :text}}
        arguments {root {:source [:source]} a {:x [:x]} b {:x [:x]} source {}}
        first-frame (frame expressions arguments)
        first-keys (memo/scope-keys first-frame)
        second-keys (memo/scope-keys (frame expressions arguments))]
    (is (= (get first-keys a) (get first-keys b)))
    (is (not= (get first-keys a) (get second-keys a)))
    (is (not-any? realized? (vals (:cells first-frame))))))


(deftest an-internal-child-capture-is-local-to-the-parent-memo
  (let [a [:root [:a]] b [:root [:b]]
        ca [:root [:a :child]] cb [:root [:b :child]]
        sa [:root [:a :source]] sb [:root [:b :source]]
        f (frame {[a [:source]] {:op :invoke :binding-id :source :target-id :producer :type :text :scope sa}
                  [b [:source]] {:op :invoke :binding-id :source :target-id :producer :type :text :scope sb}
                  [a [:result]] {:op :invoke :binding-id :child :target-id :consumer :type :text :scope ca}
                  [b [:result]] {:op :invoke :binding-id :child :target-id :consumer :type :text :scope cb}
                  [ca [:x]] {:op :read :source [a [:source]] :type :text}
                  [cb [:x]] {:op :read :source [b [:source]] :type :text}}
                 {a {:x [:result]} b {:x [:result]} ca {:x [:x]} cb {:x [:x]} sa {} sb {}})
        scope-keys (memo/scope-keys f)]
    (is (= (get scope-keys a) (get scope-keys b)))
    (is (not= (get scope-keys ca) (get scope-keys cb)))
    (is (not-any? realized? (vals (:cells f))))))


(deftest known-literal-projections-retain-value-equality
  (let [root [:root []] a [:root [:a]] b [:root [:b]]
        f (frame {[root [:source]] {:op :literal :value "same" :type :text}
                  [a [:x]] {:op :read :source [root [:source]] :type :text}
                  [b [:x]] {:op :supplied :type :text}}
                 {root {:source [:source]} a {:x [:x]} b {:x [:x]}})
        scope-keys (memo/scope-keys (assoc-in f [:supplied [b [:x]]] "same"))]
    (is (= (get scope-keys a) (get scope-keys b)))))


(deftest large-stored-records-have-a-nonforcing-value-key-within-the-plan
  (let [a [:root [:a]] b [:root [:b]] c [:root [:c]]
        addresses (mapv #(vector % [:x]) [a b c])
        entries (vec (range 10001))
        values [{:items entries} {:items (mapv identity entries)} {:items (conj entries 10001)}]
        type {:items [:list :int]}
        expressions (zipmap addresses (for [item values] {:op :literal, :value item, :type type}))
        planned (update (frame expressions (zipmap [a b c] (repeat {:x [:x]}))) :ir
                        assoc :stored-record-literals (set addresses))
        first-frame (update planned :ir memo/with-stored-record-keys)
        next-frame (update planned :ir memo/with-stored-record-keys)
        first-keys (memo/scope-keys first-frame)]
    (is (not (identical? (:items (first values)) (:items (second values)))))
    (is (= (get first-keys a) (get first-keys b)))
    (is (not= (get first-keys a) (get first-keys c)))
    (is (false? (= (get first-keys a) (get (memo/scope-keys next-frame) a))))
    (is (not-any? realized? (vals (:cells first-frame))))))


(deftest an-empty-map-literal-shares-across-alpha-equivalent-readers
  (let [a [:root [:a]] b [:root [:b]] c [:root [:c]]
        expressions {[a [:x]] {:op :literal :value {} :type '[:union :null [:map a$left :any]]}
                     [b [:x]] {:op :literal :value {} :type '[:union :null [:map a$right :any]]}
                     [c [:x]] {:op :literal :value {} :type '[:union :null [:map :text :any]]}}
        invocation (frame expressions {a {:x [:x]} b {:x [:x]} c {:x [:x]}})
        scope-keys (memo/scope-keys invocation)]
    (is (= (get scope-keys a) (get scope-keys b)))
    (is (not= (get scope-keys a) (get scope-keys c)))
    (is (not-any? realized? (vals (:cells invocation))))))


(deftest callback-memo-identity-is-fresh-and-does-not-force-captures
  (let [root [:root []] callback [:root [:callback]]
        closure [root [:func]] item [callback [:item]]
        f (frame {closure {:op :closure :scope callback :type :fn}
                  item {:op :supplied :type :any}}
                 {root {:func [:func]} callback {:item [:item]}})
        outer (assoc f :scopes [root])
        inner (assoc f :scopes [callback] :supplied {item false} :invocation-key (Object.))
        outer-key (memo/scope-keys outer)
        inner-key (memo/scope-keys inner)]
    (is (= {root {:func [:closure :fn (get-in f [:cells closure])]}} outer-key))
    (is (= #{callback} (set (keys inner-key))))
    (is (= inner-key (memo/scope-keys inner)))
    (is (not= inner-key (memo/scope-keys (assoc inner :invocation-key (Object.)))))
    (is (not-any? realized? (vals (:cells f))))))


(deftest input-streams-use-their-invocation-local-cell-without-reading
  (let [scope [:root []]
        address [scope [:body]]
        read-at [scope [:copy]]
        stream (ByteArrayInputStream. (byte-array [1 2]))
        make-frame #(assoc (frame {address {:op :supplied :type :any}
                                   read-at {:op :read :source address :type :any}}
                                  {scope {:body [:body] :copy [:copy]}})
                           :supplied {address stream})
        first-frame (make-frame)
        first-key (get (memo/scope-keys first-frame) scope)]
    (is (= [:cell :any (get-in first-frame [:cells address])] (:body first-key)))
    (is (= [:read :any (:body first-key)] (:copy first-key)))
    (is (not= first-key (get (memo/scope-keys (make-frame)) scope)))
    (is (= 2 (ByteArrayInputStream/.available stream)))))


(deftest forwarding-a-record-view-does-not-force-its-fields
  (let [scope [:root []]
        request [scope [:request]]
        model (frame {request {:op :supplied :type :any}} {scope {:request [:request]}})
        new-record #(input/record-view {:body (input/field-cell (fn [] (throw (AssertionError. "Forced request body"))))})
        supplied (new-record)
        key-for #(get (memo/scope-keys (assoc-in model [:supplied request] %)) scope)
        first-key (key-for supplied)]
    (is (= [:record-input :any (input/cache-token supplied)] (:request first-key)))
    (is (= first-key (key-for supplied)))
    (is (not= first-key (key-for (new-record))))
    (is (number? (hash first-key)))))


(deftest only-the-original-scoped-map-callback-shares-its-item-memo
  (let [root (random-uuid) declarer (random-uuid) ref (random-uuid) edge (random-uuid)
        field [(random-uuid)] path [(random-uuid)] address [[root path] field]
        row {:fn-id declarer :scope-path path :target-path field :id edge :ref-fn-id ref}
        proof {edge {:address [[declarer path] field] :row row :original-mapped-callback? true}}
        analysis {:scopes {[] {:declaration-order [declarer root]}
                           path {:bindings {address {:binding-id edge :origin-fn-id declarer :reference {:mode :graph-callable}}}}}}
        plan {:expressions {address {:op :closure :binding-id edge :target-id ref}}
              :closures {address {:scope [root (conj path edge)]}}}
        marked? (fn [graph evidence]
                  (true? (get-in (memo/with-original-map-callbacks plan graph evidence)
                                 [:closures address :original-mapped-callback?])))]
    (is (marked? analysis proof))
    (is (not (marked? analysis (assoc-in proof [edge :row :ref-fn-id] (random-uuid)))))
    (is (not (marked? (assoc-in analysis [:scopes [] :declaration-order] [root]) proof)))
    (is (not (marked? analysis {})))))


(deftest mapped-item-memo-lives-for-one-lexical-callback
  (let [scope [:root [:map]] callback [[:root []] [:reader]] item [scope [:item]]
        plan {:parameters [:item] :scope scope :call-sites [{:name :item :address item}]}
        make-callback (fn [mapped?]
                        (#'frames/lexical-callable
                         {:ir {:closures {callback (assoc plan :original-mapped-callback? mapped?)}
                               :scopes {scope {:argument-paths {:item [:item]}}}
                               :expressions {item {:op :supplied :type :text}}
                               :frame-layouts {scope {:scopes [scope] :parameters #{item}
                                                      :presence-program [{:address item :kind :supplied}]}}}
                          :lifetime {:thread (Thread/currentThread) :open? (volatile! true)}}
                         callback :reader {}))]
    (with-redefs [frames/invoke-scope (fn [local scope _] (memo/invocation-input-key local scope))]
      (let [mapped (make-callback true) ordinary (make-callback false) first-key (mapped "a")]
        (is (= {:item [:value :text "a"]} (second first-key)))
        (is (= first-key (mapped "a")))
        (is (not= first-key (mapped "b")))
        (is (not= first-key ((make-callback true) "a")))
        (is (not= (ordinary "a") (ordinary "a")))))))


(deftest a-root-writer-has-one-key-across-its-local-and-projected-reads
  (let [a [:root [:local]] b [:root [:indirect]] c [:root [:nested]]
        source [a [:value]] projection-address [b [:value]] indirect [c [:value]] scope [:root [:local :producer]]
        exprs {source {:op :invoke :type :text :target-id :producer :binding-id :writer :scope scope :projected-root-writer? true}
               projection-address {:op :read :type :text :source source}
               indirect {:op :read :type :text :source projection-address}}
        args {a {:x [:value]} b {:x [:value]} c {:x [:value]} scope {}}
        model (frame exprs args)
        key-for #(get-in (memo/scope-keys %1) [%2 :x])
        source-key (key-for model a)]
    (is (= source-key (key-for model b) (key-for model c)))
    (is (not= source-key (key-for (frame exprs args) a)))
    (let [callback-keys (memo/scope-keys (assoc model :invocation-key (Object.)))]
      (is (not= (get callback-keys a) (get callback-keys b))))
    (is (not= source-key (key-for (assoc-in model [:ir :expressions projection-address :type] :any) b)))
    (is (not= source-key (key-for (assoc-in model [:ir :value-obligations projection-address] [:uuid]) b)))
    (is (not= source-key (key-for (assoc-in model [:ir :container-obligations projection-address] {:key-type :keyword}) b)))
    (is (not-any? realized? (vals (:cells model))))))


(deftest repeated-host-field-occurrences-share-only-within-one-frame-and-read-contract
  (let [slot (random-uuid) other (random-uuid)
        [a b c d e] (mapv #(vector :root [%]) (range 5))
        tp [:fn {:x :text} :text :any :unknown]
        caller (fn [x] x)
        expr {:op :supplied :type tp}
        specs {a slot b slot c other d slot e slot}
        address (fn [scope] [scope [(specs scope)]])
        model (fn []
                (-> (frame (into {} (map #(vector (address %) expr)) (keys specs))
                           (update-vals specs #(hash-map :callback [%])))
                    (assoc :supplied (into {} (map #(vector (address %) caller)) (keys specs)))
                    (assoc-in [:supplied (address d)] str)
                    (assoc-in [:ir :value-obligations (address e)] [:any tp])))
        f (model)
        keys-for (memo/scope-keys f)]
    (is (= (keys-for a) (keys-for b)))
    (doseq [scope [c d e]] (is (not= (keys-for a) (keys-for scope))))
    (let [reader-a [:reader [:a]] reader-b [:reader [:b]]
          model (reduce (fn [model [reader original]]
                          (let [site [reader [slot]]]
                            (-> model (assoc-in [:ir :scopes reader :argument-paths] {:f [slot]})
                                (assoc-in [:present site] true)
                                (assoc-in [:ir :expressions site] {:op :read :type tp :source (address original)}))))
                        f [[reader-a a] [reader-b b]])
          same (memo/scope-keys model)
          checked (memo/scope-keys (assoc-in model [:ir :value-obligations [reader-b [slot]]] [tp]))]
      (is (= (same reader-a) (same reader-b)))
      (is (not= (checked reader-a) (checked reader-b))))
    (is (not= (keys-for a) (get (memo/scope-keys (model)) a)))
    (is (not-any? realized? (vals (:cells f))))))


(defn- check-query-count
  [model left right]
  (let [id (random-uuid)
        field-keys (memo/scope-keys model)
        reads (atom 0)
        query (fn [ctx scope]
                (eager/invoke-compiled {:target-id id :effects #{:db} :input-key (field-keys scope)}
                                       (fn [_] (swap! reads inc)) ctx))
        run (fn [] (mapv (partial query (eager/invocation-context {})) [left right]))]
    (is (= [1 1] (run)))
    (is (= [2 2] (run)))))


(deftest identical-callable-guards-do-not-split-a-shared-query
  (let [slot (random-uuid)
        [owner direct relay nested] (mapv #(vector :root [%]) (range 4))
        supplied [owner [slot]]
        mid [relay [slot]]
        via [nested [slot]]
        type [:fn {:query :jsonb} [:list :jsonb] :any :unknown]
        read-from (fn [source] {:op :read :type type :source source})
        model (-> (frame {supplied {:op :supplied :type type} mid (read-from supplied)
                          [direct [slot]] (read-from supplied) via (read-from mid)}
                         {direct {:func [slot]} nested {:func [slot]}})
                  (assoc :supplied {supplied identity})
                  (assoc-in [:ir :value-obligations] {mid [type] via [type] [direct [slot]] [type]}))
        same? (fn [fixture] (let [ks (memo/scope-keys fixture)] (= (ks direct) (ks nested))))]
    (is (same? model))
    (check-query-count model direct nested)
    (doseq [changed [(assoc-in model [:ir :value-obligations mid] [])
                     (assoc-in model [:ir :value-obligations via] [type :any])
                     (assoc-in model [:ir :container-obligations mid] [:map])
                     (assoc-in model [:ir :expressions via :memo-read-checks] [:check])
                     (assoc-in model [:ir :expressions via :nil-when-absent?] true)
                     (assoc-in model [:ir :expressions via :type] :any)]]
      (is (not (same? changed))))
    (is (not-any? realized? (vals (:cells model))))))


(deftest a-projected-outer-writer-retains-its-declaring-cell-lifetime
  (let [a [:root [:a]] b [:root [:b]]
        left-a [:root [:a :left]] left-b [:root [:b :left]]
        right-a [:root [:a :right]] right-b [:root [:b :right]]
        produce-a [:root [:a :left :producer]] produce-b [:root [:b :left :producer]]
        expressions {[left-a [:x]] {:op :invoke :binding-id :writer :target-id :producer :type :text
                                    :scope produce-a :memo-value-owner a}
                     [left-b [:x]] {:op :invoke :binding-id :writer :target-id :producer :type :text
                                    :scope produce-b :memo-value-owner b}
                     [right-a [:x]] {:op :read :type :text :source [left-a [:x]]}
                     [right-b [:x]] {:op :read :type :text :source [left-b [:x]]}
                     [a [:result]] {:op :invoke :binding-id :left :target-id :consumer :type :text :scope left-a}
                     [b [:result]] {:op :invoke :binding-id :left :target-id :consumer :type :text :scope left-b}}
        arguments {a {:result [:result]} b {:result [:result]}
                   left-a {:x [:x]} left-b {:x [:x]} right-a {:x [:x]} right-b {:x [:x]}
                   produce-a {} produce-b {}}
        model (frame expressions arguments)
        input-keys (memo/scope-keys model)]
    (is (= (input-keys left-a) (input-keys right-a)))
    (is (not= (input-keys left-a) (input-keys left-b)))
    ;; Local computations remain eligible for ordinary pure memo sharing.
    (is (= (input-keys a) (input-keys b)))
    (is (not= (input-keys left-a) (get (memo/scope-keys (frame expressions arguments)) left-a)))
    (let [callback (memo/scope-keys (assoc model :invocation-key (Object.)))]
      (is (= (callback left-a) (callback right-a)))
      (is (not= (callback left-a) (callback left-b))))
    (is (not= (input-keys left-a)
              (get (memo/scope-keys (assoc-in model [:ir :value-obligations [right-a [:x]]] [:text])) right-a)))
    (is (not-any? realized? (vals (:cells model))))))


(deftest deferred-input-keeps-its-invocation-key-without-realizing-the-sequence
  (let [scope [(random-uuid) []]
        address [scope [:value]]
        deferred (lazy-seq (throw (Exception. "forced")))
        call (assoc (frame {address {:op :supplied :type :any}} {scope {:value [:value]}})
                    :supplied {address deferred})
        key (memo/scope-keys call)]
    (is (= [:cell :any (get-in call [:cells address])] (get-in key [scope :value])))
    (is (not= key (memo/scope-keys (assoc-in call [:cells address] (delay :another)))))
    (is (thrown? clojure.lang.ExceptionInfo
          (memo/scope-keys (assoc-in call [:ir :value-obligations address] [[:list :any] :jsonb]))))
    (is (false? (realized? deferred)))))


(deftest deferred-list-items-use-the-invocation-cell-without-realizing-pairs
  (let [scope [(random-uuid) []]
        address [scope [:items]]
        type [:list :any]
        item (lazy-seq (throw (Exception. "forced")))
        call (assoc (frame {address {:op :supplied :type type}} {scope {:items [:items]}})
                    :supplied {address [item ["second" 2]]})
        key (memo/scope-keys call)]
    (is (= [:cell type (get-in call [:cells address])] (get-in key [scope :items])))
    (is (not= key (memo/scope-keys (assoc-in call [:cells address] (Object.)))))
    (is (thrown? clojure.lang.ExceptionInfo (memo/scope-keys (assoc-in call [:supplied address] [item (delay 1)]))))
    (is (thrown? clojure.lang.ExceptionInfo (memo/scope-keys (assoc-in call [:ir :expressions address :type] :any))))
    (is (false? (realized? item)))))


(deftest extra-projection-of-one-computed-scalar-retains-the-invocation-key
  (let [id (random-uuid)
        root [id []]
        left [id [:left]]
        right [id [:right]]
        source [root [:name]]
        other [root [:version]]
        via [[id [:middle]] [:name]]
        writer {:op :invoke :type :text :target-id (random-uuid) :scope [id [:call]]}
        read-name {:op :read :type :text :source source}
        f (frame {source writer other writer via read-name
                  [left [:value]] read-name [right [:value]] (assoc read-name :source via)}
                 {left {:value [:value]} right {:value [:value]}})
        same? (fn [model]
                (let [field-keys (memo/scope-keys model)]
                  (= (field-keys left) (field-keys right))))]
    (is (same? f))
    (doseq [kind [:uuid :text]
            :let [nullable (update-in f [:ir :expressions] update-vals #(assoc % :type [:union :null kind]))]]
      (is (same? nullable))
      (is (not (same? (assoc-in nullable [:ir :expressions via :source] other))))
      (is (not (same? (assoc-in nullable [:ir :expressions via :nil-when-absent?] true))))
      (is (not (same? (assoc-in nullable [:ir :value-obligations via] [[:union :null kind]])))))
    (check-query-count f left right)
    (doseq [changed [(assoc-in f [:ir :expressions via :source] other)
                     (assoc-in f [:ir :expressions via :type] :any)
                     (assoc-in f [:ir :expressions via :nil-when-absent?] true)
                     (assoc-in f [:ir :expressions via :memo-read-checks] [:text])
                     (assoc-in f [:ir :value-obligations via] [:text])
                     (assoc-in f [:ir :container-obligations via] [:text])
                     (assoc-in f [:present via] false)]]
      (is (not (same? changed))))
    (is (not-any? realized? (vals (:cells f))))))


(deftest callback-entry-reuses-only-address-presence
  (let [scope [:root [:map]] callback [[:root []] [:reader]] item [scope [:item]]
        plan {:parameters [:item] :scope scope :call-sites [{:name :item :address item}]}
        calls (atom [])
        make-callback (fn []
                        (#'frames/lexical-callable
                         {:ir {:closures {callback plan}
                               :scopes {scope {:argument-paths {:item [:item]}}}
                               :expressions {item {:op :supplied :type :any}}
                               :frame-layouts {scope {:scopes [scope] :parameters #{item} :required-addresses #{item}
                                                      :presence-program [{:address item :kind :supplied}]}}}
                          :validators {item (fn [value] (swap! calls conj value) value)}
                          :lifetime {:thread (Thread/currentThread) :open? (volatile! true)}}
                         callback :reader {}))]
    (with-redefs [frames/invoke-scope (fn [local _ _]
                                        (let [cell (get-in local [:cells item])]
                                          [(:present local) cell @cell @cell]))]
      (let [invoke (make-callback)
            [a first-cell & values] (invoke false)
            [b second-cell & more] (invoke nil)
            [c] ((make-callback) true)]
        (is (identical? a b))
        (is (not (identical? a c)))
        (is (not (identical? first-cell second-cell)))
        (is (= [false false] values))
        (is (= [nil nil] more))
        (is (= [false nil true] @calls))))))


(deftest callback-entry-rechecks-equal-sized-address-sets
  (let [cache (java.util.IdentityHashMap.)
        layout {:presence-program [{:address :a :kind :supplied} {:address :b :kind :supplied}]
                :required-addresses #{:a}}
        check #(#'frames/entry-presence layout % {} cache)
        valid (check {:a nil})]
    (is (= {:a true :b false} valid))
    (dotimes [_ 2]
      (is (= :missing-required-input
             (try (check {:b true}) (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
    (is (identical? valid (check {:a false})))
    (is (= {:a true :b true} (check {:a nil :b nil})))
    (is (= valid (check {:a true})))))


(deftest nested-entry-presence-follows-the-inherited-sources
  (let [entries (java.util.IdentityHashMap.)
        layout {:presence-program [{:address :copy :kind :any-present :sources [:outer]}]}
        check #(#'frames/entry-presence %1 {} %2 entries)
        visible {:outer true}
        initial (check layout visible)]
    (is (true? (:copy initial)))
    (is (identical? initial (check layout visible)))
    (is (false? (:copy (check layout {:outer false}))))
    (is (true? (:copy (check layout visible))))
    (is (false? (:copy (check (assoc-in layout [:presence-program 0 :sources] [:other]) visible))))))


(deftest materialized-handler-lists-use-only-the-supplying-cell
  (let [scope [(random-uuid) []]
        field (random-uuid)
        address [scope [field]]
        cell (Object.)
        calls (atom 0)
        handler (fn [_] (swap! calls inc))
        routes [["/ping" {:get handler}]]
        input {:ir {:expressions {address {:op :supplied :type [:list :any]}}
                    :scopes {scope {:argument-paths {:routes [field]}}}}
               :present {address true} :supplied {address routes} :cells {address cell}}
        keys-for #(try (memo/scope-keys %)
                       (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))
        keys-before (keys-for input)]
    (is (= {:routes [:cell [:list :any] cell]} (get keys-before scope)))
    (is (not= keys-before (keys-for (assoc-in input [:cells address] (Object.)))))
    (doseq [changed [(assoc-in input [:ir :expressions address :type] :any)
                     (assoc-in input [:supplied address 0 1 :post] (Object.))
                     (assoc-in input [:supplied address 0 1 :post] (lazy-seq (swap! calls inc) []))]]
      (is (= :opaque-input-key-required (keys-for changed))))
    (is (zero? @calls))))


(deftest supplied-atoms-use-their-invocation-cell
  (let [root [(random-uuid) []]
        path [(random-uuid)]
        address [root path]
        checked (assoc-in (frame {address {:op :supplied :type :any}} {root {:state path}})
                          [:supplied address] (atom []))
        key-for #((memo/scope-key-reader %) root)
        prior (key-for checked)]
    (let [caught (assoc-in checked [:supplied address] (ex-info "failed" {:opaque (Object.)}))]
      (is (= prior (key-for caught)))
      (is (not= prior (key-for (assoc-in caught [:cells address] (delay :other))))))
    (swap! (get-in checked [:supplied address]) conj :step)
    (is (= prior (key-for checked)))
    (is (not= prior (key-for (assoc-in checked [:cells address] (delay :other)))))
    (is (= :opaque-input-key-required
           (try (key-for (assoc-in checked [:supplied address] (Object.))) nil
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))


(deftest nullary-reads-require-the-registered-contract
  (let [id (ids/fn-id "sample.store" :list-colors)
        scope [(random-uuid) [(random-uuid)]]
        signature {:base-fn-id id :argument-paths {}
                   :root-entry {:fn-id id :namespace "sample.store" :name :list-colors :share-read? true
                                :args {} :effects #{:db} :return [:list :text]}}
        entry (assoc signature :target-id id)
        analyzed {:fn-id id :bindings {} :signature-source signature}
        reads (fn [node source]
                (#'memo/constant-reads {:scopes {scope node}} {:scopes {(second scope) source}}))
        check #(reads % analyzed)
        alias-id (random-uuid)
        derived (assoc entry :target-id alias-id)
        inherited (assoc analyzed :fn-id alias-id)]
    (is (= #{scope} (check entry)))
    (is (= #{scope} (reads derived inherited)))
    (is (empty? (reads derived (assoc inherited :bindings {:query {}}))))
    (doseq [changed [(assoc entry :target-id (random-uuid))
                     (assoc-in entry [:root-entry :effects] #{:time})
                     (assoc-in entry [:root-entry :args] {:query :text})
                     (update entry :root-entry dissoc :share-read?)]]
      (is (empty? (check changed))))))


(deftest projected-host-map-uses-only-the-current-call-cell
  (let [scope [:root []]
        address [scope [:state]]
        domain [:map :keyword :any]
        checked (fn []
                  (assoc-in (frame {address {:op :supplied :type domain}} {scope {:state [:state]}})
                            [:ir :guarded-host-maps address] #{:handler}))
        model (checked)
        read-key (fn [m state] ((memo/scope-key-reader (assoc-in m [:supplied address] state)) scope))
        state {:handler identity :path "name"}
        delayed (lazy-seq (throw (Exception. "forced")))]
    (is (= {:state [:cell domain (get-in model [:cells address])]} (read-key model state)))
    (is (not= (read-key model state) (read-key (checked) state)))
    (is (thrown? clojure.lang.ExceptionInfo (read-key model {:other identity})))
    (is (thrown? clojure.lang.ExceptionInfo (read-key model (assoc state :other identity))))
    (is (thrown? clojure.lang.ExceptionInfo (read-key model (assoc state :other delayed))))
    (is (not (realized? delayed)))))


(deftest notice-lookup-sharing-requires-equivalent-reads-in-one-frame
  (let [owner (random-uuid)
        root [owner []]
        field (random-uuid)
        anchor [root [field]]
        branch (random-uuid)
        notice [owner [branch]]
        notice-id (random-uuid)
        row-id (random-uuid)
        a [owner [branch (random-uuid)]]
        b [owner [branch (random-uuid)]]
        row {:target-id row-id :base-fn-id (random-uuid) :root-entry {:effects #{:db} :share-read? true}}
        read-arg {:op :read :source anchor}
        plan {:scopes {notice {:target-id notice-id :root-entry {:effects #{}}} a row b row}
              :frame-layouts {root {:scopes [root notice a b]}}
              :expressions {[notice [(last (second a))]] {:op :invoke :scope a :target-id row-id}
                            [notice [(last (second b))]] {:op :invoke :scope b :target-id row-id}
                            [a [field]] read-arg [b [field]] read-arg}}
        analysis {:fn-id owner :public-input {:root {:fields [{:name :request :kind :input-field :address anchor}]}}}
        reads #(repeated/groups % analysis)
        shared (reads plan)
        key-for #(memo/invocation-input-key {:ir {::memo/repeated shared} ::memo/frame-key %1} %2)
        invocation (Object.)]
    (is (= #{a b} (set (keys shared))))
    (is (= (key-for invocation a) (key-for invocation b)))
    (is (not= (key-for invocation a) (key-for (Object.) b)))
    (let [writes (atom 0)
          ctx (eager/invocation-context {})
          call (fn [token scope]
                 (eager/invoke-compiled {:target-id row-id :effects #{:db} :input-key (key-for token scope)}
                                        (fn [_] (swap! writes inc)) ctx))]
      (is (= [1 1 2] [(call invocation a) (call invocation b) (call (Object.) b)])))
    (is (empty? (reads (assoc-in plan [:scopes a :root-entry :effects] #{:time}))))
    (is (empty? (reads (assoc-in plan [:frame-layouts root :scopes] [root notice a]))))
    (is (empty? (reads (assoc-in plan [:expressions [a [field]] :source] [root [(random-uuid)]]))))
    (is (empty? (reads (assoc-in plan [:expressions [b [field]] :default] 42))))))


(deftest repeated-calls-compare-the-supplying-parameter-and-path
  (let [owner (random-uuid)
        root [owner []]
        frame-id [owner [(random-uuid)]]
        a [owner (conj (second frame-id) (random-uuid))]
        b [owner (conj (second frame-id) (random-uuid))]
        target (random-uuid)
        field [(random-uuid)]
        callback [root [(random-uuid)]]
        entry {:target-id target :base-fn-id (random-uuid) :root-entry {:effects #{:db} :share-read? true}}
        arg {:op :supplied :type :text}
        site {:name :arg :value-path [:message]}
        plan {:scopes {a entry b entry}
              :frame-layouts {frame-id {:scopes [a b]}}
              :closures {callback {:scope frame-id :call-sites [(assoc site :address [a field]) (assoc site :address [b field])]}}
              :expressions {[frame-id [(peek (second a))]] {:op :invoke :scope a :target-id target}
                            [frame-id [(peek (second b))]] {:op :invoke :scope b :target-id target}
                            [a field] arg [b field] arg}}
        groups #(repeated/groups % {})]
    (is (= #{a b} (set (keys (groups plan)))))
    (is (empty? (groups (assoc-in plan [:closures callback :call-sites 1 :value-path] [:other]))))
    (is (empty? (groups (assoc-in plan [:closures callback :call-sites 1 :name] :other))))
    (is (empty? (groups (update-in plan [:closures callback :call-sites] pop))))
    (is (empty? (groups (assoc-in plan [:scopes b :effects] #{:random}))))))


(deftest closed-map-keys-finish-their-elements-within-the-invocation
  (let [mark (random-uuid)
        visit (random-uuid)
        key-scope [mark [(random-uuid)]]
        items [mark (conj (second key-scope) (random-uuid))]
        calls (atom [])
        tail [(random-uuid)]
        scopes {[mark []] {:target-id mark :base-fn-id (random-uuid)
                           :root-entry {:map-key-arg :index :args {:index :any}}
                           :argument-paths {:index [:key]}}
                key-scope {:target-id visit :argument-paths {:elements [:items]}
                           :root-entry {:forwards-arg :elements :args {:elements [:list :any]}}
                           :impl (fn [_ _] (map #(do (swap! calls conj %) %) '("pkg" "1")))}
                items {:generated-list {:operands [:item-0 :item-1]} :argument-paths {:tail tail}}}
        prepare (fn [s t]
                  (with-redefs [list-domain/native? (constantly true)
                                list-domain/value-scope (fn [_ _ [_ path]] ({[:key] key-scope [:items] items} path))]
                    (#'frames/tuple-keys {:scopes s :expressions {[items tail] t}} {})))]
    (is (nil? (get-in (prepare scopes {:op :read}) [:scopes key-scope ::frames/key-size])))
    (is (nil? (get-in (prepare (update-in scopes [[mark []] :root-entry] dissoc :map-key-arg) {:op :literal})
                      [:scopes key-scope ::frames/key-size])))
    (is (= 3 (get-in (prepare (assoc-in scopes [items :generated-list :operands] [:x :y :z]) {:op :literal})
                     [:scopes key-scope ::frames/key-size])))
    (frames/invoke-scope {:ir (prepare scopes {:op :literal :value []}) :present {} :cells {}} key-scope {})
    (is (= ["pkg" "1"] @calls))))


(deftest direct-fix-input-preserves-state-identity-without-realizing-it
  (let [a [[:step] [:input]]
        b [[:step] [:other]]
        state {:pending (lazy-seq (throw (Exception. "deferred state")))}
        supplied {a state b state}
        plan {:fix-step? true :call-sites [{:address a :name :input} {:address b :name :other}]}]
    (is (= #{a} (set (keys (#'frames/opaque-callback-cells plan supplied)))))
    (is (nil? (#'frames/opaque-callback-cells (dissoc plan :fix-step?) supplied)))))


(deftest callback-key-rebuild-preserves-identity-after-release
  (let [scope [(random-uuid) []]
        address [scope [:items]]
        model (assoc (frame {address {:op :supplied :type [:list [:map :keyword :any]]}}
                            {scope {:items [:items]}})
                     :supplied {address (vec (repeat 4000 {:title "entry"}))}
                     :invocation-key (Object.))
        reader (memo/scope-key-reader model)
        key (reader scope)]
    (is (identical? key (reader scope)))
    (reader)
    (is (not (identical? key (reader scope))))
    (is (= key (reader scope)))
    (is (not= key ((memo/scope-key-reader (assoc model :invocation-key (Object.))) scope)))))


(deftest large-data-uses-only-frame-local-keys
  (let [scope [(random-uuid) []]
        address [scope [:items]]
        items (vec (repeat 4000 {:title "entry"}))]
    (doseq [[type value] [[[:list [:map :keyword :any]] items]
                          [[:union :null [:map :keyword :any]] {:items items}]]]
      (let [call (assoc (frame {address {:op :supplied :type type}} {scope {:items [:items]}})
                        :supplied {address value})
            key (memo/scope-keys call)]
        (is (not (capture/safe-value? value)))
        (is (= [:cell type (get-in call [:cells address])] (get-in key [scope :items])))
        (is (not= key (memo/scope-keys (assoc-in call [:cells address] (Object.)))))))))


(deftest direct-and-projected-records-share-only-without-additional-checks
  (let [root (random-uuid)
        direct [root []]
        projected [root [(random-uuid)]]
        arg [(random-uuid)]
        record [direct arg]
        copy [projected arg]
        leaf [direct (conj arg (random-uuid))]
        type {:id :int}
        fixture (frame {leaf {:op :literal :value 1 :type :int}
                        record {:op :record :type type :fields [[:id leaf]]}
                        copy {:op :read :source record :type type}}
                       {direct {:input arg} projected {:input arg}})
        shared? (fn [model]
                  (let [inputs (memo/scope-keys model)]
                    (= (inputs direct) (inputs projected))))]
    (let [checks {:required [:id] :key-type :any}
          guarded (assoc-in fixture [:ir :container-obligations copy] checks)]
      (is (not (shared? guarded)))
      (is (shared? (assoc-in guarded [:ir :container-obligations record] checks)))
      (is (not (shared? (assoc-in guarded [:ir :container-obligations record] {:key-type :any})))))
    (is (shared? fixture))
    (is (not (shared? (assoc-in fixture [:ir :expressions copy :type] :any))))
    (is (not (shared? (assoc-in fixture [:ir :value-obligations copy] [type]))))
    (is (not (shared? (assoc-in fixture [:ir :expressions copy :nil-when-absent?] true))))))


(deftest local-computations-compare-result-binders-without-changing-their-inputs
  (let [root (random-uuid)
        scopes (repeatedly 4 #(vector root [(random-uuid)]))
        binding-id (random-uuid)
        target (random-uuid)
        invocation (fn [[owner path :as scope] type]
                     [[scope [:value]] {:op :invoke :type type :scope [owner (conj path binding-id)]
                                        :binding-id binding-id :target-id target}])
        expressions (into {} (map invocation scopes
                                  '[[:map a a] [:map b b] [:map b c] [:map :text :text]]))
        model (update (frame expressions (zipmap scopes (repeat {:value [:value]}))) :ir memo/with-lookup-types)
        [left right independent concrete] (map (memo/scope-keys model) scopes)]
    (is (= left right))
    (is (not= left independent))
    (is (not= left concrete))
    (is (= expressions (get-in model [:ir :expressions])))))


(deftest only-keys-scoped-to-one-callback-use-its-private-cache
  (let [token (Object.)
        root (java.util.HashMap.)
        local (java.util.HashMap.)
        ctx {::eager/call-cache root}
        callback {:invocation-key token ::frames/private-cache local}
        context (fn [key] (#'frames/cache-context callback key ctx))]
    (is (identical? local (::eager/call-cache (context [token {}]))))
    (is (identical? ctx (context [(Object.) {}])))
    (is (identical? ctx (context (Object.))))
    (is (identical? ctx (context nil)))
    (is (identical? ctx (#'frames/cache-context {:invocation-key token} [token {}] ctx)))))


(deftest indexed-callback-arguments-force-only-worker-callables
  (let [worker [:inner [:work]]
        lazy-arg [:inner [:value]]
        callable (fn [x] x)
        plan {:root-scope :outer
              :frame-layouts {:inner {:scopes [:inner]}}
              :scopes {:inner {:argument-paths {:work [:work] :value [:value] :absent [:other]}
                               :impl (fn [args _] args)}}
              :closures {worker {:worker-inputs {}}}
              :expressions {worker {} lazy-arg {}}}]
    (doseq [ir [plan (#'frames/index-callback-arguments plan)]]
      (let [reads (atom 0)
            args (frames/invoke-scope {:ir ir
                                       :present {worker true lazy-arg true}
                                       :cells {worker (input/value-cell callable)
                                               lazy-arg (input/field-cell #(swap! reads inc))}}
                                      :inner {})]
        (is (identical? callable (:work args)))
        (is (not (contains? args :absent)))
        (is (zero? @reads))
        (is (= 1 (runtime/resolve-arg args :value) (runtime/resolve-arg args :value)))))))
