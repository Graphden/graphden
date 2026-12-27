(ns graphden.input.mcp-rebranch-request
  "Recognize the checked Ring request produced by MCP branch redispatch."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.metadata :as metadata]
    [graphden.input.package-identity :as package]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private mcp (partial ids/fn-id "app.mcp"))
(def ^:private dispatch (ids/fn-id "web.branch-router" :dispatch-to-branch))
(def ^:private assoc-in-id (ids/fn-id "core.collections" :assoc-in))
(def ^:private json-string (ids/fn-id "core.system" :to-json-string))
(def ^:private segments [:union :int :keyword :text])


(defn- argument
  [scope native field]
  [scope [(ids/slot-id native field)]])


(defn- literal?
  [expression value]
  (= [:literal value] ((juxt :op :value) expression)))


(defn- literal-path?
  [analysis expressions scopes owner [_ [field] :as address] path]
  (or (literal? (expressions address) path)
      (when-let [builder (domain/value-scope analysis expressions address)]
        (let [{:keys [builder-id binding-id tail-id]} (lists/origin owner field)
              {:keys [base-fn-id root-entry argument-paths generated-list] :as native} (get scopes builder)
              operands (mapv #(keyword (str "item-" %)) (range (count path)))
              shape [:base-fn-id :root-entry :argument-paths :generated-list]]
          (and (= binding-id (:binding-id (expressions address)))
               (= builder-id base-fn-id (:fn-id root-entry))
               (= (select-keys native shape)
                  (select-keys (get-in analysis [:scopes (second builder) :signature-source]) shape))
               (= [owner operands false true]
                  (mapv generated-list [:owner-id :operands :infer-return? :append-only?]))
               (= (assoc (zipmap operands (repeat segments)) :tail [:list segments]) (:args root-entry))
               (= [:list segments] (:return root-entry))
               (empty? (:effects root-entry))
               (= [tail-id] (:tail argument-paths))
               (literal? (expressions [builder [tail-id]]) [])
               (every? true? (map #(and (= [(ids/slot-id builder-id %1)] (argument-paths %1))
                                        (literal? (expressions [builder (argument-paths %1)]) %2))
                                  operands path)))))))


(defn- assoc-path?
  [analysis expressions scopes scope owner path]
  (and (domain/native? analysis scopes scope assoc-in-id
                       '{:m [:union :null [:map a :any]] :path [:list [:union :int :keyword :text]] :v :any}
                       :any #{})
       (literal-path? analysis expressions scopes owner (argument scope assoc-in-id :path) path)))


(defn materialized?
  "Keep the original requests and validate their fields at the redispatch boundary."
  [analysis expressions scopes [scope path :as address] expected]
  (when (and (contains? #{(mcp :mcp-route) (mcp :_mcp-dispatch)} (:fn-id analysis))
             (= path [(ids/slot-id dispatch :request)])
             (= expected (types/resolve-alias :ring-request-shape))
             (domain/native? analysis scopes scope dispatch {:router :any :request expected}
                             (types/resolve-alias :ring-response-shape) #{:network}))
    (let [node (get-in analysis [:scopes (second scope)])
          entry (get-in node [:bindings address])
          body (domain/value-scope analysis expressions address)
          header (when body (domain/value-scope analysis expressions (argument body assoc-in-id :m)))
          serialized (when body (domain/value-scope analysis expressions (argument body assoc-in-id :v)))
          branch (when header (domain/value-scope analysis expressions (argument header assoc-in-id :v)))
          owner #(get-in analysis [:scopes (second %) :fn-id])
          declarations (mapv owner [scope body header serialized branch])]
      (and (every? some? [body header serialized branch])
           (= (mapv mcp [:_mcp-dispatch-rebranched :_mcp-rebranched-request :_mcp-rebranched-request-headed
                         :_mcp-rebranched-body :_mcp-arg-branch])
              declarations)
           (every? package/known? declarations)
           (= expected (:type (expressions address))
              (metadata/asserted-read-type node entry (get-in entry [:reference :actual-type])))
           (assoc-path? analysis expressions scopes body (owner body) [:body])
           (assoc-path? analysis expressions scopes header (owner header) [:headers "x-graphden-branch"])
           (domain/native? analysis scopes serialized json-string {:data :jsonb} :text #{})
           (= :read (:op (expressions (argument header assoc-in-id :m))))))))
