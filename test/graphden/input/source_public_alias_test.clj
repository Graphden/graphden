(ns ^:serial graphden.input.source-public-alias-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as exec]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as rt]
    [graphden.input.compile :as input]
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-certification :as certification]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.input.source-rename :as rename]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(deftest a-free-alias-retains-an-ordinary-bound-reference-during-declaration-replay
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [n "alias.routed"
          forms (mapv #(assoc % :namespace n)
                      [{:name :read :args {:value :any} :return-type :any}
                       {:name :pass :args {:value :any} :return-type :any}
                       {:name :consumer :parent :read :args {:value {:as :state}}}
                       {:name :relay :parent :pass :args {:value :consumer :state {:as :x}}}])
          id #(ids/fn-id n %)
          owner (id :relay)
          impl (fn [args _] (rt/resolve-arg args :value))
          _ (doseq [d (take 2 forms)] (registry/record-rich-types! (id (:name d)) (:name d) d))
          prepared (parse/prepare-module forms {} {})
          records (parse/parse-prepared-module prepared)
          grouped (group-by :kind records)
          graph (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
                                        :bindings (:binding grouped) :list-items (:binding-list-item grouped)})
          natives (into {} (map (fn [d] [(:name d) (assoc d :impl impl)])) (take 2 forms))
          original (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map natives)))
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) records)
          impls {(id :read) impl (id :pass) impl}
          verified (certification/verify-plan prepared forms {:definitions [] :legacy-graph graph} signatures)
          result (:package verified)
          entry (get-in result [:closure-baselines owner])
          frozen (select-keys (:context (snapshot/freeze-invocation result owner signatures)) [:fns :fields :members :bindings])
          trusted (into {} (map (fn [[id f]] [id {:signature (get signatures id) :impl f}])) impls)]
      (is (contains? (:certified verified) owner))
      (is (= :authored-source-equivalent (:verification entry)))
      (is (= records (parse/parse-prepared-module (:prepared result))))
      (doseq [program [{:invoke (fn [args _] (exec/execute {:compiled-registry (atom original) :graph-cache (atom graph)} owner args))}
                       (execution/compile-package result owner signatures impls)
                       (let [legacy-module {:namespace n :fns [(dissoc (:source entry) :namespace :source-file)]}
                             text (pr-str (assoc legacy-module :input-format 2 :fns [(dissoc (:proposed entry) :namespace :source-file)]))]
                         (execution/compile-staged-module result owner signatures impls
                                                          {:legacy-module legacy-module :bytes (String/.getBytes ^String text "UTF-8")
                                                           :sha256 (ids/digest-hex "SHA-256" text)
                                                           :visible-fn-ids (set (keys (:declarations result)))}))
                       (input/compile-stored (context/build-context frozen) owner trusted)]
              args [{} {:x nil} {:x false} {:x "value"}]]
        (is (= (get args :x) (exec/with-fresh-call-cache #((:invoke program) args {})))))
      (doseq [changed [(update-in entry [:proposed :bind] dissoc :value)
                       (assoc-in entry [:proposed :bind :value] [:value "changed"])]]
        (is (= :blocked (:status (first (:definitions (source/verify-module {:definitions [changed]} (:prepared result)))))))))))


(deftest a-free-reference-alias-retains-one-public-cell-and-every-original-reader
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})]
    (let [forms [{:namespace "alias.probe" :name :take :args {:value {:type :any}} :return-type :any}
                 {:namespace "alias.probe" :name :pair :args {:left {:type :any} :right {:type :any} :unused {:type :any}} :return-type :any}
                 {:namespace "alias.probe" :name :reader :parent :take :args {:value {:as :wire}}}
                 {:namespace "alias.probe" :name :other-reader :parent :take :args {:value {:as :other :type :any}}}
                 {:namespace "alias.probe" :name :mark :args {} :return-type :any}
                 {:namespace "alias.probe" :name :both :parent :pair :args {:left :reader :right :reader :unused :other-reader}}
                 {:namespace "alias.probe" :name :owner :parent :both :args {:wire {:as :item} :other :mark}}
                 {:namespace "alias.probe" :name :child :parent :owner :args {:item {:value :from-child}}}]
          prepared (parse/prepare-module forms {} {})
          rows (parse/parse-prepared-module prepared)
          uuid (partial ids/fn-id "alias.probe")
          owner (uuid :owner)
          calls (atom 0)
          impls {(uuid :mark) (fn [_ _] (swap! calls inc) :unexpected)
                 (uuid :take) (fn [args _] (rt/resolve-arg args :value))
                 (uuid :pair) (fn [args _] [(rt/resolve-arg args :left) (rt/resolve-arg args :right)])}
          _ (doseq [form (remove :parent forms)] (registry/record-rich-types! (uuid (:name form)) (:name form) form))
          grouped (group-by :kind rows)
          raw (lookups/build-lookups {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
                                      :bindings (:binding grouped) :list-items (:binding-list-item grouped)})
          natives (into {} (for [form forms :when (not (:parent form))]
                             [(:name form) (assoc form :impl (get impls (uuid (:name form))))]))
          legacy (eager/compile-all (assoc raw :base-fns (registry/compute-base-fns-map natives)))
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          package (snapshot/package-index prepared forms)
          result (snapshot/with-public-alias-projections package owner :wire signatures)
          entry (get-in result [:closure-baselines owner])
          _ (is (= :authored-source-equivalent (:verification entry)))
          certificates (into [(get-in entry [:legacy :arguments 0 :scope-certificate])]
                             (get-in entry [:legacy :arguments 0 :scoped-copies]))
          primary (first certificates)
          secondary (second certificates)
          original (first (filter #(and (= :binding (:kind %)) (= owner (:fn-id %))
                                        (= (ids/binding-id owner (ids/slot-id (uuid :reader) :wire)) (:id %))) rows))
          [_ uses] (first (:address secondary))
          [physical] (second (:address secondary))
          _ (is (= 2 (count certificates) (count (set (map :address certificates)))))
          _ (is (= (:id original) (get-in primary [:row :id])))
          _ (is (= (ids/binding-id owner physical) (:id original)))
          _ (is (= (migration/derived-id :forwarded-field owner uses physical) (get-in secondary [:row :id])))
          frozen (select-keys (:context (snapshot/freeze-invocation result owner signatures)) [:fns :fields :members :bindings])
          trusted (into {} (map (fn [[id f]] [id {:signature (get signatures id) :impl f}])) impls)]
      (doseq [program [{:invoke (fn [args _]
                                  (exec/execute {:compiled-registry (atom legacy) :graph-cache (atom raw)} owner args))}
                       (execution/compile-package result owner signatures impls)
                       (let [legacy-module {:namespace "alias.probe" :fns [(dissoc (:source entry) :namespace :source-file)]}
                             text (pr-str (assoc legacy-module :input-format 2 :fns [(dissoc (:proposed entry) :namespace :source-file)]))]
                         (execution/compile-staged-module
                           result owner signatures impls
                           {:legacy-module legacy-module :bytes (String/.getBytes ^String text "UTF-8")
                            :sha256 (ids/digest-hex "SHA-256" text) :visible-fn-ids (set (keys (:declarations result)))}))
                       (input/compile-stored (context/build-context frozen) owner trusted)]
              args [{} {:item nil} {:item false} {:item "hello"} {:item {:a 1}}]]
        (let [actual (exec/with-fresh-call-cache #((:invoke program) args {}))
              expected [(get args :item) (get args :item)]]
          (is (= expected actual))
          (is (identical? (first actual) (second actual)))))
      (is (zero? @calls))
      (let [id (ids/slot-id owner :item)]
        (is (= (get-in raw [:slot-map id]) (get-in frozen [:fields id]))))
      (is (= rows (parse/parse-prepared-module (:prepared result))))
      (is (= forms (vec (mapcat #(get-in result [:originals (uuid (:name %))]) forms))))
      (testing "Checked helper associations preserve the original source authority"
        (let [helper {:namespace "alias.probe" :name :checked-helper :fn-id (uuid :checked-helper) :args {}}
              context (assoc-in (:prepared result) [:defs-by-name ["alias.probe" :checked-helper]] helper)
              checked (first (:definitions (source/verify-module {:definitions [entry]} context)))
              tampered (update context :defs-by-name
                               #(update-vals % (fn [d]
                                                 (if (= (uuid :take) (:fn-id d))
                                                   (assoc d :args {:value {:type [:union :null :bool]}}) d))))
              rejected (first (:definitions (source/verify-module {:definitions [entry]} tampered)))]
          (is (= :authored-source-equivalent (:verification checked)))
          (is (= :blocked (:status rejected)))))
      (testing "An inherited authored override keeps every reader and its original membership role"
        (let [child (uuid :child)
              old #(exec/with-fresh-call-cache (fn [] (exec/execute {:compiled-registry (atom legacy) :graph-cache (atom raw)} child %)))
              child-entry (first (:definitions (source/verify-module (source/plan-module [(last forms)] (:prepared result)) (:prepared result))))
              built (execution/compile-package result child signatures impls)
              rows (select-keys (:context (snapshot/freeze-invocation result child signatures)) [:fns :fields :members :bindings])
              cold (input/compile-stored (context/build-context rows) child trusted)
              membership (migration/derived-id :membership child (ids/fn-slot-id owner (ids/slot-id owner :item)))]
          (is (= :authored-source-equivalent (:verification child-entry)))
          (is (= [:from-child :from-child] (old {})))
          (is (= (old {}) (old {:item :ignored-by-original-binding})))
          (doseq [program [built cold]]
            (is (= (old {}) (exec/with-fresh-call-cache #((:invoke program) {} {}))))
            (is (= [:input/compile-rejected :unknown-input-field]
                   (try ((:invoke program) {:item :ignored-by-original-binding} {}) nil
                        (catch clojure.lang.ExceptionInfo e ((juxt :type :code) (ex-data e)))))))
          (doseq [changed [(assoc-in child-entry [:v2 :origin-ledger :mapping :memberships membership :fn-id] (random-uuid))
                           (assoc-in child-entry [:v2 :origin-ledger :mapping :memberships membership :id] (random-uuid))]]
            (is (= [:input/source-snapshot :rich-type-source-required]
                   (try (snapshot/freeze-invocation (assoc-in result [:closure-baselines child] changed) child signatures) nil
                        (catch clojure.lang.ExceptionInfo e ((juxt :type :code) (ex-data e)))))))))
      (testing "A same-erasure supplied ABI cannot narrow the immutable native source"
        (let [domain [:union :null :bool]
              roots (assoc-in signatures [(uuid :take) :args :value] domain)
              actual (readers/public-input-receipt (:prepared result) owner roots :item)
              _ (is (= :any (:type actual)))
              receipt (assoc actual :type domain)
              witness (get-in (:prepared result) [::rename/public-aliases owner :wire])
              origin (-> (:origin witness)
                         (assoc-in [:declaration :type] domain)
                         (assoc-in [:lexical-certificate :public-input-receipt] receipt)
                         (update :public-copies #(mapv (fn [copy] (assoc copy :public-input-receipt receipt)) %)))
              poisoned (assoc-in (:prepared result) [::rename/public-aliases owner :wire]
                                 (assoc witness :roots roots :receipt receipt :origin origin))
              forged (-> entry
                         (assoc-in [:proposed :input :item :type] domain)
                         (assoc-in [:legacy :arguments 0 :rename] origin)
                         (assoc-in [:legacy :arguments 0 :scope-certificate] (:lexical-certificate origin))
                         (assoc-in [:legacy :arguments 0 :scoped-copies] (:public-copies origin)))
              checked (first (:definitions (source/verify-module {:definitions [forged]} poisoned)))]
          (is (= :blocked (:status checked)))
          (is (= :unsupported-field-declarations (get-in checked [:blockers 0 :code])))))
      (testing "The complete cache capsule is checked against original dispatch"
        (let [forged (-> entry
                         (update-in [:proposed :bind] dissoc (:public-path secondary))
                         (assoc-in [:legacy :arguments 0 :scoped-copies] []))
              poisoned (assoc-in (:prepared result) [::rename/public-aliases owner :wire :origin :public-copies] [])
              changed-native (update (:prepared result) :defs-by-name assoc-in
                                     [(keyword "alias.probe" "take") :args :value :type] :text)]
          (doseq [[view candidate] [[poisoned forged] [changed-native entry]]]
            (let [checked (first (:definitions (source/verify-module {:definitions [candidate]} view)))]
              (is (= :blocked (:status checked)))
              (is (= :unsupported-field-declarations (get-in checked [:blockers 0 :code])))))))
      (testing "A primary identity, alias source, or omitted copied reader cannot be changed"
        (doseq [[changed expected-code]
                [[(update-in entry [:proposed :bind] dissoc (:public-path secondary)) :public-alias-receipt-mismatch]
                 [(assoc-in entry [:proposed :bind (:public-path secondary)] [:project [:other]]) :public-alias-receipt-mismatch]
                 [(update-in entry [:legacy :arguments 0 :scope-certificate :row] assoc :id (random-uuid)) :public-alias-receipt-mismatch]
                 [(update-in entry [:legacy :arguments 0 :scoped-copies 0 :address] assoc 0 [owner []]) :public-alias-receipt-mismatch]
                 [(update-in entry [:legacy :records]
                             #(mapv (fn [row]
                                      (cond-> row (= (:id row) (ids/slot-id owner :item))
                                              (assoc :source-slot-id (random-uuid)))) %)) :unsupported-field-declarations]]]
          (let [checked (first (:definitions (source/verify-module {:definitions [changed]} (:prepared result))))]
            (is (= :blocked (:status checked)))
            (is (= expected-code (get-in checked [:blockers 0 :code])))))))))
