(ns graphden.input.offline-public-readers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-form-captures :as forms]
    [graphden.input.offline-public-readers :as public]
    [graphden.input.source-env-routes :as routes]))


(deftest list-ownership-requires-the-actual-operand-for-every-profile
  (let [[owner slot edge item] (repeatedly 4 random-uuid)
        marker (Object.)
        reader {:fn-id owner :slot-id slot :name :arg :uses [edge] :callbacks []}
        operand (assoc reader :item-owner owner :item-id item :item-position 2 :list-slot-id (random-uuid))
        input {:markers {:arg marker} :entries []
               :profiles [[{} {}] [{:arg nil} {slot nil}] [{:arg marker} {slot marker}]]}
        routes-for (fn [_ _ args]
                     {:complete? true
                      :reads [{:reader operand
                               :origin (if (contains? args slot)
                                         {:kind :supplied :input-key slot :value (args slot)}
                                         {:kind :absent})}]})
        check #(public/list-ownership {} owner (partial = %))]
    (with-redefs [forms/public-arguments (constantly input)
                  surface/translate-arguments (fn [_ args] {slot (:arg args)})
                  routes/supplied-reader-ownership (constantly {:readers #{reader}})
                  routes/forwarding-origin-index routes-for]
      (is (nil? (public/ownership {} owner)))
      (is (= {:arg #{reader}} (check operand)))
      (is (nil? (check (assoc operand :item-position 1))))
      (is (nil? (check (assoc operand :item-id (random-uuid)))))
      (with-redefs [routes/forwarding-origin-index
                    (fn [g id args]
                      (let [result (routes-for g id args)]
                        (if (= {slot nil} args)
                          (assoc-in result [:reads 0 :origin] {:kind :absent})
                          result)))]
        (is (nil? (check operand))))
      (with-redefs [routes/forwarding-origin-index
                    (fn [g id args] (update (routes-for g id args) :reads #(into % %)))]
        (is (nil? (check operand)))))))
