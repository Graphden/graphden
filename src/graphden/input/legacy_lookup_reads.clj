(ns graphden.input.legacy-lookup-reads
  "Keep raw values on the original native lookup operands of migrated graphs."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.lookup-abi :as lookup-abi]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private parser (ids/fn-id "web.crud" :parse-json-body))
(def ^:private annotated-parser (ids/fn-id "web.crud" :_parsed-body))
(def ^:private request [(migration/derived-id :json-request-field parser)])
(def ^:private nullable-request-type (migration/derived-id :json-request-nullable parser))


(def ^:private parser-annotation
  (ids/binding-id annotated-parser (ids/slot-id (ids/fn-id "web.crud" :_request-body) :request)))


(def ^:private lookup-ports
  (into {}
        (map (fn [[owner op parameter]]
               (let [id (ids/fn-id "web.crud" owner)
                     native (ids/fn-id "core.collections" op)]
                 [(ids/slot-id id :request) {:owner id :native native :parameter parameter}])))
        [[:_request-body :get :coll]
         [:_request-content-type :get-in :map]]))


(def response-signature (ids/fn-id "web.tests" :_wt-resp-sig))


(def response-field (ids/slot-id response-signature :resp))


(def response-ports
  (into {}
        (map (fn [[owner op parameter]]
               (let [id (ids/fn-id "web.tests" owner)]
                 [(ids/slot-id id :resp) {:owner id
                                          :native (ids/fn-id "core.collections" op)
                                          :parameter parameter}])))
        [[:_anon-7e2bbe28e6a85f3d :get :coll]
         [:_anon-46edc618cf46fdb8 :get :coll]
         [:_anon-9a28da222541d9c9 :get-in :map]
         [:_anon-807dbed5ac6319dc :get-in :map]
         [:_anon-5cf308285b278a66 :get-in :map]
         [:_anon-e8bd51945e2f84c7 :get-in :map]]))


(defn- checked-source
  [analysis expressions [scope :as at]]
  (let [{:keys [op source]} (expressions at)
        bound (get-in analysis [:scopes (second scope) :bindings at])]
    (when (and (= :read op) (= :projection (get-in bound [:reference :mode]))
               (= source (get-in bound [:reference :source]))
               (= {:kind :projection :scope (first source) :path (second source)} (:expression bound)))
      source)))


(defn- read-sites
  [expressions address]
  (into #{} (keep (fn [[at {:keys [source op]}]]
                    (when (and (= :read op) (= address source)) at))) expressions))


(defn- native-port
  [analysis scopes ports [scope path]]
  (when (= 1 (count path))
    (when-let [{:keys [owner native parameter]} (ports (first path))]
      (let [node (get-in analysis [:scopes (second scope)])
            implementation (scopes scope)
            {:keys [base-fn-id root-entry argument-paths]} implementation
            collection (lookup-abi/collection-argument root-entry 'a)
            port [(ids/slot-id native parameter)]]
        (when (and (= owner (:fn-id node)) (= native base-fn-id (:fn-id root-entry))
                   (= #{} (:effects root-entry))
                   (= [base-fn-id root-entry argument-paths]
                      ((juxt :base-fn-id :root-entry :argument-paths) (:signature-source node)))
                   (= {:argument parameter :path port} collection)
                   (= port (get argument-paths parameter)))
          [scope port])))))


(defn- exact-request-reader?
  [analysis expressions scopes rows [scope :as request-address] [reader-scope path :as reader]]
  (let [[root use-path] scope
        [reader-root reader-path] reader-scope
        leaf (native-port analysis scopes lookup-ports reader)]
    (when (and leaf (= root reader-root) (< (count use-path) (count reader-path))
               (= use-path (subvec reader-path 0 (count use-path))))
      (let [relative (subvec reader-path (count use-path))
            binding (get-in analysis [:scopes reader-path :bindings reader])
            id (migration/derived-id :json-request-reader parser relative (first path))
            row (some-> (rows id) rows/normalize)]
        (and (= id (:binding-id binding))
             (= [parser relative path "projection" [] request]
                ((juxt :fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path) row))
             (= request-address (checked-source analysis expressions reader))
             (= #{leaf} (read-sites expressions reader))
             (= reader (checked-source analysis expressions leaf)))))))


(defn- request-lookup?
  [analysis expressions scopes rows [scope field :as at]]
  (when (= request field)
    (let [node (get-in analysis [:scopes (second scope)])
          annotation (some-> (rows parser-annotation) rows/normalize)
          binding (get-in node [:bindings at])
          type (:expected-type binding)
          sources (read-sites expressions at)
          source (checked-source analysis expressions at)]
      (and (= annotated-parser (:fn-id node))
           (= [annotated-parser [] request nil nullable-request-type]
              ((juxt :fn-id :scope-path :target-path :expression-kind :type-override-fn-id) annotation))
           (= :any (get-in binding [:reference :actual-type]))
           (= type (:type (expressions at))
              (:type (descriptor/find-node (:configured-contract node) field)))
           (let [arms (set (types/union-members type))
                 domain (first (disj arms :null))]
             (and (= #{:null domain} arms) (types/record-type? domain)))
           (= request (second source))
           (= (first scope) (ffirst source))
           (= 3 (count sources))
           (= #{2 1} (set (vals (frequencies (map second sources)))))
           (every? #(exact-request-reader? analysis expressions scopes rows at %) sources)))))


(defn- response-reader?
  [analysis expressions scopes rows [[root use-path] path :as at] source]
  (let [[[source-root prefix] source-path] source
        leaf (native-port analysis scopes response-ports at)]
    (when (and leaf (= [response-field] source-path) (= root source-root)
               (< (count prefix) (count use-path)) (= prefix (subvec use-path 0 (count prefix))))
      (let [relative (subvec use-path (count prefix))
            id (migration/derived-id :response-signature-reader response-signature relative (first path))
            row (some-> (rows id) rows/normalize)
            bound (get-in analysis [:scopes use-path :bindings at])
            field (descriptor/find-node (get-in analysis [:scopes prefix :configured-contract]) source-path)]
        (and (= :any (:type field)) (false? (:required field))
             (= id (:binding-id bound))
             (= [response-signature relative path "projection" [] source-path]
                ((juxt :fn-id :scope-path :target-path :expression-kind :projection-scope-path :projection-path) row))
             (= #{leaf} (read-sites expressions at))
             (= at (checked-source analysis expressions leaf)))))))


(defn read-type
  "Keep the original lookup input domain at authenticated native operand reads."
  [analysis expressions scopes rows address]
  (let [source (checked-source analysis expressions address)]
    (when (and source
               (or (request-lookup? analysis expressions scopes rows address)
                   (and (= request (second source))
                        (lookup-ports (first (second address)))
                        (request-lookup? analysis expressions scopes rows source))
                   (and (= address (native-port analysis scopes lookup-ports source))
                        (request-lookup? analysis expressions scopes rows (checked-source analysis expressions source)))
                   (response-reader? analysis expressions scopes rows address source)
                   (and (= address (native-port analysis scopes response-ports source))
                        (response-reader? analysis expressions scopes rows source (checked-source analysis expressions source)))))
      :any)))
