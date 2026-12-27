(ns graphden.input.offline-rendered-page-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as html]
    [graphden.input.offline-preview-pages :as preview-pages]
    [graphden.input.offline-public-inputs :as inputs]
    [graphden.input.offline-rendered-page :as rendered]
    [graphden.packages.records.ids :as ids]))


(deftest html-child-relays-retain-their-writer-and-version
  (let [inner (random-uuid)
        preview (ids/fn-id "app.editor" :_pv-page-html)
        page (ids/fn-id "app.page" :html-page-rendered)
        root (random-uuid)
        nested (random-uuid)
        stamp {:id (random-uuid) :branch-id (random-uuid) :change-id (random-uuid) :change-revision 1}
        order [:title :head :body :scripts]
        options (zipmap order (repeatedly #(hash-map :field (random-uuid))))
        slot #(get-in options [% :field])
        transferred #(migration/derived-id :public-html-field (slot %))
        members (mapv (fn [key] {:id (random-uuid) :slot-id (slot key) :fn-id nested}) [:title :head :scripts])
        rows (vec (for [owner [inner preview] key order]
                    (cond-> {:id (ids/binding-id owner (slot key)) :fn-id owner :scope-path [] :target-path [(slot key)]}
                      (= inner owner) (assoc :type-override-fn-id (ids/primitive-fn-id :sequence))
                      (and (= preview owner) (#{:head :scripts} key)) (assoc :expression-kind "ref" :ref-fn-id (random-uuid)))))
        version (fn [fk row] (assoc (merge stamp row) :id (random-uuid) fk (:id row)))
        data {:fn-slot members :fn-slot-version (mapv (partial version :fn-slot-id) members)
              :input-binding rows :input-binding-version (mapv (partial version :input-binding-id) rows)}
        target {:fns {page {:input-type-fn-id root} inner {:input-type-fn-id nested}}
                :members {root [{:position 0}] nested members} :bindings (group-by :fn-id rows)}
        issues (into [{:code :rename-projection-required :entity :fn :id preview}
                      {:code :rename-projection-required :entity :fn :id inner}]
                     (for [{:keys [fn-id target-path id]} rows :when (or (= preview fn-id) (= [(slot :body)] target-path))]
                       {:code :cross-reference-input :entity :binding :id id}))
        plan {:exceptions issues :additions data
              :mapping {:binding-origins (into {} (map (juxt (juxt (juxt :fn-id :scope-path) :target-path) :id)) rows)}}
        replay #(#'rendered/amend % target options {:direct #{preview} :inner inner :stamp stamp :order order})
        result (replay plan)
        stored (into {} (map (juxt :id identity)) (get-in result [:additions :input-binding]))
        versions (into {} (map (juxt :input-binding-id identity)) (get-in result [:additions :input-binding-version]))]
    (is (empty? (:exceptions result)))
    (is (= (mapv transferred order)
           (mapv :slot-id (filter #(= root (:fn-id %)) (get-in result [:additions :fn-slot])))))
    (doseq [{:keys [id input-binding-id]} (:input-binding-version data)]
      (is (= id (:id (versions input-binding-id))))
      (is (= (dissoc (stored input-binding-id) :id)
             (select-keys (versions input-binding-id) (keys (dissoc (stored input-binding-id) :id))))))
    (doseq [[key input-alias] [[:title :pv-title] [:body :pv-body]]]
      (let [id (ids/binding-id preview (slot key))]
        (is (= id (get-in result [:mapping :binding-origins [[preview []] [(transferred key)]]])))
        (is (= [(ids/slot-id preview input-alias)] (:projection-path (stored id))))))
    (is (nil? (replay (assoc-in plan [:additions :fn-slot-version 0 :change-revision] 2))))
    (is (nil? (replay (assoc-in plan [:mapping :binding-origins [[preview []] [(transferred :title)]]] (random-uuid)))))
    (is (nil? (replay (update plan :exceptions pop))))))


(deftest general-replay-defers-only-a-complete-archived-html-family
  (let [renderer (ids/fn-id "app.page" :html-page-rendered)
        preview (ids/fn-id "app.editor" :_pv-page-html)
        render (ids/fn-id "web.html" :render-hiccup)
        hiccup (ids/slot-id render :hiccup)
        inner (random-uuid)
        direct (into #{preview} (repeatedly 5 random-uuid))
        options (into {} (map (fn [key] [key {:field (random-uuid)}])) [:title :head :body :scripts])
        writer (fn [owner field] {:id (ids/binding-id owner field) :fn-id owner :slot-id field})
        rows (into [(writer inner (get-in options [:body :field]))]
                   (for [owner direct {:keys [field]} (vals options)] (writer owner field)))
        branch (random-uuid)
        stamp {:branch-id branch :change-id (random-uuid) :change-revision 1}
        source {:branch [{:id branch}]
                :binding (conj rows (assoc (writer renderer hiccup) :ref-fn-id inner))
                :binding-version (mapv #(assoc (merge stamp %) :binding-id (:id %)) rows)
                :fn-version (mapv #(assoc stamp :fn-id %) (conj direct inner))}
        graph (constantly {:children-by-fn {renderer direct preview (repeatedly 3 random-uuid)}})
        history {:graph graph :latest 2 :cuts (sorted-set 1 2) :births {renderer 1}}]
    (with-redefs [html/original-options (constantly options)]
      (is (= (set (map :id rows)) (rendered/pending-writers source history)))
      (is (nil? (rendered/pending-writers (assoc-in source [:binding-version 0 :value] "changed") history)))
      (is (nil? (rendered/pending-writers (update source :binding rest) history)))
      (is (nil? (rendered/pending-writers (assoc-in source [:branch 0 :base-branch-id] (random-uuid)) history))))))


(deftest editor-asset-instances-stay-in-the-calling-package
  (let [app (random-uuid)
        web (random-uuid)
        branch (random-uuid)
        stamp {:branch-id branch :change-id (random-uuid) :change-revision 1 :created-at (java.time.Instant/now)}
        roles [:htmx :tag :attrs :conj :assoc :hiccup]
        fns (zipmap roles (repeatedly random-uuid))
        nodes (mapv (fn [role]
                      {:id (fns role) :namespace-id (if (= role :htmx) app web)
                       :name (name role) :input-type-fn-id (random-uuid)}) roles)
        edges (into {} (for [k [:map :key :tag :children :element-attrs :item :head :url :caller :collection :value]]
                         [k {:id (random-uuid) :slot-id (random-uuid) :fn-id (fns :htmx)}]))
        inputs (mapv #(assoc % :scope-path [] :target-path [(:slot-id %)]) (vals edges))
        version (fn [fk row] (assoc (merge row stamp) fk (:id row) :id (random-uuid)))
        source {:binding-version (mapv (partial version :binding-id) (vals edges))}
        target {:fn nodes :fn-version (mapv (partial version :fn-id) nodes) :input-binding inputs}
        plan {:additions {:input-binding inputs}
              :mapping {:binding-origins (into {} (map (fn [{:keys [fn-id target-path id]}]
                                                         [[[fn-id []] target-path] id])) inputs)}}
        replay #(#'html/asset-instance source plan % branch {:fns fns :edges edges})
        additions (get-in (replay target) [:additions :fn])]
    (is (= 3 (count additions)))
    (is (= #{app} (set (map :namespace-id additions))))
    (is (nil? (replay (update-in target [:fn 0] dissoc :namespace-id))))
    (is (nil? (replay (update target :fn conj {:id (random-uuid) :namespace-id app :name "_private-assets-tag"}))))))


(deftest preview-options-preserve-the-original-writer-and-alias
  (let [[root input member] (repeatedly 3 random-uuid)
        preview (ids/fn-id "app.editor" :_pv-page-html)
        field (ids/slot-id (ids/fn-id "web.html" :html-page) :title)
        alias-id (ids/slot-id preview :pv-title)
        writer (ids/binding-id preview field)
        birth {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"
               :fn-id input :slot-id alias-id :fn-slot-id member}
        event {:id (random-uuid) :branch-id root :created-at #inst "2026-01-02" :fn-id preview
               :binding-id writer :slot-id field :value-present false}
        current (assoc (migration/path-binding {} event true)
                       :target-path [(migration/derived-id :public-html-field field)])
        ctx {:root root :histories {:binding {writer [event]}} :member-events {member [birth]}
             :graph {:slot-map {alias-id {:id alias-id}}} :projected {writer [current]}
             :target {:fields {alias-id {:name "pv-title" :source-slot-id field}}
                      :members {input [{:id member :slot-id alias-id}]}}}
        check #(#'rendered/preview-edit % input :title field)]
    (is (= [writer {:expression-kind "projection" :projection-scope-path [] :projection-path [alias-id]}]
           (check ctx)))
    (doseq [changed [(assoc-in ctx [:member-events member 0 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:target :fields alias-id :source-slot-id] (random-uuid))
                     (assoc-in ctx [:projected writer 0 :target-path] [field])
                     (assoc-in ctx [:projected writer 0 :author-label] "changed")
                     (assoc-in ctx [:histories :binding writer 0 :value-present] true)
                     (update-in ctx [:target :members input] conj {:id (random-uuid) :slot-id alias-id})]]
      (is (nil? (check changed))))))


(deftest preview-labels-follow-the-final-shared-readers
  (let [[owner root change] (repeatedly 3 random-uuid)
        [old start later] (mapv #(hash-map :id (random-uuid) :branch-id root :fn-id owner
                                           :change-id change :change-revision 7 :created-at (java.util.Date. %))
                                [1 2 3])
        entries [{:ext-name :request :optional? false} {:ext-name :default :optional? true}]
        labels [{:public-name "request"} {:public-name "default"}]
        current {:entries entries :labels labels}
        replay (fn [versions events]
                 (#'preview-pages/stable-labels
                  {:root root :source {:fn-version events} :graph current
                   :timeline (delay {:graph versions}) :list-paths (delay {})}
                  owner {} #{owner}))
        events [old start later]
        versions (zipmap (map :created-at events) [{} current current])]
    (with-redefs [surface/public-free-entries (fn [_ g] (:entries g))
                  inputs/supplied-labels (fn [_ _ _ g _] (:labels g))]
      (is (= [labels start] (replay versions events)))
      (is (nil? (replay (assoc versions (:created-at old) current) events)))
      (is (nil? (replay (assoc-in versions [(:created-at later) :labels] []) events)))
      (is (nil? (replay versions (conj events (assoc start :id (random-uuid) :change-id (random-uuid)))))))))
