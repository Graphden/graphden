(ns graphden.editor.component-bundle-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.editor.component-bundle :as bundle]
    [graphden.editor.component-config :as config]
    [graphden.editor.component-templates :as templates]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.composition.core :as composition]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.core :as types]))


(deftest selected-copies-contain-only-the-required-owned-closure
  (doseq [[group child] templates/groups]
    (let [root (str "personal.selected-" (name group))
          {:keys [definitions records]} (bundle/parse root group nil nil {})
          paths (set (map :namespace definitions))
          names (set (map :name definitions))]
      (is (= (cond-> #{root (str root "." child)}
               (= group :account-menu) (conj (str root ".theme"))) paths))
      (is (contains? names :ui))
      (is (not (contains? names :theme)) "a selected component never copies the theme entry")
      (is (not-any? names [:account-menu-query :account-menu-component :recents-component :_root-base-view])
          "Selected legacy copies keep their role closure without importing separate root entrypoints")
      (is (<= (count definitions) (count (filter #(= :fn (:kind %)) records))))
      (when (= group :canvas-values)
        (let [view-id (ids/fn-id (str root ".canvas-values") :canvas-values-view)
              fields-id (ids/fn-id "app.ui-canvas" :canvas-view-fields)
              view (first (filter #(= view-id (:id %)) records))]
          (is (= [fields-id] (:parent-ids view)))
          (is (contains? (bundle/external-identities records) fields-id))
          (is (not-any? #(= fields-id (:id %)) records)
              "the fixed public helper is authorized externally, never copied under its installed identity"))))))


(defn- manifest-operation-records
  []
  (concat (ids/boot-primitive-records)
          (mapcat #(parse/parse-fn-def % {})
                  (filter #(contains? #{[:const "core.logic"] [:list "core.collections"]
                                        [:zipmap "core.collections"] [:concat "core.collections"]}
                                      [(:name %) (:namespace %)])
                          (templates/interface-definitions)))))


(deftest immutable-extension-keeps-the-authored-manifest-reference
  (let [old-root "personal.retained-picker"
        new-root "personal.added-recents"
        old (bundle/parse old-root :fn-picker nil nil {})
        old-id (ids/fn-id old-root :ui)
        retained-ref (keyword new-root (str "_retained-target-" old-id))
        added (bundle/parse new-root :recents retained-ref nil {retained-ref old-id})
        records (concat (manifest-operation-records)
                        (map #(cond-> % (= old-id (:id %)) (assoc :name nil)) (:records old)) (:records added))
        grouped (group-by :kind records)
        graph {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
               :bindings (:binding grouped) :list-items (:binding-list-item grouped)}]
    (is (= {:fn-picker {:view (ids/fn-id (str old-root ".picker") :picker-view)}
            :recents {:initial (ids/fn-id (str new-root ".recents") :recents-initial)
                      :update (ids/fn-id (str new-root ".recents") :recents-update)
                      :view (ids/fn-id (str new-root ".recents") :recents-view)}}
           (config/configuration graph (ids/fn-id new-root :ui))))
    (is (some #(= old-id (:ref-fn-id %)) (:records added)))
    (is (not-any? #(= old-id (:id %)) (:records added)) "retained identities are never part of the create-only receipt")))


(deftest legacy-adapter-keeps-original-entry-identities-through-fixed-descriptors
  (let [root "personal.legacy-addition"
        retained {:account-menu {:initial (random-uuid) :update (random-uuid) :view (random-uuid)}
                  :fn-picker {:view (random-uuid)}}
        reference #(keyword root (str "_retained-target-" %))
        legacy (update-vals retained #(update-vals % reference))
        names (into {} (mapcat #(map (fn [id] [(reference id) id]) (vals %))) (vals retained))
        added (bundle/parse root :recents nil legacy names)
        graph (bundle/graph (concat (manifest-operation-records) (:records added)))
        actual (config/configuration graph (ids/fn-id root :ui))]
    (is (= retained (select-keys actual [:account-menu :fn-picker])))
    (is (= (ids/fn-id (str root ".recents") :recents-view) (get-in actual [:recents :view])))
    (doseq [[_ {:keys [id reference]}] config/component-contracts]
      (is (= id (ids/fn-id (namespace reference) (keyword (name reference))))))))


(deftest template-identity-targets-never-hide-an-ordinary-reference
  (let [target (random-uuid)
        slot {:kind :slot :id (random-uuid) :type-fn-id ids/fn-ref-type-id}
        identity-binding {:kind :binding :id (random-uuid) :fn-id (random-uuid)
                          :slot-id (:id slot)
                          :type-override-fn-id ids/fn-ref-type-id :ref-fn-id target :value-present false}]
    (is (= #{target} (bundle/identity-targets [identity-binding])))
    (let [inherited (dissoc identity-binding :type-override-fn-id)]
      (is (= #{target} (bundle/identity-targets [slot inherited])))
      (is (= #{} (bundle/identity-targets [inherited])))
      (is (= #{} (bundle/identity-targets [slot (assoc inherited :type-override-fn-id (random-uuid))]))))
    (is (= #{} (bundle/identity-targets [(assoc identity-binding :resolver-fn-id (random-uuid))])))
    (is (= #{} (bundle/identity-targets [identity-binding {:kind :binding-list-item :ref-fn-id target}])))
    (is (= #{} (bundle/identity-targets [(assoc identity-binding :value-present true :value "mixed")])))))


(deftest real-parser-keeps-every-copy-owned-and-color-form-compatible
  (binding [tenancy/*current-org* "acme"]
    (let [root "users.alice.ui-test"
          {:keys [records]} (bundle/parse root)
          fns (filter #(= :fn (:kind %)) records)
          expected (templates/definitions root)
          expected-ids (set (map #(ids/fn-id (:namespace %) (:name %)) expected))
          ;; V2 modules name the private helpers before the parser runs.
          ;; Include every unexpected row too, so no extra identity escapes the check.
          anonymous (filter #(or (not (contains? expected-ids (:id %)))
                                 (re-matches #"_anon-.*" (or (:name %) ""))) fns)
          owned-paths (set (map :namespace expected))
          color-id (ids/fn-id "core.refinements" :color)
          wrapper-id (ids/fn-id (str root ".theme") :color-const)
          const-slot (ids/slot-id (ids/fn-id "core.logic" :const) :value)
          wrapper-binding (first (filter #(and (= :binding (:kind %))
                                               (= wrapper-id (:fn-id %))
                                               (= const-slot (:slot-id %))) records))]
      (is (= (count expected) (count (filter #(contains? expected-ids (:id %)) fns))))
      (is (seq anonymous))
      (is (every? #(contains? owned-paths (:namespace-id %)) anonymous))
      (is (every? #(and (re-matches #"_anon-[0-9a-f]{16}" (:name %))
                        (= (:id %) (ids/fn-id (:namespace-id %) (keyword (:name %)))))
                  anonymous))
      (is (every? :name fns))
      (is (not-any? #(contains? #{"account-menu-query" "account-menu-component" "recents-component"
                                  "_root-base-view" "_root-initial-callable"} (:name %)) fns)
          "Full legacy copies omit unreachable root constructors and query bodies")
      (let [style-id (ids/fn-id (str root ".menu") :_account-menu-style)]
        (doseq [rule [:_account-menu-hover-rule :_account-menu-focus-rule]]
          (is (= style-id (:return-type-fn-id
                            (first (filter #(= (ids/fn-id (str root ".menu") rule) (:id %)) fns)))))))
      (is (some? wrapper-binding) "the wrapper narrows the inherited const value slot")
      (is (= color-id (:type-override-fn-id wrapper-binding)))
      (is (contains? (bundle/external-identities records) color-id))
      (is (not (contains? (bundle/external-identities records)
                          (ids/fn-id "core.refinements" :color-const))))
      (is (not (contains? (bundle/external-identities records) wrapper-id))))))


(deftest independent-personal-copies-do-not-shadow-qualified-state-contracts
  (binding [tenancy/*current-org* "acme"
            types/*type-aliases-override* (atom {})
            runtime/*per-org-aliases-override* (atom {})]
    (let [roots ["users.alice.ui-one" "users.bob.ui-two"]
          records (into (ids/boot-primitive-records) (mapcat #(:records (bundle/parse %))) roots)
          paths (into {} (map #(vector % (random-uuid))) (keep :namespace-id records))
          state-id (ids/fn-id "users.alice.ui-one.menu" :_account-menu-state)
          changed-slot (ids/slot-id state-id :active)
          records (mapv (fn [row]
                          (cond-> row
                            (:namespace-id row) (update :namespace-id paths)
                            (= :fn (:kind row)) (assoc :org-id "acme")
                            (= changed-slot (:id row)) (assoc :type-fn-id (ids/primitive-fn-id :text)))) records)
          grouped (group-by :kind records)
          graph {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
                 :bindings (:binding grouped) :list-items (:binding-list-item grouped)}]
      (runtime/register-type-aliases-from-db! graph ::two-copies
                                              (into {} (map (fn [[path id]] [id path])) paths))
      (is (= :text (:active (types/resolve-alias :users.alice.ui-one.menu/_account-menu-state))))
      (is (= :int (:active (types/resolve-alias :users.bob.ui-two.menu/_account-menu-state))))
      (doseq [root roots]
        (let [phase-id (ids/fn-id (str root ".menu") :account-menu-phase)
              expected-state (ids/fn-id (str root ".menu") :_account-menu-state)
              state-slot (first (filter #(and (= :slot (:kind %))
                                              (= (:id %) (ids/slot-id phase-id :state))) records))]
          (is (= expected-state (:type-fn-id state-slot))))))))


(deftest copied-components-preserve-private-local-twins
  (let [root "users.alice.twin-canvas"
        {:keys [records]} (bundle/parse root)
        bindings (filter #(= :binding (:kind %)) records)
        items (filter #(= :binding-list-item (:kind %)) records)]
    (doseq [[child entry body] [["canvas-inheritance" :inheritance-view :_body]
                                ["canvas-metadata" :metadata-view :_body]
                                ["canvas-type-structure" :type-structure-view :_view-body]
                                ["canvas-bindings" :bindings-view :_body]]]
      (let [path (str root "." child)
            view-id (ids/fn-id path entry)
            body-id (ids/fn-id path body)
            values (first (filter #(and (= view-id (:fn-id %))
                                        (= (ids/slot-id (ids/fn-id "core.collections" :zipmap) :vals) (:slot-id %))) bindings))]
        (is values)
        (is (= body-id (:ref-fn-id (first (filter #(and (= (:id values) (:binding-id %))
                                                        (zero? (:position %))) items)))))
        (is (not (contains? (bundle/external-identities records) body-id)))))))


(deftest generated-names-do-not-authorize-extra-writes
  (let [prepare composition/prepare-compositions]
    (with-redefs [composition/prepare-compositions
                  (fn [definitions names shapes]
                    (let [path (:namespace (first definitions))
                          label :_anon-0123456789abcdef]
                      (update (prepare definitions names shapes) :records conj
                              {:kind :fn :id (ids/fn-id path label)
                               :name (name label) :namespace-id path})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unsupported anonymous dependencies"
            (bundle/parse "personal.unexpected" :fn-picker nil nil {}))))))
