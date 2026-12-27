(ns graphden.input.offline-http-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-http-inputs :as http]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.packages.records.ids :as ids]))


(deftest middleware-may-not-leak-a-second-handler-or-a-required-default
  (let [owner (ids/fn-id "web.ring-adapter" :router-ring-response)
        [record handler request] (repeatedly 3 random-uuid)
        index {:fns {owner {:input-type-fn-id record}}
               :members {record [{:slot-id handler} {:slot-id request}]}
               :fields {handler {:name "func"} request {:name "request"}}}
        port (fn [id type] {:kind :input-field :address [[owner []] [id]] :whole-bindable? true :type type})
        routes {[:func] (port handler [:fn {:arg :any} :any #{} :unknown])
                [:request] (port request :any)
                [:m :default] {:kind :input-field :required false}}
        check #(#'http/verify-segment index nil nil nil owner {:public-input {:routes %}})]
    (is (nil? (check routes)))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in routes [[:m :default] :required] true))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc routes [:m :func] (routes [:func])))))
    (is (thrown? clojure.lang.ExceptionInfo (check (assoc-in routes [[:request] :address] [[owner []] [handler]]))))))


(deftest middleware-verifies-the-wrapper-even-when-forwarding-already-resolved-it
  (let [wrapper (ids/fn-id "web.branch-router" :branch-routing-wrap)
        handler (ids/fn-id "app.server" :_branch-routed-handler)
        issue (fn [id] {:code :rename-projection-required :entity :fn :id id})
        source {:branch [{:id (random-uuid)}]}
        check (fn [ids]
                (let [plan {:exceptions (mapv issue ids)}]
                  (with-redefs [mounted/restore (fn [_ _ _ _ _ family] family)]
                    (http/replay source plan {:graph identity} identity {}))))
        group [handler (ids/fn-id "web.ring-adapter" :router-ring-response)
               (ids/fn-id "app.server" :_app-ring-response) (ids/fn-id "app.server" :_app-cached)]
        partial-group (check group)
        all (check (conj group wrapper))]
    (is (= (:operations all) (merge (:operations partial-group) (:companions partial-group))))
    (is (= (set group) (set (keys (:operations partial-group)))))
    (is (= [:request :base-handler] (get-in partial-group [:companions wrapper]) (get-in all [:labels handler])))
    (is (= (:labels all) (:labels partial-group)))
    (is (= (mapv issue (rest group)) (:exceptions (check (rest group)))))))


(deftest installed-response-requires-all-six-original-projections
  (let [slot (random-uuid)
        edge {:id (random-uuid) :ref-fn-id http/router}
        rows (mapv (fn [n]
                     (cond-> {:id (random-uuid) :fn-id http/router :public-root true
                              :scope-path [(random-uuid)] :target-path [slot]}
                       (zero? n) (assoc :public-name "default")
                       (pos? n) (assoc :projection-path [slot] :projection-scope-path [])))
                   (range 6))
        stock {:fields {slot {:name "default"}} :bindings {http/ring-response [edge] http/router rows}}
        extra (#'http/default-routes stock {:routes rows})
        complete (-> stock
                     (update-in [:bindings http/ring-response] into extra)
                     (assoc :by-id (into {} (map (juxt :id identity)) extra)))
        check #(#'http/installed-response? {:stock stock :target %} (fn [t i] (get-in t [:bindings i])))]
    (is (check complete))
    (is (not (check (update-in complete [:bindings http/ring-response] pop))))
    (is (not (check (assoc-in complete [:bindings http/router 0 :public-name] "changed"))))
    (is (not (check (assoc-in complete [:by-id (:id (first extra)) :scope-path] []))))
    (is (not (check (update-in complete [:bindings http/ring-response] conj edge))))))


(deftest only-an-unused-inherited-copy-of-the-original-function-can-be-removed
  (let [[owner ancestor input branch origin] (repeatedly 5 random-uuid)
        parent (ids/fn-id "web.ring-adapter" :router-result)
        field (ids/slot-id parent :func)
        source (ids/slot-id ancestor :func)
        id (migration/derived-id :membership owner origin)
        copy {:id id :slot-id source :position 0}
        event {:id (random-uuid) :branch-id branch :slot-id source :created-at (java.util.Date.)}
        ctx {:root branch :memberships {id {:id origin :fn-id ancestor}} :member-events {id [event]}
             :origins {} :target {:fields {field {:source-slot-id source}}
                                  :fns {parent {:parent-ids [ancestor]}}
                                  :members {input [copy {:slot-id field :position 0}]}}}
        check #(#'http/inherited-shadow % owner input field)]
    (is (= copy (check ctx)))
    (doseq [changed [(assoc-in ctx [:origins [[owner []] [source]]] (random-uuid))
                     (assoc-in ctx [:member-events id] [event event])
                     (assoc-in ctx [:memberships id :fn-id] (random-uuid))
                     (assoc-in ctx [:target :members input 0 :position] 1)]]
      (is (thrown? clojure.lang.ExceptionInfo (check changed))))))
