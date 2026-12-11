(ns photochem.ui.map
  "Leaflet map with a draggable search circle."
  (:require ["leaflet" :as L]
            [re-frame.core :as rf]
            [reagent.core :as r]))

(defn- latlng [[lng lat]] #js [lat lng])

(defn area-map [_filters on-move]
  (let [state (atom {})
        el-ref (atom nil)]
    (r/create-class
     {:display-name "area-map"
      :component-did-mount
      (fn [this]
        (let [{:keys [center radius_km]} (second (r/argv this))
              el @el-ref
              m (.setView (.map L el #js {:zoomControl false :attributionControl true})
                          (latlng center) 10)
              _ (.addTo (.tileLayer L "https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png"
                                    #js {:maxZoom 18 :attribution "© OpenStreetMap"}) m)
              circle (.addTo (.circle L (latlng center) #js {:radius (* 1000 radius_km) :color "#2f6f62"
                                                             :weight 2 :fillOpacity 0.12}) m)
              marker (.addTo (.marker L (latlng center) #js {:draggable true}) m)]
          (.on marker "drag" (fn [_] (.setLatLng circle (.getLatLng marker))))
          (.on marker "dragend" (fn [_] (let [ll (.getLatLng marker)] (on-move [(.-lng ll) (.-lat ll)]))))
          (.on m "click" (fn [e] (let [ll (.-latlng e)] (on-move [(.-lng ll) (.-lat ll)]))))
          (.fitBounds m (.getBounds circle) #js {:padding #js [12 12]})
          (reset! state {:map m :circle circle :marker marker})))
      :component-did-update
      (fn [this _]
        (let [{:keys [center radius_km]} (second (r/argv this))
              {:keys [map circle marker]} @state]
          (when map
            (let [moved? (not= (latlng center) (let [ll (.getLatLng circle)] #js [(.-lat ll) (.-lng ll)]))]
              (.setLatLng circle (latlng center))
              (.setLatLng marker (latlng center))
              (.setRadius circle (* 1000 radius_km))
              (when moved? (.fitBounds map (.getBounds circle) #js {:padding #js [12 12]}))))))
      :component-will-unmount
      (fn [_] (some-> (:map @state) (.remove)))
      :reagent-render
      (fn [_ _] [:div.area-map {:ref #(reset! el-ref %)}])})))

(defn search-map []
  (let [filters @(rf/subscribe [:filters])]
    [area-map filters #(rf/dispatch [:photochem.ui.events/move-circle %])]))
