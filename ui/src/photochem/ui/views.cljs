(ns photochem.ui.views
  (:require [clojure.string :as str]
            [photochem.ui.events :as ev]
            [photochem.ui.map :as amap]
            [re-frame.core :as rf]))

(defn money [x]
  (when x (if (>= x 1e6) (str "$" (.toFixed (/ x 1e6) 2) "M") (str "$" (js/Math.round (/ x 1000)) "k"))))

(defn error-banner []
  (when-let [e @(rf/subscribe [:error])]
    [:div.error {:role "alert" :on-click #(rf/dispatch [::ev/dismiss-error])}
     e [:span.dismiss "×"]]))

(defn progress-bar [p]
  [:div.progress [:div.progress-fill {:style {:width (str (js/Math.round (* 100 (or p 0))) "%")}}]])

;; ---------------------------------------------------------------- home

(defn session-card [{:keys [id label status progress comparisons updated_at top_matches_preview]}]
  (let [finished? (= "finished" status)]
    [:li.session-card {:class (when finished? "finished")}
     [:a.session-link {:href (if finished? (str "#/s/" id "/results") (str "#/s/" id))}
      [:div.session-head
       [:span.session-label label]
       (if finished?
         [:span.badge.badge-done "✓ Finished"]
         [:span.badge "In progress"])]
      [:div.session-meta (str comparisons " comparisons · " (some-> updated_at (subs 0 10)))]
      (if finished?
        [:div.thumbs (for [{:keys [rank photo]} top_matches_preview]
                       ^{:key rank} [:div.thumb (when photo [:img {:src photo :alt (str "Top match " rank) :loading "lazy"}])
                                     [:span.thumb-rank rank]])]
        [:div.continue-row [progress-bar progress] [:span.continue "Continue →"]])]
     [:button.icon-btn.delete {:aria-label "Remove search"
                               :on-click #(rf/dispatch [::ev/delete-session id])} "×"]]))

(defn home []
  (let [sessions @(rf/subscribe [:sessions])]
    [:div.page.home
     [:header.hero
      [:h1 "Find the home you love"]
      [:p "Compare rooms side by side, without prices or addresses getting in the way. We'll show you which homes you keep choosing."]]
     [:a.btn.btn-primary.btn-big {:href "#/new"} "Start a new search"]
     (cond
       (nil? sessions) [:p.muted "Loading…"]
       (empty? sessions) [:p.muted "Your searches will appear here."]
       :else [:section [:h2 "Your searches"]
              [:ul.sessions (for [s sessions] ^{:key (:id s)} [session-card s])]])]))

;; ---------------------------------------------------------------- new search

(def price-steps [nil 300000 400000 500000 600000 700000 800000 900000 1000000 1250000 1500000 2000000 3000000])
(def sqft-steps [nil 1000 1500 2000 2500 3000 3500 4000 5000])

(defn select-num [k steps fmt placeholder]
  (let [v @(rf/subscribe [:filters])]
    [:select {:value (str (get v k))
              :on-change #(rf/dispatch [::ev/set-filter k (let [x (.. % -target -value)] (when-not (str/blank? x) (js/Number x)))])}
     (for [s steps] ^{:key (str s)} [:option {:value (str s)} (if s (fmt s) placeholder)])]))

(defn chips [k options]
  (let [v (get @(rf/subscribe [:filters]) k)]
    [:div.chips
     (for [[val label] options]
       ^{:key (str val)}
       [:button.chip {:class (when (= v val) "on") :type "button"
                      :on-click #(rf/dispatch [::ev/set-filter k val])} label])]))

(defn type-chips []
  (let [v (set (:property_types @(rf/subscribe [:filters])))]
    [:div.chips
     (for [[val label] [["single_family" "House"] ["townhomes" "Townhome"] ["condos" "Condo"]]]
       ^{:key val}
       [:button.chip {:class (when (v val) "on") :type "button"
                      :on-click #(rf/dispatch [::ev/set-filter :property_types
                                               (vec (if (v val) (disj v val) (conj v val)))])} label])]))

(defn new-search []
  (let [areas @(rf/subscribe [:areas])
        f @(rf/subscribe [:filters])
        preview @(rf/subscribe [:preview])
        loading? @(rf/subscribe [:preview-loading])
        busy? @(rf/subscribe [:busy])
        n (:count preview)
        enough? (and n (>= n (or (:min_pool preview) 4)))]
    [:div.page.new-search
     [:header.topbar [:a.back {:href "#/"} "← Back"] [:h1 "New search"]]
     [:div.search-layout
      [:div.map-col
       [amap/search-map]
       [:div.area-select
        [:select {:value (or (:area f) "")
                  :on-change #(when-let [a (first (filter (fn [a] (= (:id a) (.. % -target -value))) areas))]
                                (rf/dispatch [::ev/choose-area a]))}
         [:option {:value ""} "Custom area (drag the pin)"]
         (for [a areas] ^{:key (:id a)} [:option {:value (:id a)} (:name a)])]
        [:label.radius "Radius " [:strong (str (:radius_km f) " km")]
         [:input {:type "range" :min 2 :max 60 :step 1 :value (:radius_km f)
                  :on-change #(rf/dispatch [::ev/set-filter :radius_km (js/Number (.. % -target -value))])}]]]]
      [:div.filters-col
       [:div.field [:span.field-label "Price"]
        [:div.pair [select-num :price_min price-steps money "No min"] [:span "–"] [select-num :price_max price-steps money "No max"]]]
       [:div.field [:span.field-label "Bedrooms"] [chips :beds_min [[nil "Any"] [2 "2+"] [3 "3+"] [4 "4+"] [5 "5+"]]]]
       [:div.field [:span.field-label "Bathrooms"] [chips :baths_min [[nil "Any"] [2 "2+"] [3 "3+"] [4 "4+"]]]]
       [:div.field [:span.field-label "Square feet"]
        [:div.pair [select-num :sqft_min sqft-steps #(str % " ft²") "No min"] [:span "–"]
         [select-num :sqft_max sqft-steps #(str % " ft²") "No max"]]]
       [:div.field [:span.field-label "Home type"] [type-chips]]
       [:div.start-row
        [:div.match-count {:class (when loading? "loading")}
         (cond (nil? n) "…"
               :else [:span [:strong n] (if (= 1 n) " home matches" " homes match")])]
        [:button.btn.btn-primary {:disabled (or busy? (not enough?))
                                  :on-click #(rf/dispatch [::ev/start-session])}
         (if busy? "Starting…" "Start comparing")]]
       (when (and n (not enough?))
         [:p.muted.small "We need a few more homes to compare — try widening the area or filters."])]]]))

;; ---------------------------------------------------------------- compare

(defn photo-choice [side img chosen]
  [:button.photo {:class [(name side) (when (= chosen side) "chosen") (when (and chosen (not= chosen side)) "faded")]
                  :aria-label (str "Choose " (name side) " photo")
                  :on-click #(rf/dispatch [::ev/choose side])}
   [:img {:src img :alt "" :draggable false}]])

(defn compare-page [{:keys [id]}]
  (let [c @(rf/subscribe [:compare])
        chosen @(rf/subscribe [:chosen])
        busy? @(rf/subscribe [:busy])]
    [:div.page.compare
     [:header.compare-bar
      [:a.back {:href "#/" :aria-label "Back to searches"} "←"]
      [:div.compare-title
       (when (and c (not (:done c))) [:span.category (:category_label c)])
       [progress-bar (:progress c)]]
      [:button.link-btn {:disabled busy? :on-click #(rf/dispatch [::ev/finish id])} "See my matches"]]
     (cond
       (or (nil? c) (not= id (:session c))) [:div.center-msg "Loading…"]
       (:done c) [:div.center-msg
                  [:h2 "That's enough to know what you love"]
                  [:p "We've compared every home enough to rank them."]
                  [:button.btn.btn-primary {:on-click #(rf/dispatch [::ev/finish id])} "See my matches"]]
       :else
       [:<>
        [:p.prompt "Which " [:strong (:category_label c)] " do you prefer?"]
        [:div.pair-photos {:key (:comparison_id c)}
         [photo-choice :left (get-in c [:left :img]) chosen]
         [photo-choice :right (get-in c [:right :img]) chosen]]
        [:div.compare-actions
         [:button.link-btn {:on-click #(rf/dispatch [::ev/choose :skip])} "Can't decide — skip"]]])]))

;; ---------------------------------------------------------------- results

(defn match-card [{:keys [rank score price beds baths sqft address url photo loved_labels wins losses]}]
  [:li.match
   [:div.match-photo (when photo [:img {:src photo :alt (str "Home ranked " rank) :loading "lazy"}])
    [:span.rank (str "#" rank)]]
   [:div.match-body
    [:div.match-price (money price)]
    [:div.match-facts (str/join " · " (remove nil? [(when beds (str beds " bd")) (when baths (str baths " ba"))
                                                    (when sqft (str (.toLocaleString sqft) " ft²"))]))]
    [:div.match-address (str (:line address) ", " (:city address))]
    (when (seq loved_labels)
      [:div.loved "You loved its " (str/join ", " (map str/lower-case loved_labels))])
    [:div.match-foot
     [:span.muted.small (str "Chosen " wins " of " (+ wins losses) " times")]
     (when url [:a.listing-link {:href url :target "_blank" :rel "noopener"} "View listing ↗"])]]])

(defn results-page [{:keys [id]}]
  (let [r @(rf/subscribe [:results])]
    [:div.page.results
     [:header.topbar [:a.back {:href "#/"} "← Searches"] [:h1 "Your top matches"]]
     (cond
       (or (nil? r) (not= id (:session_id r))) [:p.muted "Loading…"]
       (empty? (:matches r)) [:p.muted "Make a few comparisons first."]
       :else
       [:<>
        [:p.muted (str (:label r) " · based on " (:comparisons r) " choices")
         (when (not= "finished" (:status r))
           [:a.link-btn {:href (str "#/s/" id)} " Keep comparing"])]
        [:ol.matches (for [m (:matches r)] ^{:key (:property_id m)} [match-card m])]])]))

;; ---------------------------------------------------------------- root

(defn root []
  (let [route @(rf/subscribe [:route])]
    [:<>
     [error-banner]
     (case (:page route)
       :new [new-search]
       :compare [compare-page route]
       :results [results-page route]
       [home])]))
