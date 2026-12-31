(ns graphden.editor.config-templates
  "Small ordinary configuration compositions. Legacy roots remain real
   dependencies; component implementations and their closures are not copied."
  (:require
    [graphden.editor.cohort-parser :as cohort]
    [graphden.editor.component-config :as config]
    [graphden.editor.component-templates :as components]
    [graphden.editor.template-compiler :as compiler]
    [graphden.editor.template-source :as source]))


(defn- identity-target
  [definition]
  (let [form (get-in definition [:bind :value])]
    (when (and (vector? form) (= :ref (first form)) (= 2 (count form))
               (= :fn-ref (get-in definition [:configure [:value] :type])))
      (second form))))


(defn interfaces
  "Canonical parse declarations only. Publication separately authorizes the
   installed dependency rows and verifies their source/type certificates."
  []
  (let [{all-fns :fns path :namespace} (source/module "app/ui-config")
        ;; Follow only the configuration template vocabulary. Unrelated browser
        ;; root helpers must not import omitted component bodies into parsing.
        fns (components/definition-closure
              (mapv #(assoc % :namespace path) all-fns)
              (mapv #(keyword path (name %))
                    [:editor-defaults :_descriptor-pair :_legacy-menu-initial
                     :_legacy-menu-update :_legacy-menu-view :_legacy-picker-view]))
        collections (source/module "core/collections")
        identity-targets (filter #(and (keyword? %) (namespace %))
                                 (keep identity-target fns))
        entries (map components/identity-interface identity-targets)]
    (into (components/interface-definitions) (map compiler/interface)
          (concat entries (map #(assoc % :namespace path) fns)
                  (map #(assoc % :namespace "core.collections")
                       (filter #(contains? #{:into :merge} (:name %)) (:fns collections)))
                  (map #(assoc % :namespace "web.graph-metadata")
                       (:fns (source/module "web/graph-metadata")))))))


(defn- role-entry
  [root label role target]
  (assoc (source/pairs [[:value :role] [:value :fn-id]] [[:value role] [:ref target]])
         :name label :namespace root :return-type :app.ui-config/_component-entry))


(defn- role-list
  [root label targets]
  {:name label :namespace root :parent :core.collections/list
   :return-type :app.ui-config/_component-entries
   :input {:items {:type [:list :any]}}
   :bind {:items (source/references targets)}})


(defn- editor
  [root sources]
  {:name :editor :namespace root :parent :core.collections/merge
   :input {:maps {:type [:list [:union :null [:map 'a :any]]]}}
   :bind {:maps (source/references (into [:app.ui-config/editor-defaults] sources))}})


(defn- record-components
  [root reference]
  (let [roles [[:account-menu :initial :_legacy-menu-initial]
               [:account-menu :update :_legacy-menu-update]
               [:account-menu :view :_legacy-menu-view]
               [:fn-picker :view :_legacy-picker-view]]
        local #(keyword (str "_legacy-" (name %1) "-" (name %2)))
        identity-name #(str (name (local %1 %2)) "-identity")
        entries (mapv (fn [[group role _]]
                        (role-entry root (local group role) role (keyword root (identity-name group role))))
                      roles)
        identities (mapv (fn [[group role getter]]
                           {:name (keyword (identity-name group role))
                            :namespace root :parent (keyword "app.ui-config" (name getter))
                            :input {:coll {:type :app.ui-components/_ui-components-identities}}
                            :bind {:coll [:ref reference]}}) roles)
        groups (mapv (fn [group]
                       (role-list root (keyword (str "_legacy-" (name group) "-entries"))
                                  (for [[component role] roles :when (= group component)]
                                    (keyword root (name (local component role))))))
                     [:account-menu :fn-picker])]
    (into (into entries identities)
          (conj groups
                (assoc (source/pairs [[:ref :app.ui-config/_account-menu-view-id] [:ref :app.ui-config/_fn-picker-view-id]]
                                     [[:ref (keyword root "_legacy-account-menu-entries")]
                                      [:ref (keyword root "_legacy-fn-picker-entries")]])
                       :name :_legacy-components :namespace root)))))


(defn- list-components
  [root reference]
  (let [input (fn [path label]
                (some #(when (= label (:name %)) (:input %)) (:fns (source/module path))))]
    [{:name :_legacy-descriptor-pairs :namespace root :parent :core.hof/map
      :input (input "core/hof" :map)
      :bind {:coll [:ref reference] :func [:ref :app.ui-config/_descriptor-pair]}}
     {:name :_legacy-components :namespace root :parent :core.collections/into
      :input (input "core/collections" :into)
      :bind {:to [:value {}] :from [:ref (keyword root "_legacy-descriptor-pairs")]}}]))


(defn definitions
  "Compose defaults with a previously authorized record, list or map manifest."
  [root reference record-format?]
  (cond
    (nil? reference) [{:name :editor :namespace root :parent :app.ui-config/editor-defaults}]
    (= :map record-format?) [(editor root [reference])]
    :else (conj (if record-format? (record-components root reference) (list-components root reference))
                (editor root [(keyword root "_legacy-components")]))))


(defn parse
  "Parse a fresh configuration cohort. Actual source-authorized UUID aliases
   are parser-only: no component implementation or shared helper is copied."
  ([root legacy-id legacy-record?]
   (parse root legacy-id legacy-record? nil))
  ([root legacy-id legacy-record? prior-id]
   (when (or (and legacy-id (not (uuid? legacy-id)))
             (and prior-id (or (not (uuid? prior-id)) (nil? legacy-id)))
             (not (contains? #{nil true false :map} legacy-record?)))
     (throw (ex-info "Invalid configuration composition"
                     {:type :browser-plan/unsupported :reason :invalid-configuration})))
   (let [reference (when legacy-id (keyword root "_retained-manifest"))
         prior-reference (when prior-id (keyword root "_prior-editor"))
         cohort-definitions (mapv (fn [definition]
                                    (if (and prior-id (= :editor (:name definition)))
                                      (update-in definition [:bind :maps 1 :items]
                                                 #(into [(first %) [:ref prior-reference]] (rest %)))
                                      definition))
                                  (definitions root reference legacy-record?))
         references (cond-> {} reference (assoc reference legacy-id)
                            prior-reference (assoc prior-reference prior-id))]
     (assoc (cohort/parse-cohort root :editor (mapv compiler/component cohort-definitions) references (interfaces))
            :retained-reference reference))))


(defn personalize
  "Create only ordinary role children and descriptor constructors. Parents
   are actual current role identities; existing edits remain inherited."
  [root component roles prior-id]
  (let [ordered (filterv #(contains? roles %) [:initial :update :view :query])]
    (when-not (and (contains? config/component-contracts component)
                   (= (set ordered) (set (keys roles)))
                   (config/valid-roles? component ordered)
                   (every? uuid? (vals roles)) (or (nil? prior-id) (uuid? prior-id)))
      (throw (ex-info "Invalid component inheritance"
                      {:type :browser-plan/unsupported :reason :invalid-configuration})))
    (let [local #(keyword root (str (name component) "-" (name %)))
          role-reference #(keyword root (str "_role-parent-" (name %)))
          identity-name #(keyword root (str "_role-identity-" (name %)))
          entry-name #(keyword root (str "_role-entry-" (name %)))
          prior-reference (when prior-id (keyword root "_prior-editor"))
          cohort-definitions (vec
                               (concat
                                 (map (fn [role]
                                        {:name (keyword (name (local role))) :namespace root
                                         :parent (role-reference role)}) ordered)
                                 (map (fn [role]
                                        (assoc (source/identity-expression (local role))
                                               :name (keyword (name (identity-name role)))
                                               :namespace root :return-type :fn-ref)) ordered)
                                 (map (fn [role]
                                        (role-entry root (keyword (name (entry-name role))) role (identity-name role))) ordered)
                                 [(role-list root :_personal-entries (map entry-name ordered))
                                  (assoc (source/pairs [[:ref (keyword "app.ui-config" (str "_" (name component) "-view-id"))]]
                                                       [[:ref (keyword root "_personal-entries")]])
                                         :name :_personal-components :namespace root)
                                  (editor root (cond-> []
                                                 prior-reference (conj prior-reference)
                                                 true (conj (keyword root "_personal-components"))))]))
          references (cond-> (into {} (map (fn [[role id]] [(role-reference role) id])) roles)
                       prior-reference (assoc prior-reference prior-id))]
      (cohort/parse-cohort root :editor (mapv compiler/component cohort-definitions) references (interfaces)))))
