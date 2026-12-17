(ns ^:serial graphden.input.source-snapshot-test
  "Snapshot proof tests replace shared analysis and named-type readers."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.input.analysis :as analysis]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.legacy-use :as legacy-use]
    [graphden.input.list-builder :as list-builder]
    [graphden.input.list-execution :as list-execution]
    [graphden.input.list-signature :as list-signature]
    [graphden.input.migration :as migration]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-certification :as cert]
    [graphden.input.source-legacy-readers :as legacy-readers]
    [graphden.input.source-named-types :as named-types]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.input.source-scope :as scope]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.sync :as sync]
    [graphden.types.check :as check]
    [graphden.types.check.literals :as literals]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]))


(deftest completed-owner-proofs-do-not-repeat-provenance-analysis
  (let [owner (ids/fn-id "fixture" :owner)
        entry {:identity owner :verification :authored-source-equivalent :legacy {:arguments []}}
        package {:prepared {}}]
    (with-redefs [snapshot/migrate-binding (fn [& _] entry)
                  legacy-readers/owner-witnesses (fn [& _] (throw (ex-info "Unnecessary source traversal" {})))]
      (is (= {:prepared {} :closure-baselines {owner entry}}
             (snapshot/with-migrated-bindings package [owner] {}))))))


(deftest joint-migration-keeps-unexpected-errors-and-unavailable-dependencies
  (let [owner (ids/fn-id "fixture" :owner)
        dependency (ids/fn-id "fixture" :dependency)]
    (doseq [data [{:type :implementation/failed :code :capture-replay-mismatch}
                  {:type :input/source-scope :code :stale-input-surface}
                  {:type :input/source-snapshot :code :unverified-source-declaration :fn-id dependency}]]
      (let [failure (ex-info "Original source failure" data)
            result (with-redefs [snapshot/migrate-binding (fn [& _] (throw failure))
                                 legacy-readers/owner-witnesses (fn [& _] (throw (ex-info "Unexpected retry" {})))]
                     (try (snapshot/with-migrated-bindings {:prepared {}} [owner] {})
                          (catch clojure.lang.ExceptionInfo error error)))]
        (is (identical? failure result))))))


(defn- read-package-edn
  [path]
  (migration-fixture/original-module (str "packages/core/" path)))


(defn- sources
  [module]
  (let [{module-ns :namespace :keys [fns]} (read-package-edn (str module "/fns.edn"))]
    (mapv #(assoc % :namespace module-ns) fns)))


(def ^:private strings
  (filterv #(contains? #{:str-upper :_csv-escape-cell} (:name %)) (sources "strings")))


(def ^:private loaded-bases (delay (:base-fn-defs (loader/load-packages ["core"]))))


(def ^:private roots
  (delay
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
      (let [loaded @loaded-bases]
        (doseq [{ns-id :namespace :keys [name]} (concat strings (filter #(#{:equal? :const :coalesce :assert-some} (:name %)) (sources "logic"))
                                                        (filter #(#{:get :zipmap :vec} (:name %)) (sources "collections"))
                                                        (filter #(#{:str :str-trim :re-find?} (:name %)) (sources "strings"))
                                                        (filter #(#{:shipped-asset :to-json-string :throw} (:name %)) (sources "system"))
                                                        (filter #(contains? #{:deref :cell :sleep :future} (:name %)) (sources "concurrency")))]
          (registry/record-rich-types! (ids/fn-id ns-id name) name (get loaded name)))
        (:by-id @registry/*rich-types-override*)))))


(def ^:private host-id (ids/fn-id "fixture" :format-cell))


(defn- fixture
  [value]
  (let [dep (parse/prepare-module strings {} {})
        host {:namespace "fixture" :name :format-cell :parent :core.strings/_csv-escape-cell
              :args {:value :core.strings/str-upper :string value}}
        prepared (parse/prepare-module [host] (:name->id dep) (:defs-by-name dep))]
    (snapshot/package-index prepared (conj strings host))))


(defn- failure
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (ex-data error))))


(deftest string-predicate-lexical-write-retains-its-original-identity
  (let [native (concat (filter #(#{:str-contains? :str-starts-with? :str-lower} (:name %)) (sources "strings"))
                       (filter #(= :const (:name %)) (sources "logic"))
                       (filter #(= :nullable-text (:name %)) (sources "refinements")))
        owners (mapv #(assoc % :namespace "fixture")
                     [{:name :haystack :parent :const :args {:value "Alpha"}}
                      {:name :needle :parent :const :args {:value "zz"}}
                      {:name :lower-a :parent :str-lower :args {:string :haystack}}
                      {:name :lower-b :parent :str-lower :args {:string :needle}}
                      {:name :contains :parent :str-contains? :args {:string :lower-a :substring :lower-b}}
                      {:name :prefix :parent :str-starts-with? :args {:string :lower-a :prefix :lower-b}}])
        prepared (parse/prepare-module (into owners native) {} {})
        records (group-by :kind (parse/parse-prepared-module prepared))
        graph {:fns (:fn records) :slots (:slot records) :fn-slots (:fn-slot records)
               :bindings (:binding records) :list-items (:binding-list-item records)}
        original (lookups/build-lookups graph)
        stored (ids/slot-id (ids/fn-id "core.strings" :str-lower) :string)]
    (doseq [[name base] [[:contains :str-contains?] [:prefix :str-starts-with?]]
            :let [owner (ids/fn-id "fixture" name) source (ids/fn-id "fixture" :lower-a)
                  target (ids/slot-id (ids/fn-id "core.strings" base) :string)
                  chosen (legacy-use/select-binding original owner)]]
      (is (= stored (:stored-slot chosen)))
      (is (= [(ids/binding-id owner stored) source [target]]
             ((juxt :id :ref-fn-id :target-path) (:binding chosen))))
      (doseq [now-open [source (ids/fn-id "fixture" :lower-b)]
              :let [trimmed (update graph :bindings (fn [rows]
                                                      (remove #(= [now-open stored] ((juxt :fn-id :slot-id) %)) rows)))]]
        (is (nil? (legacy-use/select-binding (lookups/build-lookups trimmed) owner)))))))


(deftest a-verified-record-parent-contributes-fields-to-one-executable-base
  (let [record {:namespace "fixture" :name :ExtraInput :type {:code :uuid}}
        child {:namespace "fixture" :name :upper-with-code :parents [:core.strings/str-upper :ExtraInput]}
        definitions (into [record child] (filter #(= :str-upper (:name %))) strings)
        package (snapshot/package-index (parse/prepare-module definitions {} {}) definitions)
        owner (ids/fn-id "fixture" :upper-with-code)
        record-id (ids/fn-id "fixture" :ExtraInput)
        native-id (ids/fn-id "core.strings" :str-upper)
        {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
        graph (analysis/analyze-effective-input context owner options)]
    (is (= :checked (:status graph)))
    (is (= {:code :uuid} (get-in context [:type-bodies record-id])))
    (is (= (ids/slot-id record-id :code) (get-in graph [:public-input :routes [:code] :origin-field-id])))
    (is (= native-id (get-in options [:implementations owner :base-fn-id])))
    (is (nil? (get-in options [:implementations record-id])))
    (let [{:keys [context options]} (snapshot/freeze-closure package [record-id] @roots)]
      (is (true? (get-in options [:implementations record-id :record-constructor?])))
      (is (= record-id (get-in options [:implementations record-id :base-fn-id])))
      (is (nil? (get-in context [:fns record-id :input-type-fn-id])))
      (is (nil? (get-in context [:fns record-id :return-type-fn-id]))))
    (let [reversed (mapv #(cond-> % (= (:name %) :upper-with-code) (update :parents (comp vec reverse))) definitions)
          reversed-package (snapshot/package-index (parse/prepare-module reversed {} {}) reversed)]
      (is (= :named-record-evidence-required (:code (failure #(snapshot/freeze-closure reversed-package [owner] @roots))))))
    (let [lookup named-types/lookup]
      (with-redefs [named-types/lookup (fn [& args]
                                         (let [resolve-type (apply lookup args)]
                                           (fn [name]
                                             (when-let [entry (resolve-type name)] (assoc entry :id (random-uuid))))))]
        (is (= :named-record-evidence-required (:code (failure #(snapshot/freeze-closure package [owner] @roots)))))))))


(deftest unique-direct-reference-preserves-package-field-and-binding-test
  (let [package (fixture "checked")
        certificate (snapshot/verify-binding package host-id @roots)
        field (ids/slot-id (ids/fn-id "core.strings" :str-upper) :string)
        edge (ids/binding-id host-id (ids/slot-id (ids/fn-id "core.strings" :_csv-escape-cell) :value))]
    (is (= [:value :string] (:public-path certificate)))
    (is (= [[host-id [edge]] [field]] (:address certificate)))
    (is (= (ids/binding-id host-id field) (get-in certificate [:row :id])))
    (is (= "checked" (get-in certificate [:row :value])))))


(deftest unchanged-hiccup-field-annotation-freezes-with-its-rich-collection-type
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})
            shapes/*marker-registry-override* (atom {:secret {:monotone? true :hide-result? true}})]
    (let [declarations (vec (concat (filter #(= :keyword-or-text (:name %)) (sources "refinements"))
                                    (fixtures/declarations "packages/web/html/fns.edn" #{:hiccup-node :hiccup})))
          child {:name :head-annotation :namespace "fixture" :parent :hiccup
                 :args {:children {:as :children :type [:list :hiccup-node] :description "Extra head elements"}}}
          definitions (conj declarations child)
          _ (sync/register-type-aliases! declarations)
          base (get @fixtures/web-base-definitions :hiccup)
          _ (registry/record-rich-types! (ids/fn-id "web.html" :hiccup) :hiccup base)
          signatures (:by-id @registry/*rich-types-override*)
          prepared (parse/prepare-module definitions {} {})
          package (snapshot/package-index prepared definitions)
          owner (ids/fn-id "fixture" :head-annotation)
          field (ids/slot-id (ids/fn-id "web.html" :hiccup) :children)
          binding (ids/binding-id owner field)
          {:keys [context options]} (snapshot/freeze-closure package [owner] signatures)
          graph (analysis/analyze-effective-input context owner options)
          child-field (some #(when (= field (:id %)) %) (get-in graph [:scopes [] :configured-contract :fields]))]
      (is (= :checked (:status graph)) (pr-str (:diagnostics graph)))
      (is (= #{[:value-type :field-read [field]]
               [:value-type :field-read [(ids/slot-id (ids/fn-id "web.html" :hiccup) :attrs)]]}
             (set (map (juxt :kind :trigger :path) (:obligations graph)))))
      (is (= [:list :hiccup-node] (get-in context [:source-binding-types [binding (ids/primitive-fn-id :sequence)]])))
      (is (= [:list (types/resolve-alias :hiccup-node)] (:type child-field)))
      (is (= "Extra head elements" (:description child-field)))
      (is (nil? (get-in context [:bindings binding :expression-kind])))
      (is (not (contains? (get-in graph [:public-input :bindings]) [[owner []] [field]]))))))


(deftest shipped-html-page-forwarding-preserves-operand-and-hiccup-read-types
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})
            shapes/*marker-registry-override* (atom {:secret {:monotone? true :hide-result? true}})]
    (let [core (mapcat sources (:modules (read-package-edn "package.edn")))
          html-module (edn/read-string (slurp (io/resource "packages/web/html/fns.edn")))
          html (mapv #(assoc % :namespace (:namespace html-module)) (:fns html-module))
          definitions (into (vec core) html)
          declared-ids (set (map #(ids/fn-id (:namespace %) (:name %)) definitions))
          _ (sync/register-type-aliases! definitions)
          _ (doseq [[name {fn-ns :namespace :as base}] @fixtures/web-base-definitions
                    :when (contains? declared-ids (ids/fn-id fn-ns name))]
              (registry/record-rich-types! (ids/fn-id fn-ns name) name base))
          prepared (parse/prepare-module definitions {} {})
          rows (group-by :kind (parse/parse-prepared-module prepared))
          lookup (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                         :bindings (:binding rows) :list-items (:binding-list-item rows)})
          ;; The raw child mapper has a scoped callback. Certify it before freezing the page.
          child? #(= :_raw-tag-children (:name %))
          {:keys [package]} (cert/verify-plan prepared (filterv child? html)
                                              {:definitions (remove child? definitions) :legacy-graph lookup}
                                              (:by-id @registry/*rich-types-override*))
          owner (ids/fn-id "web.html" :html-page)
          fields [:title :head :scripts]
          original (some #(when (= :html-page (:name %)) %) html)
          legacy-entry (first (:definitions (source/plan-module [original] prepared)))
          {:keys [proofs entry]} (source/forwarded-fields-baseline prepared legacy-entry fields)
          {:keys [context options]} (snapshot/freeze-closure (assoc-in package [:closure-baselines owner] entry)
                                                             [owner] (:by-id @registry/*rich-types-override*))
          certificates (scope/verify-forwarded-projections context proofs #(analysis/analyze-effective-input %1 %2 options))
          callback (some #(when (= :_hiccup-normalize-attr-key (:name %)) %) html)
          verified-callback (first (:definitions (source/verify-module (source/plan-module [callback] prepared) prepared)))
          source-links (into {} (keep #(when (and (= :slot (:kind %)) (:source-slot-id %))
                                         [(:id %) (:source-slot-id %)]))
                             (get-in legacy-entry [:legacy :records]))]
      (is (= :authored-source-equivalent (:verification entry)) (:blockers entry))
      (is (= (select-keys (:args original) fields) (get-in entry [:proposed :input])))
      (is (= (set fields) (set (map (comp peek :source-path) proofs))))
      (is (every? (comp nil? :target-address) proofs))
      (is (= source-links (into {} (map (juxt :field-id :target-field-id)) proofs)))
      (is (= :authored-source-equivalent (:verification verified-callback)) (:blockers verified-callback))
      (is (= (set fields) (set (map (comp first :source-names) certificates))))
      (doseq [{:keys [source-names address obligations]} certificates
              :when (#{[:head] [:scripts]} source-names)]
        (is (= [[:list (types/resolve-alias :hiccup-node)]]
               (mapv :expected-type (filter #(= address (:address %)) obligations))))))))


(deftest frozen-conditional-rule-does-not-read-an-ambient-predicate
  (let [predicate (random-uuid)
        target (random-uuid)
        nullable [:union :null :text]
        facts {:test {:type :bool :ref predicate}
               :then {:type nullable :ref target} :else {:type :text}}
        base-definitions @fixtures/web-base-definitions]
    (binding [registry/*rich-types-override*
              (atom {:by-name {} :by-id {predicate {:primary-parent :some? :resolved-bindings {:value {:ref target}}}}})
              registry/*per-org-rich-override* (atom {})]
      (let [id (ids/fn-id "core.logic" :if)
            _ (registry/record-rich-types! id :if (get base-definitions :if))
            entry (registry/rich-type-of-id id)
            result (check/infer-input-signature {:fn-id id :root-entry entry :bindings-info facts
                                                 :argument-effects {} :free-arguments #{}
                                                 :signature-view {:by-id {} :by-name {}}
                                                 :declaration {} :static-return nullable})]
        (is (= :text ((:return-type-rule entry) facts nullable)))
        (is (= nullable (:return result)))))))


(deftest generated-list-parameters-retain-frozen-element-variables
  (let [base (some #(when (= :zipmap (:name %)) %) (sources "collections"))
        owner (ids/fn-id "fixture" :directory)
        definitions [base {:namespace "fixture" :name :directory :parent :zipmap
                           :args {:keys {:append [{:value :first} {:value :second}] :closed true}
                                  :vals {:append ["one" 2] :closed true}}}]
        package (snapshot/package-index (parse/prepare-module definitions {} {}) definitions)
        {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
        graph (analysis/analyze-effective-input context owner options)]
    (is (= :checked (:status graph)) (pr-str (:diagnostics graph)))
    (is (empty? (:obligations graph)))
    (is (= {:first :text :second :int} (get-in graph [:scopes [] :signature :return])))))


(deftest collection-returns-retain-the-shapes-erased-by-legacy-storage
  (let [base (some #(when (= :const (:name %)) %) (sources "logic"))
        rows [{:name "Ada"}]
        row-type [:list {:name :text}]]
    (doseq [[return-type value] [[row-type rows] [{:rows row-type} {:rows rows}]]]
      (let [owner (ids/fn-id "fixture" :data)
            definitions [base {:namespace "fixture" :name :data :parent :const
                               :args {:value {:value value}} :return-type return-type}]
            package (snapshot/package-index (parse/prepare-module definitions {} {}) definitions)
            {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
            graph (analysis/analyze-effective-input context owner options)]
        (is (= :checked (:status graph)))
        (is (= return-type (get-in graph [:scopes [] :signature :return])))))))


(deftest callable-returns-retain-their-original-inline-type-declaration
  (let [base (some #(when (= :future (:name %)) %) (sources "concurrency"))
        owner (ids/fn-id "core.concurrency" :future)
        package (snapshot/package-index (parse/prepare-module [base] {} {}) [base])
        {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
        graph (analysis/analyze-effective-input context owner options)
        returned (get-in graph [:scopes [] :signature :return])]
    (is (= :checked (:status graph)))
    (is (types/fn-type? returned))
    (is (= {} (types/fn-args returned)))
    (is (= :null (types/fn-ret returned)))))


(deftest a-source-scalar-marker-retains-the-inner-storage-id
  (is (descriptor/stored-source-type? [:secret :text] (ids/primitive-fn-id :text)))
  (is (descriptor/stored-source-type? [:union :null [:secret :text]] (ids/primitive-fn-id :any)))
  (is (not (descriptor/stored-source-type? [:secret :text] (ids/primitive-fn-id :int))))
  (is (not (descriptor/stored-source-type? [:undeclared-marker :text] (ids/primitive-fn-id :text)))))


(deftest an-unqualified-return-keeps-the-owning-namespaces-type
  (let [base (some #(when (= :const (:name %)) %) (sources "logic"))
        owner (ids/fn-id "fixture" :message)
        local-type (ids/fn-id "fixture" :result)
        definitions [base {:namespace "fixture" :name :result :type {:value :text}}
                     {:namespace "other" :name :result :type {:value :int}}
                     {:namespace "fixture" :name :message :parent :const :return-type :result
                      :args {:value {:value {:value "ok"}}}}]
        prepared (parse/prepare-module definitions {} {})
        package (snapshot/package-index prepared definitions)
        {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
        graph (analysis/analyze-effective-input context owner options)]
    (is (= local-type (get-in context [:fns owner :return-type-fn-id])))
    (is (= {:value :text} (get-in graph [:scopes [] :signature :return])))))


(deftest the-refinement-on-an-inherited-field-is-frozen-by-id
  (let [base (some #(when (= :str-upper (:name %)) %) (sources "strings"))
        constraint [:matches "^[a-z]+"]
        label {:namespace "fixture" :name :label :refine {:base :text :constraint constraint}}
        child {:namespace "fixture" :name :upper-label :parent :str-upper
               :args {:string {:as :string :type :label}}}
        definitions [base label child]
        owner (ids/fn-id "fixture" :upper-label)
        label-id (ids/fn-id "fixture" :label)
        package (snapshot/package-index (parse/prepare-module definitions {} {}) definitions)
        {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
        graph (analysis/analyze-effective-input context owner options)
        [field] (get-in graph [:scopes [] :configured-contract :fields])]
    (is (= :checked (:status graph)))
    (is (= label-id (:type-id field)))
    (is (= [:refine :text constraint] (:type field)))))


(deftest shipped-generic-return-retains-per-use-substitutions-and-legacy-values
  (let [const (some #(when (= :const (:name %)) %) (sources "logic"))
        zipmap-definition (some #(when (= :zipmap (:name %)) %) (sources "collections"))
        number {:namespace "fixture" :name :number :parent :const :args {:value 7}}
        text {:namespace "fixture" :name :text :parent :const :args {:value "seven"}}
        directory {:namespace "fixture" :name :directory :parent :zipmap
                   :args {:keys {:append [{:value :number} {:value :text}] :closed true}
                          :vals {:append [:fixture/number :fixture/text] :closed true}}}
        definitions [const zipmap-definition number text directory]
        prepared (parse/prepare-module definitions {} {})
        package (snapshot/package-index prepared definitions)
        owner (ids/fn-id "fixture" :directory)
        base (ids/fn-id "core.logic" :const)
        {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
        graph (analysis/analyze-effective-input context owner options)
        per-use (into {} (for [[_ scope] (:scopes graph)
                               :when (contains? #{(ids/fn-id "fixture" :number) (ids/fn-id "fixture" :text)} (:fn-id scope))]
                           [(:fn-id scope) (get-in scope [:signature :return])]))
        grouped (group-by :kind (parse/parse-prepared-module prepared))
        env (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
                                    :bindings (:binding grouped) :list-items (:binding-list-item grouped)})
        legacy (eager/compile-all (assoc env :base-fns (registry/compute-base-fns-map @loaded-bases)))]
    (is (= 'a (get-in context [:source-return-types [base (ids/primitive-fn-id :any)]])))
    (is (= :checked (:status graph)) (pr-str (:diagnostics graph)))
    (is (= {(ids/fn-id "fixture" :number) :int (ids/fn-id "fixture" :text) :text} per-use))
    (is (= {:number :int :text :text} (get-in graph [:scopes [] :signature :return])))
    (is (= {:number 7 :text "seven"} ((legacy owner) {} {})))
    (is (= :implementation-signature-required
           (:code (failure #(snapshot/freeze-closure package [owner] (assoc-in @roots [base :return] :any))))))))


(deftest nested-record-union-return-survives-signature-inference
  (let [base (some #(when (= :const (:name %)) %) (sources "logic"))
        ;; A named leaf under an inline record still needs its frozen alias.
        named-type (some #(when (= :nullable-text (:name %)) %) (sources "refinements"))
        rich [:union :null {:groups [:list {:label :nullable-text}]}]
        child {:namespace "fixture" :name :page :parent :const
               :args {:value {:value nil}} :return-type rich}
        definitions [base named-type child]
        package (snapshot/package-index (parse/prepare-module definitions {} {}) definitions)
        owner (ids/fn-id "fixture" :page)
        type-id (ids/primitive-fn-id :any)
        {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
        graph (analysis/analyze-effective-input context owner options)]
    (is (= rich (get-in context [:source-return-types [owner type-id]])))
    (is (= :checked (:status graph)) (pr-str (:diagnostics graph)))
    (is (= (types/make-union [:null {:groups [:list {:label (types/make-union [:null :text])}]}])
           (get-in graph [:scopes [] :signature :return])))))


(deftest shipped-bottom-return-is-frozen-without-executing-the-thrower
  (let [declaration (some #(when (= :throw (:name %)) %) (sources "system"))
        id (ids/fn-id "core.system" :throw)
        package (snapshot/package-index (parse/prepare-module [declaration] {} {}) [declaration])
        {:keys [context options]} (snapshot/freeze-closure package [id] @roots)
        graph (analysis/analyze-effective-input context id options)]
    (is (= :never (get-in context [:source-return-types [id (ids/primitive-fn-id :any)]])))
    (is (= :checked (:status graph)) (pr-str (:diagnostics graph)))
    (is (= :never (get-in graph [:scopes [] :signature :return])))
    (is (= :any (get-in graph [:public-input :routes [:exception] :completion-type])))))


(deftest shipped-nullable-rename-rules-retain-the-legacy-non-null-result
  (let [base (filterv #(= :assert-some (:name %)) (sources "logic"))
        aliases (filterv #(#{:nullable-text :nullable-uuid} (:name %)) (sources "refinements"))
        children (vec (concat (fixtures/declarations "packages/app/lookups/fns.edn" #{:_frbi-id-narrowed})
                              (fixtures/declarations "packages/app/views/fns.edn" #{:_view-filter-nonnull-text})))
        definitions (into (into base aliases) children)
        package (snapshot/package-index (parse/prepare-module definitions {} {}) definitions)
        owners (mapv #(ids/fn-id (:namespace %) (:name %)) children)
        {:keys [context options]} (snapshot/freeze-closure package owners @roots)
        samples {:nullable-uuid (random-uuid) :nullable-text "checked"}
        impl (:impl (get @loaded-bases :assert-some))]
    (doseq [[child owner] (map vector children owners)
            :let [spec (get-in child [:args :value])
                  sample (get samples (:type spec))
                  graph (analysis/analyze-effective-input context owner options)
                  legacy (impl {:value sample} {})]]
      (is (= :checked (:status graph)) (pr-str (:diagnostics graph)))
      (is (= (literals/classify-literal legacy) (get-in graph [:scopes [] :signature :return])))
      (is (= sample legacy))
      (is (empty? (:obligations graph)))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"value is nil"
        ((:impl (get @loaded-bases :assert-some)) {:value nil} {}))))


(deftest shipped-list-pin-retains-uuid-elements-through-metadata-and-inference
  (let [base (filterv #(= :vec (:name %)) (sources "collections"))
        children (vec (fixtures/declarations "packages/app/views/fns.edn" #{:_explorer-uses-all :_explorer-also-all}))
        definitions (into base children)
        package (snapshot/package-index (parse/prepare-module definitions {} {}) definitions)
        owners (mapv #(ids/fn-id (:namespace %) (:name %)) children)
        target (ids/slot-id (ids/fn-id "core.collections" :vec) :coll)
        {:keys [context options]} (snapshot/freeze-closure package owners @roots)
        sample [(random-uuid) (random-uuid)]
        legacy ((:impl (get @loaded-bases :vec)) {:coll sample} {})]
    (is (= sample legacy))
    (doseq [owner owners
            :let [graph (analysis/analyze-effective-input context owner options)
                  binding (ids/binding-id owner target)
                  configured (some #(when (= target (:id %)) %) (get-in graph [:scopes [] :configured-contract :fields]))]]
      (is (= [:list :uuid] (get-in context [:source-binding-types [binding (ids/primitive-fn-id :sequence)]])))
      (is (= :checked (:status graph)) (pr-str (:diagnostics graph)))
      (is (= [:list :uuid] (:type configured)))
      (is (= [:list :uuid] (get-in graph [:scopes [] :signature :return])))
      (is (empty? (:obligations graph)))
      (let [tampered (assoc-in context [:source-binding-types [binding (ids/primitive-fn-id :sequence)]] [:list :text])
            diagnostic (failure #(analysis/analyze-effective-input tampered owner options))]
        (is (= [:input/unresolved-contract :source-annotation-type-mismatch] ((juxt :type :code) diagnostic)))))))


(deftest shipped-coalesce-rule-is-local-and-preserves-nil-and-false
  (let [base (some #(when (= :coalesce (:name %)) %) (sources "logic"))
        cases [[:missing nil 7 :int 7]
               [:present "checked" nil [:union :null :text] "checked"]
               [:falsy false true :bool true]]
        children (mapv (fn [[name value default]]
                         {:namespace "fixture" :name name :parent :coalesce :args {:value value :default default}}) cases)
        definitions (into [base] children)
        package (snapshot/package-index (parse/prepare-module definitions {} {}) definitions)
        owners (mapv #(ids/fn-id "fixture" (:name %)) children)
        {:keys [context options]} (snapshot/freeze-closure package owners @roots)
        {:keys [impl return-type-rule]} (get @loaded-bases :coalesce)]
    (doseq [[[name value default expected-type expected-value] owner] (map vector cases owners)
            :let [graph (analysis/analyze-effective-input context owner options)
                  legacy (impl {:value value :default default} {})
                  legacy-type (return-type-rule {:value {:type (literals/classify-literal value)}
                                                 :default {:type (literals/classify-literal default)}} 'a)]]
      (is (= :checked (:status graph)) (pr-str (:diagnostics graph)))
      (is (= expected-type legacy-type) name)
      (is (= legacy-type (get-in graph [:scopes [] :signature :return])) name)
      (is (= expected-value legacy) name))))


(deftest scoped-bindings-are-certified-together
  (let [declarations (into (filterv #(= :str-trim (:name %)) (sources "strings"))
                           (concat (filter #(= :equal? (:name %)) (sources "logic"))
                                   (filter #(= :to-json-string (:name %)) (sources "system"))))
        host {:namespace "fixture" :name :compare-json :parent :equal?
              :args {:a :str-trim :b :to-json-string :string " \"same\" " :data "same"}}
        owner (ids/fn-id "fixture" :compare-json)
        migrate (fn [definition]
                  (let [originals (conj declarations definition)
                        package (snapshot/package-index (parse/prepare-module originals {} {}) originals)]
                    (snapshot/migrate-binding package owner @roots)))
        result (migrate host)
        rows (get-in result [:v2 :scoped-inputs])]
    (is (= :authored-source-equivalent (:verification result)) (pr-str (:blockers result)))
    (is (= #{[:a :string] [:b :data]} (set (keys rows))))
    (doseq [[path parent field] [[[:a :string] (ids/fn-id "core.strings" :str-trim) :string]
                                 [[:b :data] (ids/fn-id "core.system" :to-json-string) :data]]]
      (is (= (ids/binding-id owner (ids/slot-id parent field)) (get-in rows [path :row :id]))))
    (is (= :types/check-failed
           (:type (failure #(migrate (assoc-in host [:args :string] 7))))))))


(deftest certified-reference-input-is-written-and-read-by-its-public-path
  (let [package (fixture "checked")
        entry (snapshot/migrate-binding package host-id @roots)
        field (ids/slot-id (ids/fn-id "core.strings" :str-upper) :string)
        link (ids/binding-id host-id (ids/slot-id (ids/fn-id "core.strings" :_csv-escape-cell) :value))
        path [:value :string]
        row (some #(when (= [link] (:scope-path %)) %) (get-in entry [:v2 :bindings]))
        reread (fn [change] (first (:definitions (source/verify-module {:definitions [(change entry)]} (:prepared package)))))]
    (is (= :authored-source-equivalent (:verification entry)) (pr-str (:blockers entry)))
    (is (= [:value "checked"] (get-in entry [:proposed :bind path])))
    (is (= (ids/binding-id host-id field) (:id row)))
    (is (= [field] (:target-path row)))
    (is (= :blocked (:status (reread #(assoc-in % [:proposed :bind path] [:value nil])))))
    (is (= :blocked (:status (reread #(assoc-in % [:proposed :bind :value] [:value "other"])))))))


(deftest forwarded-field-is-verified-with-shipped-implementation-signatures
  (let [codec (some #(when (= :to-json-string (:name %)) %) (sources "system"))
        body {:namespace "fixture" :name :body :parent :core.system/to-json-string}
        host {:namespace "fixture" :name :json-field :parent :core.strings/_csv-escape-cell
              :args {:value :body :data {:type :jsonb :description "Forwarded JSON input."}}}
        originals (into strings [codec body host])
        package (snapshot/package-index (parse/prepare-module originals {} {}) originals)
        owner (ids/fn-id "fixture" :json-field)
        migrated (snapshot/migrate-forwarded-field package owner :data @roots)
        path [:value :data]
        certificate (get-in migrated [:v2 :scoped-inputs path])
        local-slot (ids/slot-id owner :data)
        target-slot (ids/slot-id (ids/fn-id "core.system" :to-json-string) :data)]
    (is (= :authored-source-equivalent (:verification migrated)) (:blockers migrated))
    (is (= [:project [:data]] (get-in migrated [:proposed :bind path])))
    (is (= [local-slot] (get-in certificate [:row :projection-path])))
    (is (= [target-slot] (get-in certificate [:row :target-path])))
    (is (= :implementation-signature-required
           (:code (failure #(snapshot/migrate-forwarded-field package owner :data (dissoc @roots (ids/fn-id "core.system" :to-json-string)))))))
    (let [legacy {:namespace "fixture" :fns [(dissoc host :namespace)]}
          staged {:namespace "fixture" :input-format 2 :fns [(dissoc (:proposed migrated) :namespace)]}
          certified (snapshot/with-migrated-forwarding package owner :data @roots)
          replay (snapshot/with-staged-module certified legacy staged)
          {:keys [context]} (snapshot/freeze-closure replay [owner] @roots)
          row (:row certificate)]
      (is (= row (get-in context [:bindings (:id row)])))
      (is (= :unverified-staged-declaration
             (:code (failure #(snapshot/with-staged-module package legacy staged)))))
      (is (= :unverified-staged-declaration
             (:code (failure #(snapshot/with-staged-module certified legacy
                                                           (assoc-in staged [:fns 0 :bind path] [:project [:other]])))))))))


(deftest scoped-path-crosses-two-references-and-an-inherited-declaration
  (let [wrapper {:namespace "fixture" :name :upper :parent :str-upper}
        inner {:namespace "fixture" :name :inner :parent :_csv-escape-cell :args {:value :upper}}
        outer {:namespace "fixture" :name :outer :parent :_csv-escape-cell :args {:value :inner}}
        host {:namespace "fixture" :name :host :parent :outer :args {:string "  checked "}}
        ds (into strings [wrapper inner outer host])
        pkg (snapshot/package-index (parse/prepare-module ds {} {}) ds)
        owner (ids/fn-id "fixture" :host)
        slot (ids/slot-id (ids/fn-id "core.strings" :str-upper) :string)
        source-slot (ids/slot-id (ids/fn-id "core.strings" :_csv-escape-cell) :value)
        uses (mapv #(ids/binding-id (ids/fn-id "fixture" %) source-slot) [:outer :inner])
        rewritten (snapshot/migrate-binding pkg owner @roots)
        [row] (get-in rewritten [:v2 :bindings])
        path [:value :value :string]]
    (is (= :authored-source-equivalent (:verification rewritten)) (pr-str (:blockers rewritten)))
    (is (= [:value "  checked "] (get-in rewritten [:proposed :bind path])))
    (is (= uses (:scope-path row)))
    (let [stale (assoc-in rewritten [:legacy :arguments 0 :scope-certificate :edges 1 :from] [[owner []] [source-slot]])]
      (is (= :blocked (get-in (source/verify-module {:definitions [stale]} (:prepared pkg))
                              [:definitions 0 :status]))))
    (let [other (assoc-in inner [:args :value] :str-upper)
          changed (parse/prepare-module (into strings [wrapper other outer host]) {} {})
          blocked (get-in (source/verify-module {:definitions [rewritten]} changed) [:definitions 0 :status])]
      (is (= :blocked blocked)))
    (is (= [slot] (:target-path row)))
    (is (= (ids/binding-id owner slot) (:id row)))
    (is (= :blocked
           (get-in (source/verify-module {:definitions [(assoc-in rewritten [:proposed :parent] :inner)]}
                                         (:prepared pkg)) [:definitions 0 :status])))))


(defn- execute-list-comparison
  [package originals owner target]
  (let [prepared (:prepared package)
        plan (source/verify-module (source/plan-module originals prepared) prepared)
        entry (some #(when (= owner (:identity %)) %) (:definitions plan))
        trace (get-in entry [:v2 :list-builders [target]])
        grouped (group-by :kind (parse/parse-prepared-module prepared))
        env (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
                                    :bindings (:binding grouped) :list-items (:binding-list-item grouped)})
        callables (eager/compile-all (assoc env :base-fns (registry/compute-base-fns-map @loaded-bases)))
        missing-slots (update trace :records (partial remove #(= :slot (:kind %))))
        builder (list-execution/compile-rows [owner] target (:field trace) (:name->id prepared) (:records trace)
                                             {:child-callables callables :lookups env :lazy-seq? false})]
    (is (= :list-declaration-mismatch
           (:code (failure #(list-signature/entry owner (:name->id prepared) missing-slots)))))
    [(str/join (builder {} {})) ((callables owner) {} {})]))


(deftest verified-auth-page-builder-uses-the-stored-operand-identities
  (let [auth (edn/read-string (slurp (io/resource "packages/app/auth-pages/fns.edn")))
        originals (concat (filter #(= :str (:name %)) (sources "strings"))
                          (filter #(= :shipped-asset (:name %)) (sources "system"))
                          (for [d (:fns auth) :when (#{:_auth-reset-body :_auth-reset-js} (:name d))]
                            (assoc d :namespace (:namespace auth))))
        package (snapshot/package-index (parse/prepare-module originals {} {}) originals)
        owner (ids/fn-id "app.auth-pages" :_auth-reset-body)
        target (ids/slot-id (ids/fn-id "core.strings" :str) :parts)
        {:keys [binding-id builder-id tail-id]} (list-builder/origin owner target)
        {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
        checked (analysis/analyze-effective-input context owner options)
        signature (get-in checked [:scopes [binding-id] :signature])
        item (ids/slot-id builder-id :item-1)
        js (ids/fn-id "app.auth-pages" :_auth-reset-js)]
    (is (= :checked (:status checked)) (pr-str (:diagnostics checked)))
    (is (= [:list :any] (:return signature)))
    (is (= :text (get-in checked [:scopes [] :signature :return])))
    (is (= js (:ref-fn-id (some #(when (= [item] (:target-path %)) %) (vals (:bindings context))))))
    (is (= [tail-id] (get-in options [:implementations builder-id :argument-paths :tail])))
    (let [[migrated legacy] (execute-list-comparison package originals owner target)]
      (is (= legacy migrated))
      (is (str/includes? migrated (slurp (io/resource "packages/app/auth-pages/reset.js")))))))


(deftest inline-use-compares-complete-binding-rows-in-canonical-order
  (let [left {:id (random-uuid) :target-path [(random-uuid)] :expression-kind "value" :value ["one" "two"]}
        right {:id (random-uuid) :target-path [(random-uuid)] :expression-kind "value" :value 42}
        entry {:fn-id (random-uuid) :bindings [left right]}
        evidence @#'snapshot/inline-use-evidence
        same? #(migration/same-edn? (evidence entry) (evidence %))]
    (is (same? (assoc entry :bindings [right left])))
    (is (not (same? (assoc entry :bindings [left right right]))))
    (is (not (same? (assoc-in entry [:bindings 0 :value] ["two" "one"]))))
    (is (not (same? (assoc-in entry [:bindings 0 :target-path] (:target-path right)))))))


(deftest direct-inline-source-freezes-at-its-authored-use
  (let [host {:namespace "fixture" :name :format-cell :parent :_csv-escape-cell
              :args {:value {:parent :str-upper :args {:string "checked"}}}}
        originals (conj strings host)
        package (snapshot/package-index (parse/prepare-module originals {} {}) originals)
        child-id (:fn-id (first (remove #(contains? (:originals package) (:fn-id %))
                                        (get-in package [:prepared :fn-defs]))))
        base (ids/fn-id "core.strings" :str-upper)
        field (ids/slot-id base :string)
        edge (ids/binding-id host-id (ids/slot-id (ids/fn-id "core.strings" :_csv-escape-cell) :value))
        {:keys [context options]} (snapshot/freeze-closure package [host-id child-id] @roots)
        checked (analysis/analyze-effective-input context host-id options)]
    (is (uuid? child-id))
    (is (= child-id (get-in context [:bindings edge :ref-fn-id])))
    (is (= [base] (get-in context [:fns child-id :parent-ids])))
    (is (= "checked" (get-in context [:bindings (ids/binding-id child-id field) :value])))
    (is (= :checked (:status checked)) (pr-str (:diagnostics checked)))
    (is (= :text (get-in checked [:scopes [edge] :signature :return])))
    (is (= child-id (get-in (snapshot/freeze-closure package [child-id host-id] @roots) [:context :fns child-id :id])))
    (is (= child-id (get-in (snapshot/freeze-closure package [child-id] @roots) [:context :fns child-id :id])))
    (is (= :missing-original-declaration
           (:code (failure #(snapshot/freeze-closure (dissoc package :inline-origins) [child-id] @roots)))))
    (is (= :conflicting-inline-declaration
           (:code (failure #(snapshot/freeze-closure (assoc-in package [:originals child-id] [host]) [host-id] @roots)))))
    (is (= :missing-original-declaration
           (:code (failure #(snapshot/freeze-closure (update package :originals dissoc base) [host-id] @roots)))))))


(deftest inherited-literal-pin-requires-both-the-source-value-and-its-type
  (let [host {:name :variant-tag :namespace "fixture" :parent :get :args {:key {:value :tag :type :keyword}}}
        declarations (conj (filterv #(= :get (:name %)) (sources "collections")) host)
        prepared (parse/prepare-module declarations {} {})
        id (ids/fn-id "fixture" :variant-tag)
        field (ids/slot-id (ids/fn-id "core.collections" :get) :key)
        binding (ids/binding-id id field)
        type-id (ids/primitive-fn-id :keyword)
        package (snapshot/package-index prepared declarations)
        entry (-> (source/plan-module [host] prepared) (source/verify-module prepared) :definitions first)
        freeze #(snapshot/freeze-declarations (assoc-in package [:closure-baselines id] %) [id])]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= :keyword (get-in (freeze entry) [:context :source-binding-types [binding type-id]])))
    (doseq [tampered [(assoc-in entry [:v2 :source :bind :key] [:value :other])
                      (assoc-in entry [:v2 :source :configure [:key] :type] :text)
                      (update-in entry [:v2 :bindings] #(mapv (fn [row] (assoc row :value "tag")) %))]]
      (is (= :configuration-evidence-required (:code (failure #(freeze tampered))))))))


(deftest inline-projection-pin-preserves-the-stored-binding-and-type
  (let [host {:name :keyword-wrapper :namespace "fixture" :parent :const
              :args {:value {:parent :str-to-keyword :args {:string {:as :param-name :type :text}}}}}
        definitions (into [host] (concat (filter #(= :const (:name %)) (sources "logic"))
                                         (filter #(= :str-to-keyword (:name %)) (sources "strings"))
                                         (filter #(#{:nullable-text :nullable-keyword} (:name %)) (sources "refinements"))))
        prepared (parse/prepare-module definitions {} {})
        owner (ids/fn-id "fixture" :keyword-wrapper)
        entry (-> (source/plan-module [host] prepared) (source/verify-module prepared) :definitions first)
        package (snapshot/package-index prepared definitions)
        [child-path child] (first (get-in entry [:v2 :inline-definitions]))
        target (ids/slot-id (ids/fn-id "core.strings" :str-to-keyword) :string)
        bound (ids/binding-id (:fn-id child) target)
        text-id (ids/primitive-fn-id :text)
        context (:context (snapshot/freeze-declarations package [owner]))
        config-key (first (keys (:configurations child)))
        tampered (assoc-in entry [:v2 :inline-definitions child-path :configurations config-key :type] :int)]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= :text (get-in context [:source-binding-types [bound text-id]])))
    (is (= :configuration-evidence-required
           (:code (failure #(snapshot/freeze-declarations (assoc-in package [:closure-baselines owner] tampered) [owner])))))))


(deftest inline-reference-pin-retains-the-original-field-type
  (let [host {:name :take-wrapper :namespace "fixture" :parent :const
              :args {:value {:parent :take :args {:count {:ref :count-value :type :non-negative-int}}}}}
        producer {:name :count-value :namespace "fixture" :parent :const :args {:value 2} :return-type :int}
        definitions (into [host producer] (concat (filter #(= :const (:name %)) (sources "logic"))
                                                  (filter #(= :take (:name %)) (sources "collections"))
                                                  (filter #(= :non-negative-int (:name %)) (sources "refinements"))))
        prepared (parse/prepare-module definitions {} {})
        owner (ids/fn-id "fixture" :take-wrapper)
        entry (-> (source/plan-module [host] prepared) (source/verify-module prepared) :definitions first)
        package (snapshot/package-index prepared definitions)
        [child-path child] (first (get-in entry [:v2 :inline-definitions]))
        target (ids/slot-id (ids/fn-id "core.collections" :take) :count)
        binding-id (ids/binding-id (:fn-id child) target)
        type-id (ids/fn-id "core.refinements" :non-negative-int)
        context (:context (snapshot/freeze-declarations package [owner]))
        config-key (first (keys (:configurations child)))
        tampered (assoc-in entry [:v2 :inline-definitions child-path :configurations config-key :type-override-fn-id]
                           (ids/primitive-fn-id :int))]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= (ids/fn-id "fixture" :count-value) (get-in context [:bindings binding-id :ref-fn-id])))
    (is (= :non-negative-int (get-in context [:source-binding-types [binding-id type-id]])))
    (is (= :configuration-evidence-required
           (:code (failure #(snapshot/freeze-declarations (assoc-in package [:closure-baselines owner] tampered) [owner])))))))


(deftest multiple-inline-branches-freeze-every-authored-use
  (let [leaf {:parent :str-upper :args {:string "checked"}}
        host {:namespace "fixture" :name :inline-comparison :parent :equal?
              :args {:a {:parent :str-upper :args {:string leaf}}
                     :b leaf}}
        equal (some #(when (= :equal? (:name %)) %) (sources "logic"))
        originals (conj strings equal host)
        package (snapshot/package-index (parse/prepare-module originals {} {}) originals)
        owner (ids/fn-id "fixture" :inline-comparison)
        base (ids/fn-id "core.strings" :str-upper)
        field (ids/slot-id base :string)
        left-edge (ids/binding-id owner (ids/slot-id (ids/fn-id "core.logic" :equal?) :a))
        right-edge (ids/binding-id owner (ids/slot-id (ids/fn-id "core.logic" :equal?) :b))
        {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
        left (get-in context [:bindings left-edge :ref-fn-id])
        right (get-in context [:bindings right-edge :ref-fn-id])
        child-edge (ids/binding-id left field)
        child (get-in context [:bindings child-edge :ref-fn-id])
        checked (analysis/analyze-effective-input context owner options)]
    (is (= 3 (count (set [left right child]))))
    (is (every? uuid? [left right child]))
    (doseq [id [right child]]
      (is (= [base] (get-in context [:fns id :parent-ids])))
      (is (= "checked" (get-in context [:bindings (ids/binding-id id field) :value]))))
    (is (= :checked (:status checked)) (pr-str (:diagnostics checked)))
    (is (= :text (get-in checked [:scopes [left-edge child-edge] :signature :return])))
    (doseq [order [[owner left child right] [right child left owner]]]
      (is (= (select-keys context [:fns :bindings :type-bodies])
             (select-keys (:context (snapshot/freeze-closure package order @roots))
                          [:fns :bindings :type-bodies]))))))


(deftest inline-list-leaves-preserve-original-operand-positions
  (let [body {:parent :str-upper :args {:string "same"}}
        host {:name :sample :namespace "fixture" :parent :str :args {:parts [body body]}}
        originals (conj (filterv #(#{:str-upper :str} (:name %)) (sources "strings")) host)
        prepared (parse/prepare-module originals {} {})
        definition (some #(when (= :sample (:name %)) %) (:fn-defs prepared))
        children (mapv (:name->id prepared) (get-in definition [:args :parts]))
        owner (:fn-id definition)
        field (ids/slot-id (ids/fn-id "core.strings" :str) :parts)
        {:keys [binding-id builder-id]} (list-builder/origin owner field)
        {:keys [context options]} (snapshot/freeze-closure (snapshot/package-index prepared originals) [owner] @roots)
        link (get-in context [:bindings binding-id])
        ctx (assoc prepared :fn-defs [definition])
        entry (first (:definitions (source/verify-module (source/plan-module [host] ctx) ctx)))
        fragment (get-in entry [:v2 :list-builders [field] :fragments 0])
        checked (analysis/analyze-effective-input context owner options)]
    (is (= 2 (count (set children))))
    (is (= :checked (:status checked)) (pr-str (:diagnostics checked)))
    (is (= builder-id (:ref-fn-id link)))
    (is (false? (list-signature/inline-operand? fragment (assoc link :id owner) 0 (first children))))
    (is (false? (list-signature/inline-operand? (update fragment :items #(vec (reverse %))) link 0 (second children))))
    (doseq [[position child] (map-indexed vector children)]
      (let [operand (ids/binding-list-item-id binding-id position)
            row (get-in context [:bindings operand])]
        (is (uuid? child))
        (is (list-signature/inline-operand? fragment link position child))
        (is (false? (list-signature/inline-operand? fragment link (- 1 position) child)))
        (is (= [builder-id child] ((juxt :fn-id :ref-fn-id) row)))
        (is (= [(ids/slot-id builder-id (str "item-" position))] (:target-path row)))
        (is (= :text (get-in checked [:scopes [binding-id operand] :signature :return])))))))


(deftest forwarded-list-reference-retains-both-edges-in-source-replay
  (let [host {:name :sample :namespace "fixture" :parent :str
              :args {:parts [{:value "prefix"} :str-upper] :string {:type :text}}}
        originals (conj (filterv #(#{:str-upper :str} (:name %)) (sources "strings")) host)
        prepared (parse/prepare-module originals {} {})
        package (snapshot/package-index prepared originals)
        owner (ids/fn-id "fixture" :sample)
        local (ids/slot-id owner :string)
        target (ids/slot-id (ids/fn-id "core.strings" :str-upper) :string)
        list-field (ids/slot-id (ids/fn-id "core.strings" :str) :parts)
        {:keys [binding-id]} (list-builder/origin owner list-field)
        operand (ids/binding-list-item-id binding-id 1)
        result (snapshot/migrate-forwarded-field package owner :string @roots)
        path [:parts :item-1 :string]
        witness (some :scope-certificate (get-in result [:legacy :arguments]))
        certificate (get-in result [:v2 :scoped-inputs path])]
    (is (= :authored-source-equivalent (:verification result)) (:blockers result))
    (is (= [:project [:string]] (get-in result [:proposed :bind path])))
    (is (= [binding-id operand] (mapv :binding-id (:edges witness))))
    (is (= [binding-id operand] (get-in certificate [:row :scope-path])))
    (is (= [local] (get-in certificate [:row :projection-path])))
    (is (= [target] (get-in certificate [:row :target-path])))))


(deftest absent-or-incompatible-package-evidence-is-rejected-test
  (let [package (fixture "checked")
        reader (ids/fn-id "core.strings" :str-upper)]
    (is (= :missing-original-declaration
           (:code (failure #(snapshot/verify-binding (update package :originals dissoc reader) host-id @roots)))))
    (is (= :implementation-signature-required
           (:code (failure #(snapshot/verify-binding package host-id (dissoc @roots reader))))))
    (is (= :ambiguous-original-declaration
           (:code (failure #(snapshot/verify-binding (update-in package [:originals reader] into strings) host-id @roots)))))
    (is (= :rule-signature-view-required
           (:code (failure #(snapshot/verify-binding package host-id
                                                     (assoc-in @roots [reader :return-type-rule] identity))))))
    (is (= :types/check-failed
           (:type (failure #(snapshot/verify-binding (fixture 5) host-id @roots)))))))


(deftest core-prometheus-formatting-source-test
  (testing "The proposed scoped binding cannot supply its own reference occurrence"
    (let [originals (into [] (mapcat sources) (:modules (read-package-edn "package.edn")))
          prepared (binding [shapes/*marker-registry-override* (atom (shapes/markers-snapshot))]
                     (parse/prepare-module originals {} {}))
          id (ids/fn-id "core.system" :_prom-seg)
          rejected (failure #(snapshot/verify-binding (snapshot/package-index prepared originals) id @roots))]
      (is (= :missing-reference-use (:code rejected)))
      (is (= id (:fn-id rejected))))))


(deftest a-locally-equivalent-root-remap-changes-inherited-env-shadowing
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})]
    (let [child {:namespace "fixture" :name :derived :parent :web.crud/_search-normalized
                 :args {:string {:value "  ORIGINAL/CASE  "}}}
          definitions (vec (concat (filter #(= :nullable-text (:name %)) (sources "refinements"))
                                   (filter #(contains? #{:str-trim :str-lower :str-replace} (:name %)) (sources "strings"))
                                   (filter #(= :coalesce (:name %)) (sources "logic"))
                                   (fixtures/declarations "packages/web/crud/fns.edn" #{:_search-normalized})
                                   [child]))
          prepared (parse/prepare-module definitions {} {})
          grouped (group-by :kind (parse/parse-prepared-module prepared))
          graph {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
                 :bindings (:binding grouped) :list-items (:binding-list-item grouped)}
          owner (ids/fn-id "web.crud" :_search-normalized)
          derived (ids/fn-id "fixture" :derived)
          binding (some #(when (and (= owner (:fn-id %)) (:ref-fn-id %)) %) (:bindings graph))
          destination (ids/slot-id (ids/fn-id "core.strings" :str-replace) :string)
          remapped (update graph :bindings
                           #(mapv (fn [row] (if (= (:id row) (:id binding)) (assoc row :slot-id destination) row)) %))
          compile-graph #(eager/compile-all (assoc (lookups/build-lookups %) :base-fns (registry/compute-base-fns-map @loaded-bases)))
          lookup (lookups/build-lookups graph)
          selected (legacy-use/select-binding lookup owner)
          override (legacy-use/select-binding lookup derived)
          package (snapshot/package-index prepared definitions)
          _ (sync/register-type-aliases! definitions)
          _ (doseq [{module-ns :namespace :keys [name]} definitions
                    :let [base (get @loaded-bases name)]
                    :when base]
              (registry/record-rich-types! (ids/fn-id module-ns name) name base))
          signatures (:by-id @registry/*rich-types-override*)
          original-replay (snapshot/replay-legacy-use package lookup owner signatures)
          override-replay (snapshot/replay-legacy-use package lookup derived signatures)
          before (compile-graph graph)
          after (compile-graph remapped)
          refused (failure #(snapshot/verify-binding package owner {}))]
      (is (= (ids/slot-id (ids/fn-id "core.strings" :str-trim) :string) (:slot-id binding)))
      (is (= (dissoc binding :slot-id)
             (dissoc (some #(when (= (:id binding) (:id %)) %) (:bindings remapped)) :slot-id)))
      (is (= "app.fn" ((before owner) {:q "  APP/Fn  "} {}) ((after owner) {:q "  APP/Fn  "} {})))
      (is (= "  ORIGINAL.CASE  " ((before derived) {} {})))
      (is (= "" ((after derived) {} {})))
      (is (= [owner (:id binding) [destination]]
             ((juxt :fn-id :id :target-path) (:binding selected))))
      (is (= [derived (ids/binding-id derived (:slot-id binding)) [destination]]
             ((juxt :fn-id :id :target-path) (:binding override))))
      (is (= [[derived :string] [owner :string]] (:declarations override)))
      (is (= :checked (:status original-replay) (:status override-replay)))
      (is (contains? (get-in original-replay [:public-input :routes]) [:string :string :string :q]))
      (is (= {[] {:kind :input-record :type {}}} (get-in override-replay [:public-input :routes])))
      (is (= :missing-reference-use (:code refused)))
      (is (= owner (:fn-id refused))))))


(deftest lexical-leaf-keeps-the-old-binding-identity-on-source-round-trip
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            types/*type-aliases-override* (atom {})]
    (let [primitives (concat (filter #(#{:vec :empty?} (:name %)) (sources "collections"))
                             (filter #(= :not (:name %)) (sources "logic")))
          items {:namespace "fixture" :name :items :parent :vec :args {:coll {:value []}}}
          leaf {:namespace "fixture" :name :items-empty? :parent :empty? :args {:coll :items}}
          inline (assoc leaf :name :inline-items-empty? :args {:coll (select-keys items [:parent :args])})
          outer {:namespace "fixture" :name :items-present? :parent :not
                 :args {:value (select-keys inline [:parent :args])}}
          definitions (into [items leaf inline outer] primitives)
          prepared (parse/prepare-module definitions {} {})
          package (snapshot/package-index prepared definitions)
          rows (group-by :kind (parse/parse-prepared-module prepared))
          lookup (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows)
                                         :bindings (:binding rows) :list-items (:binding-list-item rows)})
          _ (doseq [{module-ns :namespace :keys [name]} primitives]
              (registry/record-rich-types! (ids/fn-id module-ns name) name (get @loaded-bases name)))
          signatures (:by-id @registry/*rich-types-override*)
          id (ids/fn-id "fixture" :items-empty?)
          old-slot (ids/slot-id (ids/fn-id "core.collections" :vec) :coll)
          reader (ids/slot-id (ids/fn-id "core.collections" :empty?) :coll)
          migrated (snapshot/migrate-legacy-leaf package lookup id signatures)
          [row] (get-in migrated [:v2 :bindings])
          inline-id (ids/fn-id "fixture" (:name inline))
          inline-result (snapshot/migrate-legacy-leaf package lookup inline-id signatures)
          [inline-row] (get-in inline-result [:v2 :bindings])
          inline-child (get-in inline-result [:v2 :inline-definitions [reader]])
          outer-id (ids/fn-id "fixture" (:name outer))
          outer-proof (get-in (snapshot/with-certified-owner (assoc package :legacy-graph lookup) outer-id signatures)
                              [:closure-baselines outer-id])
          [outer-child] (vals (get-in outer-proof [:v2 :inline-definitions]))
          [outer-child-row] (:bindings outer-child)]
      (let [analyze analysis/analyze-effective-input
            certify (fn [change]
                      (with-redefs [analysis/analyze-effective-input
                                    (fn [ctx root opts]
                                      (let [g (analyze ctx root opts)
                                            address [[root []] []]
                                            obligation {:id [address :container-type :container-materialization] :address address
                                                        :scope (first address) :path [] :kind :container-type :trigger :container-materialization
                                                        :expected-type (get-in g [:scopes [] :configured-contract :type])}]
                                        (update g :obligations conj (change obligation))))]
                        (snapshot/migrate-legacy-leaf package lookup id signatures)))]
        (is (= :authored-source-equivalent (:verification (certify identity))))
        (is (= :unverified-legacy-leaf (:code (failure #(certify (fn [check] (assoc check :expected-type :uuid))))))))
      (is (= :authored-source-equivalent (:verification migrated)))
      (is (= [:ref :fixture/items] (get-in migrated [:proposed :bind :coll])))
      (is (= [(ids/binding-id id old-slot) [reader]] ((juxt :id :target-path) row)))
      (is (= :authored-source-equivalent (:verification inline-result)))
      (let [certified (assoc-in package [:closure-baselines inline-id] inline-result)
            implementations (into {} (for [{module-name :namespace :keys [name]} primitives]
                                       [(ids/fn-id module-name name) (get-in @loaded-bases [name :impl])]))
            v2 (:invoke (execution/compile-package certified inline-id signatures implementations))
            v1 (get (eager/compile-all (assoc lookup :base-fns (registry/compute-base-fns-map @loaded-bases))) inline-id)]
        (is (= true (v1 {} {}) (v2 {} {})))
        (is (= :unsupported-scope-declaration
               (:code (failure #(snapshot/freeze-closure
                                  (assoc-in certified [:closure-baselines inline-id :legacy-leaf :slot-id] reader)
                                  [inline-id] signatures))))))
      (is (= (ids/binding-id inline-id old-slot) (:id inline-row)))
      (is (= (:ref-fn-id inline-row) (:fn-id inline-child)))
      (is (= :authored-source-equivalent (:verification outer-proof)))
      (is (= [(ids/binding-id (:fn-id outer-child) old-slot) [reader]]
             ((juxt :id :target-path) outer-child-row)))
      (is (= :unsupported-legacy-leaf
             (:code (failure #(snapshot/migrate-legacy-leaf package
                                                            (assoc-in lookup [:children-by-fn id] #{(random-uuid)})
                                                            id signatures))))))))


(deftest existing-web-reference-keeps-its-core-field-identity-test
  (let [core (filterv #(contains? #{:cell :deref} (:name %)) (sources "concurrency"))
        module (edn/read-string (slurp (io/resource "packages/web/http/fns.edn")))
        web (into [] (comp (filter #(contains? #{:_response-cache-current :response-cache-cell} (:name %)))
                           (map #(assoc % :namespace (:namespace module)))) (:fns module))
        dep (parse/prepare-module core {} {})
        prepared (parse/prepare-module web (:name->id dep) (:defs-by-name dep))
        owner (ids/fn-id "web.http" :_response-cache-current)
        target (ids/fn-id "web.http" :response-cache-cell)
        field (ids/slot-id (ids/fn-id "core.concurrency" :deref) :a)
        binding-id (ids/binding-id owner field)
        {:keys [context options]} (snapshot/freeze-closure (snapshot/package-index prepared (into core web)) [owner] @roots)
        graph (analysis/analyze-effective-input context owner options)
        [edge] (:dependencies graph)]
    (is (= target (:target-fn-id edge)))
    (is (= [[owner []] [field]] (:from edge)))
    (is (= [owner [binding-id]] (:to edge)))
    (is (= #uuid "bd46df2a-1484-5826-887c-c5657179f5df" binding-id (:binding-id edge)))
    (is (true? (get-in graph [:coverage :signatures])))))


(deftest package-renames-keep-projection-identity-and-required-input-test
  (let [core (concat (sources "concurrency") (sources "strings"))
        web (edn/read-string (slurp (io/resource "packages/web/crud-parse/fns.edn")))
        declarations (into (vec core) (map #(assoc % :namespace (:namespace web))) (:fns web))
        ;; Pinning the SAME primitive is authored policy and must survive
        ;; as a configuration on the projection destination.
        pinned {:namespace "fixture" :name :pinned-sleep :parent :sleep
                :args {:ms {:as :wait :type :int}}}
        selected (filterv #(contains? #{:sleep :str-trim :_retry-pause :_interval-sleep :_parse-fn-form-pid-trim-item}
                                      (:name %)) declarations)
        selected (conj selected pinned)
        package (snapshot/package-index (parse/prepare-module selected {} {}) selected)]
    (doseq [[owner-name owner-ns base-name base-ns field-name alias-name]
            [[:_retry-pause "core.concurrency" :sleep "core.concurrency" :ms :delay-ms]
             [:_interval-sleep "core.concurrency" :sleep "core.concurrency" :ms :every-ms]
             [:_parse-fn-form-pid-trim-item "web.crud" :str-trim "core.strings" :string :item]
             [:pinned-sleep "fixture" :sleep "core.concurrency" :ms :wait]]]
      (let [owner (ids/fn-id owner-ns owner-name)
            field (ids/slot-id (ids/fn-id base-ns base-name) field-name)
            alias-id (ids/slot-id owner alias-name)
            {:keys [context options]} (snapshot/freeze-closure package [owner] @roots)
            graph (analysis/analyze-effective-input context owner options)
            [route] (:projections graph)
            address [[owner []] [alias-id]]]
        (is (= :checked (:status graph)))
        (is (empty? (:obligations graph)))
        (is (= [address] (:required-addresses graph)))
        (is (= [[owner []] [field]] (:from route)))
        (is (= address (:source route)))
        (is (= (ids/binding-id owner field) (get-in graph [:public-input :bindings (:from route) :binding-id])))))))


(deftest checked-primitive-rename-reports-signature-coverage
  (let [defs (filterv #(#{:sleep :_retry-pause} (:name %)) (sources "concurrency"))
        id (ids/fn-id "core.concurrency" :_retry-pause)
        result (snapshot/projection-readiness (snapshot/package-index (parse/prepare-module defs {} {}) defs) id @roots)]
    (is (= :checked (:status result)))
    (is (true? (get-in result [:coverage :signatures])))
    (is (= :checked (get-in result [:projections 0 :proof :status])))
    (is (empty? (:obligations result)))))


(deftest actual-generic-get-rename-has-a-typed-route-and-explicit-rule-coverage
  (let [selected (into (filterv #(= :get (:name %)) (sources "collections"))
                       (filter #(= :_prom-stack (:name %))) (sources "system"))
        id (ids/fn-id "core.system" :_prom-stack)
        field (ids/slot-id (ids/fn-id "core.collections" :get) :coll)
        alias-id (ids/slot-id id :input)
        package (snapshot/package-index (parse/prepare-module selected {} {}) selected)
        result (snapshot/projection-readiness package id @roots)
        [route] (:projections result)]
    (is (= :checked (:status result)))
    (is (empty? (:diagnostics result)))
    (is (true? (get-in result [:coverage :signatures])))
    (is (= (ids/binding-id id field) (:binding-id route)))
    (is (= [[id []] [field]] (:from route)))
    (is (= [[id []] [alias-id]] (:source route)))
    (is (= :union (first (:actual-type route))))
    (is (= :deferred (get-in route [:proof :status])))
    (is (seq (:obligations result)))
    (is (false? (get-in (snapshot/freeze-closure package [id] @roots) [:context :fields alias-id :required])))
    (is (not-any? #{[[id []] [alias-id]]} (:required-addresses result)))))


(defn- package-record-pin
  [resource record-name host-name]
  (let [selected (fixtures/declarations resource #{record-name host-name})
        module-ns (:namespace (first selected))
        defs (into (filterv #(= :get (:name %)) (sources "collections")) selected)
        prepared (parse/prepare-module defs {} {})
        package (snapshot/package-index prepared defs)
        owner (ids/fn-id module-ns host-name)
        record-id (ids/fn-id module-ns record-name)
        entry (fn [id]
                (let [ctx (assoc prepared :fn-defs [(get-in package [:declarations id])])
                      orig (get-in package [:originals id])]
                  (first (:definitions (source/verify-module (source/plan-module orig ctx) ctx)))))]
    {:prepared package :owner owner :record-id record-id :record (entry record-id) :use-entry (entry owner)}))


(deftest stored-record-fields-survive-checked-base-signature
  (let [[record] (fixtures/declarations "packages/web/crud/fns.edn" #{:_tighten-parsed-shape})
        [base] (fixtures/declarations "packages/web/crud-seq/fns.edn" #{:try-apply-tighten})
        [dictionary] (fixtures/declarations "packages/core/refinements/fns.edn" #{:keyword-map})
        ds [record base dictionary]
        id (ids/fn-id (:namespace base) (:name base))
        type-id (ids/fn-id (:namespace record) (:name record))
        package (snapshot/package-index (parse/prepare-module ds {} {}) ds)
        implementations (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                                  types/*type-aliases-override* (atom {})
                                  shapes/*marker-registry-override* (atom (shapes/markers-snapshot))]
                          (let [loaded @fixtures/web-base-definitions]
                            (sync/register-type-aliases! ds)
                            (registry/record-rich-types! id (:name base) (get loaded (:name base)))
                            (:by-id @registry/*rich-types-override*)))
        {:keys [context options]} (snapshot/freeze-closure package [id] implementations)
        graph (analysis/analyze-effective-input context id options)
        [field] (get-in graph [:scopes [] :configured-contract :fields])]
    (is (= :checked (:status graph)) (pr-str (:diagnostics graph)))
    (is (true? (get-in graph [:coverage :signatures])))
    (is (= #{:db} (get-in graph [:scopes [] :signature :effects])))
    (let [check-literal (fn [value]
                          ((:check-expression options) {:address [[id []] [(:id field)]]
                                                        :expected (:type field) :actual (literals/classify-literal value)
                                                        :expression {:kind :value :value value} :substitution {}}))
          complete {:binding-id id :effects-val "read" :args-val 1 :ret-val 2 :delta true}]
      (is (= :checked (:status (check-literal complete))))
      (is (= :named-record-mismatch (:reason (failure #(check-literal (dissoc complete :delta)))))))
    (is (= type-id (:type-id field)))
    (is (= (:type record) (:type field)))
    (is (= (into {} (map (fn [[name _]] [name (ids/slot-id type-id name)])) (:type record))
           (into {} (map (juxt :name :id) (:fields field)))))))


(deftest named-record-pin-keeps-route-and-original-field-memberships
  (doseq [[file name host alias-name default]
          [["packages/app/ui-inspector/fns.edn" :_inspector-usages-state :_usages-query :state {:value ""}]
           ["packages/app-base/prefs/fns.edn" :_ui-pref-row-shape :_ui-pref-key :row {:value nil}]
           ["packages/app/ui-authoring/fns.edn" :_namespace-choice :_choice-key :choice {:value nil}]]]
    (let [{:keys [prepared owner record-id record use-entry]} (package-record-pin file name host)
          report (snapshot/projection-readiness prepared owner @roots)
          [route] (:projections report)
          evidence ((named-types/lookup prepared (constantly record)) name)
          {:keys [body rows]} evidence
          member-ids (into {} (comp (filter #(= :fn-slot (:kind %))) (map (juxt :slot-id :id))) rows)
          get-id (ids/fn-id "core.collections" :get)
          default-id (ids/slot-id get-id :default)
          default-row (some #(when (= [default-id] (:target-path %)) %) (get-in use-entry [:v2 :bindings]))
          target (ids/slot-id get-id :coll)]
      (is (= :authored-source-equivalent (:verification use-entry)))
      (is (= default (select-keys default-row [:value])))
      (if (contains? default :value)
        (is (= [(ids/binding-id owner default-id) "value"] [(:id default-row) (:expression-kind default-row)]))
        (is (nil? default-row)))
      (is (= :checked (:status report)) (pr-str (:diagnostics report)))
      (is (true? (get-in report [:coverage :signatures])))
      (is (= (ids/binding-id owner target) (:binding-id route)))
      (is (= [[owner []] [(ids/slot-id owner alias-name)]] (:source route)))
      (is (= (get-in record [:source :type]) body (:actual-type route)))
      (is (= (count body) (count member-ids)))
      (doseq [field (keys body) :let [id (ids/slot-id record-id field)]]
        (is (= (ids/fn-slot-id record-id id) (member-ids id))))
      (let [missing (assoc-in record [:v2 :declaration-records] [])]
        (is (= :named-record-evidence-required (:code (failure #((named-types/lookup prepared (constantly missing)) name))))))
      (let [[field type] (first body)]
        (doseq [unsupported [{:type type :required true} {:nested type}]]
          (let [changed (assoc-in record [:v2 :source :type field] unsupported)]
            (is (= :named-record-evidence-required
                   (:code (failure #((named-types/lookup prepared (constantly changed)) name))))))))
      (doseq [[kind mutate-row] [[:fn #(assoc % :expects-effects #{:db})]
                                 [:fn-slot #(update % :position inc)]
                                 [:fn-slot #(assoc % :fn-id owner)]
                                 [:slot #(assoc % :type-fn-id (ids/primitive-fn-id :null))]
                                 [:slot #(assoc % :required false)]]]
        (let [changed (update-in record [:v2 :declaration-records]
                                 (partial mapv (fn [row] (if (= kind (:kind row)) (mutate-row row) row))))]
          (is (= :named-record-evidence-required
                 (:code (failure #((named-types/lookup prepared (constantly changed)) name))))))))))


(deftest named-record-checks-qualified-references-and-records-in-lists
  (let [token {:namespace "fixture.types" :name :token :refine {:base :text}}
        items [:list {:selector :text}]
        record {:namespace "fixture.records" :name :entry :type {:key :fixture.types/token :items items}}
        definitions [token record]
        package (snapshot/package-index (parse/prepare-module definitions {} {}) definitions)
        id (ids/fn-id "fixture.records" :entry)
        planned (#'snapshot/plan-entry package id)
        search #(named-types/lookup package (constantly %))]
    (is (= {:key :token :items items} (get-in package [:declarations id :type])))
    (is (= :authored-source-equivalent (:verification planned)))
    (is (= (:type record) (get-in planned [:v2 :source :type])))
    (is (= {:key :token :items items} (:body ((search planned) :entry))))
    (let [changed (assoc-in planned [:v2 :source :type :key] :token)]
      (is (= :named-record-evidence-required
             (:code (failure #((search changed) :entry))))))))


(deftest named-dictionary-rename-reaches-the-scoped-checker
  (let [web (edn/read-string (slurp (io/resource "packages/web/crud/fns.edn")))
        child (assoc (some #(when (= :_apply-error-code (:name %)) %) (:fns web)) :namespace (:namespace web))
        ds (conj (filterv #(= :get (:name %)) (sources "collections"))
                 (some #(when (= :keyword-map (:name %)) %) (sources "refinements")) child)
        owner (ids/fn-id (:namespace child) (:name child))
        dictionary (ids/fn-id (:namespace (second ds)) :keyword-map)
        package (snapshot/package-index (parse/prepare-module ds {} {}) ds)
        report (snapshot/projection-readiness package owner @roots)
        [route] (:projections report)
        field (ids/slot-id (ids/fn-id "core.collections" :get) :coll)]
    (is (= :checked (:status report)) (pr-str (:diagnostics report)))
    (is (= [[[:map :keyword :any] :field-read]]
           (into [] (comp (filter #(= [[owner []] [field]] (:address %)))
                          (map (juxt :expected-type :trigger)))
                 (:obligations report))))
    (is (= (ids/binding-id owner field) (:binding-id route)))
    (is (= [[owner []] [(ids/slot-id owner :outcome)]] (:source route)))
    (is (= [:map :keyword :any] (:actual-type route)))
    (let [duplicates (conj ds (assoc-in (second ds) [:map :value] :bool))
          ambiguous (snapshot/package-index (parse/prepare-module duplicates {} {}) duplicates)]
      (is (= #{:non-value-binding-required :binding-metadata-required :rename-projection-required}
             (set (get-in (snapshot/projection-readiness ambiguous owner @roots) [:diagnostics 0 :blockers])))))
    (is (= :missing-original-declaration
           (-> (snapshot/projection-readiness (update package :originals dissoc dictionary) owner @roots)
               :diagnostics first :code)))))


(deftest dictionary-components-keep-their-original-type-identities
  (let [module "dictionary.fixture"
        inputs (mapv #(assoc % :namespace module)
                     [{:name :key-type :union [:keyword :text]}
                      {:name :entry-value :type {:label :text}}
                      {:name :entries :map {:key :key-type :value :entry-value}}])
        typed-package (fn [forms] (snapshot/package-index (parse/prepare-module forms {} {}) forms))
        package (typed-package inputs)
        freeze (fn [p]
                 (let [lookup (named-types/lookup p #(#'snapshot/plan-entry p %))]
                   (named-types/evidence {} lookup {} [:entries])))
        frozen (freeze package)
        ids (fn [name] (ids/fn-id module name))]
    (is (= [:map :key-type :entry-value] (get-in frozen [:aliases :entries])))
    (is (= {:label :text} (get-in frozen [:aliases :entry-value])))
    (is (= (ids :key-type) (get-in frozen [:alias-ids :key-type])))
    (is (= (ids :entry-value) (get-in frozen [:alias-ids :entry-value])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"source declaration"
          (freeze (update package :originals dissoc (ids :entry-value)))))
    (is (thrown? clojure.lang.ExceptionInfo
          (freeze (typed-package (assoc-in inputs [2 :map :value] :entries)))))))


(deftest nested-uses-retain-two-scopes-and-one-original-rename
  (let [core (into (filterv #(#{:str-trim :re-find?} (:name %)) (sources "strings"))
                   (filter #(= :equal? (:name %))) (sources "logic"))
        web (edn/read-string (slurp (io/resource "packages/web/crud-parse/fns.edn")))
        renamed (-> (some #(when (= :_parse-fn-form-pid-trim-item (:name %)) %) (:fns web))
                    (assoc :namespace (:namespace web)))
        target (keyword (:namespace web) (name (:name renamed)))
        host {:namespace "fixture" :name :matches :parent :equal? :args {:a target :b target}}
        ds (conj core renamed host)
        owner (ids/fn-id "fixture" :matches)
        origin (ids/fn-id (:namespace web) (:name renamed))
        field (ids/slot-id (ids/fn-id "core.strings" :str-trim) :string)
        alias-id (ids/slot-id origin :item)
        uses (mapv #(ids/binding-id owner (ids/slot-id (ids/fn-id "core.logic" :equal?) %)) [:a :b])
        result (snapshot/projection-readiness (snapshot/package-index (parse/prepare-module ds {} {}) ds) owner @roots)
        routes (:projections result)
        colliding (assoc host :parent :re-find? :args {:string target :pattern target})
        bad (conj core renamed colliding)
        refused (snapshot/projection-readiness (snapshot/package-index (parse/prepare-module bad {} {}) bad) owner @roots)]
    (is (= :blocked (:status refused)))
    (is (= [:ref-scope-required] (get-in refused [:diagnostics 0 :blockers])))
    (is (= :checked (:status result)) (pr-str (:diagnostics result)))
    (is (= 2 (count routes)))
    (is (= #{origin} (set (map :origin-fn-id routes))))
    (is (= #{(ids/binding-id origin field)} (set (map :binding-id routes))))
    (is (= (set (for [use-id uses] [[owner [use-id]] [field]])) (set (map :from routes))))
    (is (= (set (for [use-id uses] [[owner [use-id]] [alias-id]])) (set (map :source routes))))
    (is (every? #(= :checked (get-in % [:proof :status])) routes))))


(deftest projected-field-bindings-preserve-their-origin-across-diamond-and-reference-uses
  (let [core (into (filterv #(= :str-trim (:name %)) (sources "strings"))
                   (filter #(= :equal? (:name %)) (sources "logic")))
        web (edn/read-string (slurp (io/resource "packages/web/crud-parse/fns.edn")))
        renamed (assoc (some #(when (= :_parse-fn-form-pid-trim-item (:name %)) %) (:fns web)) :namespace (:namespace web))
        left {:namespace "test" :name :left :parent (:name renamed) :args {:item {:value "  text  "}}}
        right {:namespace "test" :name :right :parent (:name renamed)}
        merged {:namespace "test" :name :merged :parents [:left :right]}
        caller {:namespace "test" :name :compare :parent :equal? :args {:a :merged :b :merged}}
        ds (into core [renamed left right merged caller])
        replay (fn [xs]
                 (snapshot/projection-readiness (snapshot/package-index (parse/prepare-module xs {} {}) xs)
                                                (ids/fn-id "test" :compare) @roots))
        graph (replay ds)
        trim-id (ids/fn-id "core.strings" :str-trim)
        original (ids/fn-id (:namespace web) (:name renamed))
        alias-id (ids/slot-id original :item)
        owner (ids/fn-id "test" :compare)
        left-id (ids/fn-id "test" :left)
        use-ids (mapv #(ids/binding-id owner (ids/slot-id (ids/fn-id "core.logic" :equal?) %)) [:a :b])
        routes (:projections graph)
        conflicting (mapv #(if (= :right (:name %)) (assoc % :args {:item "different"}) %) ds)]
    (is (= :checked (:status graph)) (pr-str (:diagnostics graph)))
    (is (= 2 (count routes)))
    (is (= #{(ids/binding-id original (ids/slot-id trim-id :string))} (set (map :binding-id routes))))
    (is (= (set (map (fn [id]
                       {:address [[owner [id]] [alias-id]]
                        :binding-id (ids/binding-id left-id alias-id)
                        :origin-fn-id left-id :expression-kind "value"}) use-ids))
           (set (map :source-binding routes))))
    (is (= :blocked (:status (replay conflicting))))
    (is (some #{:inherited-projection-required} (get-in (replay conflicting) [:diagnostics 0 :blockers])))))


(deftest scoped-source-list-operand-keeps-the-real-item-id-and-position
  (let [directory {:namespace "fixture" :name :operand-directory :parent :zipmap
                   :args {:keys {:append [{:value :prefix} {:value :upper}] :closed true}
                          :vals {:append [{:value false} :str-upper] :closed true}}}
        child {:namespace "fixture" :name :operand-call :parent :operand-directory :args {:string "checked"}}
        declarations (into (filterv #(= :str-upper (:name %)) (sources "strings"))
                           (concat (filter #(= :zipmap (:name %)) (sources "collections")) [directory child]))
        prepared (parse/prepare-module declarations {} {})
        package (snapshot/package-index prepared declarations)
        owner (ids/fn-id "fixture" :operand-call)
        list-owner (ids/fn-id "fixture" :operand-directory)
        list-binding (ids/binding-id list-owner (ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals))
        item-id (ids/binding-list-item-id list-binding 1)
        path [:vals :item-1 :string]
        migrated (snapshot/migrate-binding package owner @roots)
        certificate (get-in migrated [:legacy :arguments 0 :scope-certificate])
        replay (fn [entry context]
                 (get-in (source/verify-module {:definitions [entry]} context) [:definitions 0 :status]))]
    (is (= :authored-source-equivalent (:verification migrated)) (:blockers migrated))
    (is (= path (:public-path certificate)))
    (is (= [list-binding item-id] (get-in certificate [:row :scope-path])))
    (is (= item-id (get-in certificate [:edges 1 :source-list-operand :item-id])))
    (is (= 1 (get-in certificate [:edges 1 :source-list-operand :position])))
    (is (= list-owner (get-in certificate [:edges 0 :source-list-fragment :owner-id])))
    (is (= [] (get-in certificate [:edges 0 :source-list-fragment :scope-path])))
    (is (= :supported (replay migrated prepared)))
    (doseq [changed [(assoc-in migrated [:legacy :arguments 0 :scope-certificate :edges 1 :source-list-operand :position] 0)
                     (assoc-in migrated [:legacy :arguments 0 :scope-certificate :edges 1 :source-list-operand :item-id] (random-uuid))
                     (assoc-in migrated [:legacy :arguments 0 :scope-certificate :edges 0 :source-list-fragment :scope-path] [(random-uuid)])]]
      (is (= :blocked (replay changed prepared))))
    (let [shifted (assoc-in directory [:args :vals :append] [:str-upper {:value false}])
          detached (assoc-in directory [:args :vals :append] [{:value false} {:value "literal"}])]
      (doseq [changed [shifted detached]]
        (is (= :blocked (replay migrated (parse/prepare-module
                                           (mapv #(if (= directory %) changed %) declarations) {} {}))))))))


(deftest untyped-positional-input-requires-the-exact-original-type-origin
  (let [directory {:namespace "fixture" :name :positional-directory :parent :str
                   :args {:parts {:append [{:value false} {:as :upper}] :closed true}}}
        wrapper {:namespace "fixture" :name :positional-wrapper :parent :const :args {:value :positional-directory}}
        child {:namespace "fixture" :name :positional-call :parent :positional-wrapper :args {:upper {:value nil}}}
        declarations (into (filterv #(= :const (:name %)) (sources "logic"))
                           (concat (filter #(= :str (:name %)) (sources "strings")) [directory wrapper child]))
        prepared (parse/prepare-module declarations {} {})
        package (snapshot/package-index prepared declarations)
        owner (ids/fn-id "fixture" :positional-call)
        migrated (snapshot/migrate-binding package owner @roots)
        certificate (get-in migrated [:legacy :arguments 0 :scope-certificate])
        origin (:target-type-origin certificate)
        replay #(get-in (source/verify-module {:definitions [%1]} %2) [:definitions 0 :status])]
    (is (= :authored-source-equivalent (:verification migrated)) (:blockers migrated))
    (is (nil? (get-in migrated [:legacy :arguments 0 :target :type])))
    (is (= [:value :upper] (:public-path certificate)))
    (is (= [:args :parts :append 1] (:source-path origin)))
    (is (= (ids/primitive-fn-id :any) (:type-fn-id origin)))
    (is (false? (:required origin)))
    (is (= :supported (replay migrated prepared)))
    (doseq [patch [{:version 2} {:slot-id (random-uuid)} {:type-fn-id (ids/primitive-fn-id :text)}
                   {:required true} {:source-path [:args :keys :append 1]}]]
      (is (= :blocked (replay (update-in migrated [:legacy :arguments 0 :scope-certificate :target-type-origin] merge patch)
                              prepared))))
    (let [shifted (assoc-in directory [:args :parts :append] [{:as :upper} {:value false}])
          changed (parse/prepare-module (mapv #(if (= directory %) shifted %) declarations) {} {})]
      (is (= :blocked (replay migrated changed))))))


(deftest a-positional-type-witness-cannot-bypass-the-polymorphic-replay-guard
  (let [directory {:namespace "fixture" :name :positional-directory :parent :zipmap
                   :args {:keys {:append [{:value :prefix} {:value :upper}] :closed true}
                          :vals {:append [{:value false} {:as :upper}] :closed true}}}
        wrapper {:namespace "fixture" :name :positional-wrapper :parent :const :args {:value :positional-directory}}
        child {:namespace "fixture" :name :positional-call :parent :positional-wrapper :args {:upper {:value nil}}}
        declarations (into (filterv #(= :const (:name %)) (sources "logic"))
                           (concat (filter #(= :zipmap (:name %)) (sources "collections")) [directory wrapper child]))
        prepared (parse/prepare-module declarations {} {})
        package (snapshot/package-index prepared declarations)
        migrated (snapshot/migrate-binding package (ids/fn-id "fixture" :positional-call) @roots)
        origin [:legacy :arguments 0 :scope-certificate :target-type-origin]
        replay #(get-in (source/verify-module {:definitions [%]} prepared) [:definitions 0 :status])]
    (is (= :authored-source-equivalent (:verification migrated)))
    (is (= {[:value :upper] [:value nil]} (get-in migrated [:proposed :bind])))
    (is (= [:args :vals :append 1] (:source-path (get-in migrated origin))))
    (is (= :supported (replay migrated)))
    (doseq [patch [{:list-slot-id (ids/slot-id (ids/fn-id "core.collections" :zipmap) :keys)}
                   {:binding-id (random-uuid)} {:item-position 0} {:required true}]]
      (is (= :blocked (replay (update-in migrated origin merge patch)))))))


(deftest lexical-initializer-keeps-a-separate-native-argument-rename
  (let [definitions (into (filterv #(#{:position-in :vec} (:name %)) (sources "collections"))
                          (concat (filter #(= :nullable-int (:name %)) (sources "refinements"))
                                  [{:namespace "fixture" :name :producer :parent :vec
                                    :args {:coll {:value ["a" "b"]}}}
                                   {:namespace "fixture" :name :owner :parent :position-in
                                    :args {:coll :producer :value {:as :marker}}}]))
        grouped (group-by :kind (parse/parse-prepared-module (parse/prepare-module definitions {} {})))
        graph (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
                                      :bindings (:binding grouped)})
        owner (ids/fn-id "fixture" :owner)
        marker (ids/slot-id owner :marker)
        source (ids/slot-id (ids/fn-id "core.collections" :vec) :coll)
        target (ids/slot-id (ids/fn-id "core.collections" :position-in) :coll)
        selected (legacy-use/select-binding graph owner)]
    (is (= [source owner] ((juxt :stored-slot :stored-owner) selected)))
    (is (= [(ids/binding-id owner source) [target] (ids/fn-id "fixture" :producer)]
           ((juxt :id :target-path :ref-fn-id) (:binding selected))))
    (is (nil? (legacy-use/select-binding (assoc-in graph [:slot-map marker :source-slot-id] target) owner)))))
