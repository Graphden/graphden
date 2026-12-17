(ns ^:integration ^:serial graphden.input.offline-forward-paths-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.structured-run :as structured-run]
    [graphden.executor.compile.surface :as surface]
    [graphden.executor.composition.core :as composition]
    [graphden.executor.context :as context]
    [graphden.executor.interface :as executor]
    [graphden.executor.runtime :as runtime]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.input.offline-forward :as forward]
    [graphden.input.offline-forward-paths :as paths]
    [graphden.packages.loader :as loader]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (setup/create-container-fixture))


(deftest historical-forwarding-checks-every-visible-reader
  (let [[owner input-alias source alternate] (repeatedly 4 random-uuid)
        reader {:fn-id owner :slot-id source :uses [(random-uuid)] :callbacks []}
        current {:readers #{reader}}
        changed {:readers #{(assoc reader :slot-id alternate)}}
        proof (fn [middle]
                {:reader-history (delay {:cuts (sorted-set 10 20 30)
                                         :latest 30
                                         :graph {10 current 20 middle}})})
        witness (fn [ctx & _] [(:graph ctx)])
        proven? (fn [history cutoff]
                  (with-redefs-fn {#'paths/reader-observations witness}
                    #(boolean (#'paths/same-readers-at-cutoffs? history owner input-alias source :method true cutoff current))))]
    (is (proven? (proof current) 10))
    (is (false? (proven? (proof changed) 10)))
    (is (false? (proven? (proof current) 30)))))


(deftest nested-forwarding-can-follow-one-renamed-public-parameter
  (let [[owner input-alias source native] (repeatedly 4 random-uuid)
        input {:ext-name :outcome :slot-id source}
        reader {:fn-id owner :slot-id source :uses [(random-uuid)] :callbacks []}
        observe (fn [_ _ _ _ args _ _]
                  {:readers #{reader}
                   :origin (if (contains? args :outcome)
                             {:kind :supplied :input-key source :value (:outcome args)}
                             {:kind :absent})})
        checked? (fn [entries]
                   (with-redefs-fn {#'surface/surface-names (constantly {:accepted #{:outcome}})
                                    #'surface/surface-entries (constantly entries)
                                    #'paths/observations observe}
                     #(seq (#'paths/reader-observations
                             {:graph {} :nested-receiver {:source source :native native}}
                             owner input-alias source :envelope true))))]
    (is (checked? [input]))
    (is (nil? (checked? [(assoc input :slot-id (random-uuid))])))
    (is (nil? (checked? [input (assoc input :ext-name :other)])))))


(deftest late-forwarding-keeps-the-rename-diagnostic-when-the-address-is-occupied
  (let [[owner membership input-alias source usage] (repeatedly 5 random-uuid)
        snapshot {:slot [{:id input-alias :source-slot-id source}]
                  :fn-slot [{:id membership :fn-id owner :slot-id input-alias}]}
        issue {:code :rename-projection-required :entity :fn :id owner}
        plan {:exceptions [issue]
              :additions {:input-binding [] :input-binding-version []}
              :mapping {:binding-origins {}}}
        row {:id (random-uuid) :fn-id owner :scope-path [usage] :target-path [source]
             :expression-kind "projection" :projection-scope-path [] :projection-path [input-alias]}
        version (assoc row :id (random-uuid) :input-binding-id (:id row))
        claim {:membership membership :row row :versions [version] :owners #{owner}}
        replay #(forward/replay-native-reader-paths snapshot % identity {:owners #{owner}})]
    (with-redefs [forward/claims (constantly [claim])]
      (let [updated (replay plan)
            occupied (assoc-in plan [:additions :input-binding] [(assoc row :id (random-uuid))])]
        (is (= [] (:exceptions updated)))
        (is (= [row] (get-in updated [:additions :input-binding])))
        (is (= [version] (get-in updated [:additions :input-binding-version])))
        (is (= (:id row) (get-in updated [:mapping :binding-origins [[owner [usage]] [source]]])))
        (is (= updated (replay updated)))
        (is (= occupied (replay occupied)))))))


(deftest shared-reader-retains-one-incoming-projection
  (let [[branch caller parent child edge input left right destination] (repeatedly 9 random-uuid)
        nested [{:fn-id parent :scope-path [left] :target-path [destination] :projection-path [input]}
                {:fn-id parent :scope-path [right] :target-path [destination] :projection-path [input]}]
        ids (sort (repeatedly 2 random-uuid))
        old (mapv (fn [id reader]
                    (assoc reader :id id :fn-id caller :scope-path (into [edge] (:scope-path reader))
                           :projection-scope-path [] :expression-kind "projection" :value-present false)) ids nested)
        versions (mapv (fn [row]
                         (assoc row :id (random-uuid) :branch-id branch :input-binding-id (:id row))) old)
        call {:id edge :fn-id caller :scope-path [] :ref-fn-id child :expression-kind "ref"}
        source {:branch [{:id branch}]}
        plan {:additions {:input-binding (into [call] old) :input-binding-version versions}}
        replay (fn [source plan] (#'forward/coalesce-incoming-readers plan source {child [child parent]} nested))
        after (replay source plan)
        moved (assoc (first old) :scope-path [edge] :target-path [input])]
    (is (= [call moved] (get-in after [:additions :input-binding])))
    (is (= [(merge (first versions) (select-keys moved [:scope-path :target-path]))]
           (get-in after [:additions :input-binding-version])))
    (is (nil? (replay (assoc source :input-binding [(second old)]) plan)))
    (is (nil? (replay source (assoc-in plan [:additions :input-binding-version 1 :deleted-at] :deleted))))
    (is (nil? (replay source (update-in plan [:additions :input-binding] pop))))))


(deftest one-computed-input-feeds-both-typed-readers
  (binding [access/*offline?* true]
    (let [storage (setup/create-versioned-test-storage)
          base (vs/unwrap storage)
          module "test.computed-forward"
          fid (partial ids/fn-id module)
          forward (fid :forward)
          pinned (fid :pinned)
          payload (ids/slot-id forward :payload)
          destination (ids/slot-id (fid :read) :payload)
          type-row {:kind :binding :id (random-uuid) :fn-id (fid :typed-read) :slot-id destination
                    :type-override-fn-id (ids/primitive-fn-id :text) :value-present false}
          forms [{:name :compute :args {:request {:type :text}} :return-type :text}
                 {:name :join :args {:left {:type :text} :right {:type :text}} :return-type :text}
                 {:name :pass :args {:value {:type :text}} :return-type :text}
                 {:name :read :args {:payload {:type :text}} :return-type :text}
                 {:name :typed-read :parent :read}
                 {:name :relay :parent :pass :args {:value :typed-read}}
                 {:name :forward :parent :join :args {:left :relay :right :relay :payload {:type :text}}}
                 {:name :pinned :parent :forward :args {:payload :compute}}]
          records (parse/parse-prepared-module (parse/prepare-module (mapv #(assoc % :namespace module) forms) {} {}))
          calls (atom [])
          reader (fn [key] (fn [args _] (runtime/resolve-arg args key)))
          impls {:pass (reader :value) :read (reader :payload)
                 :compute (fn [args _] (let [v (runtime/resolve-arg args :request)] (swap! calls conj v) v))
                 :join (fn [args _] (str (runtime/resolve-arg args :left) "|" (runtime/resolve-arg args :right)))}
          signatures (into {} (for [{:keys [name args]} forms :when (impls name)]
                                [(fid name) {:fn-id (fid name) :name name :args (update-vals args :type)
                                             :return :text :effects #{} :execution #{:jvm-server}}]))
          new-ctx #(context/create-context {:storage storage :base-fns (with-meta impls {::owned/native-signatures signatures})})
          observe (fn [run] (reset! calls []) [(mapv run ["one" "two" "one"]) @calls])]
      (try
        (owned/record-owned-impls! (into {} (map (fn [[n impl]] [(fid n) impl])) impls))
        (sp/create-entity storage :fn {:id (:type-override-fn-id type-row) :name "text"})
        (composition/write-records! storage (conj records type-row) (loader/sync-namespaces! storage #{module}))
        (let [before (observe #(executor/execute-with-named-args (new-ctx) pinned {:request %}))
              source (offline/snapshot base)
              artifact (offline/artifact source)
              plan (:plan artifact)
              rows (filter #(and (= forward (:fn-id %)) (= [payload] (:projection-path %))) (get-in plan [:additions :input-binding]))
              change (fn [row] (cond-> row (= (:id type-row) (or (:binding-id row) (:id row))) (assoc :required true)))
              altered (reduce (fn [s kind] (update s kind #(mapv change %))) source [:binding :binding-version])]
          (is (= [] (:exceptions plan)))
          (is (= [2 #{[destination]}] [(count (set (map :scope-path rows))) (set (map :target-path rows))]))
          (is (some #(= [:forwarded-input-address-conflict forward] ((juxt :code :id) %))
                    (get-in (offline/artifact altered) [:plan :exceptions])))
          (is (= [["one|one" "two|two" "one|one"] ["one" "two" "one"]] before))
          (is (= {:status :applied} (offline/apply! base artifact)))
          (let [ctx (new-ctx)
                root-plan (structured-run/plan ctx forward {:payload "x"})
                child-plan (structured-run/plan ctx pinned {:payload {:request "one"}})]
            (is (= "x|x" ((:invoke root-plan) {:payload "x"} ctx)))
            (is (= before (observe #((:invoke child-plan) {:payload {:request %}} ctx)))))
          (is (= {:status :restored} (offline/restore! base artifact)))
          (is (= (migration/fingerprint source) (migration/fingerprint (offline/snapshot base)))))
        (finally (sp/close storage))))))
