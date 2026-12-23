(ns graphden.input.offline-html-page-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-html-page :as page]))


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
