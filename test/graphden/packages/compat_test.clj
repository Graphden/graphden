(ns graphden.packages.compat-test
  "Breaking-change detection between package versions — pure over the
   exported fn-def maps."
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.packages.compat :as compat]
    [graphden.packages.export :as export]
    [graphden.packages.records.parse :as parse]))


(defn- kinds
  [old new]
  (mapv (juxt :kind :fn :arg) (compat/breaking-changes old new)))


(def ^:private base
  [{:name :greet :namespace "pkg" :input {:who :text :loud {:type :bool :required false}} :return-type :text}
   {:name :user :namespace "pkg" :type {:id :uuid :nick :text}}
   {:name :hello :namespace "pkg" :parent :greet :bind {:who [:value "world"]} :configure {[:loud] {:public-name "shout"}}}
   {:name :_helper :namespace "pkg" :parent :greet :bind {:who [:value "x"]}}])


(deftest identical-and-additive-versions-are-compatible
  (is (= [] (compat/breaking-changes base base)))
  (testing "a new fn-def, a new optional slot, a filled-in free arg, a wider arg, a narrower return"
    (let [new [{:name :greet :namespace "pkg"
                :input {:who [:union :text :keyword] :loud {:type :bool :required false}
                        :suffix {:type :text :required false}}
                :return-type [:refine :text [:matches "\\S"]]}
               {:name :user :namespace "pkg" :type {:id :uuid :nick :text :bio {:type :text :required false}}}
               {:name :hello :namespace "pkg" :parent :greet
                :bind {:who [:value "world"] :suffix [:value "!"]} :configure {[:loud] {:public-name "shout"}}}
               {:name :wave :namespace "pkg" :parent :greet :bind {:who [:value "hi"]}}]]
      (is (= [] (compat/breaking-changes base (conj new (last base)))))))
  (testing "an underscore is an ordinary part of a name"
    (is (= [[:fn-removed :_helper nil]] (kinds base (remove #(= :_helper (:name %)) base))))))


(deftest removals-and-narrowings-are-breaking
  (testing "a public fn-def removed"
    (is (= [[:fn-removed :user nil]]
           (kinds base (remove #(= :user (:name %)) base)))))
  (testing "a base-fn slot removed, a required slot added, an arg narrowed, a return widened"
    (is (= [[:arg-removed :greet :loud]
            [:arg-narrowed :greet :who]
            [:arg-required-added :greet :tone]
            [:return-widened :greet nil]]
           (kinds [{:name :greet :namespace "pkg" :input {:who :int :loud :bool} :return-type :text}]
                  [{:name :greet :namespace "pkg" :input {:who [:refine :int [:> 0]] :tone :keyword} :return-type :any}]))))
  (testing "a record field removed / required field added"
    (is (= [[:arg-removed :user :nick] [:arg-required-added :user :email]]
           (kinds [{:name :user :namespace "pkg" :type {:id :uuid :nick :text}}]
                  [{:name :user :namespace "pkg" :type {:id :uuid :email :text}}]))))
  (testing "a refinement / union type-row reshaped"
    (is (= [[:type-changed :port nil]]
           (kinds [{:name :port :namespace "pkg" :refine {:base :int :constraint [:> 0]}}]
                  [{:name :port :namespace "pkg" :refine {:base :int :constraint [:> 1024]}}])))))


(deftest composed-fn-def-contract-changes-are-breaking
  (testing "parents changed"
    (is (= [[:parents-changed :hello nil]]
           (kinds [{:name :hello :namespace "pkg" :parent :greet :bind {:who [:value "w"]}}]
                  [{:name :hello :namespace "pkg" :parent :shout :bind {:who [:value "w"]}}]))))
  (testing "a binding dropped → the consumer now has to supply the arg"
    (is (= [[:arg-unbound :hello :who]]
           (kinds [{:name :hello :namespace "pkg" :parent :greet :bind {:who [:value "w"] :loud [:value true]}}]
                  [{:name :hello :namespace "pkg" :parent :greet :bind {:loud [:value true]}}]))))
  (testing "a rename's public name changed"
    (is (= [[:arg-renamed :hello :loud]]
           (kinds [{:name :hello :namespace "pkg" :parent :greet :configure {[:loud] {:public-name "shout"}}}]
                  [{:name :hello :namespace "pkg" :parent :greet :configure {[:loud] {:public-name "yell"}}}]))))
  (testing "an input narrowed"
    (is (= [[:arg-narrowed :hello :n]]
           (kinds [{:name :hello :parent :greet :input {:n :int}}]
                  [{:name :hello :parent :greet :input {:n [:refine :int [:> 0]]}}]))))
  (testing "removing an unchanged public name preserves the contract"
    (is (empty? (kinds [{:name :hello :parent :greet :configure {[:n] {:public-name "n"}}}]
                       [{:name :hello :parent :greet}]))))
  (testing "role flip"
    (is (= [[:role-changed :hello nil]]
           (kinds [{:name :hello :namespace "pkg" :parent :greet :bind {}}]
                  [{:name :hello :namespace "pkg" :input {:x :int} :return-type :int}])))))


(deftest removing-a-structured-literal-reopens-a-nested-input
  (let [old {:name :profile :parent :lessons.structured-input/lesson-profile
             :bind {:profile {:name [:value "Ada"] :id [:value "1"]}}}]
    (is (empty? (compat/fn-def-changes old (assoc-in old [:bind :profile :name] [:value "Grace"]))))
    (is (= [{:kind :arg-unbound :fn :profile :arg :profile :path [:profile :name]}]
           (compat/fn-def-changes old (update-in old [:bind :profile] dissoc :name))))))


(deftest change-records-carry-old-and-new
  (let [[c] (compat/breaking-changes
              [{:name :greet :namespace "pkg" :input {:who :text} :return-type :text}]
              [{:name :greet :namespace "pkg" :input {:who :keyword} :return-type :text}])]
    (is (= {:kind :arg-narrowed :fn :greet :arg :who :old :text :new :keyword} c))))


(deftest added-effects-and-incompatible-dependency-bumps-are-breaking
  (testing "a fn that starts declaring an effect breaks a restricted-tier consumer; dropping one does not"
    ;; `:expects-effects` is the key the exporter writes — the rule used to
    ;; read `:effects`, which no exported bundle carries, so it never fired.
    (is (= [[:effect-added :fetch nil]]
           (kinds [{:name :fetch :namespace "pkg" :input {:u :text} :return-type :text :expects-effects [:network]}]
                  [{:name :fetch :namespace "pkg" :input {:u :text} :return-type :text :expects-effects [:network :db]}])))
    (is (= [] (compat/breaking-changes
                [{:name :fetch :namespace "pkg" :input {:u :text} :return-type :text :expects-effects [:network :db]}]
                [{:name :fetch :namespace "pkg" :input {:u :text} :return-type :text :expects-effects [:network]}]))))
  (testing "a composed fn-def's contract grows, or is dropped altogether"
    (is (= [[:effect-added :hello nil]]
           (kinds [{:name :hello :namespace "pkg" :parent :greet :bind {} :expects-effects []}]
                  [{:name :hello :namespace "pkg" :parent :greet :bind {} :expects-effects [:network]}])))
    (is (= [[:effect-added :hello nil]]
           (kinds [{:name :hello :namespace "pkg" :parent :greet :bind {} :expects-effects []}]
                  [{:name :hello :namespace "pkg" :parent :greet :bind {}}])))
    (is (= [] (compat/breaking-changes
                [{:name :hello :namespace "pkg" :parent :greet :bind {}}]
                [{:name :hello :namespace "pkg" :parent :greet :bind {} :expects-effects [:network]}]))
        "no contract before → nothing was promised"))
  (testing "effect-added works on a real export round trip"
    (let [old [{:name :fetch :namespace "pkg" :input {:u :text} :return-type :text :expects-effects [:network]}]
          new [{:name :fetch :namespace "pkg" :input {:u :text} :return-type :text :expects-effects [:network :db]}]
          rt #(export/records->fn-defs (parse/parse-module %))]
      (is (= [[:effect-added :fetch nil]] (kinds (rt old) (rt new))))))
  (testing "a package dependency outside its previous caret range"
    (is (= [{:kind :dependency-incompatible :name "lib" :old "1.2.0" :new "2.0.0"}]
           (compat/incompatible-dependency-bumps
             [{:name "lib" :version "1.2.0"} {:name "util" :version "0.3.1"} {:name "gone" :version "1.0.0"}]
             [{:name "lib" :version "2.0.0"} {:name "util" :version "0.3.9"} {:name "added" :version "1.0.0"}])))
    (is (= [{:kind :dependency-incompatible :name "util" :old "0.3.1" :new "0.4.0"}]
           (compat/incompatible-dependency-bumps [{:name "util" :version "0.3.1"}] [{:name "util" :version "0.4.0"}]))
        "below 1.0 the minor is the compatibility line")
    (is (= [] (compat/incompatible-dependency-bumps [{:name "lib" :version "1.2.0"}] [{:name "lib" :version "1.9.3"}])))))


(deftest nested-input-change-preserves-its-full-path
  (let [old {:name :sample :parent :lib/base :bind {:profile {:name [:ref :lib/name]}}}
        path [:profile :name]]
    (is (empty? (compat/fn-def-changes old (assoc old :bind {:profile [:value {:name "Sam"}]}))))
    (is (= [path] (mapv :path (compat/fn-def-changes old (dissoc old :bind)))))
    (is (= [{:kind :arg-renamed :fn :sample :arg :profile :path path :old "name" :new "display"}]
           (compat/fn-def-changes (dissoc old :bind)
                                  (assoc (dissoc old :bind) :configure {path {:public-name "display"}}))))))
