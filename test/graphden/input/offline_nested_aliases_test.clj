(ns graphden.input.offline-nested-aliases-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-nested-aliases :as aliases]))


(deftest a-caller-can-only-supply-the-alias-at-the-exact-inherited-use
  (let [[owner outer inner other slot input-alias source] (repeatedly 7 random-uuid)
        index {:by-id {outer {:ref-fn-id owner} other {:ref-fn-id (random-uuid)}}
               :fields {input-alias {:name "choice"} source {:name "choice"}}}
        row {:id (random-uuid) :scope-path [outer inner] :target-path [slot]
             :expression-kind "projection" :projection-scope-path [] :projection-path [source]}
        relay #(#'aliases/relay index owner [inner] slot input-alias %)]
    (is (= (assoc row :scope-path [outer] :target-path [input-alias]) (relay row)))
    (doseq [changed [(assoc row :scope-path [other inner])
                     (assoc row :scope-path [outer other])
                     (assoc row :target-path [source])
                     (assoc row :expression-kind "ref")
                     (assoc row :projection-scope-path [outer])
                     (assoc row :projection-path [other])]]
      (is (thrown? clojure.lang.ExceptionInfo (relay changed))))))


(deftest moving-the-writer-preserves-its-version-and-rejects-overlap
  (let [[owner slot input-alias edge id version] (repeatedly 6 random-uuid)
        raw {:id id :fn-id owner :scope-path [] :target-path [slot]}
        moved (assoc raw :scope-path [edge] :expression-kind "projection" :projection-path [input-alias] :projection-scope-path [])
        from [[owner []] [slot]]
        to [[owner [edge]] [slot]]
        plan {:mapping {:binding-origins {from id}}
              :additions {:input-binding [raw] :input-binding-version [(assoc raw :id version :input-binding-id id)]}}
        install #(#'aliases/install % {:by-id {id raw}} [{:moves [moved]}])
        result (install plan)]
    (is (= {to id} (get-in result [:mapping :binding-origins])))
    (is (= [moved] (get-in result [:additions :input-binding])))
    (is (= [(assoc moved :id version :input-binding-id id)] (get-in result [:additions :input-binding-version])))
    (is (thrown? clojure.lang.ExceptionInfo (install (assoc-in plan [:mapping :binding-origins to] (random-uuid)))))
    (is (thrown? clojure.lang.ExceptionInfo (install (assoc-in plan [:additions :input-binding-version] []))))))
