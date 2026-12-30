(ns graphden.input.editor-constructors-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.editor.cohort-preparation :as cohort]
    [graphden.editor.component-bundle :as bundle]
    [graphden.editor.component-config :as config]
    [graphden.editor.component-templates :as components]
    [graphden.editor.config-templates :as templates]
    [graphden.editor.root-legacy :as legacy]
    [graphden.editor.root-migration-parse :as root]
    [graphden.executor.browser-input :as browser-input]
    [graphden.executor.browser-source :as source]
    [graphden.executor.registry.core :as registry]
    [graphden.input.access :as access]
    [graphden.input.editor-captures :as captures]
    [graphden.input.editor-constructors :as constructors]
    [graphden.input.editor-projections :as projections]
    [graphden.input.editor-types :as editor-types]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.native-packages :as packages]
    [graphden.types.core :as types]))


(defn- fixture-implementations
  [type-id]
  (let [signatures (into {}
                         (for [[label args] {:list {:items [:list :any]}
                                             :zipmap {:keys '[:list k] :vals '[:list v]}
                                             :merge {:maps '[:list [:union :null [:map a :any]]]}}
                               :let [parent (ids/fn-id "core.collections" label)]]
                           [parent {:args args :effects #{} :constructor-kind :lists
                                    :physical-abi {:arguments (into {} (for [key (keys args)]
                                                                         [key {:field-id (ids/slot-id parent key)
                                                                               :type-id type-id}]))}}]))
        id (ids/fn-id "core.logic" :const)
        signature {:args {:value 'a} :return 'a :effects #{} :constructor-kind :reference
                   :physical-abi {:arguments {:value {:field-id (ids/slot-id id :value) :type-id type-id}}}}]
    (with-meta {} {::owned/native-signatures (assoc signatures id signature)})))


(defn- signed-fields
  [type-id]
  (constructors/native-list-fields (fixture-implementations type-id)))


(def ^:private native-constructors
  (constructors/native-constructors (fixture-implementations (ids/primitive-fn-id :sequence))))


(def ^:private list-fields (signed-fields (ids/primitive-fn-id :sequence)))


(deftest native-lists-require-the-boot-field-receipts
  (is (= 4 (count list-fields)))
  (is (empty? (signed-fields (random-uuid))))
  (is (empty? (constructors/native-list-fields {}))))


(defn- check-lists!
  [records]
  (let [owners (into {} (map (juxt :id identity)) (filter #(= :fn (:kind %)) records))
        items (group-by :binding-id (filter #(= :binding-list-item (:kind %)) records))]
    (doseq [{:keys [fn-id slot-id id] :as edge} records :when (:list-append edge)]
      (let [input (random-uuid)
            owner (assoc (owners fn-id) :namespace-id (random-uuid) :input-type-fn-id input)
            parent (first (:parent-ids owner))
            installed {:native-constructors native-constructors :native-list-fields list-fields :fns {parent {:input-type-fn-id input}}
                       :slots {slot-id {:type-fn-id (ids/primitive-fn-id :sequence)}}
                       :members {input [{:slot-id slot-id}]}}
            [link & declarations] (constructors/materialize installed owner edge (reverse (items id)))
            recover #(constructors/project installed owner link %)
            [operation recovered] (recover (reverse declarations))
            clean #(into {} (remove (comp nil? val)) %)]
        (is (= (clean edge) operation))
        (is (= (mapv clean (items id)) recovered))
        (is (thrown? clojure.lang.ExceptionInfo (recover (rest declarations))))
        (is (thrown? clojure.lang.ExceptionInfo (recover (conj declarations (first declarations)))))
        (is (thrown? clojure.lang.ExceptionInfo
              (recover (map #(if (= :fn-slot (:kind %)) (update % :position inc) %) declarations))))
        (is (thrown? clojure.lang.ExceptionInfo
              (recover (map #(if (= :input-binding (:kind %)) (assoc % :fn-id (random-uuid)) %) declarations))))))))


(deftest every-personal-component-retains-its-ordered-expressions
  (doseq [[component {:keys [roles]}] config/component-contracts]
    (let [role-ids (zipmap roles (repeatedly (count roles) random-uuid))
          {:keys [records]} (templates/personalize (str "editor-config." (random-uuid)) component role-ids (random-uuid))]
      (is (some :list-append records))
      (check-lists! records))))


(defn- check-applications!
  [records]
  (let [groups (group-by :kind records)
        by-owner (group-by :fn-id (:binding groups))
        home (random-uuid)
        owners (into {} (for [{:keys [id parent-ids] :as row} (:fn groups)
                              :when (by-owner id)]
                          [id (assoc row :namespace-id home :input-type-fn-id (ids/uuid-v5 (first parent-ids) "input"))]))
        installed (reduce (fn [catalog [id {:keys [input-type-fn-id parent-ids return-type-fn-id]}]]
                            (let [parent (first parent-ids)
                                  fields (mapv #(select-keys % [:slot-id]) (by-owner id))]
                              (-> catalog
                                  (assoc-in [:fns parent] {:id parent :input-type-fn-id input-type-fn-id})
                                  (assoc-in [:fns input-type-fn-id] {:id input-type-fn-id})
                                  (assoc-in [:fns return-type-fn-id] {:id return-type-fn-id})
                                  (assoc-in [:members input-type-fn-id] fields)
                                  (update :slots (fnil into {}) (for [{:keys [slot-id]} fields]
                                                                  [slot-id {:type-fn-id (ids/primitive-fn-id :sequence)}])))))
                          {:native-constructors native-constructors :native-list-fields list-fields} owners)
        physical (constructors/storage-rows installed owners (:binding groups) (:binding-list-item groups))
        rows (group-by :kind physical)
        select (fn [k kind ids] (filter #((set ids) (k %)) (rows kind)))
        edges (select :fn-id :input-binding (keys owners))
        recover #(constructors/applications installed owners % (constantly nil) (partial select :id) (partial select :fn-id))
        recovered (recover edges)
        clean #(set (map (fn [row] (into {} (remove (comp nil? val)) row)) %))]
    (is (every? #(constructors/native? installed %) (vals owners)))
    (is (= (clean (:binding groups)) (clean (map first recovered))))
    (is (= (clean (:binding-list-item groups)) (clean (mapcat second recovered))))
    (is (thrown? clojure.lang.ExceptionInfo (recover (next edges))))
    (is (thrown? clojure.lang.ExceptionInfo (recover (map #(assoc % :ref-fn-id (random-uuid)) edges))))))


(deftest every-personal-template-retains-function-identities
  (doseq [[component {:keys [roles]}] config/component-contracts]
    (let [role-ids (zipmap roles (repeatedly (count roles) random-uuid))]
      (check-applications! (:records (templates/personalize (str "editor-config." (random-uuid)) component role-ids nil))))))


(deftest creation-set-is-bound-to-the-verified-expression-and-branch
  (let [branch (random-uuid)
        row {:id (random-uuid) :fn-id (random-uuid) :scope-path [] :target-path [(random-uuid)]
             :expression-kind "value" :value-present true :value false}
        version (assoc row :input-binding-id (:id row) :branch-id branch :id (random-uuid))
        check #(access/assert-write! :input-binding %)
        version! #(access/assert-write! :input-binding-version %)
        delayed (access/with-binding-creates branch [row]
                                             (fn []
                                               (is (nil? (check row)))
                                               (is (nil? (version! version)))
                                               (is (thrown? clojure.lang.ExceptionInfo (check (assoc row :value true))))
                                               (is (thrown? clojure.lang.ExceptionInfo (version! (assoc version :deleted-at (java.util.Date.)))))
                                               (is (thrown? clojure.lang.ExceptionInfo (version! (assoc version :branch-id (random-uuid)))))
                                               (is (thrown? clojure.lang.ExceptionInfo (check (assoc row :fn-id (random-uuid)))))
                                               (bound-fn [] (check row))))]
    (is (thrown? clojure.lang.ExceptionInfo (delayed)))
    (is (thrown? clojure.lang.ExceptionInfo (access/with-binding-creates branch [row row] (constantly nil))))))


(deftest personal-root-retains-its-callbacks-and-renamed-inputs
  (let [home (random-uuid)
        config (into {} (for [[component {:keys [roles]}] legacy/components]
                          [component (zipmap roles (repeatedly (count roles) random-uuid))]))
        parsed (root/parse (str "root-migration." (random-uuid)) config)
        groups (group-by :kind (projections/declare-inputs
                                 (map #(cond-> % (= :fn (:kind %)) (assoc :namespace-id home)) (:records parsed))))
        rows (group-by :kind (projections/storage-rows groups))
        installed {:fns {} :members {} :bindings {}}
        select (fn [k kind ids] (filter #((set ids) (k %)) (rows kind)))
        collect (fn [query!] (browser-input/collect installed (:fn groups) (constantly nil) (partial select :id) query!))
        query! (partial select :fn-id)
        [members operations items functions] (collect query!)
        graph {:fns functions :slots (:slot groups) :fn-slots members :bindings operations :list-items items}
        clean #(set (map (fn [row] (into {} (remove (comp nil? val)) (dissoc row :kind))) %))]
    (is (seq members))
    (is (empty? items))
    (is (= (clean (:fn-slot groups)) (clean members)))
    (is (= (clean (:binding groups)) (clean operations)))
    (is (= graph (browser-input/check! installed graph)))
    (is (thrown? clojure.lang.ExceptionInfo
          (collect (fn [kind ids]
                     (map #(if (= "projection" (:expression-kind %))
                             (assoc % :projection-path [(random-uuid)]) %)
                          (query! kind ids))))))))


(deftest repeated-use-of-one-callback-argument-keeps-one-public-address
  (let [[parent type-id callback owner home public internal target] (repeatedly 8 random-uuid)
        projection {:expression-kind "projection" :target-path [internal] :scope-path [(random-uuid)]
                    :projection-path [public] :projection-scope-path []}
        installed {:fns {parent {:id parent :input-type-fn-id type-id}}
                   :members {type-id [{:slot-id public}]}
                   :bindings {parent [projection (assoc projection :scope-path [(random-uuid)])
                                      (assoc projection :target-path [public])]}}
        parent-row {:id callback :parent-ids [parent] :input-type-fn-id type-id}
        [row] (projections/declare-inputs [{:kind :fn :id owner :namespace-id home :parent-ids [callback]}])
        edge {:kind :binding :id (random-uuid) :fn-id owner :slot-id internal :value-present false :ref-fn-id target}
        groups {:fn [row] :binding [edge]}
        paths #(projections/public-addresses % {callback parent-row} {owner row})
        rows (group-by :kind (projections/storage-rows groups (paths installed)))
        inputs (:input-binding rows)
        recover #(projections/collect {owner row} % (constantly nil)
                                      (fn [_ _] (:fn rows)) (constantly []) (paths installed))]
    (is (= [[public]] (mapv :target-path inputs)))
    (let [direct (assoc edge :slot-id public :id (ids/binding-id owner public))
          stored (projections/storage-rows (assoc groups :binding [direct]) (paths installed))]
      (is (= [(dissoc direct :kind)] (:bindings (recover (filter #(= :input-binding (:kind %)) stored))))))
    (is (= [(dissoc edge :kind)] (:bindings (recover inputs))))
    (is (thrown? clojure.lang.ExceptionInfo (recover [(assoc (first inputs) :target-path [internal])])))
    (is (= {} (get (paths (assoc-in installed [:bindings parent 0 :target-path] [(random-uuid)])) owner)))))


(deftest component-copy-preserves-ordered-children-and-declared-inputs
  (let [parent (ids/fn-id "web.html" :hiccup)
        node (ids/fn-id "web.html" :hiccup-node)
        children (ids/slot-id parent :children)
        sequence-id (ids/primitive-fn-id :sequence)
        domain [:union :text :int [:list :any]]
        receipt {:effects #{} :args {:children [:list domain]} :return domain
                 :physical-abi {:return-type-id node :arguments {:children {:field-id children :type-id sequence-id}}}}
        signatures (into {parent receipt}
                         (for [[ns-name label field type] [["core.strings" :str :parts :any]
                                                           ["core.collections" :concat :colls [:list :any]]
                                                           ["core.arithmetic" :add :nums :numeric]
                                                           ["core.arithmetic" :lte :nums :numeric]]
                               :let [id (ids/fn-id ns-name label)]]
                           [id {:effects #{} :args {field [:list type]}
                                :physical-abi {:arguments {field {:field-id (ids/slot-id id field)
                                                                  :type-id sequence-id}}}}]))
        fields (merge list-fields (constructors/native-list-fields (with-meta {} {::owned/native-signatures signatures})))
        installed (reduce-kv (fn [m field {:keys [parent]}]
                               (let [input (ids/uuid-v5 parent "input")]
                                 (-> m
                                     (assoc-in [:fns parent] {:id parent :input-type-fn-id input})
                                     (assoc-in [:slots field] {:type-fn-id sequence-id})
                                     (update-in [:members input] (fnil conj []) {:slot-id field}))))
                             {:native-constructors native-constructors :native-list-fields fields
                              :fns {node {:id node :name "hiccup-node"}
                                    (ids/fn-id "app.ui-canvas" :canvas-view-fields)
                                    {:id (ids/fn-id "app.ui-canvas" :canvas-view-fields)
                                     :parent-ids [(ids/fn-id "core.collections" :zipmap)]}}
                              :bindings {}} fields)
        home (random-uuid)]
    (doseq [component (conj (keys components/groups) nil)]
      (let [raw (:records (bundle/parse "personal.ui" component nil nil {}))
            records (projections/declare-inputs (mapv #(cond-> % (= :fn (:kind %)) (assoc :namespace-id home)) raw)
                                                (partial editor-types/declaration? installed))
            groups (group-by :kind records)
            store #(binding [source/*installed-inputs* %] (cohort/storage-rows records))
            rows (group-by :kind (store installed))
            select (fn [k kind ids] (filter #((set ids) (k %)) (rows kind)))
            capture (fn [authorize!]
                      (browser-input/collect installed (:fn groups) authorize! (partial select :id) (partial select :fn-id)))
            [members operations items functions] (capture (constantly nil))
            graph {:fns functions :slots (:slot groups) :fn-slots members :bindings operations :list-items items}
            clean #(set (map (fn [row] (into {} (remove (comp nil? val)) (dissoc row :kind))) %))]
        (is (= (clean (:fn-slot groups)) (clean members)))
        (when-let [scoped (first (filter #(seq (:scope-path %)) (:input-binding rows)))]
          (is (thrown? clojure.lang.ExceptionInfo
                (browser-input/collect installed (:fn groups) (constantly nil) (partial select :id)
                                       (fn [kind ids]
                                         (map #(if (= scoped %) (assoc % :projection-path [(random-uuid)]) %)
                                              (select :fn-id kind ids)))))))
        (when-let [row (first (filter #(editor-types/declaration? installed %) functions))]
          (is (not (editor-types/declaration? installed (assoc row :return-type-fn-id node))))
          (is (not (editor-types/declaration? installed (assoc row :constraint [:fn {} :int])))))
        (is (seq items))
        (is (= (clean (:binding-list-item groups)) (clean items)))
        (is (= (clean (:binding groups)) (clean operations)))
        (is (= graph (browser-input/check! installed graph)))
        (is (= (set (map :id (:fn rows)))
               (into (set (map :id functions)) (keys (browser-input/generated-owners installed graph)))))
        (when (= :fn-picker component)
          (is (thrown? clojure.lang.ExceptionInfo (store (update installed :fns dissoc node)))))
        (is (thrown? clojure.lang.ExceptionInfo (capture #(when (:constraint %) :denied))))
        (is (thrown? clojure.lang.ExceptionInfo (browser-input/check! installed (update graph :list-items pop))))))))


(deftest borrowed-native-arguments-require-both-receipts-and-the-callee-binding
  (let [[parent callee caller child p-type c-type] (repeatedly 6 random-uuid)
        receiver (ids/slot-id parent :text)
        borrowed (ids/slot-id callee :text)
        installed {:fns {parent {:input-type-fn-id p-type} callee {:input-type-fn-id c-type}}
                   :slots {receiver {:name "text"} borrowed {:name "text"}}
                   :members {p-type [{:slot-id receiver}] c-type [{:slot-id borrowed}]}}
        owners {caller {:parent-ids [parent]} child {:parent-ids [callee]}}
        argument {:kind :binding :fn-id caller :slot-id borrowed :ref-fn-id child
                  :id (ids/binding-id caller borrowed)}
        value {:kind :binding :fn-id child :slot-id borrowed :value-present true :value "hello"}
        resolve-edge #(first (captures/resolve-receivers % owners %2))]
    (is (= (assoc argument :slot-id receiver :id (ids/binding-id caller receiver))
           (resolve-edge installed [argument value])))
    (is (= argument (resolve-edge installed [argument])))
    (doseq [descriptor [p-type c-type]]
      (is (= argument (resolve-edge (update installed :members dissoc descriptor) [argument value]))))
    (is (thrown? clojure.lang.ExceptionInfo (resolve-edge installed [(assoc argument :id (random-uuid)) value])))
    (is (thrown? clojure.lang.ExceptionInfo
          (resolve-edge installed [argument value (assoc value :fn-id caller :slot-id receiver)])))))


(deftest constructors-require-pure-consistent-native-evidence
  (let [parent (random-uuid)
        field (ids/slot-id parent :payload)
        signature {:constructor-kind :reference :effects #{} :args {:payload 't} :return 't
                   :physical-abi {:arguments {:payload {:field-id field :type-id (random-uuid)}}}}
        catalog #(constructors/native-constructors (with-meta {} {::owned/native-signatures {parent %}}))]
    (is (= {parent {:kind :reference :fields #{field}}} (catalog signature)))
    (doseq [invalid [(assoc signature :effects #{:io}) (dissoc signature :effects)
                     (assoc signature :return 'other) (dissoc signature :constructor-kind)
                     (assoc-in signature [:physical-abi :arguments :payload :field-id] (random-uuid))]]
      (is (empty? (catalog invalid))))))


(deftest native-constructor-properties-reach-the-installed-catalog
  (binding [registry/*rich-types-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (let [defs (select-keys (:base-fn-defs (packages/load-native ["core"])) [:const :merge :zipmap :list])
          {:keys [native-signatures]} (registry/prepare-native-declarations! defs {} nil)
          implementations (with-meta {} {::owned/native-signatures native-signatures})
          catalog (constructors/native-constructors implementations)]
      (is (= {:reference 1 :lists 3} (frequencies (map :kind (vals catalog)))))
      (is (= 4 (count (constructors/native-list-fields implementations)))))))


(deftest shared-captures-preserve-all-bound-fields-in-stable-order
  (let [owner (random-uuid)
        input (random-uuid)
        owners {owner {:id owner :input-type-fn-id input}}
        slots (sort [(random-uuid) (random-uuid)])
        claims (mapv (fn [id] {:id (ids/binding-id owner id) :fn-id owner :slot-id id :value-present true}) slots)
        external (set (for [slot slots] [owner slot]))
        links #(vec (captures/links owners {:binding %} external))
        stored (links claims)
        edges (mapv #(assoc % :expression-kind "value" :target-path [(:slot-id %)]) claims)
        project #(captures/projected-members owners {input owner} %1 %2
                                             (fn [_ ids] (map (fn [id] {:id id :source-slot-id (random-uuid)}) ids)))]
    (is (= stored (links (reverse claims))))
    (is (= [0 1] (mapv :position (sort-by :slot-id stored))))
    (is (= [] (project edges (reverse stored))))
    (is (thrown? clojure.lang.ExceptionInfo (project (pop edges) stored)))
    (is (thrown? clojure.lang.ExceptionInfo (project edges (assoc-in stored [1 :position] 0))))
    (is (thrown? clojure.lang.ExceptionInfo (project edges (conj stored (first stored)))))))
