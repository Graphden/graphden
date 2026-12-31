(ns graphden.editor.component-templates
  "Copy only the installed personal UI templates. No client EDN, database
   user code, implementation text or arbitrary asset path enters this bundle."
  (:require
    [clojure.string :as str]
    [graphden.editor.component-config :as config]
    [graphden.editor.template-compiler :as compiler]
    [graphden.editor.template-source :as source]
    [graphden.packages.rebase :as rebase]
    [graphden.packages.records.ids :as ids]
    [graphden.ui.component-contracts :as shipped]))


(def ^:private abi-names
  (into {}
        (for [[path names] [["core.logic" [:const :if :equal? :nil? :coalesce]]
                            ["core.collections" [:list :get :assoc :zipmap :count :take :concat :vals]]
                            ["core.arithmetic" [:add :mod :lte]]
                            ["core.hof" [:map :filter :group-by :partition-by :sort-by]]
                            ["core.strings" [:str :str-starts-with? :str-lower :str-trim :str-contains? :str-clip]]
                            ["web.html" [:hiccup]]]
              name names]
          [name (keyword path (clojure.core/name name))])))


(def ^:private public-type-names
  (into {} (map #(vector % (keyword "core.refinements" (name %))))
        [:nullable-text :color :non-negative-int :text-map :keyword-map :text-keyed-map :keyword-or-text]))


(defn- installed-definitions
  [module]
  (let [{:keys [fns private-fns]} (source/module module)]
    (into fns private-fns)))


(defn identity-interface
  "Parse-only identity metadata. It supplies no callable slots or body authority."
  [reference]
  {:namespace (namespace reference) :name (keyword (name reference))})


(defn interface-definitions
  "Fixed parse-time interfaces, not a dump of tenant definitions. The import
   resolves slots against these shipped declarations, then checks every actual
   installed dependency under source authorization before writing anything."
  []
  (let [modules {"core/logic" ["core.logic" #{:const :if :equal? :nil? :coalesce}]
                 "core/collections" ["core.collections" #{:list :get :assoc :assoc-fn :zipmap :count :take :concat :vals}]
                 "core/arithmetic" ["core.arithmetic" #{:add :mod :lte}]
                 "core/hof" ["core.hof" #{:map :filter :group-by :partition-by :sort-by}]
                 "core/strings" ["core.strings" #{:str :str-starts-with? :str-lower :str-trim :str-contains? :str-clip}]
                 "web/html" ["web.html" #{:hiccup :hiccup-node}]
                 "core/refinements" ["core.refinements" (set (keys public-type-names))]
                 "app/ui-canvas" ["app.ui-canvas" #{:canvas-view-fields}]
                 "app/ui-components" ["app.ui-components" #{:ui-components :_ui-components-identities :ui-component-entry :ui-component-entries
                                                            :ui-component-descriptor :ui-component-manifest}]}
        structural (mapcat (fn [[module [path names]]]
                             (map #(assoc % :namespace path)
                                  (filter #(contains? names (:name %)) (installed-definitions module))))
                           modules)
        ;; Installed component discriminators are only const/fn-ref targets in
        ;; this fixed template parser. Do not import their omitted body refs
        ;; into the structural interface index. Actual source authorization
        ;; reads the installed graph separately before any write/export.
        identities (map (comp identity-interface :reference val) config/component-contracts)]
    (into (mapv compiler/interface structural) identities)))


(defn definition-closure
  "Select local authored dependencies by reference positions, never literals."
  [definitions roots]
  (rebase/definition-closure definitions roots))


(defn- copy-module
  [module destination]
  (let [definitions (installed-definitions module)
        local-names (set (map :name definitions))
        fixed-names (merge public-type-names abi-names)
        source-path (str/replace module "/" ".")
        qualify (fn [reference]
                  (let [local (if (= source-path (namespace reference))
                                (keyword (name reference)) reference)]
                    (if (contains? local-names local) (keyword destination (name local))
                        (get fixed-names reference reference))))]
    (mapv #(assoc (rebase/rewrite-references % qualify) :namespace destination) definitions)))


(defn- manifest
  [root label descriptors]
  {:name label :namespace root :parent :core.collections/list
   :return-type :app.ui-components/ui-component-manifest
   :input {:items {:type [:list :any]}}
   :bind {:items (source/references descriptors)}})


(defn component-definitions
  "Ordinary descriptor graphs with terminal identity wrappers."
  [root prefix shipped roles]
  (let [local (fn [suffix] (keyword (str "_" prefix "-" suffix)))
        reference (fn [suffix] (keyword root (name (local suffix))))
        identity-row (fn [suffix target]
                       (assoc (source/identity-expression target)
                              :name (local suffix) :namespace root :return-type :uuid))
        record (fn [suffix result labels values]
                 (assoc (source/pairs (for [label labels] [:value label]) values)
                        :name (local suffix) :namespace root :return-type result))]
    (into [(identity-row "component-id" shipped)
           {:name (local "entries") :namespace root :parent :core.collections/list
            :input {:items {:type [:list :any]}} :return-type :app.ui-components/ui-component-entries
            :bind {:items (source/references (map #(reference (str (name (first %)) "-entry")) roles))}}
           (record "descriptor" :app.ui-components/ui-component-descriptor
                   [:component-id :entries] [[:ref (reference "component-id")] [:ref (reference "entries")]])]
          (mapcat (fn [[role target]]
                    (let [id (str (name role) "-id")]
                      [(identity-row id target)
                       (record (str (name role) "-entry") :app.ui-components/ui-component-entry
                               [:role :fn-id] [[:value role] [:ref (reference id)]])])) roles))))


(defn- theme-parents
  [theme]
  (into {}
        (for [reference (distinct (keep #(get-in % [:theme-leaves :parent]) shipped/templates))
              :let [module (str/replace (namespace reference) "." "/")
                    label (keyword (name reference))
                    parent (some #(when (= label (:name %)) %) (installed-definitions module))]]
          (do
            (when-not (:input parent)
              (throw (ex-info "Installed UI templates are unavailable" {:type :browser-plan/unsupported})))
            [reference (assoc parent :namespace theme)]))))


(defn- copy-template
  [root parents relocate {:keys [component suffix entries theme-leaves]}]
  (let [path (namespace (get-in config/component-contracts [component :reference]))
        destination (str root "." suffix)
        {:keys [parent bindings]} theme-leaves]
    (when-not (every? #(= path (namespace (second %))) entries)
      (throw (ex-info "Inconsistent UI template namespace" {:component component})))
    (mapv (fn [definition]
            ;; Replacing the whole binding also replaces its input contract.
            ;; The source may have a different arity or public projection.
            (rebase/rewrite-references
              (if-let [bind (get bindings (:name definition))]
                (merge (select-keys definition [:namespace :name :description])
                       (select-keys (parents parent) [:input :return-type])
                       {:parent parent :bind bind})
                definition)
              relocate))
          (copy-module (str/replace path "." "/") destination))))


(defn- component-descriptors
  [root]
  (mapcat (fn [{:keys [component suffix entries]}]
            (component-definitions root suffix (get-in config/component-contracts [component :reference])
                                   (mapv (fn [[role target]]
                                           [role (keyword (str root "." suffix) (name target))]) entries)))
          shipped/templates))


(defn definitions
  "Copy the shipped component closures and their shared theme into a personal namespace."
  [root]
  (let [theme (str root ".theme")
        parents (theme-parents theme)
        relocate (fn [target]
                   (if (or (contains? parents target) (= "app.ui-theme-template" (namespace target)))
                     (keyword theme (name target))
                     target))
        theme-definitions (mapv #(rebase/rewrite-references % relocate)
                                (copy-module "app/ui-theme-template" theme))
        configuration (assoc (manifest root :ui (map #(keyword root (str "_" (:suffix %) "-descriptor")) shipped/templates))
                             :description "Your ordinary component manifest. Each descriptor selects entry identities; browser effects remain host-owned.")]
    (definition-closure
      (into (conj (vec (vals parents)) configuration)
            (concat (component-descriptors root) theme-definitions
                    (mapcat (partial copy-template root parents relocate) shipped/templates)))
      [(keyword root "ui") (keyword theme "theme")])))


(def namespace-suffixes
  "Owned child namespaces reserved for the installed personal template bundle."
  (into ["theme"] (map :suffix) shipped/templates))


(def groups
  "Fixed creation choices and their personal namespace/descriptor prefixes."
  (into {} (map (juxt :component :suffix)) shipped/templates))


(defn selected-definitions
  "Copy only the chosen shipped component and its owned dependencies. Existing
   authored manifests are referenced by a new concat root, never rewritten.
   Legacy entries are adapted explicitly without copying their target bodies."
  [root group retained legacy]
  (let [prefix (get groups group)
        copied (definitions root)
        configuration (first (filter #(= :ui (:name %)) copied))
        new-list (manifest root :_new-components [(keyword root (str "_" prefix "-descriptor"))])
        legacy-defs (mapcat (fn [[component roles]]
                              (component-definitions root (str "retained-" (get groups component))
                                                     (:reference (get config/component-contracts component))
                                                     roles)) legacy)
        legacy-list (manifest root :_retained-components
                              (map #(keyword root (str "_retained-" (get groups %) "-descriptor")) (keys legacy)))
        existing (or retained (when (seq legacy) (keyword root "_retained-components")))
        configuration (if existing
                        (assoc configuration :parent :core.collections/concat
                               :input {:colls {:type [:list [:list :any]]}}
                               :bind {:colls (source/references [existing (keyword root "_new-components")])})
                        (assoc configuration :bind (:bind new-list)))
        all (into (vec (remove #(= :ui (:name %)) copied))
                  (concat [configuration] (when existing [new-list]) legacy-defs
                          (when (seq legacy) [legacy-list])))]
    (definition-closure all [(keyword root "ui")])))


(defn descriptor
  "Exact identities for catalog navigation and pre-apply cleanup registration."
  [root]
  (into {:configuration-id (str (ids/fn-id root :ui))
         :theme-id (str (ids/fn-id (str root ".theme") :theme))}
        (for [{:keys [suffix entries]} shipped/templates
              [_ target field] entries
              :when field]
          [field (str (ids/fn-id (str root "." suffix) (keyword (name target))))])))
