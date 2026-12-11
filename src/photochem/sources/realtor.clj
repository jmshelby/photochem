(ns photochem.sources.realtor
  "Realtor.com via the GraphQL API its web app uses (same approach as the open-source
   HomeHarvest library). Unlike HomeHarvest we keep each photo's `tags`, which give us
   free room labels (kitchen, bedroom, floor_plan, aerial_view, ...)."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [photochem.crawl.http :as http]
            [photochem.sources.protocol :as p]
            [photochem.util :as u]))

(def gql-url "https://www.realtor.com/frontdoor/graphql")

(def headers
  {"Content-Type" "application/json"
   "Accept" "*/*"
   "Accept-Language" "en-US,en;q=0.9"
   "Origin" "https://www.realtor.com"
   "Referer" "https://www.realtor.com/"
   "rdc-client-name" "RDC_WEB_SRP_FS_PAGE"
   "rdc-client-version" "3.0.2515"
   "x-is-bot" "false"})

(defn search-query [page-size]
  (str "query GetHomeSearch($search_location: SearchLocation, $offset: Int) { "
       "homeSearch: home_search(query: { search_location: $search_location status: for_sale } "
       "bucket: { sort: \"fractal_v1.1.3_fr\" } limit: " page-size " offset: $offset) { "
       "count total results { property_id listing_id href permalink status list_price list_date "
       "last_update_date flags { is_contingent is_pending is_new_construction } "
       "description { type sqft beds baths_full baths_half lot_sqft year_built stories garage text } "
       "source { id listing_id } "
       "location { address { line city state_code postal_code coordinate { lon lat } } } "
       "primary_photo(https: true) { href } "
       "photos(https: true) { title href tags { label } } } } }"))

;; ---------------------------------------------------------------- normalization

(defn- status-of [{:keys [flags status]}]
  (cond (:is_pending flags) "pending"
        (:is_contingent flags) "contingent"
        (#{"sold"} status) "sold"
        (#{"off_market"} status) "off_market"
        :else "active"))

(defn- baths-of [{:keys [baths_full baths_half]}]
  (when (or baths_full baths_half)
    (+ (or baths_full 0) (* 0.5 (or baths_half 0)))))

(defn normalize-photos [photos]
  (->> photos
       (keep (fn [{:keys [href tags title]}]
               (when (and href (str/includes? href "rdcpix.com"))
                 {:url href
                  :title title
                  :source-labels (vec (keep :label tags))})))
       (u/distinct-by :url)
       (map-indexed (fn [i ph] (assoc ph :position i)))
       vec))

(defn normalize [r]
  (let [d (:description r)
        a (get-in r [:location :address])
        c (:coordinate a)
        mls (:source r)]
    {:source "realtor"
     :source-id (str (:property_id r))
     :url (or (:href r)
              (some->> (:permalink r) (str "https://www.realtor.com/realestateandhomes-detail/")))
     :status (status-of r)
     :price (:list_price r)
     :beds (:beds d)
     :baths (baths-of d)
     :sqft (:sqft d)
     :lot-sqft (:lot_sqft d)
     :year-built (:year_built d)
     :property-type (:type d)
     :description (:text d)
     :address {:line (:line a) :city (:city a) :state (:state_code a) :zip (:postal_code a)}
     :location (when (and (:lon c) (:lat c)) [(double (:lon c)) (double (:lat c))])
     :mls (when (:listing_id mls) {:name (:id mls) :id (str (:listing_id mls))})
     :photos (normalize-photos (:photos r))}))

(def skip-types #{"land" "farm" "mobile"})

;; ---------------------------------------------------------------- fetching

(defn- location-of [query]
  (or (:location query) (:zip query)
      (throw (ex-info "realtor source supports :location or :zip queries" {:query query}))))

(defn fetch-page
  "Returns {:total n :results [...]} for one page."
  [http page-size query offset]
  (let [body (u/->json {:operationName "GetHomeSearch"
                        :query (search-query page-size)
                        :variables {:search_location {:location (location-of query)}
                                    :offset offset}})
        resp (http/request http {:method :post :url gql-url :headers headers :body body})
        data (u/<-json (:body resp))]
    (when-let [errs (seq (:errors data))]
      (throw (ex-info (str "Realtor GraphQL error: " (:message (first errs))) {:errors errs})))
    (let [hs (get-in data [:data :homeSearch])]
      {:total (or (:total hs) 0) :results (vec (:results hs))})))

(defn- paged-results
  "Lazily pages through results until exhausted, `limit` reached or the window cap."
  [fetch page-size max-results limit]
  (letfn [(step [offset seen-total]
            (lazy-seq
             (when (and (< offset max-results)
                        (or (nil? limit) (< offset limit))
                        (or (nil? seen-total) (< offset seen-total)))
               (let [{:keys [total results]} (fetch offset)]
                 (when (and (zero? offset) (> total max-results))
                   (log/warn "Search has" total "results; only the first" max-results
                             "are reachable — split this area into zip codes"))
                 (when (seq results)
                   (concat results (step (+ offset page-size) total)))))))]
    (cond->> (step 0 nil) limit (take limit))))

(defrecord RealtorSource [http page-size max-results fixture-pages]
  p/Source
  (source-name [_] "realtor")
  (supports? [_ kind] (contains? #{:location :zip} kind))
  (search [_ query {:keys [limit]}]
    (let [fetch (if fixture-pages
                  (fn [offset] (or (get fixture-pages (quot offset page-size)) {:total 0 :results []}))
                  (fn [offset] (fetch-page http page-size query offset)))]
      (->> (paged-results fetch page-size max-results nil)
           (map normalize)
           (remove #(skip-types (:property-type %)))
           (remove #(empty? (:photos %)))
           (#(if limit (take limit %) %)))))
  (photo-url [_ source-url size]
    (let [suffix (case size
                   :small "od-w480_h360.jpg"
                   :large "rd-w1280_h960.jpg"
                   :original "od.jpg"
                   "rd-w1280_h960.jpg")]
      (str/replace source-url #"s\.jpg$" suffix))))

(defn create
  "ctx: {:config cfg :http http-client :fixture path-or-nil}"
  [{:keys [config http fixture]}]
  (let [{:keys [page-size max-results-per-search]} (:crawl config)
        pages (when fixture
                (let [d (u/<-json (slurp fixture))]
                  ;; fixture file: vector of {:total :results} pages
                  (vec d)))]
    (->RealtorSource http (if pages (max 1 (count (:results (first pages)))) (or page-size 200))
                     (or max-results-per-search 2000) pages)))
