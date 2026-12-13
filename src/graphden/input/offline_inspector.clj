(ns graphden.input.offline-inspector
  "Restore captured lint suppression lists shared by inspector routes."
  (:require
    [graphden.input.offline-form-captures :as captures]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.packages.records.ids :as ids]))


(defn replay
  [source plan history trusted]
  (let [editor (partial ids/fn-id "app.editor")
        suppressed (ids/slot-id (editor :_lint-suppression-keys) :suppressed)
        producers (into #{} (map editor) [:_plint-suppressed :_plint-supp-appended :_plint-supp-removed])
        pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(and (= suppressed (:slot-id %)) (producers (:ref-fn-id %)) (pending (:id %)))
                         (:binding source))]
    (if (and (= (count producers) (count writers))
             (= producers (set (map :ref-fn-id writers))))
      (let [target (ordinary/index-target source plan)
            claims (captures/unary-reference-claims source target history writers)]
        (or (ordinary/install-group source plan claims
                                    #(ordinary/verifies-inherited-values? target claims trusted %))
            plan))
      plan)))
