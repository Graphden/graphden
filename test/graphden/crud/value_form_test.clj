(ns graphden.crud.value-form-test
  "Canonical slot navigation and storage resolvers.
   Registry parsing uses a minimal real graph; construction and presentation
   policy is covered through app.forms in value-form-graph-test."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.value-form :as vf]
    [graphden.executor.composition.core :as composition]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-records :as lists]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.exec-harness :as harness]
    [graphden.types.core :as types]))


(use-fixtures :once
  (setup/create-container-fixture)
  exec/with-isolated-rich-types)


;; Private resolver internals exercised directly.
(def ^:private nav-descend        #'vf/nav-descend)
(def ^:private nav-key-type       #'vf/nav-key-type)
(def ^:private nav-item-type      #'vf/nav-item-type)
(def ^:private item-key           #'vf/item-key)
(def ^:private current-value      #'vf/current-value)
(def ^:private registry-pairs     #'vf/registry-pairs)
(def ^:private inheritance-chain-info #'vf/inheritance-chain-info)


;; ============================================================================
;; inheritance-chain-info — level-order BFS over the parent-ids closure
;; ============================================================================

(deftest inheritance-chain-info-mi-diamond-test
  (testing "an MI diamond dedups the shared root + keeps closer-wins endpoints"
    (let [storage (setup/create-test-storage)]
      (try
        ;; leaf ─┬─ a ─┐
        ;;       └─ b ─┴─ c (shared base-fn root)
        (let [c    (setup/create-base-fn! storage (str "vf-chain-c-" (random-uuid)))
              a    (sp/create-entity storage :fn {:name (str "vf-chain-a-" (random-uuid))
                                                  :parent-ids [(:id c)]})
              b    (sp/create-entity storage :fn {:name (str "vf-chain-b-" (random-uuid))
                                                  :parent-ids [(:id c)]})
              leaf (sp/create-entity storage :fn {:name (str "vf-chain-leaf-" (random-uuid))
                                                  :parent-ids [(:id a) (:id b)]})
              {:keys [ids fn-map]} (inheritance-chain-info storage (:id leaf))]
          (is (= (:id leaf) (first ids)) "selected fn at position 0")
          (is (= (:id c) (last ids)) "shared root is deepest → last")
          (is (= 4 (count ids)) "root appears once — diamond deduped, not twice")
          (is (= #{(:id leaf) (:id a) (:id b) (:id c)} (set ids))
              "every ancestor reachable through the closure")
          (is (= #{(:id leaf) (:id a) (:id b) (:id c)} (set (keys fn-map)))
              "each ancestor row cached for downstream :name reads")
          (is (= (:name c) (:name (get fn-map (:id c))))
              "cached row carries the real fields (batched read populated it)"))
        (finally (sp/close storage))))))


;; ============================================================================
;; nav-typed sequence helpers — per-position type walk
;; ============================================================================

(deftest nav-descend-test
  (testing "a record field is followed by its keyword key"
    (is (= :int (nav-descend {:a :int :b :text} :a))))
  (testing "an unknown / nil key into a record yields :any"
    (is (= :any (nav-descend {:a :int} :missing)))
    (is (= :any (nav-descend {:a :int} nil))))
  (testing "a list descends to its element type for any key"
    (is (= :int (nav-descend [:list :int] 0))))
  (testing "a bare :sequence descends to :any (untyped element)"
    (is (= :any (nav-descend :sequence :k))))
  (testing "jsonb / any pass through; a scalar dead-ends"
    (is (= :jsonb (nav-descend :jsonb :k)))
    (is (nil? (nav-descend :int :k)))))


(deftest nav-key-type-test
  (testing "a record yields a closed keyword-enum of its (sorted) fields"
    (is (= [:refine :keyword [:in [:a :b]]]
           (nav-key-type {:b :text :a :int}))))
  (testing "an open map keys by free keyword, a list / sequence by int"
    (is (= :keyword (nav-key-type :jsonb)))
    (is (= :int (nav-key-type [:list :int])))
    (is (= :int (nav-key-type :sequence))))
  (testing "a scalar has no valid key"
    (is (nil? (nav-key-type :int)))))


(deftest item-key-test
  (testing "a keyword-valued item contributes its keyword as the nav key"
    (is (= :name (item-key {:value :name}))))
  (testing "a ref item is a dynamic segment — it has no static key"
    (is (nil? (item-key {:value :name :ref-fn-id (random-uuid)}))))
  (testing "a non-keyword literal is a dynamic segment"
    (is (nil? (item-key {:value "name"})))
    (is (nil? (item-key {:value 0})))))


(defn- literal!
  [storage owner field value]
  (setup/create-input! storage owner [field] {:expression-kind "value" :value-present true :value value}))


(defn- list!
  [storage owner field values]
  (let [origin (builder/origin owner field)
        form [:list-builder {:tail :closed :items (mapv #(vector :value %) values)}]
        fragment (merge origin (builder/parse-fragment (:binding-id origin) form {} owner))
        records (lists/materialize-chain [fragment] {:type [:list :any] :type-id (ids/primitive-fn-id :sequence)} {})]
    (binding [access/*package-input-types* (into {} (keep #(when (:input-type-fn-id %) [(:id %) (:input-type-fn-id %)])) records)]
      (composition/write-records! storage (remove #(= :input-binding (:kind %)) records) {}))
    (doseq [{:keys [fn-id id] :as row} records :when (= :input-binding (:kind row))]
      (access/with-binding-write fn-id id #(sp/create-entity storage :input-binding (dissoc row :kind))))
    (into [{:id (:binding-id fragment)}] (:items fragment))))


(deftest nav-item-type-test
  (let [storage (setup/create-test-storage)]
    (try
      (let [slot (setup/create-slot! storage "path" :sequence)
            fr   (setup/create-base-fn! storage "nav-owner")
            [bnd i0 i1] (list! storage (:id fr) (:id slot) [:user :name])
            nav  {:user {:name :text :age :int}}]
        (testing "the first segment keys into the root structure"
          (is (= [:refine :keyword [:in [:user]]]
                 (nav-item-type storage (:id bnd) (:id i0) nav))))
        (testing "a later segment keys into the structure the prefix reached"
          (is (= [:refine :keyword [:in [:age :name]]]
                 (nav-item-type storage (:id bnd) (:id i1) nav))))
        (testing "an item-id past the end walks the full prefix — a scalar
                  path has no further key"
          (is (nil? (nav-item-type storage (:id bnd) (random-uuid) nav))))
        (testing "a nil binding-id resolves to nil"
          (is (nil? (nav-item-type storage nil (:id i0) nav)))))
      (finally (sp/close storage)))))


;; ============================================================================
;; current-value — the literal bound at the edit site
;; ============================================================================

(deftest current-value-test
  (let [storage (setup/create-test-storage)]
    (try
      (testing "with a binding-id, reads the literal on the binding row"
        (let [slot (setup/create-slot! storage "cv1" :int)
              fr   (setup/create-base-fn! storage "cv-owner-1")
              b    (literal! storage (:id fr) (:id slot) 42)]
          (is (= 42 (current-value storage {:binding-id (:id b)})))))
      (testing "a list operand belongs to one exact binding"
        (let [slot (setup/create-slot! storage "cv2" :sequence)
              fr   (setup/create-base-fn! storage "cv-owner-2")
              [b it] (list! storage (:id fr) (:id slot) [7])
              other (setup/create-base-fn! storage "cv-owner-3")
              [link item] (list! storage (:id other) (:id slot) [false])]
          (is (false? (current-value storage {:binding-id (:id link) :item-id (:id item)})))
          (is (nil? (current-value storage {:binding-id (:id b) :item-id (:id item)})))
          (is (= 7 (current-value storage {:binding-id (:id b)
                                           :item-id (:id it)})))))
      (testing "an unbound free-arg (no ids) has no current value"
        (is (nil? (current-value storage {}))))
      (finally (sp/close storage)))))


;; ============================================================================
;; resolve-slot-effective-type — storage-backed type resolution
;; ============================================================================

(deftest resolve-slot-effective-type-test
  (let [storage (setup/create-test-storage)]
    (try
      (testing "a primitive-typed slot resolves to its primitive"
        (let [slot (setup/create-slot! storage "n" :int)
              fr   (setup/create-base-fn! storage "owner-1")
              b    (literal! storage (:id fr) (:id slot) 5)]
          (is (= :int (vf/resolve-slot-effective-type
                        storage {:binding-id (:id b)})))))

      (testing "nullable nominal assertions retain the checked refinement"
        (let [slot (setup/create-slot! storage "item" :any)
              owner (setup/create-base-fn! storage "optional-item")
              constraint [:matches "^test.*"]
              target (sp/create-entity storage :fn {:name "label" :parent-ids []
                                                    :base-fn-id (get setup/primitive-fn-ids :text)
                                                    :constraint constraint})
              shape [:union :null :example/label]
              row (records/nullable-assertion-row shape)
              policy (sp/create-entity storage :fn (-> row (dissoc :kind)
                                                       (assoc-in [:constraint 2] [:graphden.input/nominal (str (:id target))])))
              binding (setup/create-input! storage (:id owner) [(:id slot)]
                                           {:expression-kind "value" :value-present true :value nil
                                            :type-override-fn-id (:id policy)})]
          (is (= [:union :null [:refine :text constraint]]
                 (vf/resolve-slot-effective-type storage {:binding-id (:id binding)})))))
      (testing "an explicit type-override pin wins over the slot's type"
        (let [slot (setup/create-slot! storage "n2" :int)
              fr   (setup/create-base-fn! storage "owner-2")
              b    (setup/create-input! storage (:id fr) [(:id slot)]
                                        {:expression-kind "value" :value-present true :value 5
                                         :type-override-fn-id
                                         (get setup/primitive-fn-ids :text)})]
          (is (= :text (vf/resolve-slot-effective-type
                         storage {:binding-id (:id b)})))))

      (testing "an unbound fn+slot resolves via the slot's declared type"
        (let [slot (setup/create-slot! storage "n3" :bool)
              fr   (setup/create-base-fn! storage "owner-3")]
          (is (= :bool (vf/resolve-slot-effective-type
                         storage {:fn-id (:id fr) :slot-id (:id slot)})))))

      (testing "a bound descendant retains its parent's explicit type pin"
        (let [slot (setup/create-slot! storage "inherited-value" :any)
              parent (setup/create-base-fn! storage "pinned-parent")
              child (sp/create-entity storage :fn
                                      {:name "pinned-child" :parent-ids [(:id parent)]})
              _ (setup/create-input! storage (:id parent) [(:id slot)]
                                     {:value-present false
                                      :type-override-fn-id (get setup/primitive-fn-ids :text)})
              binding (literal! storage (:id child) (:id slot) "hello")]
          (is (= :text (vf/resolve-slot-effective-type storage {:binding-id (:id binding)})))
          (let [provenance (vf/slot-type-provenance storage {:binding-id (:id binding)})]
            (is (= :override (:winner provenance)))
            (is (= (:id parent) (get-in provenance [:tiers 0 :source :fn-id]))))
          (let [pin! (fn [id]
                       (access/with-binding-write (:id child) (:id binding)
                                                  #(sp/update-entity storage :input-binding (:id binding) {:type-override-fn-id id})))]
            (pin! (get setup/primitive-fn-ids :int))
            (is (= :int (vf/resolve-slot-effective-type storage {:binding-id (:id binding)})))
            (pin! nil))
          (is (= :text (vf/resolve-slot-effective-type storage {:binding-id (:id binding)})))))

      (testing "a list-item resolves to the list's element type"
        (let [list-fn (sp/create-entity storage :fn
                                        {:name "int-list"
                                         :element-fn-id (get setup/primitive-fn-ids :int)})
              slot    (setup/create-slot! storage "items" (:id list-fn))
              fr      (setup/create-base-fn! storage "owner-4")
              b       (literal! storage (:id fr) (:id slot) [])]
          (is (= :int (vf/resolve-slot-effective-type
                        storage {:binding-id (:id b)
                                 :item-id (random-uuid)})))))

      (testing "a list-item under a slot that degraded to bare :sequence
                falls back to the rich-types registry's declared arg
                element type (the hiccup :children case)"
        (let [slot (setup/create-slot! storage "children" :sequence)
              fr   (setup/create-base-fn! storage "owner-5")
              _    (registry/record-rich-types-raw!
                     :owner-5 {:return :any
                               :args {:children [:list :hiccup-node]}
                               :effects #{}})
              [b] (list! storage (:id fr) (:id slot) [])]
          (binding [types/*type-aliases-override* (atom {})]
            (let [resolve-item #(vf/resolve-slot-effective-type storage {:binding-id (:id b) :item-id (random-uuid)})]
              (is (= :hiccup-node (resolve-item)) "Preserve an unregistered element alias")
              (types/register-type-alias! :hiccup-node [:union :text [:list :any]])
              (is (= [:union :text [:list :any]] (resolve-item)) "Resolve a registered element alias")))))
      (finally (sp/close storage)))))


(deftest resolve-slot-effective-type-identity-keyed-test
  ;; Regression: tier-2 (backward-unified slot-types) must
  ;; be keyed by fn IDENTITY, not by name — a leftover same-named fn
  ;; (e.g. from a deleted tutorial-branch run) used to dictate another
  ;; fn's value-form shape through the name-keyed registry lookup.
  (let [storage (setup/create-test-storage)]
    (try
      (let [slot     (setup/create-slot! storage "value" :any)
            stale-id (random-uuid)
            _        (registry/record-rich-types-raw!
                       stale-id :dup-owner
                       {:return {:body :text :status :int}
                        :args {}
                        :slot-types {:value {:body :text :status :int}}
                        :effects #{}})
            fresh    (sp/create-entity
                       storage :fn
                       {:id (random-uuid)
                        :name "dup-owner"
                        :return-type-fn-id (get setup/primitive-fn-ids :any)})]
        (testing "a same-named OTHER fn's recorded slot-types don't leak in"
          (is (= :any (vf/resolve-slot-effective-type
                        storage {:fn-id (:id fresh) :slot-id (:id slot)}))
              "tier-2 skipped (no id-keyed entry) — falls to the declared
               slot type instead of the stale fn's record shape"))
        (testing "the fn's OWN recorded slot-types still apply on id match"
          (registry/record-rich-types-raw!
            (:id fresh) :dup-owner
            {:return :any
             :args {}
             :slot-types {:value {:body :text :status :int}}
             :effects #{}})
          (is (= {:body :text :status :int}
                 (vf/resolve-slot-effective-type
                   storage {:fn-id (:id fresh) :slot-id (:id slot)})))))
      (finally (sp/close storage)))))


;; ============================================================================
;; Registry parsing, driven
;; against a minimal in-storage forms package.
;; ============================================================================

(deftest registry-pairs-test
  ((harness/exec-fixture (str (ns-name *ns*)) ["core"])
   (fn []
     (let [ctx harness/*context*
           rows [["text" "_form-text"] ["int" "_form-number"]
                 ["numeric" "_form-number"] ["any" "_form-json"]]
           structural [["text" "_form-text"] [["secret" "any"] "_form-secret-binding"]]]
       (testing "a missing registry leaves the default form available"
         (is (= [] (registry-pairs ctx))))
       (setup/sync-and-invalidate!
         ctx harness/*storage*
         [{:name :_value-form-registry :parent :const :bind {:value [:value rows]}}
          {:name :other-forms :parent :const :bind {:value [:value structural]}}])
       (testing "stored declarations resolve type names through the presentation executor"
         (is (= [[:text "_form-text"] [:int "_form-number"]
                 [:numeric "_form-number"] [:any "_form-json"]]
                (registry-pairs ctx))))
       (testing "structural keys survive a JSONB round trip in a separately named registry"
         (is (= [[:text "_form-text"] [[:secret :any] "_form-secret-binding"]]
                (registry-pairs ctx "other-forms"))))))))


(deftest resolve-slot-effective-type-degraded-marker-test
  ;; A `[:secret :text]` arg is stored on the slot row as its inner
  ;; `:text` (a marker is not a type-fn). The value-form must still
  ;; dispatch the secret-binding widget for a CHILD of the declaring
  ;; fn — the closest ancestor's rich `:args` entry is the type the
  ;; checker enforces; the row is its degraded projection.
  (let [storage (setup/create-test-storage)]
    (try
      (let [slot  (setup/create-slot! storage "password" :text)
            base  (setup/create-base-fn! storage (str "vf-sec-base-" (random-uuid)))
            _     (setup/attach-slot! storage (:id base) (:id slot) 0)
            _     (registry/record-rich-types-raw!
                    (:id base) (keyword (:name base))
                    {:return :int
                     :args {:password [:secret :text] :sql :text}
                     :effects #{}})
            child (sp/create-entity storage :fn {:name (str "vf-sec-child-" (random-uuid))
                                                 :parent-ids [(:id base)]})]
        (testing "the child's free :password edits as the declared marker type"
          (is (= [:secret :text]
                 (vf/resolve-slot-effective-type storage {:fn-id (:id child) :slot-id (:id slot)}))))
        (testing "…and so does the declaring fn's own slot"
          (is (= [:secret :text]
                 (vf/resolve-slot-effective-type storage {:fn-id (:id base) :slot-id (:id slot)}))))
        (testing "a row that is NOT a projection of the declared type keeps winning"
          (let [other (setup/create-slot! storage "sql" :int)]
            (setup/attach-slot! storage (:id base) (:id other) 1)
            (is (= :int (vf/resolve-slot-effective-type storage {:fn-id (:id child) :slot-id (:id other)}))
                ":int is not what :text degrades to — the row's own type stands")))
        (testing "only a MARKER promotes — a list declaration keeps the row's :sequence for the whole-slot form"
          (let [items (setup/create-slot! storage "items" :sequence)]
            (setup/attach-slot! storage (:id base) (:id items) 2)
            (registry/record-rich-types-raw!
              (:id base) (keyword (:name base))
              {:return :int
               :args {:password [:secret :text] :sql :text :items [:list :text]}
               :effects #{}})
            (is (= :sequence (vf/resolve-slot-effective-type storage {:fn-id (:id child) :slot-id (:id items)}))
                "the list form readers type into stays; the element rule lives in the item path")))
        (testing "provenance's slot tier reads the marker too"
          (let [prov (vf/slot-type-provenance storage {:fn-id (:id child) :slot-id (:id slot)})
                slot-tier (some #(when (= :slot (:key %)) %) (:tiers prov))]
            (is (= :slot (:winner prov)))
            (is (= [:secret :text] (:type slot-tier))))))
      (finally (sp/close storage)))))
