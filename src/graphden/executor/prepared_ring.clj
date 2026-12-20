(ns graphden.executor.prepared-ring
  "One prepared Ring generation per branch context. Readers share a build,
   while a write can invalidate it without waiting for compilation. Each
   invalidation issues a distinct pending token so CAS detects another
   write even if the previous generation was already dirty."
  (:require
    [graphden.tenancy.context :as tenancy])
  (:import
    (java.util.concurrent.locks
      ReentrantLock)))


(defn invalidate!
  "Only the authorized source closure can affect a warm handler. During a
   rebuild even an unrelated seed may be a dependency of the NEW graph."
  [{:keys [prepared-ring]} seeds]
  (when (and prepared-ring @prepared-ring (or (nil? seeds) (seq seeds)))
    (swap! prepared-ring
           (fn [{:keys [dependencies pending] :as generation}]
             (if (or pending (nil? seeds) (nil? dependencies) (some dependencies seeds))
               (assoc generation :pending (Object.) :healing? false)
               generation)))))


(defn- rebuild!
  [state]
  (let [^ReentrantLock lock (:lock @state)]
    (ReentrantLock/.lock lock)
    (try
      (loop []
        (let [{:keys [build pending handler] :as before} @state]
          (if pending
            (do
              ;; A branch cache is shared across request principals. A
              ;; browser's personal source grants cannot populate it.
              (when (or tenancy/*current-principal* (not (tenancy/current-platform-tier?)))
                (throw (ex-info "Shared Ring preparation requires server authority" {:type :authz/forbidden})))
              (let [fresh (build)
                    after (assoc before :handler fresh :pending nil :healing? false
                                 :dependencies (::dependencies (meta fresh)))]
                (if (compare-and-set! state before after)
                  fresh
                  (recur))))
            handler)))
      (finally (ReentrantLock/.unlock lock)))))


(defn current!
  "Select the callable and discovery metadata from the same generation."
  [state]
  (let [{:keys [pending healing? handler]} @state]
    (if (and pending (not healing?)) (rebuild! state) handler)))


(defn available-handler
  "Read the generation that can serve immediately. An epoch heal may keep
   serving its previous handler while the server refreshes it."
  [state]
  (let [{:keys [pending healing? handler]} @state]
    (when (or (nil? pending) healing?) handler)))


(defn installation-state
  "The first router takes the context's empty invalidation cell. A router
   created from a copy of that context must own its own dispatcher, since
   the copy may have different authentication or request policy."
  [state]
  (if (and state (nil? @state)) state (atom nil)))


(defn install!
  "Install a lightweight dispatcher before preparation. The branch must be
   visible to invalidations by the time its first snapshot is opened."
  [state build]
  (when-not (compare-and-set! state nil {:lock (ReentrantLock.) :build build :pending (Object.)})
    (throw (ex-info "Ring dispatcher already installed" {:type :branch-router/already-installed})))
  (fn [request] (let [handler (current! state)] (handler request))))


(defn heal!
  "A missed event has no seeds. Serve the previous handler while the epoch
   worker refreshes it. A failed refresh leaves an ordinary retry pending."
  [{:keys [prepared-ring]}]
  (when (and prepared-ring @prepared-ring)
    (swap! prepared-ring #(assoc % :pending (Object.) :healing? (nil? (:pending %))))
    (try
      (rebuild! prepared-ring)
      (finally (swap! prepared-ring assoc :healing? false)))))
