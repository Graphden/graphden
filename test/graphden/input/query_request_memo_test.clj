(ns ^:serial graphden.input.query-request-memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [clojure.walk :as walk]
    [graphden.crud.entities :as entities]
    [graphden.executor.compile-runtime :as executor]
    [graphden.input.hof-memo :as hof-memo]
    [graphden.input.memo :as memo]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.native-packages :as native-packages]))


(deftest ^:serial independent-queries-see-updates-and-check-effects
  (let [query (get-in (native-packages/load-native ["web"]) [:base-fn-defs :query-entities :impl])
        effects (atom [])
        rows (atom [])]
    (with-redefs [entities/list-entities (fn [_ _ _] @rows)]
      (doseq [entity ["package-version" "sample"]]
        (let [args {:entity-type entity :where {:name "example"}}]
          (reset! rows [])
          (reset! effects [])
          (binding [executor/*allowed-effects* #{:db} executor/*effect-trace* effects]
            (is (= [] (query args {})))
            (reset! rows [{:name "example"}])
            (is (= @rows (query args {})))
            (is (= [:db :db] @effects)))
          (binding [executor/*allowed-effects* #{}]
            (is (= :execution/forbidden-effect
                   (try (query args {}) (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))))))


(deftest request-closures-require-a-checked-pair-and-native-opt-in
  (let [root (random-uuid)
        download (random-uuid)
        try-id (ids/fn-id "core.system" :try)
        request (random-uuid)
        try-scope [root [(random-uuid)]]
        body [try-scope [(ids/slot-id try-id :body)]]
        child [root (conj (second try-scope) (random-uuid))]
        url [child [(ids/slot-id request :url)]]
        method [child [(ids/slot-id request :method)]]
        source [[root []] [(random-uuid)]]
        try-args '{:body [:fn {} a :any :unknown] :on-throw [:fn {:exception :any} b :any :unknown]}
        try-abi {:base-fn-id try-id :target-id download
                 :argument-paths (into {} (map #(vector % [(ids/slot-id try-id %)])) (keys try-args))
                 :root-entry {:fn-id try-id :namespace "core.system" :name :try :control-op :catch-error :args try-args :return '[:union a b] :effects #{}}}
        plan {:scopes {try-scope try-abi
                       child {:base-fn-id request :argument-paths {:method (second method)}
                              :root-entry {:fn-id request :once-per-input? true :effects #{:network}}}}
              :expressions {body {:op :closure :scope child :target-id request}
                            url {:op :read :type :text :source source}
                            method {:op :literal :type :text :value "get"}}
              :closures {body {:scope child :parameters [] :call-sites []}}
              :value-obligations {} :container-obligations {}
              :frame-layouts {child {:scopes #{child} :required-addresses #{}}}}
        analysis {:fn-id root :scopes {(second try-scope) {:signature-source try-abi}}}
        handler [try-scope [(ids/slot-id try-id :on-throw)]]
        fallback [root (conj (second try-scope) (random-uuid))]
        paired (-> plan
                   (assoc-in [:scopes fallback :root-entry :effects] #{})
                   (assoc-in [:expressions handler] {:op :closure :scope fallback :target-id (random-uuid)})
                   (assoc-in [:closures handler] {:scope fallback :parameters [] :call-sites []})
                   (assoc-in [:frame-layouts fallback] {:scopes #{fallback} :required-addresses #{}}))
        profiles #(hof-memo/profiles % analysis)]
    (let [db (assoc-in paired [:scopes child :root-entry :effects] #{:db})
          guarded (assoc-in db [:scopes child :root-entry :share-guarded-write?] true)
          other [root [(random-uuid)]]]
      (let [copy (partial walk/postwalk-replace {(peek (second try-scope)) (peek (second other))})
            both (merge-with merge guarded (copy guarded))
            check #(hof-memo/profiles % (update analysis :scopes merge (:scopes (copy analysis))))
            keys-by-site (check both)]
        (is (= 4 (count keys-by-site)))
        (is (identical? (get-in keys-by-site [body :body]) (get-in keys-by-site [(copy body) :body])))
        (is (empty? (check (assoc-in both [:expressions (copy method) :value] "post"))))
        (is (empty? (check (assoc-in both [:expressions (copy url) :source] [[root []] [(random-uuid)]])))))
      (is (empty? (profiles db)) "a bare once-per-input command cannot share its guard")
      (is (= request (get-in (profiles guarded) [body :write])))
      (is (empty? (::memo/request-scopes (memo/with-checked-hof-keys guarded analysis)))
          "a guarded database command never shares across callback invocations")
      (is (empty? (profiles (assoc-in guarded [:scopes fallback :root-entry :effects] #{:db})))
          "the failure handler must be pure")
      (is (empty? (profiles (assoc-in guarded [:scopes other] (get-in guarded [:scopes child]))))
          "a separate unguarded write prevents sharing"))
    (is (empty? (profiles plan)))
    (is (= [source] (get-in (profiles paired) [body :external])))
    (is (= :on-throw (get-in (profiles paired) [handler :role])))
    (is (empty? (profiles (assoc-in paired [:scopes child :root-entry :once-per-input?] false))))
    (is (empty? (profiles (assoc-in paired [:scopes child :root-entry :effects] #{:io}))))
    (is (empty? (profiles (assoc-in paired [:scopes fallback :root-entry :effects] #{:network}))))
    (is (empty? (profiles (assoc-in paired [:scopes try-scope :target-id] try-id))))))


(deftest request-keys-share-only-their-own-root-invocation
  (let [owner (random-uuid)
        request [owner [(random-uuid)]]
        ordinary [owner [(random-uuid)]]
        scopes (zipmap [request ordinary] (repeat {:argument-paths {}}))
        plan {:scopes scopes ::memo/request-scopes #{request}}
        root-key (Object.)
        main (memo/scope-key-reader {:ir plan :root-request-key root-key})
        callback (memo/scope-key-reader {:ir plan :root-request-key root-key :invocation-key (Object.)})
        next-root (memo/scope-key-reader {:ir plan :root-request-key (Object.)})]
    (is (= (main request) (callback request)))
    (is (not= (main request) (next-root request)))
    (is (not= (main ordinary) (callback ordinary)))))
