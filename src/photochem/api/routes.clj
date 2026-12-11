(ns photochem.api.routes
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [io.pedestal.service.resources :as resources]
            [photochem.api.common :as c]
            [photochem.api.visitor :as visitor]
            [photochem.areas :as areas]
            [photochem.db :as db]
            [photochem.discover.session :as session]
            [photochem.photos.store :as store]
            [photochem.queue :as queue]))

(defn- photo-response [request photo-id cache]
  (let [photo (some->> photo-id (db/find-by-id (c/mongo request) :photos))
        f (some->> (:path photo) (store/file-for (get-in (c/config request) [:photos :dir])))]
    (if (and f (.exists ^java.io.File f))
      {:status 200
       :headers {"Content-Type" "image/jpeg" "Cache-Control" cache}
       :body f}
      (c/not-found))))

;; ---------------------------------------------------------------- handlers

(defn health [request]
  (db/ping (c/mongo request))
  (c/json {:ok true}))

(defn internal-photo [request]
  (photo-response request (get-in request [:path-params :id]) "private, max-age=86400"))

(defn public-photo
  "Used only on results screens (identities are revealed there)."
  [request]
  (photo-response request (get-in request [:path-params :id]) "public, max-age=86400"))

(defn comparison-image
  "Opaque per-comparison image URL: reveals nothing about which home it is."
  [request]
  (let [{:keys [token side]} (:path-params request)]
    (photo-response request (session/image-for-token (c/mongo request) token side) "private, max-age=3600")))

(defn list-areas [_] (c/json {:areas (areas/all-presets)}))

(defn- query-filters [request]
  (let [q (:query-params request)]
    (cond-> (select-keys q [:area :radius_km :price_min :price_max :beds_min :baths_min :sqft_min :sqft_max])
      (:lng q) (assoc :center [(:lng q) (:lat q)])
      (:property_types q) (assoc :property_types (str/split (:property_types q) #",")))))

(defn pool-preview [request]
  (c/json (session/preview (c/mongo request) (c/config request) (query-filters request))))

(defn list-sessions [request]
  (c/json {:sessions (session/list-sessions (c/mongo request) (c/config request) (:visitor-id request))}))

(defn create-session [request]
  (let [s (session/create! (c/mongo request) (c/config request) (:visitor-id request) (c/body request))]
    (c/json 201 {:session_id (:_id s) :label (:label s) :pool_size (count (:pool s))})))

(defn- sid [request] (get-in request [:path-params :id]))

(defn get-session [request]
  (let [s (session/get-session (c/mongo request) (:visitor-id request) (sid request))]
    (c/json {:id (:_id s) :label (:label s) :status (:status s) :comparisons (:comparisons s)
             :pool_size (count (:pool s)) :filters (:filters s)
             :progress (session/progress (c/config request) s)})))

(defn next-comparison [request]
  (c/json (session/next-comparison! (c/mongo request) (c/config request) (:visitor-id request) (sid request))))

(defn answer [request]
  (c/json (session/answer! (c/mongo request) (c/config request) (:visitor-id request) (sid request)
                           (get-in request [:path-params :cid]) (:choice (c/body request)))))

(defn results [request]
  (c/json (session/results (c/mongo request) (c/config request) (:visitor-id request) (sid request))))

(defn finish [request]
  (c/json (session/finish! (c/mongo request) (c/config request) (:visitor-id request) (sid request))))

(defn delete-session [request]
  (c/json (session/delete! (c/mongo request) (:visitor-id request) (sid request))))

(defn stats [request]
  (let [m (c/mongo request)
        q (:queue (c/sys request))
        group (fn [coll field] (into (sorted-map) (map (juxt #(str (:_id %)) :n))
                                     (db/aggregate m coll [{:$group {:_id (str "$" field) :n {:$sum 1}}}])))]
    (c/json {:properties (db/count-docs m :properties {})
             :comparable_properties (db/count-docs m :properties {:comparable_categories.2 {:$exists true}})
             :photos_by_status (group :photos "status")
             :photos_by_category (group :photos "classification.category")
             :photos_by_classifier (group :photos "classification.classifier_id")
             :sessions (db/count-docs m :sessions {})
             :queues (when q (mapv #(queue/status q %)
                                   [queue/download-queue (queue/classify-queue "fast") (queue/classify-queue "vlm")]))
             :last_crawl (first (db/find-many m :crawl_runs {} {:sort {:started_at -1} :limit 1}))})))

(defn list-properties [request]
  (let [limit (min 200 (or (some-> request :query-params :limit parse-long) 50))]
    (c/json {:properties (db/find-many (c/mongo request) :properties {}
                                       {:limit limit :sort {:last_seen -1}
                                        :projection {:address 1 :price 1 :beds 1 :baths 1 :sqft 1
                                                     :status 1 :comparable_categories 1}})})))

(defn get-property [request]
  (let [m (c/mongo request)
        id (get-in request [:path-params :id])]
    (if-let [p (db/find-by-id m :properties id)]
      (c/json (assoc p :photos (db/find-many m :photos {:property_id id}
                                             {:sort {:position 1}
                                              :projection {:position 1 :status 1 :source_labels 1
                                                           :classification 1}})))
      (c/not-found))))

(defn index-html [_]
  (if-let [r (io/resource "public/index.html")]
    {:status 200 :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-cache"}
     :body (slurp r)}
    {:status 200 :headers {"Content-Type" "text/plain"} :body "photochem API (UI not built)"}))

;; ---------------------------------------------------------------- routes

(defn routes [sys]
  (let [v (visitor/interceptor (:mongo sys) (get-in sys [:config :visitor :secret]))]
    #{["/" :get index-html :route-name ::index]
      ["/health" :get health :route-name ::health]
      ["/internal/photos/:id/file" :get internal-photo :route-name ::internal-photo]
      ["/api/photos/:id/file" :get public-photo :route-name ::public-photo]
      ["/img/:token/:side" :get comparison-image :route-name ::comparison-image]
      ["/api/areas" :get list-areas :route-name ::areas]
      ["/api/stats" :get stats :route-name ::stats]
      ["/api/properties" :get list-properties :route-name ::properties]
      ["/api/properties/:id" :get get-property :route-name ::property]
      ["/api/pool/preview" :get [v pool-preview] :route-name ::pool-preview]
      ["/api/sessions" :get [v list-sessions] :route-name ::list-sessions]
      ["/api/sessions" :post [v create-session] :route-name ::create-session]
      ["/api/sessions/:id" :get [v get-session] :route-name ::get-session]
      ["/api/sessions/:id" :delete [v delete-session] :route-name ::delete-session]
      ["/api/sessions/:id/next" :get [v next-comparison] :route-name ::next]
      ["/api/sessions/:id/comparisons/:cid" :post [v answer] :route-name ::answer]
      ["/api/sessions/:id/results" :get [v results] :route-name ::results]
      ["/api/sessions/:id/finish" :post [v finish] :route-name ::finish]}))

(defn asset-routes []
  (resources/resource-routes {:resource-root "public/assets" :prefix "/assets" :cache? false}))
