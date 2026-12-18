(ns graphden.input.source-annotations-test
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is]]
    [graphden.input.format :as format]
    [graphden.input.migration-fixture :as migration-fixture]
    [graphden.input.source :as source]
    [graphden.input.source-annotations :as annotations]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core.shapes :as shapes]))


(defn- fixture
  [spec]
  (let [base {:name :base :namespace "fixture" :args {:title :text :head {:type [:list :text]}} :return-type :text}
        child {:name :child :namespace "fixture" :parent :base :args spec}
        definitions [base child]
        context (parse/prepare-module definitions {} {})
        plan (source/plan-module definitions context)]
    {:context context :plan plan :entry (second (:definitions (source/verify-module plan context)))}))


(deftest exact-free-annotations-retain-rows-and-do-not-bind-a-value-test
  (let [args {:title {:as :title :type :text :description "Document title"}
              :head {:as :head :type [:list :text] :description "Extra head elements"}}
        {:keys [entry]} (fixture args)
        owner (:identity entry)
        base (ids/fn-id "fixture" :base)
        rows (get-in entry [:v2 :bindings])]
    (is (= :authored-source-equivalent (:verification entry)) (:blockers entry))
    (is (= {[:title] {:type :text :description "Document title"}
            [:head] {:type [:list :text] :description "Extra head elements"}}
           (get-in entry [:proposed :configure])))
    (is (not (contains? (:proposed entry) :bind)))
    (is (empty? (get-in entry [:v2 :binding-state])))
    (is (= #{(ids/binding-id owner (ids/slot-id base :title))
             (ids/binding-id owner (ids/slot-id base :head))}
           (set (map :id rows))))
    (is (every? #(and (nil? (:expression-kind %)) (false? (:value-present %))) rows))
    (is (= #{"Document title" "Extra head elements"} (set (map :description rows))))))


(deftest metadata-and-type-drift-cannot-use-the-original-annotation-test
  (let [{:keys [context plan]} (fixture {:title {:as :title :type :text :description "Original"}})]
    (doseq [change [#(assoc-in % [:configure [:title] :description] "Changed")
                    #(assoc-in % [:configure [:title] :type] :any)
                    #(update % :configure dissoc [:title])]]
      (let [changed (update-in plan [:definitions 1 :proposed] change)
            entry (second (:definitions (source/verify-module changed context)))]
        (is (= :blocked (:status entry)))))))


(deftest a-same-name-refinement-keeps-the-original-type-id
  (let [refinement {:namespace "fixture" :name :label :refine {:base :text :constraint [:matches "^[a-z]+"]}}
        base {:namespace "fixture" :name :base :args {:value :text} :return-type :text}
        child {:namespace "fixture" :name :child :parent :base :args {:value {:as :value :type :label}}}
        definitions [refinement base child]
        context (parse/prepare-module definitions {} {})
        planned (source/plan-module definitions context)
        replay #(last (:definitions (source/verify-module % context)))
        entry (replay planned)
        [row] (get-in entry [:v2 :bindings])]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= (ids/fn-id "fixture" :label) (:type-override-fn-id row)))
    (is (= [(ids/slot-id (ids/fn-id "fixture" :base) :value)] (:target-path row)))
    (is (false? (:value-present row)))
    (is (= :blocked (:status (replay (assoc-in planned [:definitions 2 :proposed :configure [:value] :type] :text)))))))


(deftest inherited-any-field-retains-an-explicit-primitive-pin
  (let [base {:namespace "fixture" :name :contains-key :args {:key :any} :return-type :bool}
        child {:namespace "fixture" :name :json-key :parent :contains-key
               :args {:key {:as :key :type :keyword :description "JSON key"}}}
        definitions [base child]
        context (parse/prepare-module definitions {} {})
        plan (source/plan-module definitions context)
        replay #(last (:definitions (source/verify-module % context)))
        entry (replay plan)
        [row] (get-in entry [:v2 :bindings])]
    (is (= :authored-source-equivalent (:verification entry)) (:blockers entry))
    (is (= {:type :keyword :description "JSON key"} (get-in entry [:proposed :configure [:key]])))
    (is (= (ids/primitive-fn-id :keyword) (:type-override-fn-id row)))
    (is (= [(ids/slot-id (ids/fn-id "fixture" :contains-key) :key)] (:target-path row)))
    (is (false? (:value-present row)))
    (is (= :blocked (:status (replay (assoc-in plan [:definitions 1 :proposed :configure [:key] :type] :text)))))))


(deftest renamed-field-description-stays-on-the-original-binding
  (let [spec {:as :public-title :type :text :description "Authored title"}
        {:keys [entry context plan]} (fixture {:title spec})
        owner (:identity entry)
        field (ids/slot-id (ids/fn-id "fixture" :base) :title)
        alias-id (ids/slot-id owner :public-title)
        [row] (get-in entry [:v2 :bindings])
        slot (some #(when (= alias-id (:id %)) %) (get-in entry [:v2 :declaration-records]))]
    (is (= :authored-source-equivalent (:verification entry)) (:blockers entry))
    (is (= (dissoc spec :as) (get-in entry [:proposed :configure [:title]])))
    (is (= {:type :text :required false} (get-in entry [:proposed :input :public-title])))
    (is (= [:project [:public-title]] (get-in entry [:proposed :bind :title])))
    (is (= {:id (ids/binding-id owner field) :target-path [field] :projection-path [alias-id]
            :expression-kind "projection" :description "Authored title"}
           (select-keys row [:id :target-path :projection-path :expression-kind :description])))
    (is (nil? (:description slot)))
    (doseq [change [#(assoc-in % [:configure [:title] :description] "Edited")
                    #(update % :configure dissoc [:title])
                    #(assoc-in % [:configure [:public-title]] (dissoc spec :as))
                    #(assoc-in % [:input :public-title :description] "Authored title")]]
      (let [changed (update-in plan [:definitions 1 :proposed] change)
            result (second (:definitions (source/verify-module changed context)))]
        (is (= :blocked (:status result)))))))


(deftest description-only-rename-retains-the-original-any-slot
  (let [definitions [{:namespace "fixture" :name :base :args {:value :any} :return-type :any}
                     {:namespace "fixture" :name :renamed :parent :base
                      :args {:value {:as :body :description "Body"}}}]
        context (parse/prepare-module definitions {} {})
        entry (last (:definitions (source/verify-module (source/plan-module definitions context) context)))]
    (is (= :authored-source-equivalent (:verification entry)) (:blockers entry))
    (is (= {:body {:type :any :required false}} (get-in entry [:proposed :input])))
    (is (= {[:value] {:description "Body"}} (get-in entry [:proposed :configure])))
    (is (= "Body" (get-in entry [:v2 :bindings 0 :description])))))


(deftest described-rename-allows-descendants-to-use-the-same-alias-slot
  (let [definitions [{:namespace "fixture" :name :base :args {:value :text} :return-type :text}
                     {:namespace "fixture" :name :renamed :parent :base
                      :args {:value {:as :body :type :text :description "Body documentation"}}}
                     {:namespace "fixture" :name :child :parent :renamed :args {:body "content"}}]
        context (parse/prepare-module definitions {} {})
        report (source/verify-module (source/plan-module definitions context) context)
        child (last (:definitions report))
        alias-id (ids/slot-id (ids/fn-id "fixture" :renamed) :body)]
    (is (= {:supported 3 :blocked 0} (:counts report)))
    (is (= :authored-source-equivalent (:verification child)))
    (is (= [alias-id] (get-in child [:v2 :bindings 0 :target-path])))
    (is (= "content" (get-in child [:v2 :bindings 0 :value])))))


(deftest described-renames-refuse-unknown-policies-and-nontext-descriptions
  (doseq [spec [{:as :public-title :description false}
                {:as :public-title :description nil}
                {:as :public-title :description "Title" :terminal true}
                {:as :public-title :description "Title" :required true}]]
    (is (= :blocked (:status (:entry (fixture {:title spec})))))))


(deftest same-name-noop-retains-its-empty-binding-row-without-a-type-assertion
  (let [{:keys [entry context plan]} (fixture {:title {:as :title}})
        row (first (get-in entry [:v2 :bindings]))
        owner (:identity entry)
        field (ids/slot-id (ids/fn-id "fixture" :base) :title)
        changed (source/verify-module (assoc-in plan [:definitions 1 :proposed :configure [:title] :type] :text) context)]
    (is (= :authored-source-equivalent (:verification entry)) (:blockers entry))
    (is (= {[:title] {}} (get-in entry [:proposed :configure])))
    (is (= {:kind :input-binding :id (ids/binding-id owner field) :fn-id owner
            :scope-path [] :target-path [field] :expression-kind nil :value-present false} row))
    (is (empty? (get-in entry [:v2 :binding-state])))
    (is (= :blocked (get-in changed [:definitions 1 :status])))))


(deftest annotations-do-not-admit-narrowing-or-extra-policy-test
  (doseq [spec [{:as :title :type :any}
                {:as :title :type :text :required true}
                {:as :title :type :text :terminal true}
                {:as :title :type :text :description false}]]
    (is (= :blocked (:status (:entry (fixture {:title spec})))))))


(deftest inline-annotation-spelling-and-argument-order-round-trip-test
  (let [body {:parent :base
              :args (array-map :head (array-map :description "Head" :type [:list :text] :as :head)
                               :title (array-map :as :title))}
        definitions [{:name :base :namespace "fixture" :args {:title :text :head {:type [:list :text]}} :return-type :text}
                     {:name :sink :namespace "fixture" :args {:value :text} :return-type :text}
                     {:name :inline :namespace "fixture" :parent :sink :args {:value body}}]
        context (parse/prepare-module definitions {} {})
        entry (last (:definitions (source/verify-module (source/plan-module definitions context) context)))
        migrated (get-in entry [:proposed :bind :value 1])
        restored (format/inline-origin migrated)]
    (is (= :authored-source-equivalent (:verification entry)) (:blockers entry))
    (is (= body restored))
    (is (= (pr-str (:args body)) (pr-str (:args restored))))
    (is (= [:head :title] (:legacy-args-order migrated)))
    (is (nil? (format/inline-origin {:parent :base :legacy-args-order [:head :title]})))
    (is (nil? (format/inline-origin (assoc migrated :legacy-args-order [:head :head]))))
    (is (nil? (format/inline-origin (assoc-in migrated [:configure [:head] :required] true))))))


(deftest scoped-copies-preserve-the-inline-argument-order-and-id
  (let [fields [:kind :description :category :tags :payload]
        body {:parent :listing-normalize :args (into (array-map) (map #(vector % {:value nil})) fields)}
        primary [:listing :kind]
        copies (into {} (for [reader [:category :tags :description :error :listing :label]]
                          [[reader :value :kind] primary]))
        paths (concat (rest fields) [primary] (keys copies))
        proposal {:bind (into {} (map #(vector % [:value nil])) paths)
                  :legacy-scope-names {primary :kind} :legacy-scope-copies copies}
        migrated (format/migrate-inline body proposal)
        inline-id (fn [form]
                    (let [module-ns "app.registry.tests"
                          host [:listing-normalize-defaults-a-blank-listing :actual]]
                      (ids/fn-id module-ns (:name (parse/inline-declaration form host module-ns)))))
        original-id #uuid "c6ef7ade-89a0-52d2-8987-cc649fc2c36e"]
    (is (= 11 (count (:bind migrated))))
    (is (= fields (:legacy-args-order migrated)))
    (is (= original-id (inline-id body) (inline-id (format/inline-origin migrated))))
    (is (not= original-id (inline-id (format/inline-origin (dissoc migrated :legacy-args-order)))))
    (is (nil? (format/inline-origin (assoc-in migrated [:bind [:category :value :kind]] [:value "different"]))))))


(defn- resource-definitions
  [path]
  (let [module (migration-fixture/original-module path)]
    (mapv #(assoc % :namespace (:namespace module)) (:fns module))))


(deftest real-page-inline-distinguishes-noop-metadata-from-reference-forwarding-test
  (binding [shapes/*marker-registry-override* (atom {:secret {:monotone? true :hide-result? true}})]
    (let [core-modules (:modules (edn/read-string (slurp (io/resource "packages/core/package.edn"))))
          page (first (resource-definitions "packages/app/page/fns.edn"))
          definitions (into (vec (mapcat #(resource-definitions (str "packages/core/" % "/fns.edn")) core-modules))
                            (conj (resource-definitions "packages/web/html/fns.edn") page))
          context (parse/prepare-module definitions {} {})
          owner (some #(when (and (= "app.page" (:namespace %)) (= :html-page-rendered (:name %))) %) (:fn-defs context))
          child-name (get-in owner [:args :hiccup])
          child (get-in context [:defs-by-name child-name])
          rows (parse/parse-prepared-module (assoc context :fn-defs [child]))
          original (assoc (get-in page [:args :hiccup]) :name (:name child) :namespace (:namespace child))
          annotations (mapv #(annotations/annotation context original rows %) [:title :head :scripts])
          body-evidence (annotations/reference-annotation context original rows :body)
          planned (first (:definitions (source/plan-module [page] context)))
          paths (set (map :source-path (:blockers planned)))]
      (is (every? some? annotations))
      (is (= ["Document `<title>` text."
              "Extra `<head>` hiccup nodes — typically `:graphden-page-head` for the default stylesheet, or `{:value []}` for none."
              "End-of-body `<script>` hiccup nodes — typically `:graphden-runtime-scripts` for the standard dispatcher bundle, or `{:value []}` for none."]
             (mapv :description annotations)))
      (is (nil? (annotations/annotation context original rows :body)))
      (is (nil? (annotations/reference-annotation context original rows :title)))
      (is (= (ids/fn-id "web.html" :_html-body-children-head) (:declaring-id body-evidence)))
      (is (= {:type :hiccup-node :description "Page body hiccup tree."}
             (annotations/configuration body-evidence)))
      (is (= {:id (ids/binding-id (:fn-id child) (first (:target-path body-evidence)))
              :expression-kind nil :value-present false}
             (select-keys (:row body-evidence) [:id :expression-kind :value-present])))
      (is (nil? (annotations/reference-annotation context (assoc-in original [:args :body :type] :any) rows :body)))
      (is (not-any? paths [[:args :hiccup :args :title] [:args :hiccup :args :head] [:args :hiccup :args :scripts]]))
      (is (= [:ref-scope-required]
             (mapv :code (filter #(= [:args :hiccup :args :body] (:source-path %)) (:blockers planned)))))
      (is (= :blocked (:status planned))))))


(deftest primitive-pin-on-a-direct-generic-alias-keeps-both-field-identities
  (let [base {:namespace "fixture" :name :reader :args {:arg {:type 'a}} :return-type 'a}
        parent {:namespace "fixture" :name :named-reader :parent :reader :args {:arg {:as :item}}}
        child {:namespace "fixture" :name :text-reader :parent :named-reader :args {:item {:as :item :type :text}}}
        definitions [base parent child]
        prepared (parse/prepare-module definitions {} {})
        verified (source/verify-module (source/plan-module definitions prepared) prepared)
        result (last (:definitions verified))
        owner (ids/fn-id "fixture" :text-reader)
        parent-id (ids/fn-id "fixture" :named-reader)
        alias-id (ids/slot-id parent-id :item)
        source-id (ids/slot-id (ids/fn-id "fixture" :reader) :arg)
        field {:id alias-id :name :item :type 'a :type-id (ids/primitive-fn-id :any)}
        annotation (get-in result [:v2 :configurations [:item]])]
    (is (= :authored-source-equivalent (:verification result)) (pr-str (:blockers result)))
    (is (= {:parent-id parent-id :alias-id alias-id :source-id source-id :variable 'a} (:generic-parent-alias annotation)))
    (is (= (ids/binding-id owner alias-id) (get-in annotation [:row :id])))
    (is (= (ids/primitive-fn-id :text) (:type-override-fn-id annotation)))
    (is (annotations/exact? {:id owner :parent-ids [parent-id]} field annotation))
    (is (not (annotations/exact? {:id owner :parent-ids []} field annotation)))
    (is (not (annotations/exact? {:id owner :parent-ids [parent-id]} (assoc field :type 'b) annotation)))))


(deftest empty-self-annotation-in-the-lineage-leaves-the-field-available
  (let [base {:namespace "fixture" :name :reader :args {:argument {:type :int} :test {:type :bool}} :return-type :int}
        parent {:namespace "fixture" :name :named :parent :reader
                :args {:argument {:as :item} :test {:as :test}}}
        child {:namespace "fixture" :name :filtered :parent :named :args {:test {:value true}}}
        descendant {:namespace "fixture" :name :use :parent :filtered :args {:item {:value 1}}}
        definitions [base parent child descendant]
        prepared (parse/prepare-module definitions {} {})
        result (last (:definitions (source/verify-module (source/plan-module definitions prepared) prepared)))]
    (is (= :authored-source-equivalent (:verification result)) (pr-str (:blockers result)))))
