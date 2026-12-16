(ns graphden.input.offline-public-aliases-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.input.offline-public-aliases :as public]))


(deftest a-shared-port-preserves-absent-and-explicit-nil
  (let [[owner input field a b] (repeatedly 5 random-uuid)
        first-use [[owner [a]] [field]]
        second-use [[owner [b]] [field]]
        path {:required false :default? false}
        index {:fns {owner {:input-type-fn-id input}}}
        proposal (fn [left right]
                   (first (#'public/proposal index owner
                                             {:routes [[:request #{first-use second-use}]]
                                              :ports {first-use left second-use right}})))
        absent (proposal path path)
        explicit (assoc path :default? true)]
    (is (= #{[a] [b]} (set (map :scope-path (:rows absent)))))
    (is (= [field] (mapv :slot-id [(:member absent)])))
    (is (not (contains? (:member absent) :input-default)))
    (is (= {:value nil} (get-in (proposal explicit explicit) [:member :input-default])))
    (is (thrown? clojure.lang.ExceptionInfo (proposal explicit path)))))


(deftest alias-relocation-preserves-identity-and-stamp
  (let [[owner id outer inner src dst stamp] (repeatedly 7 random-uuid)
        row {:id id :fn-id owner :scope-path [outer inner] :target-path [src]
             :expression-kind "value" :value-present true :value nil}
        version (assoc row :id stamp :input-binding-id id :change-revision 3)
        port {:scope-path [inner] :target-path [src] :projection-path [dst]}
        move (first (#'public/moves [[row 1]] [{:rows [port]}]))
        plan {:mapping {:binding-origins {[[owner [outer inner]] [src]] id}}
              :additions {:input-binding [row] :input-binding-version [version]}}
        result (#'public/relocate plan move)]
    (is (= {[[owner [outer]] [dst]] id} (get-in result [:mapping :binding-origins])))
    (is (= [(assoc row :scope-path [outer] :target-path [dst])] (get-in result [:additions :input-binding])))
    (is (= [(assoc version :scope-path [outer] :target-path [dst])] (get-in result [:additions :input-binding-version])))
    (is (thrown? clojure.lang.ExceptionInfo
                 (#'public/relocate (assoc-in plan [:mapping :binding-origins [[owner [outer]] [dst]]] stamp) move)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (#'public/moves [[(assoc row :expression-kind "ref") 1]] [{:rows [port]}])))))


(deftest closed-page-assets-retain-their-list-builder-and-reader
  (let [[owner field id consumer edge] (repeatedly 5 random-uuid)
        path [(migration/derived-id :public-html-field field)]
        root [[owner []] path]
        writer {:id id :slot-id field :list-append true}
        row {:id id :fn-id owner :scope-path [] :target-path path :expression-kind "ref"
             :ref-fn-id (:builder-id (builder/origin owner field))}
        a {:projections [{:source root :from [[owner [edge]] [field]]}]
           :scopes {[] {:bindings {root {:binding-id id}}} [edge] {:fn-id consumer}}}
        check #(#'public/option-bound? {:by-id {id %1}} %2 owner writer {:field field :reader {:fn-id consumer}})]
    (is (check row a))
    (is (not (check (assoc row :ref-fn-id (random-uuid)) a)))
    (is (not (check (assoc row :target-path [field]) a)))
    (is (not (check row (assoc-in a [:scopes [edge] :fn-id] (random-uuid)))))
    (is (not (check row (update a :projections into (:projections a)))))))


(deftest optional-alias-requires-the-archived-writer-and-omission-default
  (let [[parent owner input field id producer] (repeatedly 6 random-uuid)
        optional (migration/derived-id :archived-optional-forwarded-input field)
        member {:fn-id parent :slot-id field}
        entry {:slot-id optional :input-default {:value nil}}
        writer {:id id :ref-fn-id producer}
        index {:fns {owner {:input-type-fn-id input}} :members {input [entry]}
               :bindings {owner [(assoc writer :scope-path [] :target-path [optional])]}}
        graph {:binding-by-fn-slot {[owner field] writer}}
        check #(#'public/bound-field % graph owner member)]
    (is (= optional (check index)))
    (is (thrown? clojure.lang.ExceptionInfo (check (update-in index [:members input 0] dissoc :input-default))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in index [:bindings owner 0 :id] (random-uuid)))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in index [:bindings owner 0 :ref-fn-id] (random-uuid)))))))
