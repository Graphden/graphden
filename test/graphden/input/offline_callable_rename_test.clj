(ns graphden.input.offline-callable-rename-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-types :as offline-types]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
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
