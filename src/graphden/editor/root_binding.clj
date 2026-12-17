(ns graphden.editor.root-binding
  "The editor handler's two graph edges: a static root fallback and a
   protected, graph-visible personal-root resolver."
  (:require
    [graphden.editor.config-resolution :as resolution]
    [graphden.input.read-view :as view]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.binding-read :as binding-read]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]))


(def ^:private handler-id (ids/fn-id "app.editor" :_editor-handler))
(def ^:private carrier-id (ids/fn-id "app.editor" :client-handler))
(def ^:private root-slot-id (ids/slot-id carrier-id :root))
(def ^:private selector-slot-id (ids/slot-id carrier-id :root-selector))


(defn- reject!
  [reason]
  (throw (ex-info "Editor root binding is unavailable"
                  {:type :browser-plan/unsupported :reason reason})))


(defn- static-ref?
  [rows expected]
  (let [row (first rows)]
    (and (= 1 (count rows))
         (uuid? (:ref-fn-id row))
         (or (nil? expected) (= expected (:ref-fn-id row)))
         (nil? (:value row)) (not (:value-present row))
         (nil? (:resolver-fn-id row)) (nil? (:type-override-fn-id row))
         (not (:list-append row)) (not (:list-closed row)) (not (:terminal row)))))


(defn- owned-handler
  [storage]
  (let [handler (sp/read-entity storage :fn handler-id)]
    (when-not (and handler (owned/owned-fn-id? handler-id)
                   (= tenancy/public-org (or (:org-id handler) tenancy/public-org)))
      (reject! :root-owner))
    handler))


(defn- capture-slots
  "Read and validate both exact handler bindings in the current snapshot."
  [storage]
  ;; The bounded query charges all handler identities before filtering by slot.
  (let [bindings (binding-read/owner-bindings storage handler-id)
        roots (binding-read/exact-slot bindings root-slot-id)
        selectors (binding-read/exact-slot bindings selector-slot-id)]
    (when-not (and (static-ref? roots nil)
                   (static-ref? selectors resolution/root-resolver-id))
      (reject! :root-binding))
    {:root (:ref-fn-id (first roots))
     :root-row (first roots)
     :selector-row (first selectors)}))


(defn- capture-input
  "Read the editor's identity edges from the caller's authorized V2 snapshot."
  [storage authorize! handler]
  (let [bindings (view/owner-bindings storage handler-id authorize!)
        root-rows (filterv #(= [root-slot-id] (:target-path %)) bindings)
        selector-rows (filterv #(= [selector-slot-id] (:target-path %)) bindings)
        [root] root-rows
        [bound-selector] selector-rows]
    (when-not (and (uuid? (:input-type-fn-id handler)) (= [carrier-id] (:parent-ids handler))
                   (static-ref? root-rows nil)
                   (static-ref? selector-rows resolution/root-resolver-id)
                   (every? #(= ["ref" []] ((juxt :expression-kind :scope-path) %)) [root bound-selector]))
      (reject! :root-binding))
    {:root (:ref-fn-id root) :root-row root :selector-row bound-selector}))


(defn capture-structured!
  "Read the authorized V2 bindings used by the installed editor route."
  [storage authorize!]
  (capture-input storage authorize! (owned-handler storage)))


(defn capture!
  "Select the handler's declared representation before reading its edges.
   An invalid structured binding cannot fall back to an archived row."
  [storage authorize!]
  (let [handler (owned-handler storage)]
    (if (some? (:input-type-fn-id handler))
      (capture-input storage authorize! handler)
      (capture-slots storage))))


(defn http-execution-view
  "Keep the editor configuration for browser selection and prepare the HTML
   route's independent execution view from the same authorized snapshot."
  [storage authorize!]
  (let [{:keys [root-row selector-row] :as metadata} (capture-structured! storage authorize!)]
    {:metadata metadata
     :execution (view/collect-execution-projection storage (ids/fn-id "app.routes" :editor) authorize!
                                                   [root-row selector-row] #{handler-id carrier-id})}))


(defn selected-root
  "Apply the resolver's personal identity to the handler's static fallback."
  [handler-root choice]
  (if (= resolution/default-root-id (:id choice)) handler-root (:id choice)))
