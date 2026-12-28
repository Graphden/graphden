(ns graphden.test-infra.route-contract)


(def templates
  [{:name :entry :namespace "fixture" :bind {:key [:value "handler"] :value [:project [:handler]]}}
   {:name :method :namespace "fixture"
    :bind {:key [:project [:verb]] :value [:ref :fixture/entry]}}
   {:name :pair :namespace "fixture"
    :bind {:items [:list-builder {:tail :closed :items [[:project [:path]] [:ref :fixture/method]]}]}}
   {:namespace "app.routes.method" :name :get-route :parent :fixture/pair}
   {:namespace "app.routes.method" :name :post-route :parent :fixture/pair}])
