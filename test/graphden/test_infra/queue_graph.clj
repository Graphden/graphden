(ns graphden.test-infra.queue-graph
  "Declare a message once at the handler boundary and project it to the payload reader.")


(def ^:private message
  {:type {:id :uuid :queue :text :payload :jsonb :attempts :int
          :trace-id [:union :null :uuid] :parent-execution-id [:union :null :uuid]}
   :required false :description nil})


(defn payload-reader
  [label]
  {:name label :parent :core.collections/get
   :configure {[:coll] {:type :storage.queue/queue-message-shape}}
   :input {:message message}
   :bind {:coll [:project [:message]] :key [:value :payload] :default [:value nil]}})


(defn handler
  [path definition]
  (-> definition
      (assoc :input {:message message}
             :alias-sources {:message {:path path :type :storage.queue/queue-message-shape}})
      (assoc-in [:bind path] [:project [:message]])))
