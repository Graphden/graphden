(ns graphden.input.ambient-method-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [graphden.input.ambient-method :as method]
    [graphden.input.offline-ambient-methods :as offline]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]))


(deftest only-the-certified-application-method-gets-the-outer-request
  (let [owner (ids/fn-id "app.routes" :layout-api)
        allocation (ids/binding-id owner method/method-port)
        handler (ids/fn-id "app.layout" :_layout-api-handler)
        decoder (ids/fn-id "app.layout" :_layout-read-json-body)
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
    (is (= (set reads) (:reads receipt)))
    (is (= #{[0 :request] [1 :request]} (set (method/request-paths analysis receipt))))
    (is (nil? (method/request-paths (update analysis :scopes dissoc (first reads)) receipt)))
    (is (nil? (method/request-paths (update-in analysis [:public-input :routes] dissoc [0 :request]) receipt)))
    (is (nil? (issue (assoc value 3 (str (random-uuid))))))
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


(deftest nested-labels-require-the-independent-package-declaration
  (let [owner (random-uuid) nested (random-uuid) id (random-uuid)
        row {:id id :fn-id nested :scope-path [(random-uuid)] :target-path [(random-uuid)]
             :value-present false :public-name "display" :public-root true}
        base {:fns {owner {:id owner} nested {:id nested}} :bindings {}}
        sealed (method/factory-hash base owner)
        installed (method/public-labels [row])
        matches? (fn [value labels]
                   (method/matches-factory? (assoc-in base [:bindings id] value) owner sealed labels))]
    (is (matches? row installed))
    (is (not (matches? row {})))
    (is (not (method/matches-factory? base owner sealed installed)))
    (is (not (matches? (assoc row :public-name "changed") installed)))
    (is (not (matches? (assoc row :scope-path []) installed)))
    (is (not (matches? (assoc row :expression-kind "ref" :ref-fn-id owner) installed)))
    (let [local (assoc row :fn-id owner)]
      (is (not (matches? local (method/public-labels [local])))))
    (let [projection (-> row (dissoc :public-name) (assoc :expression-kind "projection" :projection-path (:target-path row) :projection-scope-path [(random-uuid)]))]
      (is (not (matches? projection (method/public-labels [projection])))))))


(deftest stored-middleware-includes-its-own-labels-in-the-seal
  (let [[owner target edge] (repeatedly 3 random-uuid)
        label {:id edge :fn-id target :scope-path [(random-uuid)] :target-path [(random-uuid)]
               :value-present false :public-root true :public-name "request"}
        view {:fns {owner {:id owner} target {:id target}} :bindings {edge label}}
        seal (method/stored-factory-hash view owner)
        matches? #(method/matches-factory? % owner seal {})]
    (is (matches? view))
    (is (not= seal (method/factory-hash view owner)))
    (is (not (matches? (assoc view :bindings {}))))
    (is (not (matches? (assoc-in view [:bindings edge :public-name] "other"))))
    (is (not (matches? (assoc-in view [:fns target :parent-ids] [(random-uuid)]))))))


(deftest nullary-handler-activation-keeps-the-prior-signature
  (let [[owner branch] (repeatedly 2 random-uuid)
        birth {:fn-id owner :id (random-uuid) :branch-id branch :created-at (java.util.Date. 1)}
        stamp {:id (random-uuid) :branch-id branch :created-at (java.util.Date. 2)}
        plan {:changes {:fn [{:id owner}] :fn-version [birth]} :additions {:fn-version []}}
        activate #(revisions/activate-function plan % owner :lambda-params [])
        result (activate stamp)]
    (is (= [] (get-in result [:changes :fn 0 :lambda-params])))
    (is (= (assoc birth :lambda-params nil) (get-in result [:changes :fn-version 0])))
    (is (= [] (get-in result [:additions :fn-version 0 :lambda-params])))
    (is (= (:created-at stamp) (get-in result [:additions :fn-version 0 :created-at])))
    (is (nil? (activate (assoc stamp :branch-id (random-uuid)))))
    (is (nil? (activate birth)))))


(deftest preview-activation-needs-all-three-request-readers
  (let [root (random-uuid)
        plan @#'offline/preview-plan
        ids (repeatedly 3 random-uuid)
        stamp (fn [id] {:id (random-uuid) :branch-id root :fn-slot-id id :created-at (java.util.Date. 2000)})
        target {:bindings {plan (mapv #(hash-map :ref-fn-id %) ids)}
                :fns (into {} (map #(vector % {:input-type-fn-id %})) ids)
                :members (into {} (map #(vector % [{:id % :slot-id %}])) ids)
                :fields (zipmap ids (repeat {:name "request"}))}
        ctx {:root root :target target :member-events (into {} (map #(vector % [(stamp %)])) ids)}]
    (is (contains? (set ids) (:fn-slot-id (#'offline/preview-stamp ctx))))
    (is (nil? (#'offline/preview-stamp (update ctx :member-events dissoc (first ids)))))
    (is (nil? (#'offline/preview-stamp (assoc-in ctx [:member-events (first ids) 0 :created-at] (java.util.Date. 3000)))))
    (is (nil? (#'offline/preview-stamp (assoc-in ctx [:target :fields (first ids) :name] "other"))))))


(deftest moving-a-preview-writer-keeps-the-previous-revision
  (let [writer {:id (random-uuid) :scope-path [] :target-path [(random-uuid)] :author-id "creator"}
        via [(random-uuid)]
        stamp {:id (random-uuid) :branch-id (random-uuid) :change-revision 3 :author-id "editor" :created-at (java.util.Date. 4000)}
        frame (#'offline/preview-placement {} writer via stamp)
        event (:transition frame)]
    (is (= {:scope-path via} (get-in frame [:edits (:id writer)])))
    (is (= (:id writer) (:input-binding-id event)))
    (is (= [via 3 "editor"] (mapv event [:scope-path :change-revision :author-id])))
    (is (= {} (#'offline/preview-placement {} nil nil stamp)))))
