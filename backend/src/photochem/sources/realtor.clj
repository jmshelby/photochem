(ns photochem.sources.realtor
  "Realtor.com via the GraphQL API its web app uses (same approach as the open-source
   HomeHarvest library). Unlike HomeHarvest we keep each photo's `tags`, which give us
   free room labels (kitchen, bedroom, floor_plan, aerial_view, ...).

   Inventory and changes pages are one query over a polygon, newest change first; listings
   come 100 homes per request, by id. See docs/aws/crawl-probe.md for the limits."
  (:require [clojure.string :as str]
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

(def listing-fields
  (str "property_id listing_id href permalink status list_price list_date last_update_date "
       "flags { is_contingent is_pending is_new_construction } "
       "description { type sqft beds baths_full baths_half lot_sqft year_built stories garage text } "
       "source { id listing_id } "
       "location { address { line city state_code postal_code coordinate { lon lat } } } "
       "primary_photo(https: true) { href } "
       "photos(https: true) { title href tags { label } }"))

(def entry-fields
  (str "property_id status list_price last_update_date photo_count flags { is_contingent is_pending } "
       "description { type } location { address { coordinate { lon lat } } }"))

(defn polygon
  "[w s e n] -> the GraphQL literal of its polygon."
  [[w s e n]]
  (let [pt (fn [x y] (format "[%.6f,%.6f]" (double x) (double y)))]
    (str "{ type: \"Polygon\", coordinates: [[" (str/join "," [(pt w s) (pt e s) (pt e n) (pt w n) (pt w s)]) "]] }")))

(defn home-search
  "The query for homes for sale matching criteria, newest change first."
  [criteria fields limit offset]
  (str "query GetHomeSearch { s: home_search(query: { status: for_sale " criteria " } "
       "sort: [{ field: last_update_date, direction: desc }] limit: " limit " offset: " offset ") { "
       "total results { " fields " } } }"))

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
     :version (:last_update_date r)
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

(defn- coordinate [r]
  (let [{:keys [lon lat]} (get-in r [:location :address :coordinate])]
    (when (and lon lat) [(double lon) (double lat)])))

(defn entry
  "An inventory result -> Entry, or nil for homes the crawler never stores (land, no photos),
   which would otherwise look new on every pass."
  [r]
  ;; photo_count is null, not 0, for homes without photos
  (when-not (or (skip-types (get-in r [:description :type])) (not (pos? (or (:photo_count r) 0))))
    {:source-id (str (:property_id r))
     :version (:last_update_date r)
     :price (:list_price r)
     :status (status-of r)
     :location (coordinate r)}))

(defn- newest-per-home [listings]
  (vals (reduce (fn [m l]
                  (let [kept (get m (:source-id l))]
                    (if (and kept (neg? (compare (str (:version l)) (str (:version kept))))) m (assoc m (:source-id l) l))))
                {} listings)))

;; ---------------------------------------------------------------- fetching

(def ids-per-request
  "200 ids returned 204 rows, cut off at 200: some homes have two listings."
  100)

(defn- post! [http query]
  (let [resp (http/request http {:method :post :url gql-url :headers headers
                                 :body (u/->json {:operationName "GetHomeSearch" :query query :variables {}})})
        data (u/<-json (:body resp))]
    (when-let [errs (seq (:errors data))]
      (throw (ex-info (str "Realtor GraphQL error: " (:message (first errs))) {:errors errs})))
    (get-in data [:data :s])))

(defn- page [fetch page-size max-offset box cursor]
  (let [offset (or cursor 0)
        {:keys [total results]} (fetch box offset)
        total (or total 0)
        next-offset (+ offset page-size)]
    {:total total
     :entries (into [] (keep entry) results)
     :next (when (and (= page-size (count results)) (< next-offset total) (<= next-offset max-offset))
             next-offset)}))

(defn- usable? [l] (and (not (skip-types (:property-type l))) (seq (:photos l))))

(defrecord RealtorSource [http page-size max-offset fixture]
  p/Source
  (source-name [_] "realtor")
  (inventory-page [_ box cursor]
    (page (if fixture
            (fn [_ offset] {:total (count fixture) :results (->> fixture (drop offset) (take page-size))})
            (fn [box offset] (post! http (home-search (str "boundary: " (polygon box)) entry-fields page-size offset))))
          page-size max-offset box cursor))
  (changes-page [this box cursor]
    ;; the inventory is already newest first
    (p/inventory-page this box cursor))
  (listings [_ entries]
    (let [ids (distinct (map :source-id entries))
          results (if fixture
                    (let [wanted (set ids)] (filter #(wanted (str (:property_id %))) fixture))
                    (mapcat (fn [chunk]
                              (:results (post! http (home-search (str "property_id: " (u/->json chunk)) listing-fields
                                                                 (* 2 ids-per-request) 0))))
                            (partition-all ids-per-request ids)))]
      ;; a home can have a newer listing that's land, which its inventory entry skipped
      (->> results (map normalize) (filter usable?) newest-per-home vec)))
  (photo-url [_ source-url size]
    (let [suffix (case size
                   :small "od-w480_h360.jpg"
                   :large "rd-w1280_h960.jpg"
                   :original "od.jpg"
                   "rd-w1280_h960.jpg")]
      (str/replace source-url #"s\.jpg$" suffix))))

(defn create
  "ctx: {:config cfg :http http-client :fixture path-or-nil}. A fixture file is a vector of
   {:total :results} pages of full results, served for any box."
  [{:keys [config http fixture]}]
  (let [{:keys [page-size max-offset]} (:crawl config)]
    (->RealtorSource http (or page-size 200) (or max-offset 10000)
                     (when fixture (vec (mapcat :results (u/<-json (slurp fixture))))))))
