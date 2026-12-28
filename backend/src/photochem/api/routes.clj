(ns photochem.api.routes
  "The app's HTTP API. A request is {:method :get :path \"/api/areas\" :query {k string}
   :headers {lower-case string} :body string}; a response {:status :headers :body}, the body a
   string or bytes. Everything here is public: nothing may tell which home a photo is of
   before the results."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [photochem.api.photos :as photos]
            [photochem.api.visitor :as visitor]
            [photochem.areas :as areas]
            [photochem.discover.session :as session]
            [photochem.store :as store]
            [photochem.util :as u]))

(defn- json
  ([body] (json 200 body))
  ([status body]
   {:status status
    :headers {"Content-Type" "application/json; charset=utf-8" "Cache-Control" "no-store"}
    :body (u/->json body)}))

;; ------------------------------------------------------------------ handlers

(defn- photo-response [sys photo]
  (let [{:keys [status type bytes]} (if photo (photos/fetch sys photo) {:status 404})]
    (if (= 200 status)
      ;; what a URL shows never changes
      {:status 200 :headers {"Content-Type" type "Cache-Control" "public, max-age=31536000, immutable"} :body bytes}
      (json status {:error (if (= 404 status) "Not found" "Photo unavailable")}))))

(defn- comparison-image [{:keys [store] :as sys} {{:keys [token side]} :params}]
  (photo-response sys (when (#{"left" "right"} side) (session/comparison-photo store token side))))

(defn- result-image
  "Its URL is only ever given out with results."
  [{:keys [store] :as sys} {{:keys [id]} :params}]
  (photo-response sys (store/photo-by-id store id)))

(defn- list-areas [_ _] (json {:areas (areas/all-presets)}))

(defn- query-filters [{:keys [query]}]
  (cond-> (select-keys query [:area :radius_km :price_min :price_max :beds_min :baths_min :sqft_min :sqft_max])
    (:lng query) (assoc :center [(:lng query) (:lat query)])
    (:property_types query) (assoc :property_types (str/split (:property_types query) #","))))

(defn- pool-preview [{:keys [store config]} request]
  (json (session/preview store config (query-filters request))))

(defn- list-sessions [{:keys [store config]} {:keys [visitor-id]}]
  (json {:sessions (session/list-sessions store config visitor-id)}))

(defn- body-params [{:keys [body]}]
  (let [m (when-not (str/blank? body)
            (try (u/<-json body)
                 (catch com.fasterxml.jackson.core.JsonProcessingException _ ::invalid)))]
    (if (or (nil? m) (map? m)) m (throw (session/http-error 400 "The body must be a JSON object")))))

(defn- create-session [{:keys [store config]} {:keys [visitor-id] :as request}]
  (let [s (session/create! store config visitor-id (body-params request))]
    (json 201 {:session_id (:id s) :label (:label s) :pool_size (count (:pool s))})))

(defn- get-session [{:keys [store config]} {:keys [visitor-id params]}]
  (json (session/summary config (session/get-session store visitor-id (:id params)))))

(defn- on-session
  "Handler for f, called with the store, config, visitor and session id."
  [f]
  (fn [{:keys [store config]} {:keys [visitor-id params]}]
    (json (f store config visitor-id (:id params)))))

(defn- delete-session [{:keys [store]} {:keys [visitor-id params]}]
  (json (session/delete! store visitor-id (:id params))))

(defn- answer [{:keys [store config]} {:keys [visitor-id params] :as request}]
  (json (session/answer! store config visitor-id (:id params) (:cid params) (:choice (body-params request)))))

;; ------------------------------------------------------------------ routing

(def ^:private routes
  "[method path handler]. A keyword in a path matches any one segment. The first match wins."
  [[:get ["img" "photo" :id] result-image]
   [:get ["img" :token :side] comparison-image]
   [:get ["api" "areas"] list-areas]
   [:get ["api" "pool" "preview"] pool-preview]
   [:get ["api" "sessions"] list-sessions]
   [:post ["api" "sessions"] create-session]
   [:get ["api" "sessions" :id] get-session]
   [:delete ["api" "sessions" :id] delete-session]
   [:get ["api" "sessions" :id "next"] (on-session session/next-comparison!)]
   [:post ["api" "sessions" :id "comparisons" :cid] answer]
   [:get ["api" "sessions" :id "results"] (on-session session/results)]
   [:post ["api" "sessions" :id "finish"] (on-session session/finish!)]])

(defn- match-path [pattern segments]
  (when (= (count pattern) (count segments))
    (reduce (fn [params [p s]]
              (cond (keyword? p) (assoc params p s)
                    (= p s) params
                    :else (reduced nil)))
            {} (map vector pattern segments))))

(defn- route [{:keys [method path]}]
  (let [segments (vec (remove str/blank? (str/split path #"/")))]
    (some (fn [[m pattern handler]]
            (when (= m method)
              (when-let [params (match-path pattern segments)] [handler params])))
          routes)))

(defn- dispatch [sys request]
  (try
    (if-let [[handler params] (route request)]
      (handler sys (assoc request :params params))
      (json 404 {:error "Not found"}))
    (catch Exception e
      (if-let [status (:http/status (ex-data e))]
        (json status {:error (:http/message (ex-data e))})
        (do (log/error e "Unhandled API error" (:method request) (:path request))
            (json 500 {:error "internal error"}))))))

(defn handler
  "sys: {:store :config :client (photos/create-client)}. Returns a function of a request."
  [{:keys [store] :as sys}]
  (let [respond (partial dispatch sys)
        with-visitor (visitor/wrap respond (store/visitor-secret! store visitor/new-secret))]
    (fn [{:keys [path] :as request}]
      ;; a cookie would keep CloudFront from caching photos
      (if (str/starts-with? path "/img/") (respond request) (with-visitor request)))))
