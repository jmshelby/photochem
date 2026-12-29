(ns photochem.ui.events
  (:require [clojure.string :as str]
            [photochem.ui.api]
            [re-frame.core :as rf]))

(def default-filters
  {:area "denver-metro" :center [-104.9903 39.7392] :radius_km 20
   :price_min nil :price_max nil :beds_min nil :baths_min nil :sqft_min nil :sqft_max nil
   :property_types []})

(rf/reg-event-db ::init
  (fn [_ _]
    {:route {:page :home} :sessions nil :areas [] :filters default-filters
     :preview nil :compare nil :results nil :error nil :busy false}))

;; ---------------------------------------------------------------- routing

(defn parse-hash [h]
  (let [parts (vec (remove str/blank? (str/split (str/replace (or h "") #"^#/?" "") #"/")))]
    (case (first parts)
      "new" {:page :new}
      "s" (if (= "results" (get parts 2))
            {:page :results :id (get parts 1)}
            {:page :compare :id (get parts 1)})
      {:page :home})))

(rf/reg-event-fx ::navigated
  (fn [{:keys [db]} [_ hash]]
    (let [route (parse-hash hash)]
      {:db (assoc (dissoc db :chosen :saving :finish-after-saving) :route route :error nil)
       :fx [(case (:page route)
              :home [:dispatch [::load-sessions]]
              :new [:dispatch [::load-areas]]
              :compare [:dispatch [::load-next (:id route)]]
              :results [:dispatch [::load-results (:id route)]]
              nil)]})))

(rf/reg-fx :navigate (fn [hash] (set! (.-hash js/location) hash)))

(rf/reg-event-fx ::go (fn [_ [_ hash]] {:navigate hash}))

(rf/reg-event-db ::failed
  (fn [db [_ {:keys [error]}]]
    (assoc db :error (or error "Something went wrong") :busy false)))

(rf/reg-event-db ::dismiss-error (fn [db _] (assoc db :error nil)))

;; ---------------------------------------------------------------- sessions list

(rf/reg-event-fx ::load-sessions
  (fn [_ _]
    {:fetch {:url "/api/sessions" :on-success [::sessions-loaded] :on-failure [::failed]}}))

(rf/reg-event-db ::sessions-loaded (fn [db [_ {:keys [sessions]}]] (assoc db :sessions sessions)))

(rf/reg-event-fx ::delete-session
  (fn [_ [_ id]]
    {:fetch {:method :delete :url (str "/api/sessions/" id)
             :on-success [::load-sessions] :on-failure [::failed]}}))

;; ---------------------------------------------------------------- new search

(rf/reg-event-fx ::load-areas
  (fn [{:keys [db]} _]
    {:fx [(when (empty? (:areas db))
            [:fetch {:url "/api/areas" :on-success [::areas-loaded] :on-failure [::failed]}])
          [:dispatch [::refresh-preview]]]}))

(rf/reg-event-db ::areas-loaded (fn [db [_ {:keys [areas]}]] (assoc db :areas areas)))

(defn preview-url [{:keys [area center radius_km property_types] :as f}]
  (let [params (cond-> (select-keys f [:price_min :price_max :beds_min :baths_min :sqft_min :sqft_max])
                 true (assoc :lng (first center) :lat (second center) :radius_km radius_km)
                 (seq property_types) (assoc :property_types (str/join "," property_types)))
        _ area]
    (str "/api/pool/preview?"
         (str/join "&" (for [[k v] params :when (some? v)]
                         (str (name k) "=" (js/encodeURIComponent (str v))))))))

(rf/reg-event-fx ::set-filter
  (fn [{:keys [db]} [_ k v]]
    {:db (assoc-in db [:filters k] v)
     :dispatch-debounce [::refresh-preview]}))

(rf/reg-event-fx ::choose-area
  (fn [{:keys [db]} [_ {:keys [id center radius-km]}]]
    {:db (update db :filters assoc :area id :center center :radius_km radius-km)
     :dispatch-debounce [::refresh-preview]}))

(rf/reg-event-fx ::move-circle
  (fn [{:keys [db]} [_ center]]
    {:db (update db :filters assoc :center center :area nil)
     :dispatch-debounce [::refresh-preview]}))

(defonce debounce-timer (atom nil))
(rf/reg-fx :dispatch-debounce
  (fn [ev]
    (js/clearTimeout @debounce-timer)
    (reset! debounce-timer (js/setTimeout #(rf/dispatch ev) 350))))

(rf/reg-event-fx ::refresh-preview
  (fn [{:keys [db]} _]
    {:db (assoc db :preview-loading true)
     :fetch {:url (preview-url (:filters db)) :on-success [::preview-loaded] :on-failure [::failed]}}))

(rf/reg-event-db ::preview-loaded
  (fn [db [_ p]] (assoc db :preview p :preview-loading false)))

(rf/reg-event-fx ::start-session
  (fn [{:keys [db]} _]
    (let [f (:filters db)]
      {:db (assoc db :busy true)
       :fetch {:method :post :url "/api/sessions"
               :body (into {} (remove (comp nil? val)) f)
               :on-success [::session-started] :on-failure [::failed]}})))

(rf/reg-event-fx ::session-started
  (fn [{:keys [db]} [_ {:keys [session_id]}]]
    {:db (assoc db :busy false :compare nil)
     :navigate (str "#/s/" session_id)}))

;; ---------------------------------------------------------------- comparing

;; The server sends the pair after the current one along as :upcoming, so its photos load while the
;; visitor looks at the current pair and a choice shows them at once. :saving is true from sending
;; a choice until the server's next pair is here; what the visitor does meanwhile waits for it.

(def confirm-ms
  "How long a choice stays highlighted. Taps are ignored meanwhile, so a double tap can't answer
   the next pair unseen."
  250)

(rf/reg-fx :preload
  (fn [{:keys [left right]}]
    (doseq [u [(:img left) (:img right)] :when u]
      (set! (.-src (js/Image.)) u))))

(defn- reset-compare [db] (dissoc db :chosen :saving :finish-after-saving))

(rf/reg-event-fx ::load-next
  (fn [{:keys [db]} [_ id]]
    {:db (assoc db :loading-next true)
     :fetch {:url (str "/api/sessions/" id "/next") :on-success [::next-loaded id] :on-failure [::failed]}}))

(defn- save-choice
  "Effects that send the choice made for the pair on screen."
  [{:keys [compare chosen] :as db}]
  (let [{:keys [session comparison_id]} compare]
    {:db (assoc db :saving true)
     :fetch {:method :post :url (str "/api/sessions/" session "/comparisons/" comparison_id)
             :body {:choice (name chosen)}
             :on-success [::answered session] :on-failure [::answer-failed session]}
     :dispatch-later {:ms confirm-ms :dispatch [::advance comparison_id]}}))

(rf/reg-event-fx ::next-loaded
  (fn [{:keys [db]} [_ id c]]
    (let [same? (and (:comparison_id c) (= (:comparison_id c) (get-in db [:compare :comparison_id])))
          db' (cond-> (assoc db :loading-next false :saving false :compare (assoc c :session id))
                (not same?) (dissoc :chosen))]
      (cond
        ;; the visitor went elsewhere
        (not= {:page :compare :id id} (:route db)) {:db (reset-compare (assoc db :loading-next false))}
        (:finish-after-saving db) {:db (reset-compare db') :dispatch [::finish id]}
        ;; chosen while the last choice was being saved
        (:chosen db') (assoc (save-choice db') :preload (:upcoming c))
        :else {:db db' :fx [[:preload c] [:preload (:upcoming c)]]}))))

(rf/reg-event-fx ::choose
  (fn [{:keys [db]} [_ choice]]
    (let [{:keys [comparison_id done]} (:compare db)]
      (when (and comparison_id (not done) (not (:chosen db)) (not (:finish-after-saving db)))
        (let [db (assoc db :chosen choice)]
          (if (:saving db) {:db db} (save-choice db)))))))

(rf/reg-event-db ::advance
  (fn [{:keys [compare] :as db} [_ comparison-id]]
    (if (and (= comparison-id (:comparison_id compare)) (:chosen db) (:upcoming compare))
      (-> db
          (assoc :compare (assoc (:upcoming compare) :session (:session compare)))
          (dissoc :chosen))
      db)))

(rf/reg-event-fx ::answered
  (fn [_ [_ session]] {:dispatch [::load-next session]}))

(rf/reg-event-fx ::answer-failed
  (fn [{:keys [db]} [_ session error]]
    ;; back to the pair the server is waiting on
    {:db (assoc (reset-compare db) :compare nil :busy false)
     :fx [[:dispatch [::failed error]] [:dispatch [::load-next session]]]}))

(rf/reg-event-fx ::finish
  (fn [{:keys [db]} [_ id]]
    (if (:saving db)
      ;; the last choice counts too
      {:db (assoc db :busy true :finish-after-saving true)}
      {:db (assoc db :busy true)
       :fetch {:method :post :url (str "/api/sessions/" id "/finish")
               :on-success [::finished id] :on-failure [::failed]}})))

(rf/reg-event-fx ::finished
  (fn [{:keys [db]} [_ id r]]
    {:db (assoc db :busy false :results r)
     :navigate (str "#/s/" id "/results")}))

(rf/reg-event-fx ::load-results
  (fn [_ [_ id]]
    {:fetch {:url (str "/api/sessions/" id "/results") :on-success [::results-loaded] :on-failure [::failed]}}))

(rf/reg-event-db ::results-loaded (fn [db [_ r]] (assoc db :results r)))
