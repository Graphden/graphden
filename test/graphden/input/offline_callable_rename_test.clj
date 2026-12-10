(ns graphden.input.offline-callable-rename-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-types :as offline-types]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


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
        alias (ids/slot-id owner :handler)
        binding (ids/binding-id owner prior)
        type-id (:type-fn-id (first (filter #(= alias (:id %)) (:slot source))))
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
    (is (= [[prior] [alias] "projection"] ((juxt :target-path :projection-path :expression-kind) row)))
    (is (= (select-keys version [:change-revision :change-id :branch-id :id])
           (select-keys stamped [:change-revision :change-id :branch-id :id])))
    (is (blocked? (plan (update source :fn-version conj change) packages)))
    (is (blocked? (plan source (assoc-in packages [:fn-defs 0 :args :func :type] contract))))))
