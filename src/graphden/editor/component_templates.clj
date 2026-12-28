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


(defn component-definitions
  "Ordinary descriptor graphs with terminal identity wrappers."
  [root prefix shipped roles]
  (let [local (fn [suffix] (keyword (str "_" prefix "-" suffix)))
        reference (fn [suffix] (keyword root (name (local suffix))))
        definition (fn [suffix parent args]
                     (cond-> {:name (local suffix) :namespace root :parent parent :args args}
                       (= parent :core.logic/const) (assoc :return-type :uuid)
                       (= suffix "entries") (assoc :return-type :app.ui-components/ui-component-entries)
                       (= suffix "descriptor") (assoc :return-type :app.ui-components/ui-component-descriptor)
                       (str/ends-with? suffix "-entry") (assoc :return-type :app.ui-components/ui-component-entry)))]
    (into [(definition "component-id" :core.logic/const
             {:value {:ref shipped :type :fn-ref}})
           (definition "entries" :core.collections/list
             {:items (mapv #(reference (str (name (first %)) "-entry")) roles)})
           (definition "descriptor" :core.collections/zipmap
             {:keys [{:value :component-id} {:value :entries}]
              :vals [(reference "component-id") (reference "entries")]})]
          (mapcat (fn [[role target]]
                    [(definition (str (name role) "-id") :core.logic/const
                       {:value {:ref target :type :fn-ref}})
                     (definition (str (name role) "-entry") :core.collections/zipmap
                       {:keys [{:value :role} {:value :fn-id}]
                        :vals [{:value role} (reference (str (name role) "-id"))]})]) roles))))


(defn- copy-template
  [root theme {:keys [component suffix entries bindings]}]
  (let [path (namespace (get-in config/component-contracts [component :reference]))
        destination (str root "." suffix)
        relocate (fn [target]
                   (cond
                     (= target :core.refinements/color-const) (keyword theme "color-const")
                     (= "app.ui-theme-template" (namespace target)) (keyword theme (name target))
                     :else target))]
    (when-not (every? #(= path (namespace (second %))) entries)
      (throw (ex-info "Inconsistent UI template namespace" {:component component})))
    (mapv (fn [definition]
            (let [value (get bindings (:name definition))]
              (rebase/rewrite-references
                (cond-> definition
                  value (dissoc :public-names)
                  value (assoc :bind {:value value}))
                relocate)))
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
        color-const (some #(when (= :color-const (:name %)) %) (installed-definitions "core/refinements"))
        color-parent (keyword theme "color-const")
        theme-definitions (mapv #(rebase/rewrite-references
                                   % (fn [reference]
                                       (if (= :core.refinements/color-const reference)
                                         color-parent reference)))
                                (copy-module "app/ui-theme-template" theme))
        configuration {:name :ui :namespace root :parent :core.collections/list
                       :return-type :app.ui-components/ui-component-manifest
                       :description "Your ordinary component manifest. Each descriptor selects entry identities; browser effects remain host-owned."
                       :args {:items (mapv #(keyword root (str "_" (:suffix %) "-descriptor")) shipped/templates)}}]
    (when-not color-const
      (throw (ex-info "Installed UI templates are unavailable" {:type :browser-plan/unsupported})))
    (definition-closure
      (into [(assoc color-const :namespace theme) configuration]
            (concat (component-descriptors root) theme-definitions
                    (mapcat (partial copy-template root theme) shipped/templates)))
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
        new-list (assoc configuration :name :_new-components
                        :args {:items [(keyword root (str "_" prefix "-descriptor"))]})
        legacy-defs (mapcat (fn [[component roles]]
                              (component-definitions root (str "retained-" (get groups component))
                                                     (:reference (get config/component-contracts component))
                                                     roles)) legacy)
        legacy-list {:name :_retained-components :namespace root :parent :core.collections/list
                     :return-type :app.ui-components/ui-component-manifest
                     :args {:items (mapv #(keyword root (str "_retained-" (get groups %) "-descriptor"))
                                         (keys legacy))}}
        existing (or retained (when (seq legacy) (keyword root "_retained-components")))
        configuration (if existing
                        (assoc configuration :parent :core.collections/concat
                               :args {:colls [existing (keyword root "_new-components")]})
                        (assoc configuration :args (:args new-list)))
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
