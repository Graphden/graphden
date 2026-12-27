(ns graphden.input.ambient-method-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [graphden.input.ambient-method :as method]
    [graphden.packages.records.ids :as ids]))


(deftest only-the-certified-application-method-gets-the-outer-request
  (let [owner (random-uuid)
        port (random-uuid)
        allocation (ids/binding-id owner port)
        handler (random-uuid)
        decoder (random-uuid)
        field (ids/slot-id decoder :request)
        scope [(random-uuid)]
        reads [[(random-uuid)] [(random-uuid)]]
        seal (str/join (repeat 64 "a"))
        issue #(method/receipt {:id owner :constraint %})
        value (method/constraint allocation scope handler decoder field reads seal)
        receipt (issue value)
        analysis {:fn-id handler
                  :scopes (zipmap reads (repeat {:signature-source {:base-fn-id decoder :root-entry {:fn-id decoder}}}))
                  :public-input {:routes (into {} (map-indexed (fn [i path]
                                                                 [[i :request] {:kind :input-field :whole-bindable? true
                                                                                :origin-field-id field :address [[handler path] [field]]
                                                                                :type (zipmap method/request-keys (repeat :any))}])
                                                               reads))}}]
    (is (method/allocation-port? owner allocation [port]))
    (is (not (method/allocation-port? owner allocation [(random-uuid)])))
    (is (not (method/allocation-port? owner allocation [port port])))
    (is (= (set reads) (:reads receipt)))
    (is (= #{[0 :request] [1 :request]} (set (method/request-paths analysis receipt))))
    (is (nil? (method/request-paths (update analysis :scopes dissoc (first reads)) receipt)))
    (is (nil? (method/request-paths (update-in analysis [:public-input :routes] dissoc [0 :request]) receipt)))
    (is (nil? (method/request-paths analysis (issue (assoc value 3 (str (random-uuid)))))))
    (is (nil? (issue (assoc value 3 "broken"))))
    (is (nil? (issue (assoc value 4 (str (random-uuid))))))
    (is (nil? (issue (assoc value 5 (str (random-uuid))))))
    (is (nil? (issue (assoc value 6 [(first (value 6)) (first (value 6))]))))
    (is (nil? (issue (assoc value 7 "broken"))))))


(deftest middleware-and-method-order-are-sealed
  (let [owner (random-uuid) middleware (random-uuid) input (random-uuid)
        field (random-uuid) member (random-uuid)
        view {:fns {owner {:id owner :parent-ids [middleware]} middleware {:id middleware}}
              :members {input [{:id member :fn-id input :slot-id field :position 0}]}
              :fields {field {:id field :name "handler"}}
              :bindings {}}
        seal #(method/factory-hash % owner)]
    (is (= (seal view) (seal (assoc-in view [:fns owner :description] "new description"))))
    (is (= (seal view) (seal (update view :fns #(into {} (reverse %))))))
    (is (not= (seal view) (seal (assoc-in view [:members input 0 :position] 1))))
    (is (not= (seal view) (seal (assoc-in view [:fns owner :parent-ids] []))))))


(deftest a-catalog-primitive-identity-keeps-the-installed-middleware-seal
  (let [owner (random-uuid)
        primitive (ids/primitive-fn-id :text)
        installed (some #(when (= primitive (:id %)) %) (ids/boot-primitive-records))
        view {:fns {owner {:id owner :return-type-fn-id primitive} primitive installed}}
        seal #(method/factory-hash % owner)]
    (is (= (seal view) (seal (assoc-in view [:fns primitive] {:id primitive}))))
    (is (not= (seal view) (seal (assoc-in view [:fns primitive :constraint] "changed type"))))
    (is (not= (seal view) (seal (assoc-in view [:fns primitive] {:id (random-uuid)}))))))


(deftest stored-middleware-includes-its-own-labels-in-the-seal
  (let [[owner target edge] (repeatedly 3 random-uuid)
        label {:id edge :fn-id target :scope-path [(random-uuid)] :target-path [(random-uuid)]
               :value-present false :public-root true :public-name "request"}
        view {:fns {owner {:id owner} target {:id target}} :bindings {edge label}}
        seal (method/factory-hash view owner)
        matches? #(= seal (method/factory-hash % owner))]
    (is (matches? view))
    (is (not (matches? (assoc view :bindings {}))))
    (is (not (matches? (assoc-in view [:bindings edge :public-name] "other"))))
    (is (not (matches? (assoc-in view [:fns target :parent-ids] [(random-uuid)]))))))
