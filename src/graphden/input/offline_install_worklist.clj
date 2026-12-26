(ns graphden.input.offline-install-worklist
  "Restore the install worklist's shared arguments and its two request readers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-action-frames :as actions]
    [graphden.input.offline-method-readers :as methods]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-registry-update-inputs :as updates]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private step (registry :_inst-step))
(def ^:private install (registry :install-package))
(def ^:private form (registry :_pkg-install-do))
(def ^:private json (registry :_install-result))


(def ^:private signatures
  {step [[:input false] [:default false] [:source true] [:self true]]
   install [[:pkg-name true] [:pkg-version true] [:default false] [:source true]]
   form [[:request true] [:default false]]
   json [[:request false] [:default false]]})


(defn- advance
  "An archived edge can now read the projected writer of a parent argument
   or be an operand of a generated list. Require a unique checked child."
  [target scopes links owner prefix id]
  (let [row (get-in target [:by-id id])
        [[_ via] path] (links [[owner prefix] (:target-path row)])
        child (cond
                (scopes (conj prefix id)) (conj prefix id)
                via (let [writer (paths/local-row target (:fn-id (scopes via)) (one path))]
                      (conj via (:id writer)))
                :else (one (for [p (keys scopes)
                                 :when (and (= (+ 2 (count prefix)) (count p))
                                            (= prefix (subvec p 0 (count prefix)))
                                            (= id (last p))
                                            (= (:fn-id row) (get-in target [:by-id (peek (pop p)) :ref-fn-id])))]
                             p)))]
    (prove! (and row (scopes child)))
    child))


(defn- terminals
  [target lists a graph {:keys [ext-name captured?]}]
  (let [owner (:fn-id a)
        sites (if captured?
                (routes/captured-readers graph owner ext-name)
                (:readers (routes/supplied-reader-ownership graph owner ext-name)))
        links (into {} (map (juxt :from :source)) (:projections a))
        follow (partial advance target (:scopes a) links owner)]
    (prove! (seq sites))
    (set (for [{:keys [uses slot-id]} sites
               :let [[via _] (scoped/replay-address lists [uses [slot-id]])
                     path (reduce follow [] via)]]
           (paths/terminal links {} owner {:uses path :slot-id slot-id})))))


(defn- local-name?
  "Mirror writes use the current dependency's name, not the initial package."
  [target a k [[_ via] path]]
  (let [id (get-in a [:scopes via :fn-id])]
    (and (= install (:fn-id a)) (= :pkg-name k)
         (contains? #{(registry :_anon-21d22df29cd226fd) (registry :_anon-4f72e7ea4c897008)} id)
         (= path [(paths/slot target id "pkg-name")])
         (= (registry :_inst-op-name) (:ref-fn-id (paths/local-row target id (one path)))))))


(defn- port
  [target owner {:keys [ext-name slot-id]}]
  (if (and (= install owner) (#{:pkg-name :pkg-version} ext-name))
    (paths/slot target owner (name ext-name))
    slot-id))


(defn- reader-rows
  [target lists a graph entries]
  (let [owner (:fn-id a)]
    (vec
      (for [{:keys [ext-name] :as entry} entries
            :let [slot (port target owner entry)]
            [[_ via] path :as address] (sort (terminals target lists a graph entry))
            :when (and (seq via) (not (local-name? target a ext-name address)))]
        (paths/project owner slot [via path])))))


(defn- frame
  [ctx {:keys [closure analyze]} target owner]
  (let [[stamp graphs] (updates/activation ctx closure owner)
        entries (one (set (map #(surface/public-free-entries owner %) graphs)))
        fields (cond
                 (= step owner) entries
                 (= install owner) (drop 2 entries)
                 :else (take 1 entries))
        a (analyze target owner)]
    (prove! (and (= :checked (:status a)) (= owner (:fn-id a))
                 (= (mapv first (signatures owner)) (mapv :ext-name entries))))
    (let [rows (one (set (map #(reader-rows target @(:list-paths ctx) a % entries) graphs)))]
      (prove! (seq rows))
      (assoc (updates/checked-frame ctx target owner stamp (mapv :slot-id fields) rows)
             :expected (signatures owner)))))


(defn- verified?
  [ctx target a]
  (let [owner (:fn-id a)
        graph (:graph ctx)]
    (every? (fn [{:keys [ext-name] :as entry}]
              (let [addresses (terminals target @(:list-paths ctx) a graph entry)]
                (= #{[[owner []] [(port target owner entry)]]}
                   (set (remove (partial local-name? target a ext-name) addresses)))))
            (surface/public-free-entries owner graph))))


(defn- migrate
  [{:keys [target] :as ctx} plan {:keys [add-frame analyze] :as ops} issues]
  (let [work (frame ctx ops target step)
        with-step (add-frame target work)
        package (frame ctx ops with-step install)
        base (add-frame with-step package)
        frames [work package (frame ctx ops base form) (frame ctx ops base json)]
        verify (fn [t owner]
                 (let [a (analyze t owner)]
                   (prove! (and (= :checked (:status a)) (verified? ctx t a)))
                   a))]
    (actions/checked-plan target plan (assoc ops :analyze verify) frames issues)))


(defn installed
  [{:keys [target] :as ctx} plan ops]
  (let [issues (filterv #(and (= :cross-reference-input (:code %))
                              (contains? #{form json} (get-in target [:by-id (:id %) :fn-id]))) (:exceptions plan))]
    (or (when (and (= 2 (count issues))
                   (= #{form json} (set (map #(get-in target [:by-id (:id %) :fn-id]) issues)))
                   (every? #(= ["source"] (mapv (fn [s] (get-in target [:fields s :name]))
                                                (get-in target [:by-id (:id %) :target-path]))) issues))
          (try
            (migrate ctx plan ops issues)
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))


(defn- json-endpoint
  [ctx plan {:keys [closure analyze] :as ops}]
  (let [handler (registry :install-package-handler)
        owner (registry :api-packages-install)
        t (:target ctx)
        [stamp graphs] (updates/activation ctx closure handler)
        call (one (filter #(= json (:ref-fn-id %)) (get-in t [:bindings handler])))
        fields [(paths/slot t json "request") (paths/slot t install "default")]
        rows (mapv #(paths/project handler % [[(:id call)] [%]]) fields)
        adapter (assoc (updates/checked-frame ctx t handler stamp fields rows)
                       :expected [[:request false] [:default false]])
        [cut snapshots] (updates/activation ctx closure owner)
        writer (one (filter #(= handler (:ref-fn-id %)) (get-in t [:bindings owner])))
        mount (methods/omit-lexical-argument ctx snapshots writer (last fields) cut)]
    (prove! (and mount (= (:created-at stamp) (:created-at cut))
                 (every? #(= [[:request (first fields)] [:default (last fields)]]
                             (mapv (juxt :ext-name :slot-id) (surface/public-free-entries handler %))) graphs)))
    (let [verify (fn [target i]
                   (let [a (analyze target i)]
                     (prove! (= :checked (:status a)))
                     (when (= i handler)
                       (doseq [graph graphs]
                         (prove! (verified? (assoc ctx :graph graph) target a))))
                     a))]
      (actions/checked-plan t plan (assoc ops :analyze verify) [adapter mount] []))))


(defn installed-json
  [{:keys [target] :as ctx} plan ops]
  (let [handler (registry :install-package-handler)]
    (or (when (and (= [install] (get-in target [:fns json :parent-ids]))
                   (= 1 (count (get-in target [:bindings handler])))
                   (some #(= "request" (get-in target [:fields (:slot-id %) :name]))
                         (get-in target [:members (get-in target [:fns json :input-type-fn-id])])))
          (try
            (json-endpoint ctx plan ops)
            (catch clojure.lang.ExceptionInfo error
              (when-not (#{::paths/unsupported ::routes/unsupported} (:type (ex-data error)))
                (throw error)))))
        plan)))
