(ns graphden.input.offline-public-inputs-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.input.offline-public-inputs :as inputs]))


(deftest recovered-labels-preserve-physical-identities
  (let [[owner outer inner status body] (repeatedly 5 random-uuid)
        ports {status :status body :body}
        route {:kind :input-field :address [[owner [outer inner]] [status]] :whole-bindable? true}
        local {:kind :input-field :address [[owner []] [body]] :whole-bindable? true}
        path [:map :map :code]
        analysis {:status :checked :public-input {:routes {path route [:body] local}}}
        labels (inputs/labels owner ports analysis)]
    (is (= 1 (count labels)))
    (is (= {:fn-id owner :scope-path [outer inner] :target-path [status]
            :public-root true :public-name "status" :value-present false}
           (dissoc (first labels) :id)))
    (is (uuid? (:id (first labels))))
    (is (= labels (inputs/labels owner ports analysis)))
    (testing "never relabel a subset, a foreign scope, or a duplicate use"
      (doseq [changed [(assoc analysis :status :invalid)
                       (assoc-in analysis [:public-input :routes path :whole-bindable?] false)
                       (assoc-in analysis [:public-input :routes path :address] [[inner [outer inner]] [status]])
                       (assoc-in analysis [:public-input :routes [:other :code]]
                                 (assoc route :address [[owner [outer]] [status]]))
                       (update-in analysis [:public-input :routes] dissoc [:body])]]
        (is (nil? (inputs/labels owner ports changed))))
      (is (nil? (inputs/labels owner (assoc ports body :different) analysis)))
      (is (nil? (inputs/labels owner (assoc ports status :body) analysis)))
      (is (nil? (inputs/labels owner (assoc ports status :bad/name) analysis))))))
