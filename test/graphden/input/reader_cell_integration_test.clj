(ns ^:serial graphden.input.reader-cell-integration-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.compile :as compiled]
    [graphden.input.package-execution :as execution]
    [graphden.input.source :as source]
    [graphden.input.source-certification :as certification]
    [graphden.input.source-legacy-readers :as original-readers]
    [graphden.input.source-reader-cells :as cells]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.native-abi :as native]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.test-infra.input-rows :as stored]))


(defn- executable-case
  [n forms functions]
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [id #(ids/fn-id n %)
          declarations (mapv #(assoc % :namespace n) forms)
          natives (filter #(contains? functions (:name %)) declarations)
          _ (doseq [d natives] (registry/record-rich-types! (id (:name d)) (:name d) d))
          prepared (parse/prepare-module declarations {} {})
          rows (parse/parse-prepared-module prepared)
          grouped (group-by :kind rows)
          raw {:fns (:fn grouped) :slots (:slot grouped) :fn-slots (:fn-slot grouped)
               :bindings (:binding grouped) :list-items (:binding-list-item grouped)}
          graph (lookups/build-lookups raw)
          native-defs (into {} (map #(vector (:name %) (assoc % :impl (functions (:name %))))) natives)
          old (eager/compile-all (assoc graph :base-fns (registry/compute-base-fns-map native-defs)))
          signatures (native/with-physical-abis (:by-id @registry/*rich-types-override*) rows)
          impls (into {} (map (fn [[name impl]] [(id name) impl])) functions)
          result (certification/verify-plan prepared declarations {:definitions [] :legacy-graph graph} signatures)
          package (:package result)
          owner (id :owner)
          entry (first (filter #(= owner (:identity %)) (get-in result [:plan :definitions])))
          frozen (:context (snapshot/freeze-invocation package owner signatures))
          records (concat (map #(assoc % :kind :fn) (vals (:fns frozen)))
                          (map #(assoc % :kind :slot) (vals (:fields frozen)))
                          (map #(assoc % :kind :fn-slot) (mapcat val (:members frozen)))
                          (map #(assoc % :kind :input-binding) (vals (:bindings frozen))))
          trusted (into {} (map (fn [[uuid impl]] [uuid {:signature (get signatures uuid) :impl impl}])) impls)
          legacy {:namespace n :fns [(dissoc (:source entry) :namespace :source-file)]}
          staged-text (pr-str (assoc legacy :input-format 2 :fns [(dissoc (:proposed entry) :namespace :source-file)]))
          programs [(execution/compile-package package owner signatures impls)
                    (execution/compile-staged-module package owner signatures impls
                                                     {:legacy-module legacy :bytes (String/.getBytes staged-text "UTF-8")
                                                      :sha256 (ids/digest-hex "SHA-256" staged-text)
                                                      :visible-fn-ids (set (keys (:declarations package)))})
                    (compiled/compile-stored (stored/collect records owner (constantly nil)) owner trusted)]
          complete (:context (snapshot/freeze-source-analysis package (mapv :fn-id (:fn-defs prepared)) signatures))]
      (doseq [[uuid row] (:slot-map graph)] (is (= row (get-in complete [:fields uuid]))))
      {:entry entry :package package :programs programs
       :original #(executor/execute {:compiled-registry (atom old) :graph-cache (atom raw)} owner %)})))


(deftest original-reader-cells-survive-existing-public-alias-projections
  (let [{:keys [entry package programs original]}
        (executable-case "test.reader.cells"
                         [{:name :read :args {:value :any} :return-type :any}
                          {:name :pass :args {:value :any} :return-type :any}
                          {:name :pair :args {:left :any :right :any :y {:type :any :required false}} :return-type [:list :any]}
                          {:name :consumer :parent :read :args {:value {:as :state}}}
                          {:name :relay :parent :pass :args {:value :consumer :state {:as :x}}}
                          {:name :other :parent :read :args {:value {:as :state}}}
                          {:name :owner :parent :pair :args {:left :relay :right :other :state {:value "local"}}}]
                         {:read (fn [args _] (runtime/resolve-arg args :value))
                          :pass (fn [args _] (runtime/resolve-arg args :value))
                          :pair (fn [args _] (mapv #(runtime/resolve-arg args %) [:left :right :y]))})]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (seq (get-in entry [:captured-inputs :joint-writers])))
    (let [changed (update-in entry [:captured-inputs :joint-writers] dissoc :callable-entries)
          checked (first (:definitions (source/verify-module {:definitions [changed]} (:prepared package))))]
      (is (not= :authored-source-equivalent (:verification checked)))
      (is (= :captured-input-source-mismatch (get-in checked [:blockers 0 :code]))))
    (is (some (comp seq :retained-projection-chain) (get-in entry [:captured-inputs :readers])))
    (let [path [:proposed :configure [:right :state] :default]
          [operation [field]] (get-in entry path)]
      (is (= :project operation))
      (is (= [:value "local"] (get-in entry [:proposed :bind field])))
      (doseq [altered [(assoc-in entry path [:project [:y]])
                       (assoc-in entry [:proposed :bind field] [:value "changed"])]]
        (is (not= :authored-source-equivalent
                  (get-in (source/verify-module {:definitions [altered]} (:prepared package)) [:definitions 0 :verification])))))
    (doseq [v [nil false "explicit"]
            program programs]
      (is (= ["local" v nil] (original {:state v}) ((:invoke program) {:right {:state v}} {}))))
    (doseq [args [{} {:x nil} {:x false} {:x "ignored"} {:y false} {:x false :y "supplied"}]
            program programs]
      (is (= (original args)
             ((:invoke program) args {}))))))


(deftest several-leaf-reads-of-one-writer-share-a-projection
  (let [calls (atom 0)
        demand? (atom true)
        forms [{:name :read :args {:value :text} :return-type :text}
               {:name :pair :args {:left :text :right :text} :return-type :text}
               {:name :fetch :args {} :return-type :text :effects #{:io}}
               {:name :left :parent :read :args {:value {:as :state :type :text}}}
               {:name :right :parent :read :args {:value {:as :state :type :text}}}
               {:name :collector :parent :pair :args {:state {:type :text} :left :left :right :right}}
               {:name :relay-left :parent :read :args {:value :collector}}
               {:name :relay-right :parent :read :args {:value {:as :state :type :text}}}
               {:name :relay :parent :pair :args {:left :relay-left :right :relay-right}}
               {:name :owner :parent :relay :args {:state :fetch}}]
        functions {:read (fn [args _] (runtime/resolve-arg args :value))
                   :pair (fn [args _]
                           (if @demand?
                             (str (runtime/resolve-arg args :left) (runtime/resolve-arg args :right)) "unused"))
                   :fetch (fn [_ _] (swap! calls inc) "X")}
        {:keys [entry package programs original]} (executable-case "test.reader.shared" forms functions)
        proofs (get-in entry [:captured-inputs :readers])
        index (first (keep-indexed (fn [i r] (when (seq (::cells/occurrences r)) i)) proofs))]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= 2 (count proofs)))
    (is (= 2 (count (::cells/occurrences (get proofs index)))))
    (let [trimmed (update-in entry [:captured-inputs :readers index ::cells/occurrences] pop)
          checked (first (:definitions (source/verify-module {:definitions [trimmed]} (:prepared package))))]
      (is (= :captured-input-source-mismatch (get-in checked [:blockers 0 :code]))))
    (doseq [[demand expected n] [[false "unused" 0] [true "XXX" 1]]
            invoke (cons original (map (fn [program] #((:invoke program) % {})) programs))]
      (reset! demand? demand)
      (reset! calls 0)
      (is (= expected (executor/with-fresh-call-cache #(invoke {}))))
      (is (= n @calls)))))


(deftest original-reader-type-follows-an-inherited-declaration-on-its-physical-port
  (let [n "test.reader.inherited"
        id #(ids/fn-id n %)
        type [:fn {:arg :text} :text]
        base (id :apply)
        owner (id :child)
        slot (ids/slot-id (id :renamed) :callback)
        declarations (mapv #(assoc % :namespace n)
                           [{:name :apply :args {:f '[:fn {:arg a} b]} :return-type :text}
                            {:name :renamed :parent :apply :args {:f {:as :callback :type type}}}
                            {:name :child :parent :renamed}])
        prepared (parse/prepare-module declarations {} {})
        records (parse/parse-prepared-module prepared)
        rows (group-by :kind records)
        graph (lookups/build-lookups {:fns (:fn rows) :slots (:slot rows) :fn-slots (:fn-slot rows) :bindings (:binding rows)})
        source (into {} (map (juxt :fn-id identity)) (vals (:defs-by-name prepared)))
        roots (native/with-physical-abis {base {:fn-id base :args (:args (first declarations))}} records)
        read-type (fn [g defs abi]
                    (:type (original-readers/original-reader-type g prepared defs abi
                                                                  {:fn-id owner :slot-id slot :name :callback})))]
    (is (= type (read-type graph source roots)))
    (doseq [[g defs abi] [[graph (assoc-in source [(id :renamed) :fn-id] (random-uuid)) roots]
                          [graph (assoc-in source [(id :renamed) :args :f :as] :another) roots]
                          [graph (assoc-in source [(id :renamed) :args :f :type] [:fn {:arg :int} :int]) roots]
                          [(assoc-in graph [:slot-map slot :source-slot-id] (random-uuid)) source roots]
                          [graph source (assoc-in roots [base :physical-abi :arguments :f :field-id] (random-uuid))]
                          [graph source (assoc-in roots [base :physical-abi :arguments :f :type-id] (random-uuid))]]]
      (is (not= type (read-type g defs abi))))))
