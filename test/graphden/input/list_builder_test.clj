(ns graphden.input.list-builder-test
  (:require
    [clojure.set :as set]
    [clojure.test :refer [deftest is]]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.list-records :as list-records]
    [graphden.input.list-signature :as signature]
    [graphden.input.migration :as migration]
    [graphden.input.source :as source]
    [graphden.input.source-list :as source-list]
    [graphden.input.source-list-forms :as forms]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- fixture
  [start end]
  (let [base {:namespace "demo" :name :consume :args {:xs {:type [:list :any]}} :return-type :any}
        source [{:namespace "demo" :name :source :args {} :return-type :int}
                base {:namespace "demo" :name :first-step :parent :consume :args {:xs start}}
                {:namespace "demo" :name :last-step :parent :first-step :args {:xs end}}]
        context (parse/prepare-module source {} {})
        rows (parse/parse-prepared-module context)
        fragments (for [[n form] [[:first-step start] [:last-step end]]
                        :let [binding (some #(when (and (= :binding (:kind %)) (= (ids/fn-id "demo" n) (:fn-id %))) %) rows)
                              items (filterv #(= (:id binding) (:binding-id %)) rows)]]
                    (forms/source-fragment binding items form (:name->id context)))]
    (vec fragments)))


(defn- reason
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))


(deftest constructor-dependencies-may-share-one-type
  (let [[fragment] (fixture [] [])
        any-id (ids/primitive-fn-id :any)]
    (is (= #{any-id} (receipt/dependency-ids (receipt/receipt fragment any-id any-id [:list :any]))))))


(deftest ordered-fragments-use-separate-continuations
  (let [[head tail :as fragments] (fixture [:source {:value :source} nil false] {:append [:source] :closed true})
        source-id (ids/fn-id "demo" :source)
        first-id (:binding-id head)
        {:keys [bindings open-continuation]} (builder/link-fragments fragments)
        [initial next-fragment seal] bindings
        form (builder/emit-fragment head {source-id :demo/source})]
    (is (= [:list-builder {:tail :open :items [[:ref :demo/source] [:value :source] [:value nil] [:value false]]}] form))
    (is (= (dissoc head :owner-id :target-id) (builder/parse-fragment first-id form {:demo/source source-id})))
    (is (= (mapv #(ids/binding-list-item-id first-id %) (range 4)) (mapv :id (:items head))))
    (is (= [(:target-id head)] (:target-path initial)))
    (is (= [first-id] (:scope-path next-fragment)))
    (is (= [(:tail-id head)] (:target-path next-fragment)))
    (is (= (:binding-id tail) (:id next-fragment)))
    (is (= [(:tail-id tail)] (:target-path seal)))
    (is (= [] (:value seal)))
    (is (nil? open-continuation))
    (is (= [[first-id] [(:tail-id head)]] (:open-continuation (builder/link-fragments [head]))))))


(deftest explicit-blockers-for-unmapped-or-closed-routes
  (is (= :positional-list-input-required (reason #(fixture [{:value {:as :input}}] []))))
  (is (= :unsupported-list-binding (reason #(fixture {:append [] :closed? true} []))))
  (is (= :closed-list-continuation (reason #(builder/link-fragments (fixture {:append [] :closed true} [])))))
  (is (= :invalid-list-chain (reason #(let [[head] (fixture [] [])] (builder/link-fragments [head head]))))))


(deftest append-only-continuation-round-trips-through-declarations
  (let [[head child] (fixture [1 2] {:append [3]})
        append-only (assoc head :tail :append-only)
        field {:id (:target-id head) :type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        owners (mapv :owner-id [append-only child])
        records (list-records/materialize-chain [append-only child] field {})
        recovered (list-records/recover-chain owners (:id field) field {} records)
        source (builder/emit-fragment append-only {})]
    (is (= (dissoc append-only :owner-id :target-id)
           (builder/parse-fragment (:binding-id head) source {})))
    (is (= [append-only child] (:fragments recovered)))
    (is (nil? (:open-continuation (builder/link-fragments [append-only]))))
    (is (= [(:binding-id head)] (get-in recovered [:bindings 1 :scope-path])))
    (is (= [(:tail-id head)] (get-in recovered [:bindings 1 :target-path])))))


(deftest source-planner-records-the-authored-chain-only
  (let [base {:namespace "demo" :name :consume :args {:xs {:type [:list :any]}} :return-type :any}
        head {:namespace "demo" :name :head :parent :consume :args {:xs [1]}}
        tail {:namespace "demo" :name :tail :parent :head :args {:xs [2]}}
        originals [base head tail]
        ctx (parse/prepare-module originals {} {})
        trace (fn [forms]
                (-> (source/plan-module forms ctx) :definitions last :legacy :arguments first :list-builder))
        linked (trace originals)]
    (is (= [[1] [2]] (mapv #(mapv :value (:items %)) (:fragments linked))))
    (is (= (mapv :binding-id (:fragments linked)) (mapv :id (:bindings linked))))
    (is (= :list-source-origin-required (:blocker (trace [tail]))))))


(deftest nested-list-operands-retain-their-element-signatures-and-literal-data
  (let [declarations [{:namespace "demo" :name :consume :args {:xs {:type [:list [:list :text]]}} :return-type :any}
                      {:namespace "demo" :name :source :args {} :return-type [:list :text]}
                      {:namespace "demo" :name :child :parent :consume
                       :args {:xs [:source {:value ["literal" "data"]}]}}]
        context (parse/prepare-module declarations {} {})
        entry (last (:definitions (source/plan-module declarations context)))
        trace (get-in entry [:legacy :arguments 0 :list-builder])
        generated (signature/entry (:identity entry) (:name->id context) trace)
        fields (get-in generated [:contract :fields])]
    (is (= [[:list :text] [:list :text] [:list [:list :text]]] (mapv :type fields)))
    (is (not (contains? (:list-implementation generated) :argument-declarations)))
    (is (= [:list [:list :text]] (get-in generated [:list-implementation :root-entry :return])))
    (is (= #{:jvm-server} (get-in generated [:list-implementation :root-entry :execution])))
    (is (= ["literal" "data"] (get-in trace [:fragments 0 :items 1 :value])))
    (is (= 2 (count (get-in generated [:list-implementation :generated-list :operands]))))))


(deftest native-merge-checks-each-dictionary-with-its-own-key-type
  (let [element '[:union :null [:map a :any]]
        build (fn [module native field type]
                (let [declarations [{:namespace module :name native :args {field {:type [:list type]}} :return-type :any}
                                    {:namespace "fixture" :name :child :parent (keyword module (name native))
                                     :args {field [{:value {:name "Ada"}} {:value {"class" "active"}}]}}]
                      prepared (parse/prepare-module declarations {} {})
                      child (last (:definitions (source/plan-module declarations prepared)))
                      trace (get-in child [:legacy :arguments 0 :list-builder])]
                  (:list-implementation (signature/entry (:identity child) (:name->id prepared) trace))))]
    (let [{:keys [argument-declarations argument-paths]} (build "core.collections" :merge :maps element)]
      (is (= #{:item-0 :item-1 :tail} (set (keys argument-declarations))))
      (is (= '[:union :null [:map operand-key-0 :any]] (get-in argument-declarations [:item-0 :type])))
      (is (= '[:union :null [:map operand-key-1 :any]] (get-in argument-declarations [:item-1 :type])))
      (is (= [:list [:union :null [:map :any :any]]] (get-in argument-declarations [:tail :type])))
      (is (= [(get-in argument-declarations [:item-0 :id])] (:item-0 argument-paths))))
    (is (nil? (:argument-declarations (build "fixture" :merge :maps element))))
    (is (nil? (:argument-declarations (build "core.collections" :merge :maps :text))))))


(deftest compiler-receives-ordered-refs-and-opaque-literals
  (let [owner (ids/fn-id "demo" :consumer)
        target (ids/fn-id "demo" :target)
        origin (ids/binding-id owner (ids/slot-id owner :items))
        fragment (builder/parse-fragment origin [:list-builder {:items [[:ref :target] [:value {:as :data}] [:value nil]]
                                                                :tail :open}] {:target target})
        [ref-row literal nil-row] (builder/compiler-items fragment)]
    (is (= [target 0 origin] ((juxt :ref-fn-id :position :binding-id) ref-row)))
    (is (= [{:as :data} true] ((juxt :value :literal) literal)))
    (is (= [nil nil 2] ((juxt :value :ref-fn-id :position) nil-row)))
    (is (= :list-item-origin-mismatch
           (reason #(builder/compiler-items (assoc-in fragment [:items 1 :id] (:id ref-row))))))))


(deftest resolved-list-operands-preserve-their-stored-identities
  (let [[owner target binding-id ref-id null-id literal-id read-id] (repeatedly 7 random-uuid)
        input (ids/slot-id owner :item)
        append {:id binding-id :fn-id owner :slot-id target :list-append true}
        items (mapv #(assoc %1 :binding-id binding-id :position %2)
                    [{:id ref-id :ref-fn-id target}
                     {:id null-id :value nil}
                     {:id literal-id :value {:as :item} :literal true}
                     {:id read-id :value {:as :item :description "Input item"} :read-key [input :item]}]
                    (range))
        fragment (builder/resolved-fragment append items)]
    (is (= :append-only (:tail fragment)))
    (is (= [ref-id null-id literal-id read-id] (mapv :id (:items fragment))))
    (is (= [:ref :value :value :projection] (mapv :kind (:items fragment))))
    (is (= {:id read-id :position 3 :kind :projection :source-id input
            :description "Input item" :source-marker {:as :item}}
           (peek (:items fragment))))
    (is (= :positional-list-field-mismatch
           (reason #(builder/resolved-fragment append (update items 3 dissoc :read-key)))))
    (is (= :list-item-origin-mismatch
           (reason #(builder/resolved-fragment append (assoc-in items [1 :id] ref-id)))))
    (is (= :list-item-origin-mismatch
           (reason #(builder/resolved-fragment append (assoc-in items [1 :binding-id] (random-uuid))))))
    (let [field {:id target :type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
          records (list-records/materialize-chain [fragment] field {})
          version-id (random-uuid)
          old-version {:id version-id :item-id read-id :binding-id binding-id :position 3
                       :value {:as :item :description "Earlier label"}}
          replay #(first (list-records/replay-item-versions [fragment] records [%]))
          version (replay old-version)]
      (is (= [version-id read-id "projection" [input] "Earlier label" false]
             ((juxt :id :input-binding-id :expression-kind :projection-path :description :value-present) version)))
      (is (= :list-item-structure-history-required
             (reason #(replay (assoc-in old-version [:value :type] :text))))))))


(deftest ambiguous-bare-refs-use-their-authoring-namespace
  (let [alpha {:namespace "alpha" :name :read :args {} :return-type :int}
        beta (assoc alpha :namespace "beta")
        names (:name->id (parse/prepare-module [alpha beta] {} {}))
        original [:read {:value :read} {:ref :read} {:value {:ref :read}}]
        scoped (source-list/field-names names "alpha" original)
        form (forms/source-form original scoped)
        fragment (builder/parse-fragment (ids/fn-id "demo" :test) form scoped)]
    (is (= [(ids/fn-id "alpha" :read) :read (ids/fn-id "alpha" :read) {:ref :read}]
           (mapv #(or (:fn-id %) (:value %)) (:items fragment))))))


(deftest source-evidence-refuses-unmapped-columns-and-relabelled-item-rows
  (let [[fragment] (fixture [1N nil] [])
        rows (builder/compiler-items fragment)
        binding {:kind :binding :id (:binding-id fragment) :fn-id (:owner-id fragment)
                 :slot-id (:target-id fragment) :list-append true :list-closed nil :value-present false}
        check (fn [binding rows] (forms/source-fragment binding rows [1N nil] {}))]
    (is (= fragment (check binding rows)))
    (is (= :unsupported-list-binding (reason #(check (assoc binding :new-policy nil) rows))))
    (is (= :unsupported-list-binding (reason #(check (assoc binding :list-closed false) rows))))
    (is (= :list-item-origin-mismatch (reason #(check binding (assoc-in rows [1 :new-policy] false)))))
    (is (= :list-item-origin-mismatch (reason #(check binding (assoc-in rows [0 :value] 1)))))
    (is (= :list-item-origin-mismatch (reason #(check binding (assoc-in rows [0 :position] 1)))))))


(deftest generated-callable-records-recover-every-item-and-its-order
  (let [[fragment] (fixture [:source nil false 1N] [])
        field {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        records (list-records/materialize fragment field {})
        origin (dissoc fragment :items)
        rows (filterv #(= :input-binding (:kind %)) records)
        idx (java.util.List/.indexOf records (first rows))]
    (is (= (mapv :id (:items fragment)) (mapv :id rows)))
    (is (= fragment (list-records/recover origin field {} (reverse records))))
    (is (= :list-declaration-mismatch
           (reason #(list-records/recover origin field {} (assoc-in records [idx :terminal] true)))))
    (is (= :missing-list-operand
           (reason #(list-records/recover origin field {} (remove #{(first rows)} records)))))
    (is (= :list-element-declarations-required
           (reason #(list-records/materialize fragment (assoc field :type :text) {}))))))


(deftest full-row-inverse-checks-the-tail-use-site-and-seal
  (let [fragments (fixture [1] {:append [:source] :closed true})
        field {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        records (list-records/materialize-chain fragments field {})
        recover #(list-records/recover-chain (mapv :owner-id fragments) (:target-id (first fragments)) field {} %)
        [base append seal] (:bindings (builder/link-fragments fragments))]
    (is (= fragments (:fragments (recover (reverse records)))))
    (is (= :list-declaration-mismatch (reason #(recover (remove #{base} records)))))
    (is (= :list-declaration-mismatch (reason #(recover (replace {append (assoc append :scope-path [])} records)))))
    (is (= :list-declaration-mismatch (reason #(recover (replace {seal (assoc seal :value [0])} records)))))))


(deftest direct-source-replay-compares-the-authored-chain-with-the-v2-rows
  (let [base {:namespace "demo" :name :consume :args {:xs :sequence} :return-type :any}
        read-fn {:namespace "demo" :name :read :args {} :return-type :int}
        owner {:namespace "demo" :name :batch :parent :consume :args {:xs {:append [:read nil 1N] :closed true}}}
        sources [base read-fn owner]
        ctx (parse/prepare-module sources {} {})
        plan (source/plan-module [owner] ctx)
        check #(first (:definitions (source/verify-module % ctx)))
        entry (check plan)
        slot (ids/slot-id (ids/fn-id "demo" :consume) :xs)
        binding (ids/binding-id (ids/fn-id "demo" :batch) slot)
        expected (get-in entry [:legacy :arguments 0 :list-builder])
        actual (get-in entry [:v2 :list-builders [slot]])
        path [:definitions 0 :proposed :bind :xs]]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= expected actual))
    (is (= (mapv #(ids/binding-list-item-id binding %) (range 3))
           (mapv :id (get-in actual [:fragments 0 :items]))))
    (is (= (first (:bindings actual)) (get-in entry [:v2 :bindings 0])))
    (is (= :list-fragment-mismatch
           (reason #(builder/reference-expression actual [:list-builder {:items [] :tail :closed}] {}))))
    (doseq [change-plan [(fn [d] (assoc-in d (into path [1 :items 2]) [:value 1]))
                         (fn [d] (assoc-in d (into path [1 :tail]) :open))
                         (fn [d] (assoc-in d (into path [1 :items 0]) [:value :read]))
                         (fn [d] (update-in d (into path [1 :items]) #(vec (reverse %))))
                         (fn [d] (update-in d [:definitions 0 :proposed :bind] dissoc :xs))]]
      (is (= [:legacy-v2-meaning-mismatch] (mapv :code (:blockers (check (change-plan plan)))))))
    (is (= [:unresolved-list-item-ref]
           (mapv :code (:blockers (check (assoc-in plan (into path [1 :items 0]) [:ref :consume]))))))))


(deftest descendants-author-only-their-own-tail-contributions
  (let [base {:name :collect :namespace "demo" :args {:xs :sequence} :return-type :any}
        step (fn [name parent body] {:name name :namespace "demo" :parent parent :args {:xs body}})
        head (step :head :collect [1])
        middle (step :middle :head [2])
        tail (step :tail :middle {:append [3] :closed true})
        sibling (step :sibling :head [4])
        sealed (step :sealed :tail [5])
        sources [base head middle tail sibling sealed]
        ctx (parse/prepare-module sources {} {})
        checked (source/verify-module (source/plan-module sources ctx) ctx)
        [_ first-entry second-entry third-entry sibling-entry sealed-entry] (:definitions checked)
        field (ids/slot-id (ids/fn-id "demo" :collect) :xs)
        trace #(get-in % [:v2 :list-builders [field]])
        [a b c] (:fragments (trace third-entry))
        bind #(get-in % [:v2 :bindings 0])
        second-edge (bind second-entry)
        third-edge (bind third-entry)
        sibling-edge (bind sibling-entry)
        third-state (get-in third-entry [:v2 :binding-state])
        own (list-records/authored-records (trace third-entry))]
    (is (= {:supported 5 :blocked 1} (:counts checked)))
    (is (= [:list-builder-required :closed-list-continuation] (mapv :code (:blockers sealed-entry))))
    (is (= [[1] [2] [3]] (mapv #(mapv :value (:items %)) [a b c])))
    (is (= [(:binding-id a)] (:scope-path second-edge) (:scope-path sibling-edge)))
    (is (= [(:tail-id a)] (:target-path second-edge) (:target-path sibling-edge)))
    (is (not= (:fn-id second-edge) (:fn-id sibling-edge)))
    (is (= [(:binding-id a) (:binding-id b)] (:scope-path third-edge)))
    (is (= [(:tail-id b)] (:target-path third-edge)))
    (is (= #{[[(:owner-id c) (:scope-path third-edge)] [(:tail-id b)]]} (set (keys third-state))))
    (is (= #{(:builder-id c) (:owner-id c)}
           (set (map :fn-id (filter #(= :input-binding (:kind %)) own)))))
    (is (empty? (set/intersection (set own) (set (list-records/authored-records (trace first-entry))))))
    (is (= (:records (trace third-entry))
           (list-records/materialize-chain [a b c] (:field (trace third-entry)) (:name->id ctx))))))


(deftest missing-or-malformed-frozen-list-history-cannot-reopen-a-field
  (let [[head] (fixture {:append [1] :closed true} [])
        id (:owner-id head)
        slot (:target-id head)
        context {:fn-id id :scope [id []] :binding-id (fn [_ _] (:binding-id head)) :name->id {}}
        field {:id slot :type :sequence :type-id (ids/primitive-fn-id :sequence)}
        form [:list-builder {:items [] :tail :open}]
        read-list #(list-records/parse-contribution % field form)]
    (is (= :list-history-required (reason #(read-list context))))
    (is (= :list-history-required (reason #(read-list (assoc-in context [:list-history [slot]] nil)))))
    (is (= :invalid-list-chain (reason #(read-list (assoc-in context [:list-history [slot]] [head])))))))


(deftest positional-projections-retain-source-slots-and-occurrence-uuids
  (let [base {:namespace "fixture" :name :consumer :args {:xs :sequence} :return-type :any}
        head {:namespace "fixture" :name :head :parent :consumer :args {:xs [{:as :x} {:as :x}]}}
        tail {:namespace "fixture" :name :tail :parent :head :args {:xs [{:as :y :type :text}]}}
        defs [base head tail]
        prepared (parse/prepare-module defs {} {})
        planned (source/plan-module defs prepared)
        replay (source/verify-module planned prepared)
        [_ head-entry tail-entry] (:definitions replay)
        x (ids/slot-id (:identity head-entry) :x)
        y (ids/slot-id (:identity tail-entry) :y)
        field (ids/slot-id (ids/fn-id "fixture" :consumer) :xs)
        trace (get-in tail-entry [:v2 :list-builders [field]])
        [a b] (mapv :binding-id (:fragments trace))
        rows (filterv #(= "projection" (:expression-kind %)) (:records trace))
        all (distinct (mapcat (fn [{:keys [v2]}]
                                (concat (:declaration-records v2) (:bindings v2)
                                        (mapcat list-records/authored-records (vals (:list-builders v2)))))
                              (:definitions replay)))
        recover #(list-records/recover-use [(:identity head-entry) (:identity tail-entry)] field (:field trace)
                                           (:name->id prepared) %)
        bad (source/verify-module (update-in planned [:definitions 2 :proposed :input] dissoc :y) prepared)
        shadow [base head (assoc-in tail [:args :xs] [{:as :x}])]
        shadow-ctx (parse/prepare-module shadow {} {})]
    (is (= [:ambiguous-inherited-input]
           (mapv :code (get-in (source/verify-module (source/plan-module shadow shadow-ctx) shadow-ctx)
                               [:definitions 2 :blockers]))))
    (is (= {:supported 3 :blocked 0} (:counts replay)))
    (is (= {:x {:type :any :required false}} (get-in head-entry [:proposed :input])))
    (is (= {:y {:type :text :required false}} (get-in tail-entry [:proposed :input])))
    (is (= [[x] [x] [y]] (mapv :projection-path rows)))
    (is (= [[] [] []] (mapv :projection-scope-path rows)))
    (is (= [[a] [a] [a b]] (mapv :scope-path rows)))
    (is (= [(ids/binding-list-item-id a 0) (ids/binding-list-item-id a 1) (ids/binding-list-item-id b 0)] (mapv :id rows)))
    (is (= (:fragments trace) (:fragments (recover all))))
    (is (= :list-item-origin-mismatch
           (reason #(builder/compiler-items (dissoc (first (:fragments trace)) :owner-id)))))
    (is (= :positional-list-field-mismatch
           (reason #(recover (remove (fn [r] (and (= :slot (:kind r)) (= x (:id r)))) all)))))
    (is (= :positional-list-field-mismatch (get-in bad [:definitions 2 :blockers 0 :code])))))


(deftest occurrence-policy-is-stored-on-the-projected-item
  (let [base {:namespace "fixture" :name :consumer :args {:xs :sequence} :return-type :any}
        marker {:as :word :type :text :required false :description "describes the occurrence"}
        child {:namespace "fixture" :name :child :parent :consumer :args {:xs [marker {:as :word :type :text}]}}
        defs [base child]
        prepared (parse/prepare-module defs {} {})
        planned (source/plan-module defs prepared)
        entry (peek (:definitions (source/verify-module planned prepared)))
        trace (first (vals (get-in entry [:v2 :list-builders])))
        rows-by-id (into {} (map (juxt :id identity)) (filter #(= "projection" (:expression-kind %)) (:records trace)))
        rows (mapv (comp rows-by-id :id) (get-in trace [:fragments 0 :items]))
        policy {:description "describes the occurrence" :required false}
        altered (assoc-in planned [:definitions 1 :proposed :bind :xs 1 :items 0 2 :description] "changed")]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= {:word {:type :text :required false}} (get-in entry [:proposed :input])))
    (is (= [[:project [:word] policy] [:project [:word]]] (get-in entry [:proposed :bind :xs 1 :items])))
    (is (= [policy {}] (mapv #(select-keys % [:description :required]) rows)))
    (is (= :blocked (get-in (source/verify-module altered prepared) [:definitions 1 :status])))))


(deftest positional-marker-annotations-are-not-interpreted-as-input-requirements
  (let [base {:namespace "fixture" :name :consumer :args {:xs :sequence} :return-type :any}
        child {:namespace "fixture" :name :child :parent :consumer
               :args {:xs [{:as :name :required true :description "marker documentation"}]}}
        defs [base child]
        entry (peek (:definitions (source/plan-module defs (parse/prepare-module defs {} {}))))]
    (is (= #{:positional-list-annotation-required :list-builder-required} (set (map :code (:blockers entry)))))
    (is (nil? (:proposed entry)))))


(deftest inherited-list-metadata-keeps-a-single-contribution
  (let [declarations [{:namespace "demo" :name :consume :args {:items {:type [:list :text]}} :return-type :any}
                      {:namespace "demo" :name :described :parent :consume
                       :args {:items {:as :items :type [:list :text] :description "Display order."}}}
                      {:namespace "demo" :name :contribution :parent :described :args {:items ["first"]}}]
        replay (fn [definitions]
                 (let [context (parse/prepare-module definitions {} {})]
                   (:definitions (source/verify-module (source/plan-module definitions context) context))))
        [_ parent child] (replay declarations)
        parent-description (get-in parent [:proposed :configure [:items] :description])
        fragments (get-in child [:legacy :arguments 0 :list-builder :fragments])
        changed (assoc-in declarations [1 :args :items :type] [:list :int])]
    (is (= "Display order." parent-description))
    (is (= :authored-source-equivalent (:verification child)))
    (is (= [["first"]] (mapv #(mapv :value (:items %)) fragments)))
    (is (= :unsupported-list-binding (get-in (peek (replay changed)) [:legacy :arguments 0 :list-builder :blocker])))))


(deftest typed-list-refs-round-trip-their-own-operand-row
  (let [fragments (fixture [{:ref :source :type :int}] [])
        item (first (:items (first fragments)))
        field {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        records (list-records/materialize-chain fragments field {})
        row (some #(when (= (:id item) (:id %)) %) records)
        recover #(list-records/recover-chain (mapv :owner-id fragments) (:target-id (first fragments)) field {} %)]
    (is (= [(ids/primitive-fn-id :int) (ids/fn-id "demo" :source)]
           ((juxt :type-override-fn-id :ref-fn-id) row)))
    (is (= fragments (:fragments (recover (reverse records)))))
    (is (= :unsupported-list-reference-type
           (reason #(recover (map (fn [r]
                                    (cond-> r (= (:id r) (:id row))
                                            (assoc :type-override-fn-id (:id row)))) records)))))))


(deftest positional-items-resolve-the-unique-declared-slot
  (let [[owner target slot] (repeatedly 3 random-uuid)
        origin (builder/origin owner target)
        form [:list-builder {:tail :open :items [[:project [:title]]]}]
        contract {:fields [{:name :title :id slot}]}
        read-form #(builder/parse-fragment (:binding-id origin) form {} owner {} %)
        fragment (merge origin (read-form contract))
        reread #(builder/reference-expression {:fragments [fragment]} form {} {} %)]
    (is (= slot (get-in fragment [:items 0 :source-id])))
    (is (= (:builder-id origin) (:fn-id (reread contract))))
    (is (= :list-fragment-mismatch (reason #(reread (assoc-in contract [:fields 0 :id] target)))))
    (doseq [changed [{:fields []} (update contract :fields conj {:name :title :id target})]]
      (is (= :positional-list-field-mismatch (reason #(read-form changed)))))))


(deftest optional-html-operands-preserve-the-projection-under-the-adapter
  (let [owner (random-uuid)
        field (migration/derived-id :public-html-field (ids/slot-id owner :head))
        contract {:fields [{:id field :name :head :type :any :required false}]}
        edge (ids/binding-id owner (ids/slot-id (ids/fn-id "core.collections" :concat) :colls))
        item {:kind :input-binding :id (ids/binding-list-item-id edge 1) :fn-id owner
              :target-path [(random-uuid)] :scope-path [edge] :value-present false
              :expression-kind "projection" :projection-path [field] :projection-scope-path [] :required false}
        [ref child] (list-records/expand-public-operands [item] owner contract)]
    (let [unrelated (assoc item :scope-path [(random-uuid)])]
      (is (= [unrelated] (list-records/expand-public-operands [unrelated] owner contract))))
    (is (= (:id item) (:id ref)))
    (is (= list-records/concat-operand (:ref-fn-id ref)))
    (is (= [edge (:id item)] (:scope-path child)))
    (is (= [field] (:projection-path child)))
    (is (= (migration/derived-id :public-html-operand (:id item)) (:id child)))
    (is (= [item] (list-records/expand-public-operands [item] owner (assoc-in contract [:fields 0 :id] edge))))))


(deftest typed-list-references-require-an-exact-qualified-type-identity
  (let [fragments (assoc-in (fixture [{:ref :source :type :int}] []) [0 :items 0 :type] :demo/value-type)
        field {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        names {:demo/value-type (ids/fn-id "demo" :value-type)}
        records (list-records/materialize-chain fragments field names)]
    (is (= fragments (:fragments (list-records/recover-chain (mapv :owner-id fragments) (:target-id (first fragments)) field names records))))
    (doseq [changed [{} {:demo/value-type (random-uuid)}]]
      (is (= :unsupported-list-reference-type (reason #(list-records/materialize-chain fragments field changed)))))))


(deftest pinned-partial-constructor-keeps-the-second-operand-free
  (let [[owner target edge item callee other] (repeatedly 6 random-uuid)
        field {:id target :type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        template {:owner-id owner :target-id target :binding-id edge :item-id item :ref-fn-id callee}
        names {:callee callee :other other}
        context {:fn-id owner :scope [owner []] :name->id names :binding-id (constantly edge)
                 :origin-ledger {:list-templates {target template}}}
        form [:list-builder {:tail :append-only :items [[:ref :callee] [:input :item-1]]}]
        read-form #(list-records/parse-contribution % field %2)
        parsed (read-form context form)
        fragment (peek (:fragments parsed))
        records (:records parsed)]
    (is (= form (builder/emit-fragment fragment {callee :callee} {})))
    (is (= {:kind :ref :fn-id (:builder-id fragment)} (builder/reference-expression parsed form names)))
    (is (= #{edge item} (into #{} (keep #(when (= :input-binding (:kind %)) (:id %))) records)))
    (is (some #(and (= :slot (:kind %)) (= "item-1" (:name %)) (:required %)) records))
    (is (= :list-fragment-mismatch (reason #(read-form context (assoc-in form [1 :items 1] [:value nil])))))
    (is (= :list-binding-origin-mismatch (reason #(read-form context (assoc-in form [1 :items 0] [:ref :other])))))
    (is (= :list-binding-origin-mismatch (reason #(read-form (assoc context :binding-id (constantly other)) form))))
    (is (thrown? clojure.lang.ExceptionInfo (read-form (dissoc context :origin-ledger) form)))))
