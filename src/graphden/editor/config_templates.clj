(ns graphden.editor.config-templates
  "Small ordinary configuration compositions. Legacy roots remain real
   dependencies; component implementations and their closures are not copied."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [graphden.editor.cohort-parser :as cohort]
    [graphden.editor.component-config :as config]
    [graphden.editor.component-templates :as components]
    [graphden.editor.template-compiler :as compiler]))


(defn- module
  [path]
  (edn/read-string (slurp (io/resource (str "packages/" path "/fns.edn")))))


(defn- identity-target
  [definition]
  (if (contains? definition :bind)
    (let [form (get-in definition [:bind :value])]
      (when (and (vector? form) (= :ref (first form)) (= 2 (count form))
                 (= :fn-ref (get-in definition [:configure [:value] :type])))
        (second form)))
    (get-in definition [:args :value :ref])))


(defn interfaces
  "Canonical parse declarations only. Publication separately authorizes the
   installed dependency rows and verifies their source/type certificates."
  []
  (let [{all-fns :fns path :namespace} (module "app/ui-config")
        ;; Follow only the configuration template vocabulary. Unrelated browser
        ;; root helpers must not import omitted component bodies into parsing.
        fns (components/definition-closure
              (mapv #(assoc % :namespace path) all-fns)
              (mapv #(keyword path (name %))
                    [:editor-defaults :_descriptor-pair :_legacy-menu-initial
                     :_legacy-menu-update :_legacy-menu-view :_legacy-picker-view]))
        collections (module "core/collections")
        identity-targets (filter #(and (keyword? %) (namespace %))
                                 (keep identity-target fns))
        entries (map components/identity-interface identity-targets)]
    (into (components/interface-definitions) (map compiler/interface)
          (concat entries (map #(assoc % :namespace path) fns)
                  (map #(assoc % :namespace "core.collections")
                       (filter #(contains? #{:into :merge} (:name %)) (:fns collections)))
                  (map #(assoc % :namespace "web.graph-metadata")
                       (:fns (module "web/graph-metadata")))))))


(defn- legacy-record
  [root reference]
  (let [roles [[:account-menu :initial :_legacy-menu-initial]
               [:account-menu :update :_legacy-menu-update]
               [:account-menu :view :_legacy-menu-view]
               [:fn-picker :view :_legacy-picker-view]]
        local #(keyword (str "_legacy-" (name %1) "-" (name %2)))
        entries (mapv (fn [[group role _]]
                        {:name (local group role) :namespace root :parent :core.collections/zipmap
                         :return-type :app.ui-config/_component-entry
                         :args {:keys [{:value :role} {:value :fn-id}]
                                :vals [{:value role} (keyword root (str (name (local group role)) "-identity"))]}})
                      roles)
        identities (mapv (fn [[group role getter]]
                           {:name (keyword (str (name (local group role)) "-identity"))
                            :namespace root :parent (keyword "app.ui-config" (name getter))
                            :args {:coll {:ref reference}}}) roles)
        groups (mapv (fn [group]
                       {:name (keyword (str "_legacy-" (name group) "-entries")) :namespace root
                        :parent :core.collections/list :return-type :app.ui-config/_component-entries
                        :args {:items (mapv (fn [[entry-group role]] (keyword root (name (local entry-group role))))
                                            (filter #(= group (first %)) roles))}})
                     [:account-menu :fn-picker])]
    (into (into entries identities)
          (conj groups
                {:name :_legacy-components :namespace root :parent :core.collections/zipmap
                 :args {:keys [:app.ui-config/_account-menu-view-id :app.ui-config/_fn-picker-view-id]
                        :vals [(keyword root "_legacy-account-menu-entries")
                               (keyword root "_legacy-fn-picker-entries")]}}))))


(defn definitions
  "Use a fresh parser namespace/identity cohort, then persist in the exact
   authorized home. Never derive cross-organization identity from a home path.
   The legacy reference is an internal alias for one source-authorized UUID."
  [root legacy-reference legacy-record?]
  (if-not legacy-reference
    [{:name :editor :namespace root :parent :app.ui-config/editor-defaults}]
    (into (cond
            (= :map legacy-record?) []
            legacy-record? (legacy-record root legacy-reference)
            :else [{:name :_legacy-descriptor-pairs :namespace root :parent :core.hof/map
                    :args {:coll {:ref legacy-reference} :func {:ref :app.ui-config/_descriptor-pair}}}
                   {:name :_legacy-components :namespace root :parent :core.collections/into
                    :args {:to {:value {}} :from (keyword root "_legacy-descriptor-pairs")}}])
          [{:name :editor :namespace root :parent :core.collections/merge
            :args {:maps [:app.ui-config/editor-defaults
                          (if (= :map legacy-record?) {:ref legacy-reference} (keyword root "_legacy-components"))]}}])))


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
                                      (update-in definition [:args :maps]
                                                 #(into [(first %) {:ref prior-reference}] (rest %)))
                                      definition))
                                  (definitions root reference legacy-record?))
         references (cond-> {} reference (assoc reference legacy-id)
                            prior-reference (assoc prior-reference prior-id))]
     (assoc (cohort/parse-cohort root :editor cohort-definitions references (interfaces))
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
                                        {:name (keyword (name (identity-name role))) :namespace root
                                         :parent :core.logic/const :return-type :fn-ref
                                         :args {:value {:ref (local role) :type :fn-ref}}}) ordered)
                                 (map (fn [role]
                                        {:name (keyword (name (entry-name role))) :namespace root
                                         :parent :core.collections/zipmap :return-type :app.ui-config/_component-entry
                                         :args {:keys [{:value :role} {:value :fn-id}]
                                                :vals [{:value role} (identity-name role)]}}) ordered)
                                 [{:name :_personal-entries :namespace root :parent :core.collections/list
                                   :return-type :app.ui-config/_component-entries
                                   :args {:items (mapv entry-name ordered)}}
                                  {:name :_personal-components :namespace root :parent :core.collections/zipmap
                                   :args {:keys [(keyword "app.ui-config" (str "_" (name component) "-view-id"))]
                                          :vals [(keyword root "_personal-entries")]}}
                                  {:name :editor :namespace root :parent :core.collections/merge
                                   :args {:maps (cond-> [:app.ui-config/editor-defaults]
                                                  prior-reference (conj {:ref prior-reference})
                                                  true (conj (keyword root "_personal-components")))}}]))
          references (cond-> (into {} (map (fn [[role id]] [(role-reference role) id])) roles)
                       prior-reference (assoc prior-reference prior-id))]
      (cohort/parse-cohort root :editor cohort-definitions references (interfaces)))))
