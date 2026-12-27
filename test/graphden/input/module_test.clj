(ns graphden.input.module-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.core :as input]
    [graphden.input.list-records :as list-records]
    [graphden.input.migration :as migration]
    [graphden.input.module :as module]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as records]))


(defn- field-id
  [name]
  (ids/fn-id "fixture.fields" name))


(def ^:private contract
  {:type :fixture/input
   :fields [{:id (field-id :options) :name :options :type {:record {:flag :bool :data :jsonb}}
             :required false
             :fields [{:id (field-id :flag) :name :flag :type :bool}
                      {:id (field-id :data) :name :data :type :jsonb}]}
            {:id (field-id :value) :name :value :type :int}
            {:id (field-id :hof) :name :hof :type [:fn {:x :int} :int]}
            {:id (field-id :fnref) :name :fnref :type :fn-ref}]})


(defn- context-for
  [{module-namespace :namespace :keys [name type]}]
  (let [owner (ids/fn-id module-namespace name)
        input-id (ids/fn-id "fixture" :input)
        common {:fn-id owner :origin-ledger {:source-owner owner}}]
    (if type
      (assoc common :declaration-records [{:kind :fn :id owner :type type}])
      (merge common
             {:scope [owner []] :input-type-id input-id :contract contract
              :name->id {:leaf (ids/fn-id module-namespace :leaf)
                         :other/leaf (ids/fn-id "other" :leaf)}
              :binding-id (fn [scope path] (ids/uuid-v5 owner (pr-str [scope path])))
              :declaration-records [{:kind :fn :id owner :input-type-fn-id input-id}]}))))


(defn- source-module
  [definition]
  {:input-format 2 :namespace "fixture" :description "Module documentation"
   :fns [(merge {:name :main :parent :fixture/base} definition)]})


(defn- parse
  [source]
  (module/parse-module-v2 source {:context-for context-for}))


(defn- error-code
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(deftest partial-bindings-retain-rich-declarations-and-origins
  (let [declaration {:options {:type {:record {:flag :bool :data :jsonb}}
                               :required false :description "Options" :value {:flag true}}}
        source (source-module {:input declaration :description "Authored metadata"
                               :bind {:options {:flag false :data [:value nil]}
                                      :value [:ref :leaf] :hof [:ref :leaf] :fnref [:ref :leaf]}})
        parsed (parse source)
        definition (first (:definitions parsed))
        rows (:bindings definition)
        emitted (module/emit-module-v2 parsed {:context-for context-for})]
    (is (= declaration (get-in emitted [:fns 0 :input])))
    (is (= "Authored metadata" (get-in emitted [:fns 0 :description])))
    (is (= "Module documentation" (:description emitted)))
    (is (= 5 (count rows)))
    (is (= #{false nil} (set (map :value (filter :value-present rows)))))
    (is (= 3 (count (filter #(= "ref" (:expression-kind %)) rows)))
        "value/HOF/fn-ref leaves retain ordinary refs; reader never selects dispatch")
    (is (every? #(= (ids/fn-id "fixture" :leaf) (:ref-fn-id %))
                (filter #(= "ref" (:expression-kind %)) rows)))
    (is (= (:records parsed) (:records (parse emitted))))
    (is (= (:origin-ledger definition) (get-in (parse emitted) [:definitions 0 :origin-ledger])))
    (is (= (first (:fns source)) (:source definition)))))


(deftest literal-payloads-are-atomic-and-scalars-are-literal
  (doseq [payload [nil false {:ref :leaf :value 42 :configure {:x true}} [:ref :leaf]]]
    (let [parsed (parse (source-module {:bind [:value payload]}))
          row (first (get-in parsed [:definitions 0 :bindings]))]
      (is (= [] (:target-path row)))
      (is (true? (:value-present row)))
      (is (= payload (:value row)))
      (is (= [:value payload]
             (get-in (module/emit-module-v2 parsed {:context-for context-for}) [:fns 0 :bind])))))
  (let [row (first (get-in (parse (source-module {:bind {:value :leaf}})) [:definitions 0 :bindings]))]
    (is (= "value" (:expression-kind row)))
    (is (= :leaf (:value row)))))


(deftest declared-defaults-and-missing-required-input-do-not-create-bindings
  (let [source (source-module {:input {:value {:type :int :value 42 :required false}}})
        parsed (parse source)
        {input-contract :contract :keys [binding-state fn-id bindings]} (first (:definitions parsed))]
    (is (empty? bindings))
    (is (seq (:missing (input/remaining-input input-contract binding-state [fn-id []]))))
    (is (= source (module/emit-module-v2 parsed {:context-for context-for}))))
  (let [parsed (parse (source-module {:bind {}}))]
    (is (empty? (get-in parsed [:definitions 0 :bindings])))))


(deftest type-only-definitions-preserve-source
  (let [source {:input-format 2 :fns [{:name :record :type {:x :int} :description "Rich type"}]}
        parsed (parse source)]
    (is (= source (module/emit-module-v2 parsed {:context-for context-for})))
    (is (= 1 (count (:records parsed))))
    (is (not (contains? (first (:definitions parsed)) :contract)))))


(deftest frozen-reference-context-is-namespace-specific
  (doseq [module-namespace ["left" "right" nil]]
    (let [source (assoc (source-module {:bind {:value [:ref :leaf] :hof [:ref :other/leaf]}})
                        :namespace module-namespace)
          rows (get-in (parse source) [:definitions 0 :bindings])]
      (is (= #{(ids/fn-id module-namespace :leaf) (ids/fn-id "other" :leaf)} (set (map :ref-fn-id rows))))))
  (is (= :invalid-input-context
         (error-code #(module/parse-module-v2 (source-module {})
                                              {:context-for (fn [definition]
                                                              (assoc (context-for definition)
                                                                     :name->id {:leaf :ambiguous}))}))))
  (is (= :unresolved-ref (error-code #(parse (source-module {:bind {:value [:ref :missing]}}))))))


(deftest reject-format-and-source-errors-before-context-callback
  (let [calls (atom 0)
        options {:context-for (fn [_] (swap! calls inc))}]
    (doseq [source [(dissoc (source-module {}) :input-format)
                    (assoc (source-module {}) :input-format 1)
                    (assoc (source-module {}) :input-format 3)
                    (source-module {:args {}})
                    (source-module {:configure {[:value] {:unsupported true}}})
                    (source-module {:namespace "wrong"})
                    {:input-format 2 :fns [{:name :x} {:name :x}]}
                    {:input-format 2 :fns [{:name :x :type {:a :int} :bind {}}]}]]
      (is (some? (error-code #(module/parse-module-v2 source options)))))
    (is (zero? @calls))))


(deftest configuration-validates-the-owned-path-and-named-type-before-emitting-a-row
  (let [configured (source-module {:bind {:value false} :configure {[:value] {:type :bool}}})
        parse-with (fn [document resolver]
                     (module/parse-module-v2 document {:context-for #(assoc (context-for %) :resolve-config-type resolver)}))
        resolver (fn [type] {:type type :type-override-fn-id (ids/primitive-fn-id type)})]
    (is (= (ids/primitive-fn-id :bool) (get-in (parse-with configured resolver) [:definitions 0 :bindings 0 :type-override-fn-id])))
    (is (= :configuration-type-resolver-required (error-code #(parse configured))))
    (is (= :unresolved-configuration-type (error-code #(parse-with configured (constantly {})))))
    (is (= :configuration-requires-bound-field
           (error-code #(parse-with (update-in configured [:fns 0] dissoc :bind) resolver))))
    (is (= :unsupported-field-configuration
           (error-code #(parse-with (assoc-in configured [:fns 0 :configure] {[:options :flag] {:type :bool}})
                                    resolver))))))


(deftest reject-drifted-and-incomplete-contexts
  (doseq [[change expected]
          [[(constantly nil) :invalid-definition-context]
           [#(assoc % :fn-id (random-uuid)) :invalid-definition-context]
           [#(assoc % :scope [(random-uuid) []]) :invalid-definition-context]
           [#(assoc % :input-type-id (random-uuid)) :invalid-input-context]
           [#(assoc % :declaration-records []) :missing-owner-declaration]
           [#(assoc-in % [:declaration-records 0 :id] "not-uuid") :invalid-declaration-record]
           [#(assoc-in % [:contract :fields 0 :state] :free) :residual-contract-forbidden]
           [#(update-in % [:contract :fields] conj (first (:fields contract))) :duplicate-field]
           [#(assoc % :binding-id (constantly "not-uuid")) :invalid-owner]]]
    (is (= expected
           (error-code #(module/parse-module-v2 (source-module {:bind {:value 1}})
                                                {:context-for (comp change context-for)})))))
  (let [source (update (source-module {}) :fns conj {:name :late})
        original source]
    (is (= :invalid-definition-context
           (error-code #(module/parse-module-v2 source
                                                {:context-for (fn [definition]
                                                                (when-not (= :late (:name definition))
                                                                  (context-for definition)))}))))
    (is (= original source) "No mutation or partial result escapes a failed module")))


(deftest export-rechecks-origin-and-context-drift
  (let [parsed (parse (source-module {:bind {:value 1}}))]
    (is (= :export-origin-drift
           (error-code #(module/emit-module-v2 parsed
                                               {:context-for (fn [definition]
                                                               (assoc (context-for definition)
                                                                      :binding-id (fn [_ _] (random-uuid))))}))))
    (is (= :export-context-drift
           (error-code #(module/emit-module-v2 parsed
                                               {:context-for (fn [definition]
                                                               (assoc (context-for definition)
                                                                      :origin-ledger {:changed true}))}))))))


(deftest forward-refs-use-frozen-context-without-installing-earlier-definitions
  (let [source (update (source-module {:bind {:value [:ref :later]}}) :fns conj {:name :later :bind {}})
        calls (atom [])
        options {:context-for (fn [definition]
                                (swap! calls conj (:name definition))
                                (assoc-in (context-for definition) [:name->id :later]
                                          (ids/fn-id "fixture" :later)))}
        parsed (module/parse-module-v2 source options)]
    (is (= [:main :later] @calls))
    (is (= (ids/fn-id "fixture" :later)
           (get-in parsed [:definitions 0 :bindings 0 :ref-fn-id])))
    (is (empty? (get-in parsed [:definitions 1 :bindings])))))


(deftest reused-origin-identities-cannot-hide-distinct-bindings
  (let [origin (random-uuid)
        options {:context-for (fn [definition]
                                (assoc (context-for definition) :binding-id (fn [_ _] origin)))}]
    (is (= :binding-identity-conflict
           (error-code #(module/parse-module-v2 (source-module {:bind {:value 1 :hof 1}}) options))))
    (is (= :conflicting-record-identity
           (error-code #(module/parse-module-v2
                          (update (source-module {:bind {:value 1}}) :fns conj
                                  {:name :other :bind {:value 1}})
                          options))))))


(deftest fresh-inline-source-keeps-own-identity-through-export
  (let [source (source-module {:bind {:value [:ref {:parent :other/leaf}]}})
        options {:context-for context-for
                 :normalize-inline-parent (fn [ns-id parent]
                                            (when (= ["fixture" :other/leaf] [ns-id parent]) :leaf))}
        parsed (module/parse-module-v2 source options)
        path [(field-id :value)]
        child (get-in parsed [:definitions 0 :inline-definitions path])
        child-id (:fn-id child)
        parent (first (:definitions parsed))]
    (is (uuid? child-id))
    (is (= child-id (:ref-fn-id (first (:bindings parent)))))
    (is (some #(= child-id (:id %)) (:records parsed)))
    (is (= source (module/emit-module-v2 parsed options)))
    (is (= :inline-parent-resolver-required (error-code #(parse source))))
    (is (= :unresolved-inline-parent
           (error-code #(module/parse-module-v2 (assoc-in source [:fns 0 :bind :value 1 :parent] :unknown)
                                                options))))
    (is (= :unsupported-inline-declaration
           (error-code #(module/parse-module-v2 (assoc-in source [:fns 0 :bind :value 1 :bind] []) options))))
    (is (= :duplicate-definition
           (error-code #(module/parse-module-v2 (update source :fns conj (:source child)) options))))
    (is (= :export-origin-drift
           (error-code #(module/emit-module-v2
                          (assoc-in parsed [:definitions 0 :inline-definitions path :origin-ledger] {}) options))))))


(deftest inline-identity-preserves-explicit-value-and-reference-forms
  (let [options {:context-for context-for
                 :normalize-inline-parent (fn [_ ref] (get {:fixture/base :base :leaf :leaf} ref))}
        read-form (fn [value]
                    (let [body {:parent :fixture/base :bind {:value value}}
                          source (source-module {:bind {:hof [:ref body]}})
                          parsed (module/parse-module-v2 source options)]
                      (is (= source (module/emit-module-v2 parsed options)))
                      (first (vals (get-in parsed [:definitions 0 :inline-definitions])))))
        bare (read-form false)
        wrapped (read-form [:value false])
        reference (read-form [:ref :leaf])
        data (read-form [:value :leaf])]
    (is (apply distinct? (map :fn-id [bare wrapped reference data])))
    (is (= false (get-in bare [:bindings 0 :value]) (get-in wrapped [:bindings 0 :value])))
    (is (= (ids/fn-id "fixture" :leaf) (get-in reference [:bindings 0 :ref-fn-id])))
    (is (= :leaf (get-in data [:bindings 0 :value])))
    (doseq [[value code] [[:leaf :inline-binding-origin-mismatch] [[:ref :missing] :unresolved-inline-reference]]]
      (is (= code (error-code #(read-form value)))))))


(deftest list-uses-recover-from-the-combined-records-of-a-v2-module
  (let [list-slot (ids/slot-id (ids/fn-id "fixture" :base) :items)
        field {:id list-slot :name :items :type :sequence :type-id (ids/primitive-fn-id :sequence)}
        context (fn [source]
                  (let [ctx (context-for source)]
                    (assoc ctx :contract {:type {:items :sequence} :fields [field]}
                           :binding-id (fn [[owner _] [slot]] (ids/binding-id owner slot))
                           :list-history {[list-slot] []})))
        definition (fn [name value]
                     {:name name :parent :fixture/base
                      :bind {:items [:list-builder {:items [[:value value]] :tail :open}]}})
        module {:namespace "fixture" :input-format 2 :fns [(definition :left 1) (definition :right 2)]}
        {:keys [definitions records]} (module/parse-module-v2 module {:context-for context})
        [left right] definitions
        recover #(list-records/recover-use [%1] list-slot (select-keys field [:type :type-id]) {} %2)
        left-trace (get-in left [:list-builders [list-slot]])
        edge (first (:bindings left-trace))
        overlay (assoc edge :id (ids/fn-id "fixture" :extra) :scope-path [(:id edge)]
                       :target-path [(get-in left-trace [:fragments 0 :tail-id])])]
    (is (= [1] (mapv :value (get-in (recover (:fn-id left) records) [:fragments 0 :items]))))
    (is (= [2] (mapv :value (get-in (recover (:fn-id right) records) [:fragments 0 :items]))))
    (is (= :list-declaration-mismatch (error-code #(recover (:fn-id left) (conj records overlay)))))
    (is (= [2] (mapv :value (get-in (recover (:fn-id right) (conj records overlay)) [:fragments 0 :items]))))
    (is (= :list-declaration-mismatch
           (error-code #(recover (:fn-id left) (remove (fn [row] (= (:id edge) (:id row))) records)))))))


(deftest scoped-inline-reference-uses-the-entire-binding-path
  (let [namespace-id "fixture"
        owner (ids/fn-id namespace-id :main)
        parent (ids/fn-id namespace-id :base)
        root-slot (field-id :value)
        remote-fn (ids/fn-id namespace-id :leaf)
        remote-slot (ids/slot-id remote-fn :remote)
        edge (ids/binding-id owner root-slot)
        body {:parent :fixture/base :bind {:value [:value 42]}}
        inline (records/inline-declaration body [:main [:value :remote]] namespace-id)
        inline-id (ids/fn-id namespace-id (:name inline))
        path [:value :remote]
        row {:kind :input-binding :id (ids/binding-id owner remote-slot) :fn-id owner
             :scope-path [edge] :target-path [remote-slot]
             :expression-kind "ref" :ref-fn-id inline-id :value-present false}
        certificate {:public-path path :snapshot-id (random-uuid)
                     :address [[owner [edge]] [remote-slot]] :edges [{:from [[owner []] [root-slot]]
                                                                      :name :value :origin-fn-id owner
                                                                      :target-fn-id remote-fn :binding-id edge}]
                     :field-owner remote-fn :owner-parents [parent] :row row}
        context (fn [{:keys [name] :as source}]
                  (let [ctx (context-for source)]
                    (cond-> (assoc ctx :binding-id (fn [[id] [slot]] (ids/binding-id id slot)))
                      (= :main name) (-> (assoc-in [:declaration-records 0 :parent-ids] [parent])
                                         (assoc :scoped-inputs {path certificate})))))
        options {:context-for context :normalize-inline-parent (fn [_ ref] ref)}
        source (source-module {:bind {:value [:ref :leaf] path [:ref body]}})
        parsed (module/parse-module-v2 source options)
        [root] (:definitions parsed)]
    (is (= inline-id (get-in root [:inline-definitions [remote-slot] :fn-id])))
    (is (= row (get-in root [:scoped-inputs path :row])))
    (is (= [:ref body] (get-in (module/emit-module-v2 parsed options) [:fns 0 :bind path])))
    (is (= :scoped-inline-origin-mismatch
           (error-code #(module/parse-module-v2 (assoc-in source [:fns 0 :bind path 1 :bind :value] [:value 43])
                                                options))))
    (is (= :unsupported-scoped-inline-declaration
           (error-code #(module/parse-module-v2 source (assoc options :context-for context-for)))))))


(deftest a-scoped-default-round-trips-with-an-unoccupied-reader
  (let [owner (ids/fn-id "fixture" :main)
        parent (ids/fn-id "fixture" :base)
        target (ids/fn-id "fixture" :leaf)
        slot (field-id :value)
        edge (ids/binding-id owner slot)
        source-field (ids/slot-id target :source)
        reader-field (ids/slot-id target :reader)
        from [:value :source]
        to [:value :reader]
        configuration {:default [:project from]}
        certificate (fn [path id row]
                      {:public-path path :snapshot-id (random-uuid)
                       :address [[owner [edge]] [id]] :field-owner target :owner-parents [parent]
                       :edges [{:from [[owner []] [slot]] :name :value
                                :origin-fn-id owner :target-fn-id target :binding-id edge}]
                       :row (merge {:kind :input-binding :fn-id owner :scope-path [edge] :target-path [id]} row)})
        source-cert (certificate from source-field {:id (ids/binding-id owner source-field)
                                                    :expression-kind "value" :value-present true :value 42})
        default-cert (assoc (certificate to reader-field
                                         {:id (migration/derived-id :default-projection owner [edge] reader-field)
                                          :expression-kind nil :value-present false
                                          :projection-scope-path [edge] :projection-path [source-field]})
                            :configuration configuration :fallback-origin (get-in source-cert [:row :id]))
        options {:context-for (fn [definition]
                                (-> (context-for definition)
                                    (assoc-in [:declaration-records 0 :parent-ids] [parent])
                                    (assoc :binding-id (fn [[id] [field]] (ids/binding-id id field))
                                           :scoped-inputs {from source-cert to default-cert})))}
        authored (source-module {:bind {:value [:ref :leaf] from [:value 42]}
                                 :configure {to configuration}})
        parsed (module/parse-module-v2 authored options)
        root (first (:definitions parsed))
        emitted (module/emit-module-v2 parsed options)]
    (is (= (:row default-cert) (get-in root [:configurations to :row])))
    (is (not (contains? (rows/state (:bindings root)) (:address default-cert))))
    (is (= authored emitted))
    (doseq [change [#(update-in % [:fns 0 :configure] dissoc to)
                    #(assoc-in % [:fns 0 :configure to :default] [:project to])
                    #(assoc-in % [:fns 0 :bind to] [:value 0])]]
      (is (some? (error-code #(module/parse-module-v2 (change authored) options)))))))


(deftest shared-readers-project-the-effective-value-of-one-overridable-physical-field
  (let [owner (ids/fn-id "fixture" :main)
        parent (ids/fn-id "fixture" :base)
        target (ids/fn-id "fixture" :leaf)
        certificate (fn [[role field :as path] expression]
                      (let [argument (field-id role)
                            edge (ids/binding-id owner argument)
                            id (ids/slot-id target field)]
                        {:public-path path :address [[owner [edge]] [id]] :field-owner target :owner-parents [parent]
                         :snapshot-id owner :edges [{:from [[owner []] [argument]] :name role :origin-fn-id owner
                                                     :target-fn-id target :binding-id edge}]
                         :row (merge {:kind :input-binding :fn-id owner :scope-path [edge] :target-path [id]} expression)}))
        source [:value :source] anchor [:value :reader] copy [:hof :reader] foreign [:value :other]
        original-id (ids/binding-id owner (ids/slot-id target :source))
        producer (certificate source {:id original-id :expression-kind "ref" :value-present false :ref-fn-id target})
        fallback (fn [path]
                   (let [row (:row (certificate path {}))]
                     (assoc (certificate path {:id (migration/derived-id :default-projection owner (:scope-path row) (first (:target-path row)))
                                               :expression-kind nil :value-present false
                                               :projection-scope-path (get-in producer [:row :scope-path])
                                               :projection-path (get-in producer [:row :target-path])})
                            :configuration {:default [:project source]} :fallback-origin original-id)))
        project (fn [default]
                  (let [row (:row (certificate copy {}))]
                    (assoc (certificate copy {:id (migration/derived-id :scoped-ref-read owner (:scope-path row) (first (:target-path row)))
                                              :expression-kind "projection" :value-present false
                                              :projection-scope-path (get-in default [:row :scope-path])
                                              :projection-path (get-in default [:row :target-path])})
                           :shared-source (assoc (select-keys default [:address :public-path]) :default-of original-id)
                           :copy-of original-id)))
        certificates {source producer anchor (fallback anchor) copy (project (fallback anchor))}
        options (fn [proofs]
                  {:context-for (fn [definition]
                                  (-> (context-for definition)
                                      (assoc-in [:declaration-records 0 :parent-ids] [parent])
                                      (assoc :binding-id (fn [[id] [field]] (ids/binding-id id field))
                                             :scoped-inputs proofs)))})
        authored (source-module {:bind {:value [:ref :leaf] :hof [:ref :leaf] source [:ref :leaf] copy [:project anchor]}
                                 :configure {anchor {:default [:project source]}}})
        opts (options certificates)
        parsed (module/parse-module-v2 authored opts)]
    (is (= authored (module/emit-module-v2 parsed opts)))
    (is (= (:records parsed) (:records (module/parse-module-v2 (module/emit-module-v2 parsed opts) opts))))
    (doseq [[proofs changed]
            [[certificates (assoc-in authored [:fns 0 :bind source] [:ref :other/leaf])]
             [certificates (assoc-in authored [:fns 0 :configure anchor :default] [:project copy])]
             [(assoc-in certificates [anchor :fallback-origin] (random-uuid)) authored]
             [(assoc certificates foreign (fallback foreign) copy (project (fallback foreign)))
              (-> authored (assoc-in [:fns 0 :configure foreign] {:default [:project source]})
                  (assoc-in [:fns 0 :bind copy] [:project foreign]))]]]
      (is (= :scoped-origin-mismatch (error-code #(module/parse-module-v2 changed (options proofs))))))))


(deftest nested-inline-v2-retains-each-use-and-literal
  (let [options {:context-for context-for :normalize-inline-parent (fn [_ ref] ref)}
        nested (fn [value] [:ref {:parent :fixture/base :bind {:value [:value value]}}])
        outer (fn [value] [:ref {:parent :fixture/base :bind {:hof (nested value)}}])
        module (fn [value] (source-module {:bind {:value (outer value) :hof (outer value)}}))
        parse-uses (fn [source]
                     (let [parsed (module/parse-module-v2 source options)
                           root (first (:definitions parsed))
                           uses (rest (tree-seq :inline-definitions (comp vals :inline-definitions) root))]
                       (is (= source (module/emit-module-v2 parsed options)))
                       (is (= 4 (count uses)))
                       (is (apply distinct? (map :fn-id uses)))
                       (set (map :fn-id uses))))
        left (parse-uses (module 42))]
    (is (= left (parse-uses (module 42))))
    (is (not= left (parse-uses (module 42.0))))))


(deftest inline-v2-refuses-ambiguous-input-and-identity-hints
  (let [options {:context-for context-for :normalize-inline-parent (fn [_ ref] ref)}]
    (doseq [hint [:args :legacy-forms :legacy-order :legacy-scope-names :legacy-args-order :legacy-scope-copies]]
      (let [body {:parent :fixture/base :bind {:value [:value 4]} hint {}}
            source (source-module {:bind {:hof [:ref body]}})]
        (is (= :unsupported-inline-declaration (error-code #(module/parse-module-v2 source options))))))))
