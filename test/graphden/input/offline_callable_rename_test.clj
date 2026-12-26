(ns graphden.input.offline-callable-rename-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-types :as offline-types]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as record-types]
    [graphden.types.nominal :as nominal]))


(defn- original
  [declarations]
  (let [rows (group-by :kind (parse/parse-prepared-module (parse/prepare-module declarations {} {})))
        branch (random-uuid)
        stamp {:branch-id branch :change-id (random-uuid) :change-revision 1 :created-at (java.util.Date. 1)}]
    (reduce (fn [source kind]
              (let [fk (keyword (str (name kind) "-id"))
                    version (keyword (str (name kind) "-version"))]
                (assoc source version (mapv #(assoc (merge % stamp) fk (:id %) :id (random-uuid)) (rows kind)))))
            (assoc rows :branch [{:id branch}]) [:fn :fn-slot :binding])))


(deftest callable-alias-preserves-native-binders-and-writer-history
  (let [module "test.offline-callable"
        contract '[:fn {:arg a} b #{}]
        call {:namespace module :name :call :args {:func {:type contract} :arg {:type 'a}} :return-type 'b}
        rename {:namespace module :name :aliased :parent :call :args {:func {:as :handler}}}
        packages {:base-fn-defs {:call call} :fn-defs [rename]}
        source (original [call rename])
        owner (ids/fn-id module :aliased)
        prior (ids/slot-id (ids/fn-id module :call) :func)
        input-alias (ids/slot-id owner :handler)
        binding (ids/binding-id owner prior)
        type-id (:type-fn-id (first (filter #(= input-alias (:id %)) (:slot source))))
        plan (fn [snapshot p]
               (let [domains (offline-types/package-fields p snapshot)
                     aliases (offline-types/structural-aliases domains snapshot)]
                 (migration/plan snapshot (set (keys aliases)))))
        result (plan source packages)
        blocked? (fn [p] (some #(= [:rename-projection-required owner] ((juxt :code :id) %)) (:exceptions p)))
        row (first (filter #(= binding (:id %)) (get-in result [:additions :input-binding])))
        version (first (filter #(= binding (:binding-id %)) (:binding-version source)))
        stamped (first (filter #(= binding (:input-binding-id %)) (get-in result [:additions :input-binding-version])))
        original-type (first (filter #(= type-id (:fn-id %)) (:fn-version source)))
        change (assoc original-type :id (random-uuid) :change-revision 2 :constraint '[:fn {:arg a} a #{}])]
    (is (empty? (:exceptions result)) (pr-str (:exceptions result)))
    (is (= [[prior] [input-alias] "projection"] ((juxt :target-path :projection-path :expression-kind) row)))
    (is (= (select-keys version [:change-revision :change-id :branch-id :id])
           (select-keys stamped [:change-revision :change-id :branch-id :id])))
    (is (blocked? (plan (update source :fn-version conj change) packages)))
    (is (blocked? (plan source (assoc-in packages [:fn-defs 0 :args :func :type] contract))))))


(deftest authored-callable-fields-resolve-to-their-stored-nominal-types
  (let [module "offline-callable"
        namespace-id (random-uuid)
        contract [:fn {} :nullable-sentence]
        native {:namespace module :name :call :args {:func {:type '[:fn {} a]}} :return-type 'a}
        nominal {:namespace module :name :nullable-sentence :union [:null :text]}
        child {:namespace module :name :aliased :parent :call :args {:func {:as :fragment :type contract}}}
        owner (ids/fn-id module :aliased)
        nominal-id (ids/fn-id module :nullable-sentence)
        packages {:base-fn-defs {:call native} :fn-defs [nominal child]}
        add-namespace (fn [row]
                        (if (#{owner nominal-id} (or (:fn-id row) (:id row)))
                          (assoc row :namespace-id namespace-id)
                          row))
        source (-> (original [native nominal child])
                   (update :fn #(mapv add-namespace %))
                   (update :fn-version #(mapv add-namespace %))
                   (assoc :ns [{:id namespace-id :name module}]))
        changes (fn [snapshot pkgs]
                  (offline-types/canonical-nominals (offline-types/package-fields pkgs snapshot) snapshot))
        result (changes source packages)
        stored-type (some #(when (= contract (:constraint %)) %) (:fn source))
        [current] (:fn result)
        [version] (:fn-version result)
        expected [:fn {} [nominal/tag (str nominal-id)]]
        input-alias (ids/slot-id owner :fragment)
        prior (ids/slot-id (ids/fn-id module :call) :func)
        package-plan (fn [snapshot pkgs]
                       (let [domains (offline-types/package-fields pkgs snapshot)
                             aliases (offline-types/structural-aliases domains snapshot)]
                         (migration/plan snapshot aliases)))
        projected (some #(when (= (ids/binding-id owner prior) (:id %)) %)
                        (get-in (package-plan source packages) [:additions :input-binding]))
        changed-history (update source :fn-version
                                (fn [rows]
                                  (mapv #(if (= (:id stored-type) (:fn-id %))
                                           (assoc % :constraint [:fn {} :any])
                                           %) rows)))]
    (is (uuid? (:id stored-type)))
    (is (= (:id stored-type) (:id current) (:fn-id version)))
    (is (= expected (:constraint current) (:constraint version)))
    (is (= [[prior] [input-alias] (:id stored-type) "projection"]
           ((juxt :target-path :projection-path :type-override-fn-id :expression-kind) projected)))
    (is (empty? (:fn (changes changed-history packages))))
    (is (some #(= [:rename-projection-required owner] ((juxt :code :id) %))
              (:exceptions (package-plan changed-history packages))))
    (is (empty? (:fn (changes source (update packages :fn-defs pop)))))))


(deftest named-callable-types-retain-nominal-dependencies-in-history
  (let [module "offline-named-callable"
        declarations [{:namespace module :name :nullable-sentence :union [:null :text]}
                      {:namespace module :name :handler :fn-type [{:input :nullable-sentence} :nullable-sentence]}]
        owner (ids/fn-id module :handler)
        type-id (ids/fn-id module :nullable-sentence)
        source (original declarations)
        namespace-id (:namespace-id (some #(when (= owner (:id %)) %) (:fn source)))
        source (assoc source :ns [{:id namespace-id :name module}])
        domains (offline-types/package-fields {:base-fn-defs {} :fn-defs declarations} source)
        changes (offline-types/canonical-nominals domains source)
        current (some #(when (= owner (:id %)) %) (:fn changes))
        version (some #(when (= owner (:fn-id %)) %) (:fn-version changes))
        original-version (some #(when (= owner (:fn-id %)) %) (:fn-version source))
        nominal [nominal/tag (str type-id)]]
    (is (= [:fn {:input nominal} nominal :any] (:constraint current) (:constraint version)))
    (is (= ((juxt :id :change-id :change-revision) original-version)
           ((juxt :id :change-id :change-revision) version)))))


(deftest anonymous-callable-results-and-record-members-retain-their-nominal-origins
  (let [module "offline-callbacks"
        declarations [{:namespace module :name :message :union [:null :text]}
                      {:namespace module :name :service :type {:send [:fn {:body :message} :bool]}}
                      {:namespace module :name :reader :return-type [:fn {} :message]}]
        source (original declarations)
        owner (ids/fn-id module :reader)
        namespace-id (:namespace-id (some #(when (= owner (:id %)) %) (:fn source)))
        source (assoc source :ns [{:id namespace-id :name module}])
        domains (offline-types/package-fields {:base-fn-defs {} :fn-defs declarations} source)
        rewrite #(offline-types/canonical-nominals domains %)
        changes (rewrite source)
        nominal [nominal/tag (str (ids/fn-id module :message))]
        expected #{[:fn {:body nominal} :bool] [:fn {} nominal]}]
    (is (= expected (set (map :constraint (:fn changes))) (set (map :constraint (:fn-version changes)))))
    (is (= [[:fn {} nominal]] (mapv :constraint (:fn (rewrite (assoc source :fn-slot []))))))
    (is (empty? (:fn (rewrite (update source :fn-version
                                      (fn [versions] (mapv #(assoc % :constraint [:fn {} :int]) versions)))))))))


(deftest historical-callable-restores-only-the-published-variables
  (let [module "historical-callables"
        authored [:fn {:arg 'b} 'c]
        declarations [{:namespace module :name :reader :return-type authored}]
        source (original declarations)
        owner (first (filter #(= "reader" (:name %)) (:fn source)))
        id (:return-type-fn-id owner)
        source (assoc source :ns [{:id (:namespace-id owner) :name module}])
        replace-body (fn [key rows body]
                       (mapv #(if (= id (key %)) (assoc % :constraint body) %) rows))
        stored [:fn {:arg "b"} "c"]
        legacy (-> source (update :fn (partial replace-body :id) stored)
                   (update :fn-version (partial replace-body :fn-id) stored))
        domains (offline-types/package-fields {:base-fn-defs {} :fn-defs declarations} legacy)
        changes #(offline-types/canonical-nominals domains %)
        result (changes legacy)]
    (is (uuid? id))
    (is (= [authored] (mapv :constraint (:fn result))))
    (is (= [authored] (mapv :constraint (:fn-version result))))
    (is (empty? (:fn (changes source))))
    (is (empty? (:fn (changes (update legacy :fn-version (partial replace-body :fn-id) [:fn {:arg "x"} "c"])))))
    (is (empty? (:fn (changes (-> legacy
                                  (update :fn (partial replace-body :id) [:fn {:arg "b"} "d"])
                                  (update :fn-version (partial replace-body :fn-id) [:fn {:arg "b"} "d"]))))))))


(deftest callable-alias-needs-the-declared-parent-and-original-field
  (let [form [:fn {:arg 'b} 'c]
        module "inherited-callables"
        owner (ids/fn-id module :adapter)
        parent (ids/fn-id module :specialized)
        slot (ids/slot-id owner :handler)
        source-id (random-uuid)
        inline (first (record-types/inline-fn-type-rows-from-form form))
        source {:fn-slot [{:fn-id owner :slot-id slot :id (ids/fn-slot-id owner slot)}]
                :slot [{:id slot :name "handler" :source-slot-id source-id :type-fn-id (:id inline)}
                       {:id source-id :name "value"}]}
        fns {owner {:parent-ids [parent]}}
        published {owner {:args {:value {:as :handler}}}
                   parent {:namespace module :args {:value {:as :value :type form}}}}
        proof #'offline-types/inherited-callables]
    (is (= [[inline module]] (proof source fns published)))
    (is (empty? (proof source {} published)))
    (is (empty? (proof source fns (assoc-in published [parent :args :value :as] :other))))
    (is (empty? (proof (assoc-in source [:slot 1 :name] "other") fns published)))
    (is (empty? (proof (assoc-in source [:slot 0 :type-fn-id] (random-uuid)) fns published)))))


(deftest historical-native-domain-needs-unchanged-platform-births
  (let [module "core.collections"
        ns-id (random-uuid)
        branch (random-uuid)
        fork (random-uuid)
        owner (ids/fn-id module :get)
        slot (ids/slot-id owner :coll)
        member (ids/fn-slot-id owner slot)
        physical (ids/primitive-fn-id :any)
        revision (history/revision {:id slot})
        field {:id slot :name "coll" :type-fn-id physical :required true
               :description (first (:descriptions revision))}
        f {:id owner :namespace-id ns-id :name "get" :parent-ids [] :return-type-fn-id physical}
        m {:id member :fn-id owner :slot-id slot :position 0}
        domains {:names {} :native-ids #{owner}
                 :fields {slot {:id slot :type (:after revision) :type-id physical
                                :membership m :row field :module module}}}
        source {:branch [{:id fork :base-branch-id branch} {:id branch}] :ns [{:id ns-id :name module}]
                :fn [f] :fn-slot [m] :slot [field]
                :fn-version [(assoc f :fn-id owner :id (random-uuid) :branch-id branch :created-at (java.util.Date. 1))]
                :fn-slot-version [(assoc m :fn-slot-id member :id (random-uuid) :branch-id branch :created-at (java.util.Date. 2))]}
        proof #(get (offline-types/structural-aliases domains %) slot)]
    (is (= {:physical physical :native? true :type [history/tag (str slot)]} (proof source)))
    (let [edited (assoc (first (:fn-version source)) :id (random-uuid) :created-at (java.util.Date. 3)
                        :description "Updated help text")
          with-edit #(update source :fn-version conj %)]
      (is (= (proof source) (proof (with-edit edited))))
      (doseq [[k v] [[:return-type-fn-id (random-uuid)] [:lambda-params ["coll"]] [:branch-id fork]
                     [:deleted-at (java.util.Date. 4)] [:created-at (java.util.Date. 1)]]]
        (is (nil? (proof (with-edit (assoc edited k v)))) k)))
    (doseq [changed [(assoc source :branch-merge [{}])
                     (update source :fn-version into (:fn-version source))
                     (update source :fn-slot-version into (:fn-slot-version source))
                     (assoc-in source [:fn-version 0 :return-type-fn-id] (random-uuid))
                     (assoc-in source [:fn-version 0 :author-id] (random-uuid))
                     (assoc-in source [:fn-slot-version 0 :branch-id] fork)
                     (assoc-in source [:fn-slot-version 0 :created-at] (java.util.Date. 0))
                     (assoc-in source [:fn-slot-version 0 :position] 1)
                     (assoc-in source [:fn-slot-version 0 :change-revision] 3)
                     (assoc-in source [:fn 0 :org-id] (random-uuid))]]
      (is (nil? (proof changed))))))


(deftest historical-host-domain-requires-both-published-shapes
  (let [old [:null :text :int :float :bool [:list :any]]
        current (conj old :hiccup-raw-string)
        declaration {:namespace "web.html" :name :hiccup-node :union old}
        raw (original [declaration])
        row (first (:fn raw))
        source (-> raw
                   (assoc :ns [{:id (:namespace-id row) :name "web.html"}])
                   (update-in [:fn-version 0] dissoc :change-id :change-revision))
        rewrite (fn [snapshot union]
                  (let [packages {:base-fn-defs {} :fn-defs [(assoc declaration :union union)]}]
                    (offline-types/canonical-nominals (offline-types/package-fields packages snapshot) snapshot)))
        changes (rewrite source current)]
    (is (= [(into [:union] current)] (mapv :constraint (:fn changes)) (mapv :constraint (:fn-version changes))))
    (is (= (mapv :id (:fn-version source)) (mapv :id (:fn-version changes))))
    (is (empty? (:fn (rewrite source (conj current :keyword)))))
    (doseq [changed [(assoc-in source [:fn 0 :org-id] (random-uuid))
                     (assoc-in source [:fn-version 0 :change-revision] 4)
                     (assoc-in source [:fn-version 0 :branch-id] (random-uuid))
                     (update source :fn-version into (:fn-version source))
                     (update-in source [:fn 0 :constraint] pop)
                     (update-in source [:fn-version 0 :constraint] pop)]]
      (is (empty? (:fn (rewrite changed current)))))))


(deftest historical-rename-requires-the-physical-parent-and-annotation
  (let [module "core.system"
        root (random-uuid)
        ns-id (random-uuid)
        parent (ids/fn-id "core.collections" :assoc)
        port (ids/slot-id parent :value)
        owner (ids/fn-id module :_ring-response--w-headers)
        field (ids/slot-id owner :headers)
        policy (history/revision {:id field :source-slot-id port})
        physical (:before-id policy)
        row {:id field :name "headers" :type-fn-id physical :source-slot-id port :required false}
        member {:id (ids/fn-slot-id owner field) :fn-id owner :slot-id field :position 0}
        native {:id (ids/fn-slot-id parent port) :fn-id parent :slot-id port :position 2}
        f {:id owner :name "_ring-response--w-headers" :namespace-id ns-id :parent-ids [parent]}
        annotation {:id (ids/binding-id owner port) :fn-id owner :slot-id port :type-override-fn-id physical}
        version (fn [r k t] (assoc r k (:id r) :id (random-uuid) :branch-id root :created-at (java.util.Date. t)))
        domains {:names {} :native-ids #{parent}
                 :fields {field {:row row :membership member :module module :type (:after policy) :type-id physical}}}
        source {:branch [{:id root} {:id (random-uuid) :base-branch-id root}] :ns [{:id ns-id :name module}]
                :fn [f] :slot [row] :fn-slot [member native] :binding [annotation]
                :fn-version [(version f :fn-id 1)]
                :fn-slot-version [(version member :fn-slot-id 2) (version native :fn-slot-id 2)]
                :binding-version [(version annotation :binding-id 3)]}
        proof #(get (offline-types/structural-aliases domains %) field)]
    (is (= physical (:physical (proof source))))
    (is (= (:id annotation) (:binding-id (proof source))))
    (is (= (:after policy) (:after (history/resolve-token (:type (proof source))))))
    (doseq [changed [(assoc-in source [:fn 0 :parent-ids] [])
                     (assoc-in source [:fn-slot-version 1 :slot-id] (random-uuid))
                     (assoc-in source [:fn-version 0 :name] "other")
                     (assoc-in source [:binding 0 :type-override-fn-id] (random-uuid))
                     (assoc-in source [:binding-version 0 :ref-fn-id] (random-uuid))
                     (assoc-in source [:binding-version 0 :created-at] (java.util.Date. 1))
                     (update source :binding-version into (:binding-version source))
                     (update source :fn-slot-version pop)]]
      (is (nil? (proof changed))))))


(deftest validator-literal-must-postdate-the-immutable-boot-type
  (let [[root id] (repeatedly 2 random-uuid)
        row {:id id :name "attributes" :constraint [:map :keyword :any]}
        boot (assoc row :id (random-uuid) :branch-id root :fn-id id :created-at #inst "2026-01-01")
        stamp {:id (random-uuid) :branch-id root :change-id (random-uuid)
               :change-revision 7 :created-at #inst "2026-01-02"}
        proof #(#'offline-types/installed-validator-type? root row %1 %2 [:name :constraint])]
    (is (proof [boot] [stamp]))
    (doseq [changed [[boot boot] [(assoc boot :branch-id (random-uuid))]
                     [(assoc boot :deleted-at (:created-at boot))]
                     [(assoc boot :fn-id (random-uuid))]
                     [(assoc boot :constraint [:map :text :any])]
                     [(assoc boot :created-at (:created-at stamp))]]]
      (is (not (proof changed [stamp]))))
    (doseq [changed [[stamp stamp] [(assoc stamp :branch-id (random-uuid))]
                     [(dissoc stamp :change-revision :change-id)]]]
      (is (not (proof [boot] changed))))))


(deftest revised-type-only-encodes-the-attested-later-event
  (let [module "offline-revised"
        declarations [{:namespace module :name :message :union [:null :text]}
                      {:namespace module :name :result :union [:message :int]}]
        source (original declarations)
        owner (ids/fn-id module :result)
        ref-id (ids/fn-id module :message)
        row (some #(when (= owner (:id %)) %) (:fn source))
        prior [:union :old-message :int]
        events (into {} (map (fn [v] [(:fn-id v) (dissoc v :change-id :change-revision)])) (:fn-version source))
        before (assoc (events owner) :constraint prior)
        after (assoc (events owner) :id (random-uuid) :created-at (java.util.Date. 3))
        message (events ref-id)
        base (-> source
                 (assoc :ns [{:id (:namespace-id row) :name module}])
                 (update :fn #(mapv (fn [r] (if (= owner (:id r)) (assoc r :constraint prior) r)) %)))
        domains (offline-types/package-fields {:base-fn-defs {} :fn-defs declarations} base)
        rewrite (fn [& history] (offline-types/canonical-nominals domains (assoc base :fn-version history)))
        changes (rewrite after message before)]
    (is (empty? (:fn changes)))
    (is (= [(assoc after :constraint [:union [nominal/tag (str ref-id)] :int])] (:fn-version changes)))
    (doseq [events [[before after]
                    [before after (assoc message :created-at (:created-at after))]
                    [before after (assoc message :name "other")]
                    [before message (assoc after :branch-id (random-uuid))]
                    [before message (assoc after :constraint [:union :message :text])]
                    [(assoc before :constraint :int) message after]
                    [before message (assoc after :deleted-at (java.util.Date. 4))]]]
      (is (empty? (:fn-version (apply rewrite events)))))))


(deftest copied-types-do-not-obscure-a-verified-package-local-result
  (let [module "menu"
        declarations [{:namespace module :name :state :union [:null :text]}
                      {:namespace module :name :initial :fn-type [{} :state]}]
        source (original declarations)
        owner (ids/fn-id module :initial)
        result (ids/fn-id module :state)
        ns-id (:namespace-id (some #(when (= owner (:id %)) %) (:fn source)))
        other (random-uuid)
        source (assoc source :ns [{:id ns-id :name module} {:id other :name "copy"}])
        domains (offline-types/package-fields {:base-fn-defs {} :fn-defs declarations} source)
        rewrite (fn [ns-id]
                  (offline-types/canonical-nominals
                    domains (update source :fn conj {:id (random-uuid) :namespace-id ns-id :name "state"})))
        changed (rewrite other)]
    (is (= [[:fn {} [nominal/tag (str result)] :any]]
           (mapv :constraint (:fn changed)) (mapv :constraint (:fn-version changed))))
    (is (= [owner] (mapv :id (:fn changed))))
    (is (empty? (:fn (rewrite ns-id))))))
