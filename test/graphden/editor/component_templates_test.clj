(ns graphden.editor.component-templates-test
  (:require
    [cheshire.core :as json]
    [clojure.java.io :as io]
    [clojure.set :as set]
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [graphden.crud.entities.function-batch-budget :as batch-budget]
    [graphden.editor.component-bundle :as bundle]
    [graphden.editor.component-config :as config]
    [graphden.editor.component-templates :as templates]
    [graphden.editor.template-compiler :as compiler]
    [graphden.packages.rebase :as rebase]
    [graphden.packages.records.ids :as ids]
    [graphden.ui.component-contracts :as shipped]))


(deftest shipped-component-interfaces-and-builtins-match-trusted-discriminators
  (let [contracts config/component-contracts
        interfaces (templates/interface-definitions)
        paths (set (map (comp namespace :reference) (vals contracts)))
        interface-paths (set (filter #(and (str/starts-with? % "app.ui-")
                                           (not= % "app.ui-components"))
                                     (map :namespace interfaces)))
        interface-refs (set (map #(keyword (:namespace %) (name (:name %))) interfaces))
        plans (:plans (json/parse-string
                        (slurp (io/resource "packages/app/ui-preview/builtin-plans.json")) true))
        plan-key (fn [component]
                   (let [[head & tail] (str/split (name component) #"-")]
                     (keyword (apply str head (map str/capitalize tail)))))]
    (is (= paths interface-paths))
    (is (every? interface-refs (map :reference (vals contracts))))
    (is (= (set (map plan-key (keys contracts))) (set (keys plans))))
    (is (= (count shipped/templates) (count contracts) (count (set (map :suffix shipped/templates)))))
    (let [catalog (templates/descriptor "personal")]
      (doseq [{:keys [component suffix entries]} shipped/templates
              [role target field] entries]
        (is (= (str (ids/fn-id (namespace target) target)) (get-in plans [(plan-key component) :entries role])))
        (when field
          (is (= (str (ids/fn-id (str "personal." suffix) target)) (get catalog field))))))
    (doseq [[component {:keys [id roles]}] contracts]
      (let [entries (get-in plans [(plan-key component) :entries])]
        (is (= (str id) (:view entries)))
        (is (set/subset? roles (set (keys entries))))))))


(deftest copied-colors-share-canonical-typed-leaves-without-source-wrapper-access
  (let [root "users.alice.ui-test"
        definitions (templates/definitions root)
        by-name (into {} (map (juxt (juxt :namespace :name) identity)) definitions)
        theme (str root ".theme")
        menu (str root ".menu")
        color (fn [leaf] (get-in by-name [[menu leaf] :bind :value]))
        manifest-items (get-in by-name [[root :ui] :bind :items 1 :items])]
    (is (not-any? #(contains? % :args) definitions))
    (is (= :core.refinements/color
           (get-in by-name [[theme :color-const] :return-type])))
    (is (= (keyword theme "color-const")
           (get-in by-name [[theme :theme-accent-color] :parent])))
    (doseq [label [:theme-accent :theme-canvas-background :account-menu-hover]
            :let [leaf (get by-name [menu label])]]
      (is (= (keyword theme "color-const") (:parent leaf)))
      (is (= (:input (get by-name [theme :color-const])) (:input leaf)))
      (is (= #{:value} (set (keys (:bind leaf)))))
      (is (not (contains? leaf :public-names))))
    (is (= [:ref (keyword theme "theme-accent-color")] (color :theme-accent)))
    (is (= [:ref (keyword theme "theme-canvas-color")] (color :theme-canvas-background)))
    (is (= [:value "#f8fafc"] (color :account-menu-hover))
        "The local hover leaf has its own literal; shared canvas edits do not replace it")
    (is (= :core.collections/zipmap
           (get-in by-name [[menu :account-menu-key-map] :parent])))
    (is (= :core.collections/list (:parent (get by-name [root :ui]))))
    (is (= (count manifest-items) (count (set manifest-items)))
        "Each component descriptor occurs exactly once")
    (is (= (set (keys config/component-contracts)) (set (keys templates/groups))))
    (is (= (into #{} (map #(vector :ref (keyword root (str "_" % "-descriptor")))) (vals templates/groups))
           (set manifest-items)))
    (is (= [:ref (keyword (str root ".recents") "recents-view")]
           (get-in by-name [[root :_recents-view-id] :bind :value])))
    (is (= :fn-ref (get-in by-name [[root :_recents-view-id] :configure [:value] :type])))))


(deftest fixed-abi-qualification-leaves-literal-reference-shaped-data-intact
  (let [definition {:parent :const :args {:value {:value {:parent :const :ref :const :type :const}}}
                    :return-type [:list [:map :text [:secret :text]]]
                    :description "const" :refine {:base :const :constraint {:ref :const}}}
        qualified (rebase/rewrite-references definition #(if (= :const %) :core.logic/const %))]
    (is (= :core.logic/const (:parent qualified)))
    (is (= (get-in definition [:args :value :value]) (get-in qualified [:args :value :value])))
    (is (= {:ref :const} (get-in qualified [:refine :constraint])))
    (is (= (:return-type definition) (:return-type qualified)))
    (is (= :core.logic/const (get-in qualified [:refine :base])))))


(deftest selected-inspector-copies-usages-composition-and-its-fixed-interfaces
  (let [root "users.alice.ui-usages"
        definitions (templates/selected-definitions root :inspector nil nil)
        parents (set (map :parent definitions))
        interfaces (set (map #(keyword (:namespace %) (name (:name %)))
                             (templates/interface-definitions)))
        operations #{:core.collections/vals :core.hof/group-by :core.hof/sort-by
                     :core.strings/str-lower :core.strings/str-trim :core.strings/str-contains?}]
    (doseq [operation operations]
      (is (contains? parents operation) (str operation " is qualified in the copied graph"))
      (is (contains? interfaces operation) (str operation " has its shipped parse-time interface")))
    (is (some #(= :_usages-view (:name %)) definitions))
    (is (every? #(contains? #{root (str root ".inspector")} (:namespace %)) definitions)
        "The section remains part of the Inspector component, without a theme or another personal group")))


(deftest type-constructors-are-not-operation-references
  (let [definition {:parent :list :return-type [:list [:map :text :text]]}
        qualified (rebase/rewrite-references
                    definition #(get {:list :core.collections/list :map :core.hof/map} % %))]
    (is (= :core.collections/list (:parent qualified)))
    (is (= [:list [:map :text :text]] (:return-type qualified)))))


(deftest every-template-body-has-a-reserved-owned-namespace
  (let [root "users.alice.ui-test"
        reserved (into #{root} (map #(str root "." %)) templates/namespace-suffixes)]
    (is (= reserved (set (map :namespace (templates/definitions root)))))
    (is (= (inc (count templates/namespace-suffixes)) (count reserved)))))


(deftest selected-tutorial-catalog-retains-ordinary-adjacent-partition
  (let [root "users.alice.ui-catalog"
        selected (templates/selected-definitions root :tutorial-catalog nil nil)
        by-name (into {} (map (juxt (juxt :namespace :name) identity)) selected)
        parents (set (map :parent selected))
        interfaces (set (map #(keyword (:namespace %) (name (:name %)))
                             (templates/interface-definitions)))]
    (is (< (count selected) 512))
    (is (contains? parents :core.hof/partition-by))
    (is (contains? interfaces :core.hof/partition-by))
    (is (every? #(contains? #{root (str root ".tutorial-catalog")} (:namespace %)) selected))
    (is (some #(= :catalog-view (:name %)) selected))
    (is (= [:ref (keyword (str root ".tutorial-catalog") "session-view")]
           (get-in by-name [[root :_tutorial-catalog-query-id] :bind :value])))
    (is (= :fn-ref (get-in by-name [[root :_tutorial-catalog-query-id] :configure [:value] :type])))))


(deftest explorer-template-stays-finite-and-within-existing-receipt-bounds
  (let [root "users.alice.ui-explorer"
        selected (templates/selected-definitions root :explorer nil nil)
        full (filter #(= :fn (:kind %)) (:records (bundle/parse root)))]
    (is (< (count selected) 512))
    (is (batch-budget/accepted-count? (count full)))
    (is (every? #(contains? #{root (str root ".explorer")} (:namespace %)) selected))
    (is (every? (set (map :name selected)) [:explorer-toolbar-initial :explorer-toolbar-update :explorer-toolbar-view]))))


(deftest copied-recents-request-union-retains-local-member-identities
  (let [root "users.alice.ui-test"
        recents-namespace (str root ".recents")
        definitions (templates/definitions root)
        by-reference (into {} (map #(vector (keyword (:namespace %) (name (:name %))) %)) definitions)
        union (first (filter #(and (= recents-namespace (:namespace %)) (= :_recents-request (:name %))) definitions))]
    (is (= [(keyword recents-namespace "_recents-persist-request")
            (keyword recents-namespace "_recents-navigate-request")]
           (:union union)))
    (doseq [member (:union union)]
      (is (contains? by-reference member)
          "Every copied union member resolves inside the same bundle"))))


(deftest selected-canvas-values-keeps-its-finite-contract-and-passive-closure
  (let [root "users.alice.ui-values"
        definitions (templates/selected-definitions root :canvas-values nil nil)
        interfaces (set (map #(keyword (:namespace %) (name (:name %)))
                             (templates/interface-definitions)))]
    (is (contains? interfaces :app.ui-canvas-values/canvas-values-view))
    (is (some #(= :canvas-values-view (:name %)) definitions))
    (is (every? #(contains? #{root (str root ".canvas-values")} (:namespace %)) definitions))
    (is (= #{:surface :label :secondary :secondary-title :secondary-kind :history}
           (set (keys (:type (first (filter #(= :_canvas-values-inputs (:name %)) definitions)))))))
    (is (not-any? #(or (= :render-value-repr (:parent %)) (= :fn-return-type (:parent %))) definitions))))


(deftest installed-role-interfaces-carry-identity-without-body-peers
  (let [interfaces (templates/interface-definitions)
        by-ref (into {} (map #(vector (keyword (:namespace %) (name (:name %))) %)) interfaces)]
    (doseq [reference [:app.ui-canvas-inheritance/inheritance-view
                       :app.ui-canvas-metadata/metadata-view
                       :app.ui-canvas-type-structure/type-structure-view
                       :app.ui-canvas-bindings/bindings-view]]
      (is (= #{:name :namespace} (set (keys (get by-ref reference))))))
    (is (= :zipmap (:parent (get by-ref :app.ui-canvas/canvas-view-fields))))
    (is (not (contains? by-ref :app.ui-canvas-metadata/_body)))
    (is (not (contains? by-ref :app.ui-canvas-type-structure/_view-body)))
    (is (not (contains? by-ref :app.ui-canvas-bindings/_body)))
    (is (not (contains? by-ref :app.ui-canvas-inheritance/_body)))))


(deftest lexical-readers-use-one-reference-without-exposing-a-synthetic-input
  (let [source :items-provider
        base {:parent :core.collections/count
              :input {source {:type :sequence} :coll {:type :sequence}}
              :bind {source [:ref :personal/items] :coll [:project [source]]}}
        inherited (assoc base :bind {source [:ref :personal/items]
                                     [:a :coll] [:project [source]]
                                     [:b :coll] [:project [source]]})]
    (doseq [definition [base inherited]]
      (is (= {:coll {:ref :personal/items}} (:args (compiler/component definition)))))
    (doseq [invalid [(assoc-in inherited [:bind [:b :other]] [:project [source]])
                     (assoc-in inherited [:bind [:a :coll]] [:value "unexpected"])
                     (assoc-in base [:bind source] [:value :personal/items])
                     (assoc base :args {})]]
      (is (thrown? clojure.lang.ExceptionInfo (compiler/component invalid))))))


(deftest component-compiler-follows-declared-order-and-list-item-type
  (let [source {:parent :example/base
                :input {:test {} :then {} :else {} :label {:type :text}}
                :bind {:else [:list-builder {:tail :append-only :items [[:project [:label]]]}]
                       :then [:value :example/tag]
                       :test [:ref :example/test]}}
        args (:args (compiler/component source))]
    (is (= [:test :then :else] (keys args)))
    (is (= [{:as :label :type :text}] (:else args)))
    (is (= {:value :example/tag} (:then args)))
    (is (= {:ref :example/test} (:test args)))))
