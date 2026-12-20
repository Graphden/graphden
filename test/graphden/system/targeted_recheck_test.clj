(ns ^:serial graphden.system.targeted-recheck-test
  "Targeted futures report bounded terminal outcomes, including stale presence."
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [clojure.tools.logging :as log]
    [clojure.tools.logging.impl :as log-impl]
    [graphden.crud.type-check :as type-check]
    [graphden.executor.browser-source :as source]
    [graphden.executor.registry.core :as registry]
    [graphden.input.compile :as input-compile]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as input-view]
    [graphden.input.stored-implementations :as implementations]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router.recheck :as recheck]
    [graphden.system.branch-router.recheck-lifecycle :as lifecycle]))


(def ^:private receipt-prefix "targeted branch type recheck ")


(defn- capture-factory
  [lines terminal]
  (reify log-impl/LoggerFactory
    (name [_] "targeted-recheck-test")

    (get-logger
      [_ _]
      (reify log-impl/Logger
        (enabled? [_ _] true)

        (write!
          [_ level _ message]
          (let [text (str message)]
            (swap! lines conj {:level level :message text})
            (when (str/starts-with? text receipt-prefix)
              (deliver terminal (edn/read-string (subs text (count receipt-prefix)))))))))))


(defn- run-targeted!
  "Wait for both the receipt and admission callback completion before mocks end."
  [ctx ids checker admission]
  (let [lines (atom [])
        terminal (promise)
        completed (promise)]
    (binding [log/*logger-factory* (capture-factory lines terminal)]
      (with-redefs [type-check/type-check-fn-after-mutation! checker
                    lifecycle/with-recovery-admission
                    (fn [_ callback]
                      (try (admission callback)
                           (finally (deliver completed true))))]
        (is (nil? (recheck/recheck-ctx-types! ctx nil ids)) "the public API remains asynchronous and nil-returning")
        (let [receipt (deref terminal 5000 ::timeout)]
          (is (map? receipt) "the targeted worker emits a terminal receipt")
          (is (true? (deref completed 5000 ::timeout)) "the admission callback has finished")
          (is (= 1 (count (filter #(str/starts-with? (:message %) receipt-prefix) @lines)))
              "exactly one terminal receipt")
          {:receipt receipt :lines @lines})))))


(defn- context
  [rich]
  {:rich-types-atom (atom {:by-id rich :by-name {}})
   :per-org-rich-atom (atom {})
   :compile-deps (atom {:reverse-deps {}})
   :type-recheck-state (atom {:generation 1})})


(deftest targeted-check-reports-publication-and-missing-separately
  (doseq [publish? [true false]]
    (testing (if publish? "the checker records an entry" "nil alone does not prove publication")
      (let [id (random-uuid)
            ctx (context {})
            calls (atom [])
            checker (fn [storage checked-id options]
                      (swap! calls conj [storage checked-id options])
                      (when publish?
                        (swap! (:rich-types-atom ctx) assoc-in [:by-id checked-id] {:return :int}))
                      nil)
            {:keys [receipt]} (run-targeted! ctx [id] checker (fn [callback] (callback)))]
        (is (= [[nil id {}]] @calls) "internal collection options never reach the checker")
        (is (= {:status :checked :outcome (if publish? :present :missing)
                :requested-count 1 :checked-count 1 :diagnostic-count 0 :exception-count 0
                :present-before 0 :present-after (if publish? 1 0) :missing-count (if publish? 0 1)}
               (select-keys receipt [:status :outcome :requested-count :checked-count
                                     :diagnostic-count :exception-count :present-before :present-after :missing-count])))
        (is (<= 0 (:admitted-after-ms receipt) (:elapsed-ms receipt)))))))


(deftest diagnostic-and-exception-outcomes-override-old-presence
  (doseq [failure [:diagnostic :exception]]
    (testing (name failure)
      (let [ids (vec (repeatedly 12 random-uuid))
            ctx (context (zipmap ids (repeat {:return :int})))
            private-payload "must-never-appear-in-recheck-receipt"
            checker (fn [& _]
                      (if (= failure :diagnostic)
                        {:reason private-payload :diagnostic {:value private-payload}}
                        (throw (ex-info private-payload {:private private-payload}))))
            {:keys [receipt lines]} (run-targeted! ctx ids checker (fn [callback] (callback)))]
        (is (= :checked (:status receipt)))
        (is (= (if (= failure :diagnostic) :diagnostic :failed) (:outcome receipt)))
        (is (= 12 (:checked-count receipt) (:present-before receipt) (:present-after receipt)))
        (is (zero? (:missing-count receipt)))
        (is (= 12 (get receipt (if (= failure :diagnostic) :diagnostic-count :exception-count))))
        (is (= 10 (count (:issues receipt))) "examples are capped independently of complete counts")
        (is (every? #(and (contains? (set ids) (:fn-id %))
                          (= (if (= failure :diagnostic) #{:fn-id :outcome}
                                 #{:fn-id :outcome :exception-class}) (set (keys %))))
                    (:issues receipt)))
        (is (not (str/includes? (pr-str lines) private-payload)) "no diagnostic body, exception message or ex-data")))))


(deftest admission-failure-and-generation-cancellation-are-terminal
  (doseq [failure [:exception :cancelled]]
    (testing (name failure)
      (let [ctx (context {})
            calls (atom 0)
            {:keys [receipt lines]}
            (run-targeted! ctx [(random-uuid)] (fn [& _] (swap! calls inc))
                           (fn [callback]
                             (if (= failure :exception)
                               (throw (ex-info "private-admission-error" {:private "private-admission-error"}))
                               (do (swap! (:type-recheck-state ctx) update :generation inc)
                                   (callback)))))]
        (is (zero? @calls) "no checker runs after an admission failure or generation change")
        (is (= (if (= failure :exception) :failed :cancelled) (:status receipt) (:outcome receipt)))
        (is (not (str/includes? (pr-str lines) "private-admission-error")))
        (when (= failure :exception)
          (is (= "clojure.lang.ExceptionInfo" (:exception-class receipt)))
          (is (= :warn (:level (last lines)))))))))


(deftest import-snapshot-reads-only-the-checked-owner-inputs
  (let [[a b pinned] (repeatedly 3 random-uuid)
        ctx {:storage {} :stock-source {:fns {pinned {:id pinned}}}}
        calls (atom [])
        edge {:id (random-uuid) :fn-id a}
        item {:binding-id (:id edge) :position 0}
        member {:fn-id b :slot-id (random-uuid)}]
    (with-redefs [source/capture-nodes
                  (fn [_ ids _]
                    (is (identical? (:stock-source ctx) source/*installed-inputs*))
                    (swap! calls conj (vec ids))
                    {:fns (mapv #(hash-map :id %) ids)
                     :bindings [edge] :fn-slots [member] :list-items [item]})]
      (let [{read! :read} (#'recheck/input-reader ctx [a b pinned])]
        (is (nil? (read! {:id pinned})))
        (is (= {:bindings [edge] :list-items [item] :fn-slots nil} (read! {:id a})))
        (is (= {:bindings nil :list-items [] :fn-slots [member]} (read! {:id b})))
        (is (= [[a b]] @calls))))
    (with-redefs [source/capture-nodes
                  (fn [_ ids _]
                    (if (= [b] (vec ids))
                      {:fns [{:id b}]}
                      (throw (ex-info "Refused" {:type :authz/forbidden}))))]
      (let [{read! :read} (#'recheck/input-reader ctx [a b])]
        (is (thrown? clojure.lang.ExceptionInfo (read! {:id a})))
        (is (= {:fns [{:id b}]} (read! {:id b})))))))


(deftest import-orders-references-across-projection-batches
  (let [ids (vec (repeatedly 129 random-uuid))
        consumer (first ids)
        producer (peek ids)
        captures (atom 0)
        ctx {:storage {} :stock-source {:fns {}}}]
    (with-redefs [source/capture-nodes
                  (fn [_ batch _]
                    (swap! captures inc)
                    {:fns (mapv #(hash-map :id %) batch)
                     :bindings (when (= consumer (first batch))
                                 [{:id (random-uuid) :fn-id consumer :ref-fn-id producer}])})]
      (let [{:keys [reverse-deps] read! :read} (#'recheck/input-reader ctx ids)]
        (is (= #{consumer} (reverse-deps producer)))
        (is (= producer (get-in (read! {:id consumer}) [:bindings 0 :ref-fn-id])))
        (is (= 2 @captures))))))


(deftest imported-inputs-and-editor-descriptors-use-different-readers
  (let [owner {:id (random-uuid) :namespace-id (random-uuid)}
        descriptor (migration/input-type-record owner)
        row (assoc owner :input-type-fn-id (:id descriptor))
        current (atom descriptor)]
    (with-redefs [sp/read-entity (fn [_ kind id]
                                   (is (= [:fn (:id descriptor)] [kind id]))
                                   @current)]
      (is (true? (#'recheck/structured-input? {} {} row)))
      (reset! current (assoc descriptor :namespace-id (:namespace-id owner)))
      (is (not (#'recheck/structured-input? {} {} row)))
      (reset! current nil)
      (is (not (#'recheck/structured-input? {} {} row))))))


(deftest inherited-inputs-from-a-parent-added-after-boot
  (let [parent (random-uuid)
        descriptor (random-uuid)
        row {:id (random-uuid) :parent-ids [parent] :input-type-fn-id descriptor}]
    (with-redefs [sp/read-entity (fn [_ kind id]
                                   (is (= [:fn parent] [kind id]))
                                   {:id parent :input-type-fn-id descriptor})]
      (is (true? (#'recheck/structured-input? {:fns {}} {} row)))
      (is (not (#'recheck/structured-input? {:fns {}} {} (assoc row :input-type-fn-id (random-uuid))))))))


(deftest branch-recovery-publishes-only-checked-remaining-inputs
  (let [[parent child ns-id] (repeatedly 3 random-uuid)
        row {:id child :name "local" :namespace-id ns-id :parent-ids [parent] :input-type-fn-id (random-uuid)}
        ctx {:storage {} :stock-application-source {:fns {parent {:id parent} (:input-type-fn-id row) {}}}}
        calls (atom [])
        status (atom :checked)
        record! #(#'recheck/record-structured! ctx % (delay {ns-id "test.space"}))]
    (with-redefs [sp/read-entity (fn [_ _ id] (is (= child id)) row)
                  input-view/collect (fn [_ id _] {:fns {id row}})
                  implementations/boot-native-roots (constantly {})
                  input-compile/analyze-stored
                  (fn [_ _ _]
                    {:analysis {:status @status
                                :scopes {[] {:signature {:args {:value :int :default :text}
                                                         :return :int :effects #{:time}}}}
                                :public-input {:root {:fields [{:name :default :type :text}]}}}})
                  registry/record-rich-types-raw! (fn [& args] (swap! calls conj (vec args)))]
      (is (nil? (record! parent)))
      (is (nil? (#'recheck/record-structured! (assoc ctx :stock-application-source {:fns {parent {}}}) child nil)))
      (is (true? (record! child)))
      (reset! status :rejected)
      (is (thrown? clojure.lang.ExceptionInfo (record! child)))
      (is (= [[child :local {:namespace "test.space" :args {:default :text} :return :int :effects #{:time}}]]
             @calls)))))
