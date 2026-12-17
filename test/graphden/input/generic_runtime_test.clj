(ns graphden.input.generic-runtime-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.generic-runtime :as generic]
    [graphden.input.variables :as variables]))


(deftest projected-map-key-remains-independent-only-through-the-original-argument
  (let [[owner native-id edge input field] (repeatedly 5 random-uuid)
        root [[owner []] [input]]
        scope [owner [edge]]
        input-alias [scope [input]]
        native [scope [field]]
        schema '[:union :null [:map k :any]]
        expected (variables/type-in-scope [owner []] schema)
        declaration (variables/type-in-scope scope schema)
        abi {:base-fn-id native-id :root-entry {:args {:map schema} :return :any}
             :argument-paths {:map [field]}}
        graph {:substitution {}
               :scopes {[edge] {:signature-source abi
                                :bindings {input-alias {:expected-type declaration :reference {:source root}}
                                           native {:expected-type declaration :reference {:source input-alias}}}}}
               :public-input {:routes {[:request] {:address root :kind :input-field :completion-type expected}}}
               :projections [{:source root :from input-alias} {:source input-alias :from native}]}
        check (fn [g] (generic/projected-domain g {scope (get-in g [:scopes [edge] :signature-source])} root expected))]
    (is (= [:union :null [:map :any :any]] (check graph)))
    (let [site {:target root :parameter :request :value-path []}
          callback (assoc (dissoc graph :public-input) :closures {input-alias {:parameters [:request] :call-sites [site]}})]
      (is (= [:union :null [:map :any :any]] (check callback)))
      (is (nil? (check (assoc-in callback [:closures input-alias :parameters] [:other]))))
      (is (nil? (check (assoc-in callback [:closures input-alias :call-sites 0 :value-path] [:body]))))
      (is (nil? (check (update-in callback [:closures input-alias :call-sites] conj site)))))
    (is (nil? (check (assoc-in graph [:scopes [edge] :signature-source :root-entry :return] 'k))))
    (is (nil? (check (assoc-in graph [:scopes [edge] :bindings native :reference :source] root))))
    (is (nil? (check (update graph :projections conj {:source root :from native}))))
    (is (nil? (check (assoc-in graph [:substitution (get-in expected [2 1])] :keyword))))
    (is (nil? (check (assoc-in graph [:substitution (get-in declaration [2 1])] :keyword))))))
