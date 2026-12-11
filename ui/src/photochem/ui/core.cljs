(ns photochem.ui.core
  (:require [photochem.ui.events :as ev]
            [photochem.ui.subs]
            [photochem.ui.views :as views]
            [re-frame.core :as rf]
            [reagent.dom.client :as rdc]))

(defonce root (atom nil))

(defn mount []
  (rf/clear-subscription-cache!)
  (when-not @root (reset! root (rdc/create-root (js/document.getElementById "app"))))
  (rdc/render @root [views/root]))

(defn on-key [e]
  (when (= :compare (:page @(rf/subscribe [:route])))
    (case (.-key e)
      "ArrowLeft" (rf/dispatch [::ev/choose :left])
      "ArrowRight" (rf/dispatch [::ev/choose :right])
      ("s" "S") (rf/dispatch [::ev/choose :skip])
      nil)))

(defn init []
  (rf/dispatch-sync [::ev/init])
  (.addEventListener js/window "hashchange" #(rf/dispatch [::ev/navigated (.-hash js/location)]))
  (.addEventListener js/window "keydown" on-key)
  (rf/dispatch [::ev/navigated (.-hash js/location)])
  (mount))
