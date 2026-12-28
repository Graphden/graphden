(ns graphden.input.list-builder-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.list-records :as list-records]
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]))


(defn- fixture
  [start end]
  (let [slot (ids/slot-id (ids/fn-id "demo" :consume) :xs)
        names {:source (ids/fn-id "demo" :source)}]
    (mapv (fn [step spec]
            (let [origin (builder/origin (ids/fn-id "demo" step) slot)]
              (merge origin (builder/parse-fragment (:binding-id origin) [:list-builder spec] names))))
          [:first-step :last-step] [start end])))


(defn- reason
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))


(deftest constructor-dependencies-may-share-one-type
  (let [[fragment] (fixture {:items [] :tail :open} {:items [] :tail :open})
        any-id (ids/primitive-fn-id :any)]
    (is (= #{any-id} (receipt/dependency-ids (receipt/receipt fragment any-id any-id [:list :any]))))))


(deftest ordered-fragments-use-separate-continuations
  (let [[head tail :as fragments] (fixture {:items [[:ref :source] [:value :source] [:value nil] [:value false]] :tail :open} {:items [[:ref :source]] :tail :closed})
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
  (is (= :invalid-list-builder (reason #(fixture {:items [] :tail :unknown} {:items [] :tail :open}))))
  (is (= :closed-list-continuation (reason #(builder/link-fragments (fixture {:items [] :tail :closed} {:items [] :tail :open})))))
  (is (= :invalid-list-chain (reason #(let [[head] (fixture {:items [] :tail :open} {:items [] :tail :open})] (builder/link-fragments [head head]))))))


(deftest append-only-continuation-round-trips-through-declarations
  (let [[head child] (fixture {:items [[:value 1] [:value 2]] :tail :open} {:items [[:value 3]] :tail :open})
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


(deftest generated-callable-records-recover-every-item-and-its-order
  (let [[fragment] (fixture {:items [[:ref :source] [:value nil] [:value false] [:value 1N]] :tail :open} {:items [] :tail :open})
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
  (let [fragments (fixture {:items [[:value 1]] :tail :open} {:items [[:ref :source]] :tail :closed})
        field {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)}
        records (list-records/materialize-chain fragments field {})
        recover #(list-records/recover-chain (mapv :owner-id fragments) (:target-id (first fragments)) field {} %)
        [base append seal] (:bindings (builder/link-fragments fragments))]
    (is (= fragments (:fragments (recover (reverse records)))))
    (is (= :list-declaration-mismatch (reason #(recover (remove #{base} records)))))
    (is (= :list-declaration-mismatch (reason #(recover (replace {append (assoc append :scope-path [])} records)))))
    (is (= :list-declaration-mismatch (reason #(recover (replace {seal (assoc seal :value [0])} records)))))))


(deftest missing-or-malformed-frozen-list-history-cannot-reopen-a-field
  (let [[head] (fixture {:items [[:value 1]] :tail :closed} {:items [] :tail :open})
        id (:owner-id head)
        slot (:target-id head)
        context {:fn-id id :scope [id []] :binding-id (fn [_ _] (:binding-id head)) :name->id {}}
        field {:id slot :type :sequence :type-id (ids/primitive-fn-id :sequence)}
        form [:list-builder {:items [] :tail :open}]
        read-list #(list-records/parse-contribution % field form)]
    (is (= :list-history-required (reason #(read-list context))))
    (is (= :list-history-required (reason #(read-list (assoc-in context [:list-history [slot]] nil)))))
    (is (= :invalid-list-chain (reason #(read-list (assoc-in context [:list-history [slot]] [head])))))))


(deftest typed-list-refs-round-trip-their-own-operand-row
  (let [fragments (fixture {:items [[:ref :source {:type :int}]] :tail :open} {:items [] :tail :open})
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
  (let [fragments (assoc-in (fixture {:items [[:ref :source {:type :int}]] :tail :open} {:items [] :tail :open}) [0 :items 0 :type] :demo/value-type)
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
