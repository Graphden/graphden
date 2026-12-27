(ns graphden.input.offline-html-page-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-cdn-script :as cdn]
    [graphden.input.offline-editor-page :as editor]
    [graphden.input.offline-html-page :as page]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest positional-readers-appear-at-the-original-list-item
  (let [[first-cut between last-cut later] (map #(java.util.Date. %) (range 4))
        timeline {:cuts (sorted-set first-cut between last-cut later)
                  :graph {first-cut #{:direct} between #{:direct}
                          last-cut #{:direct :item} later #{:direct :item}}}
        starts {:direct first-cut :item last-cut}
        check (fn [history events]
                (with-redefs-fn {#'page/positional-reads (fn [sites _ _] sites)}
                  #(#'page/observed-readers history :owner :writer events)))]
    (is (= #{:direct :item} (check timeline starts)))
    (is (nil? (check timeline (assoc starts :item first-cut))))
    (is (nil? (check timeline (assoc starts :item later))))
    (is (nil? (check (update timeline :cuts disj last-cut) starts)))
    (is (nil? (check (assoc-in timeline [:graph between] #{}) starts)))
    (is (nil? (check (assoc-in timeline [:graph later] #{:direct :other}) starts)))))


(deftest option-reads-require-a-single-stable-start
  (let [[birth before start later] (map #(java.util.Date. %) (range 4))
        root (random-uuid)
        event (fn [t] {:id (random-uuid) :branch-id root :created-at t})
        options (into {} (map (fn [k] [k {:reader {:item-id (random-uuid)}}])) [:body :title :head :scripts])
        ids (map #(get-in % [:reader :item-id]) (vals options))
        ctx {:root root :histories {:fn {@#'page/page [(event birth)]}}
             :projected (into {} (map (fn [id] [id [(event start)]])) ids)}
        cuts (sorted-set birth before start later)
        sites {birth {} before {} start options later options}
        check (fn [ctx sites]
                (with-redefs-fn {#'page/option-sites identity}
                  #(#'page/option-activation (assoc ctx :timeline (delay {:cuts cuts :graph sites})) options)))]
    (is (= start (:created-at (check ctx sites))))
    (is (nil? (check ctx (assoc sites before (select-keys options [:title])))))
    (is (nil? (check ctx (assoc sites later (dissoc options :head)))))
    (is (nil? (check (assoc-in ctx [:projected (first ids)] [(event before)]) sites)))
    (is (nil? (check (update-in ctx [:projected (first ids)] conj (event later)) sites)))))


(deftest lift-only-the-matching-list-reader
  (let [paths {[:inner] [[:list :item] :outer]}
        row {:id :writer :target-path [:inner] :scope-path [:wrapper :list :item]
             :projection-scope-path [] :projection-path [:source]}]
    (is (= (assoc row :scope-path [:wrapper] :target-path [:outer]) (#'page/lift-option paths row)))
    (doseq [r [(assoc row :scope-path [:item]) (assoc row :scope-path [:wrapper :list :other])
               (assoc row :target-path [:other])]]
      (is (= r (#'page/lift-option paths r))))))


(deftest option-history-cannot-cross-branches-or-reuse-a-writer
  (let [row {:fn-id :page :id :a :scope-path [] :target-path [:title]}
        event (assoc row :branch-id :root :input-binding-id :a)
        options {:title {:field :title :reader {:slot-id :child}}}
        check (fn [versions]
                (#'page/isolated-option-writers?
                 {:timeline (delay {:root-only? #{:page}}) :root :root :projected (group-by :input-binding-id versions)}
                 {:additions {:input-binding [row] :input-binding-version versions}} options))]
    (is (check [event]))
    (is (not (check [])))
    (is (not (check [event (assoc event :branch-id :other)])))
    (is (not (check [event (assoc event :target-path [:child])])))
    (is (not (check [event (assoc event :input-binding-id :missing)])))))


(deftest installed-page-literal-follows-its-callback-edge
  (let [[owner id field read-slot first-use second-use root input record] (repeatedly 9 random-uuid)
        handler (ids/fn-id "app.page" :html-page-handler)
        renderer (ids/fn-id "app.page" :html-page-rendered)
        port (migration/derived-id :public-html-field read-slot)
        stamp {:id (random-uuid) :branch-id root :created-at (java.util.Date. 1)}
        current {:fn-id owner :scope-path [] :target-path [field] :expression-kind "value" :value "T" :value-present true}
        ctx {:root root
             :graph {:binding-by-fn-slot {[owner field] (assoc current :id id)}
                     :slot-map {field {:name "title"} read-slot {:name "title"}}}
             :histories {:binding {id [(merge stamp current {:binding-id id :slot-id field})]}}
             :projected {id [(merge stamp current {:input-binding-id id})]}
             :origins {[[owner []] [field]] id}
             :stock {:by-id {id {:target-path [port]}} :members {input [{:slot-id port :id :public}]}}
             :target {:by-id {id current first-use {:ref-fn-id handler} second-use {:ref-fn-id renderer}}
                      :fns {renderer {:input-type-fn-id record}}
                      :fields {port {:name "title"}}
                      :members {record [{:slot-id port :id :destination}]}}
             :member-events {:destination [(assoc stamp :id (random-uuid))]}}
        reader {:slot-id read-slot :callbacks [[owner nil handler first-use]] :uses [first-use second-use]}
        check (fn [c readers]
                (with-redefs [routes/literal-reader-index (fn [& _] {:complete? true :readers-by-origin {{:binding-id id} readers}})]
                  (#'page/route-literal c owner input id)))
        result (check ctx [reader])]
    (is (= [first-use second-use] (get-in result [:route :scope-path])))
    (is (= [id {:target-path [port]}] (:edit result)))
    (is (nil? (check ctx [reader reader])))
    (is (nil? (check ctx [(assoc-in reader [:callbacks 0 3] second-use)])))
    (is (nil? (check (assoc-in ctx [:member-events :destination 0 :created-at] (java.util.Date. 2)) [reader])))
    (is (nil? (check (assoc-in ctx [:origins [[owner []] [port]]] (random-uuid)) [reader])))
    (is (nil? (check (assoc-in ctx [:target :fields port :name] "body") [reader])))))


(deftest installed-script-default-starts-with-the-last-operand
  (let [[edge first-item last-item root] (repeatedly 4 random-uuid)
        event (fn [ms] {:id (random-uuid) :branch-id root :created-at (java.util.Date. ms)})
        last-event (event 3)
        events {edge [(event 1)] first-item [(event 2)] last-item [last-event]}
        activate (fn [rows]
                   (#'cdn/activation {:root root :projected rows} nil
                                     [{:scope-path [edge last-item]} {:scope-path [edge first-item]}]))]
    (is (= last-event (activate events)))
    (is (thrown? clojure.lang.ExceptionInfo (activate (dissoc events first-item))))
    (is (thrown? clojure.lang.ExceptionInfo (activate (update events edge conj (event 4)))))
    (is (thrown? clojure.lang.ExceptionInfo (activate (assoc-in events [edge 0 :branch-id] (random-uuid)))))))


(deftest editor-version-path-keeps-both-sides-of-the-changed-operand
  (let [old [:scripts :operand :hash :frontend]
        current [:scripts :operand :version :parts :hash :frontend]
        prior #(#'editor/previous-path % :operand [old])]
    (is (= old (prior current)))
    (is (nil? (prior [:other :operand :version :parts :hash :frontend])))
    (is (nil? (prior [:scripts :operand :version :parts :hash :packages])))
    (is (nil? (prior [:scripts :other :version :parts :hash :frontend])))
    (is (nil? (prior old)))))
