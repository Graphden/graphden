(ns graphden.input.conditional-record-result-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.conditional-reads :as conditional]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(deftest projected-conditional-validates-its-records-without-realizing-the-node-list
  (let [root (random-uuid) outer [root []] edge (random-uuid) scope [root [edge]]
        source [outer [(random-uuid)]]
        success {:nodes [:list :any]} error {:ok :bool :message :text}
        joined (types/make-union [success error])
        id (ids/fn-id "core.logic" :if)
        args '{:test :any :then a :else b}
        ports (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
        native {:base-fn-id id :root-entry {:fn-id id :name :if :namespace "core.logic" :control-op :choose :args args
                                            :return '[:union a b] :effects #{}}
                :argument-paths ports}
        call (fn [id address target type]
               {:address address :binding-id id :expected-type type :expression {:kind :ref :fn-id target}
                :reference {:mode :value :actual-type type}})
        invocation (fn [edge scope target type]
                     {:op :invoke :scope scope :binding-id edge :type type :target-id target})
        target (random-uuid)
        checked (reduce
                  (fn [state [port type]]
                    (let [field [scope (ports port)] edge (random-uuid) callee (random-uuid)
                          path (conj (second scope) edge)]
                      (-> state
                          (assoc-in [:analysis :scopes (second scope) :bindings field] (call edge field callee type))
                          (assoc-in [:analysis :scopes path] {:fn-id callee :signature {:return type}})
                          (assoc-in [:expressions field] (invocation edge [root path] callee type)))))
                  {:analysis {:scopes {[] {:bindings {source (call edge source target joined)}}
                                       [edge] {:fn-id target :signature-source native :signature {:return joined}}}}
                   :expressions {source (invocation edge scope target joined)}}
                  [[:then success] [:else error]])
        read-type #(conditional/shallow-record-result-type (:analysis %) (:expressions %) {scope native} source joined)
        accepted (read-type checked)]
    (is (= joined accepted))
    (when accepted
      (let [guard (validator/build accepted)
            value {:nodes (lazy-seq (throw (AssertionError. "Realized the node list")))}]
        (is (identical? value (guard value)))
        (is (thrown? clojure.lang.ExceptionInfo (guard {:nodes "invalid"})))))
    (is (nil? (read-type (assoc-in checked [:expressions source :binding-id] (random-uuid)))))
    (is (nil? (read-type (assoc-in checked [:analysis :scopes [edge] :signature-source :root-entry :effects] #{:io}))))
    (is (nil? (read-type (assoc-in checked [:expressions [scope (ports :else)] :type] success))))))
