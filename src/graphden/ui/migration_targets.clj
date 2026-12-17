(ns graphden.ui.migration-targets
  "Historical shipped identities used by offline input migration. They do
   not authorize access or designate the current user's UI components."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.ui.component-contracts :as contracts]))


(def appearance (get-in contracts/component-contracts [:appearance :id]))
(def recents-root (ids/fn-id "app.ui-recents" :root-view))
(def preview-handler (ids/fn-id "app.ui-preview" :_ui-preview-page-handler))
(def preview-route (ids/fn-id "app.ui-preview" :ui-preview-page-route))


(defn- identities
  [path names]
  (into {} (map (fn [n] [n (ids/fn-id path n)])) names))


(def account
  (identities "app.ui-account-menu"
              [:_root-base-view :_account-menu-common-rows :settings-row :organization-row]))


(def catalog
  (identities "app.ui-tutorial-catalog"
              [:root-view :catalog-component :_section-rows :_catalog-inputs :_catalog-text-only-copy
               :_catalog-query-input :_catalog-resume-input :_catalog-lessons-input :_catalog-lessons]))


(def theme
  (identities "app.ui-theme"
              [:_ui-theme-create-reserved :_ui-theme-create-parent-path :_ui-theme-create-envelope
               :api-ui-theme-create-template :_ui-theme-create-parent-raw :_ui-theme-create-parent-id
               :_ui-theme-create-destination]))
