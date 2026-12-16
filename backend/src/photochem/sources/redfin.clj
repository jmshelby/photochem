(ns photochem.sources.redfin
  "Redfin via its public map-search JSON (`/stingray/api/gis`). Photo URLs are derived from
   fields in the search results, so no per-listing request is needed. No room tags: photos
   are classified by the model (or inherit labels when they duplicate a Realtor photo)."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [photochem.crawl.http :as http]
            [photochem.sources.protocol :as p]
            [photochem.util :as u]))

(def gis-url "https://www.redfin.com/stingray/api/gis")
(def cap 350)

(def property-types {1 "single_family" 2 "condos" 3 "townhomes" 4 "multi_family" 5 "land" 6 "other"})

(defn- v [x] (if (map? x) (:value x) x))

(defn parse-photo-ranges
  "\"0-20:0\" or \"0-5:0,7-9:0\" -> [0 1 ... 20]"
  [s]
  (->> (str/split (or s "") #",")
       (mapcat (fn [part]
                 (when-let [[_ a b] (re-find #"^(\d+)-(\d+)" part)]
                   (range (parse-long a) (inc (parse-long b))))))
       distinct vec))

(defn photo-urls [{:keys [dataSourceId mlsId photos]}]
  (let [mls (str (v mlsId))
        last3 (subs mls (max 0 (- (count mls) 3)))]
    (when (and dataSourceId (seq mls))
      (for [n (parse-photo-ranges (v photos))]
        (if (zero? n)
          (str "https://ssl.cdn-redfin.com/photo/" dataSourceId "/bigphoto/" last3 "/" mls "_0.jpg")
          (str "https://ssl.cdn-redfin.com/photo/" dataSourceId "/bigphoto/" last3 "/" mls "_" n "_0.jpg"))))))

(defn- status-of [h]
  (let [s (str/lower-case (str (v (:mlsStatus h))))]
    (cond (str/includes? s "pending") "pending"
          (str/includes? s "contingent") "contingent"
          (str/includes? s "sold") "sold"
          :else "active")))

(defn normalize [h]
  (let [ll (v (:latLong h))]
    {:source "redfin"
     :source-id (str (:propertyId h))
     :url (some->> (:url h) (str "https://www.redfin.com"))
     :status (status-of h)
     :price (v (:price h))
     :beds (:beds h)
     :baths (:baths h)
     :sqft (v (:sqFt h))
     :lot-sqft (v (:lotSize h))
     :year-built (v (:yearBuilt h))
     :property-type (property-types (:uiPropertyType h) "other")
     :description (v (:listingRemarks h))
     :address {:line (v (:streetLine h)) :city (:city h) :state (:state h) :zip (v (:postalCode h))}
     :location (when (and (:longitude ll) (:latitude ll)) [(double (:longitude ll)) (double (:latitude ll))])
     :mls (when-let [id (v (:mlsId h))] {:name (str "redfin-ds" (:dataSourceId h)) :id (str id)})
     :photos (vec (map-indexed (fn [i url] {:url url :position i :source-labels []}) (photo-urls h)))}))

(defn- poly [[w s e n]]
  (str w " " s "," e " " s "," e " " n "," w " " n "," w " " s))

(defn fetch-bbox [http bbox]
  (let [resp (http/request http {:url gis-url
                                 :query-params {"al" 1 "num_homes" cap "poly" (poly bbox) "status" 9
                                                "uipt" "1,2,3" "v" 8 "ord" "redfin-recommended-asc"}
                                 :headers {"Accept" "application/json"}})
        body (:body resp)
        data (u/<-json (if (str/starts-with? body "{}&&") (subs body 4) body))]
    (when-not (zero? (:resultCode data 0))
      (throw (ex-info (str "Redfin error: " (:errorMessage data)) {:data (dissoc data :payload)})))
    (vec (get-in data [:payload :homes]))))

(defn- quadrants [[w s e n]]
  (let [mx (/ (+ w e) 2.0) my (/ (+ s n) 2.0)]
    [[w s mx my] [mx s e my] [w my mx n] [mx my e n]]))

(defn search-bbox
  "Lazily fetches a bbox; splits into quadrants (up to depth 4) when the result cap is hit."
  [fetch bbox depth]
  (lazy-seq
   (let [homes (fetch bbox)]
     (if (and (>= (count homes) cap) (< depth 4))
       (do (log/info "Redfin cap hit; splitting bbox" bbox)
           (mapcat #(search-bbox fetch % (inc depth)) (quadrants bbox)))
       homes))))

(defn bbox-around
  "[lng lat] + radius km -> [w s e n]"
  [[lng lat] km]
  (let [dlat (/ km 111.0)
        dlng (/ km (* 111.0 (Math/cos (Math/toRadians lat))))]
    [(- lng dlng) (- lat dlat) (+ lng dlng) (+ lat dlat)]))

(defrecord RedfinSource [http fixture]
  p/Source
  (source-name [_] "redfin")
  ;; :location queries work only for named areas (they carry :center/:radius-km)
  (supports? [_ kind] (contains? #{:bbox :location} kind))
  (search [_ {:keys [bbox center radius-km location]} {:keys [limit]}]
    (let [bbox (or bbox (when center (bbox-around center radius-km)))
          fetch (if fixture (fn [_] fixture) #(fetch-bbox http %))]
      (when-not bbox
        (throw (ex-info (str "Redfin needs a bbox or a named --area (got location " location ")") {})))
      (cond->> (->> (search-bbox fetch bbox 0)
                    (u/distinct-by :propertyId)
                    (map normalize)
                    (remove #(#{"land" "other"} (:property-type %)))
                    (remove #(empty? (:photos %)))
                    ;; builder floor-plan listings ("Evander Plan") are not real homes
                    (remove #(not (re-find #"^\s*\d" (str (get-in % [:address :line]))))))
        limit (take limit))))
  (photo-url [_ source-url _size] source-url))

(defn create [{:keys [http fixture]}]
  (->RedfinSource http (when fixture (vec (get-in (u/<-json (slurp fixture)) [:payload :homes])))))
