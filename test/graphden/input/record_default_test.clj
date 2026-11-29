(ns graphden.input.record-default-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.runtime :as rt]
    [graphden.input.frame :as frame]
    [graphden.input.ir :as ir]
    [graphden.types.validator :as validator]))


(defn- evaluate-cases
  []
  (let [root [:root []] producer [:root [:primary]]
        address (fn [& p] [root (vec p)]) source (address :primary)
        left (address :left) right (address :right)
        field (fn [[s path] k] [s (conj path k)])
        record-node (fn [address]
                      {:op :record :type {:required :text :spare :text} :default-source source
                       :fields [[:required (field address :required)] [:spare (field address :spare)]]
                       :required-fields [(field address :required)]})
        defs (into {source {:op :invoke :scope producer :target-id :producer :type {:required :text :spare :text}}}
                   (mapcat (fn [a]
                             (cons [a (record-node a)]
                                   (for [k [:required :spare]] [(field a k) {:op :supplied :type :text}]))))
                   [left right])
        calls (atom 0) supplies (atom nil) read? (atom :required)
        scopes {root {:argument-paths {:left [:left] :right [:right]}
                      :impl (fn [args _]
                              (case @read?
                                :none :skipped
                                :keys (mapv #(set (keys (rt/resolve-arg args %))) [:left :right])
                                (mapv #(get (rt/resolve-arg args %) @read?) [:left :right])))}
                producer {:argument-paths {} :impl (fn [_ _] (swap! calls inc) @supplies)}}
        program (ir/presence-program {:expressions defs :root-scope root :record-inputs #{left right}})
        leaves (into #{} (for [a [left right] k [:required :spare]] (field a k)))
        plan {:root-scope root :expressions defs :scopes scopes :whole-record-inputs {left :keyword right :keyword}
              :frame-layouts {root {:scopes [root producer] :presence-program program :parameters leaves :required-addresses #{(field left :required) (field right :required)} :record-inputs #{left right}}}}
        run (fn [input supply demand]
              (reset! calls 0) (reset! supplies supply) (reset! read? demand)
              [(try (frame/invoke-root (frame/instantiate plan (zipmap leaves (repeat (validator/build :text))) input {}) {})
                    (catch clojure.lang.ExceptionInfo e (or (:code (ex-data e)) (:type (ex-data e)))))
               @calls])
        complete (fn [a v] {a {} (field a :required) v})]
    {:unread-fallback (run {} nil :none)
     :shared-fallback (run {} {:required "from" :spare 7} :required)
     :extras (run {} {:required "from" :extra 8} :keys)
     :validation-at-leaf (run {} {:required "from" :spare 7} :spare)
     :required-fallback (run {} {:spare "x"} :required)
     :choose-one (run (complete left "left") {:required "from"} :required)
     :both-supplied (run (merge (complete left "left") (complete right "right")) nil :required)
     :empty-override (run {left {}} {:required "from"} :required)
     :explicit-nil (run {left nil} {:required "from"} :required)}))


(deftest replace-a-whole-record-while-preserving-required-and-lazy-field-checks
  (is (= {:unread-fallback [:skipped 0]
          :shared-fallback [["from" "from"] 1]
          :extras [[#{:extra :required} #{:extra :required}] 1]
          :validation-at-leaf [:execution-error/type-mismatch 1]
          :required-fallback [:missing-required-input 1]
          :choose-one [["left" "from"] 1]
          :both-supplied [["left" "right"] 0]
          :empty-override [:missing-required-input 0]
          :explicit-nil [:unknown-supplied-address 0]}
         (evaluate-cases))))
