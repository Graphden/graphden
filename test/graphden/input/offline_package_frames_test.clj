(ns graphden.input.offline-package-frames-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-package-frames :as frames]))


(deftest reference-pins-are-independent-of-the-local-plan
  (let [before {:fn [{:id (random-uuid)}]}
        image {:input-binding [{:id (random-uuid) :fn-id (random-uuid) :scope-path [] :target-path [(random-uuid)]
                                :expression-kind "value" :value-present true :value false}]}
        pins {:source-fingerprint (migration/fingerprint before) :image-fingerprint (migration/fingerprint image)}
        verify #(frames/with-reference %1 %2 pins (constantly :checked))]
    (is (= :checked (verify before image)))
    (is (thrown? clojure.lang.ExceptionInfo (verify {} image)))
    (is (thrown? clojure.lang.ExceptionInfo (verify before (assoc-in image [:input-binding 0 :value] nil))))))


(deftest an-installed-frame-can-add-wiring-but-no-executable-payload
  (let [[owner input slot member child edge field root namespace-id] (repeatedly 9 random-uuid)
        row {:id owner :namespace-id namespace-id :input-type-fn-id input}
        start {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"}
        writer {:id edge :fn-id owner :scope-path [] :target-path [field] :expression-kind "ref" :ref-fn-id child}
        event (assoc writer :id (random-uuid) :input-binding-id edge :branch-id root
                     :created-at #inst "2026-01-02" :author-label "local")
        port {:id member :fn-id input :slot-id slot :position 0}
        route {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [field]
               :expression-kind "projection" :projection-scope-path [] :projection-path [slot] :value-present false}
        local {:fns {owner row input {:id input}} :fields {slot {:id slot :name "input"}}
               :bindings {owner [writer]} :by-id {edge writer}}
        package (-> local (assoc-in [:members input] [port]) (update-in [:bindings owner] conj route))
        original {owner [{:id owner :name "test"} [] [] [] []]}
        ctx {:stock package :target local :original original :installed original :root root
             :histories {:fn {owner [start]}} :projected {edge [event]}}
        propose #(#'frames/candidate % owner)
        frame (propose ctx)
        additions (:additions (#'frames/install {:additions {:fn-slot [] :fn-slot-version []
                                                             :input-binding [] :input-binding-version []}} frame))]
    (is (= [route] (:input-binding additions)))
    (is (= [port] (:fn-slot additions)))
    (is (= (:created-at start) (get-in additions [:fn-slot-version 0 :created-at])))
    (is (= (:created-at event) (get-in additions [:input-binding-version 0 :created-at])))
    (is (= "local" (get-in additions [:input-binding-version 0 :author-label])))
    (doseq [[k v] [[:ref-fn-id child] [:value false] [:value-present true] [:expression-kind "value"]
                   [:resolver-fn-id child] [:org-id (random-uuid)] [:scope-path []]]]
      (is (nil? (propose (assoc-in ctx [:stock :bindings owner 1 k] v))) k))
    (doseq [changed [(assoc-in ctx [:installed owner 0 :name] "edited")
                     (assoc-in ctx [:projected edge 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:histories :fn owner 0 :deleted-at] #inst "2026-01-03")
                     (update-in ctx [:histories :fn owner] conj start)
                     (assoc-in ctx [:target :bindings owner 0 :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:stock :members input 0 :input-default] {:value nil})
                     (assoc-in ctx [:stock :fields slot :name] "changed")]]
      (is (nil? (propose changed))))))


(deftest every-inherited-reference-and-resolver-must-match
  (let [[owner parent child resolver] (repeatedly 4 random-uuid)
        graph {:fns {owner {:parent-ids [parent]}}
               :bindings {parent [{:ref-fn-id child :resolver-fn-id resolver}] child [{:ref-fn-id owner}]}}
        expected #{owner parent child resolver}]
    (is (= expected (#'frames/matched-closure graph expected owner)))
    (doseq [id expected]
      (is (nil? (#'frames/matched-closure graph (disj expected id) owner))))))
