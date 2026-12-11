(ns photochem.merge
  "Turns NormalizedListings from any source into canonical `properties` (one per house),
   `source_listings` (one per source per house) and `photos`."
  (:require [clojure.string :as str]
            [photochem.classify.taxonomy :as tax]
            [photochem.db :as db]
            [photochem.util :as u]))

(def ^:private street-abbrev
  {"street" "st" "avenue" "ave" "road" "rd" "drive" "dr" "lane" "ln" "court" "ct"
   "circle" "cir" "boulevard" "blvd" "place" "pl" "parkway" "pkwy" "terrace" "ter"
   "trail" "trl" "way" "way" "highway" "hwy" "north" "n" "south" "s" "east" "e" "west" "w"
   "apartment" "unit" "apt" "unit" "#" "unit"})

(defn normalize-address [{:keys [line zip]}]
  (when-not (str/blank? line)
    (let [toks (-> (str/lower-case line)
                   (str/replace #"[.,]" " ")
                   (str/replace #"#" " unit ")
                   (str/split #"\s+"))]
      (str (str/join " " (map #(get street-abbrev % %) (remove str/blank? toks)))
           "|" (or zip "")))))

(defn mls-key [{:keys [mls]}]
  (when (and (:name mls) (:id mls)) (str (:name mls) ":" (:id mls))))

(defn- front-exterior? [{:keys [source-labels]}]
  (= "exterior_front" (:category (tax/tag-category source-labels))))

(defn select-photos
  "Keeps at most n photos: always one front exterior (revealed with results), then photos
   tagged as comparable interiors, then the rest — in original order."
  [photos n]
  (if (or (nil? n) (<= (count photos) n))
    photos
    (let [front (or (first (filter front-exterior? photos)) (first photos))
          rest-photos (remove #{front} photos)
          {interior true other false} (group-by (comp boolean tax/interior-tagged? :source-labels) rest-photos)]
      (->> (concat [front] interior other) (take (max 1 n)) (sort-by :position) vec))))

(def match-distance-m 30)

(defn- house-number [line] (second (re-find #"^\s*(\d+[a-zA-Z]?)\b" (or line ""))))

(defn- unit-of [address]
  (let [line (first (str/split (or (normalize-address address) "") #"\|"))]
    (second (re-find #"(?:unit|#)\s*(\S+)$" line))))

(defn near-match
  "The same home listed by another source: within a few meters, from a different source,
   same house number and unit, and the same MLS number when both sides have one."
  [mongo {:keys [source location mls address]}]
  (when-let [num (and location (house-number (:line address)))]
    (->> (db/find-many mongo :properties
                       {:location {:$near {:$geometry {:type "Point" :coordinates location}
                                           :$maxDistance match-distance-m}}
                        :sources.source {:$ne source}}
                       {:limit 10 :projection {:_id 1 :mls 1 :address 1}})
         (filter #(= num (house-number (get-in % [:address :line]))))
         (filter #(= (unit-of address) (unit-of (:address %))))
         (remove #(and (:id mls) (get-in % [:mls :id]) (not= (:id mls) (get-in % [:mls :id]))))
         first :_id)))

(defn find-property-id [mongo {:keys [source source-id] :as listing}]
  (or (:property_id (db/find-one mongo :source_listings {:source source :source_id source-id}))
      (when-let [k (mls-key listing)] (:_id (db/find-one mongo :properties {:mls_key k} {:projection {:_id 1}})))
      (when-let [a (normalize-address (:address listing))]
        (:_id (db/find-one mongo :properties {:address.normalized a} {:projection {:_id 1}})))
      (near-match mongo listing)))

(defn property-fields [{:keys [status price beds baths sqft lot-sqft year-built property-type
                               description address location mls] :as l}]
  (u/remove-nils
   {:status status :price price :beds beds :baths baths :sqft sqft :lot_sqft lot-sqft
    :year_built year-built :property_type property-type :description description
    :address (assoc address :normalized (normalize-address address))
    :location (when location {:type "Point" :coordinates location})
    :mls mls :mls_key (mls-key l)}))

(def source-precedence
  "Lower index wins when two sources disagree on a property field."
  ["realtor" "fixture" "redfin" "zillow"])

(defn- rank [source] (let [i (.indexOf ^java.util.List source-precedence source)] (if (neg? i) 99 i)))

(defn fields-to-set
  "Full field set from the best source; from a lower-precedence source only fields the
   property doesn't have yet."
  [existing {:keys [source] :as listing}]
  (let [fields (property-fields listing)
        best (some->> (:sources existing) (map (comp rank :source)) seq (apply min))]
    (if (or (nil? existing) (nil? best) (<= (rank source) best))
      fields
      (into {} (remove (fn [[k _]] (some? (get existing k)))) fields))))

(defn upsert-listing!
  "Returns {:property-id id :created? bool :new-photo-ids [..]}"
  [mongo {:keys [source source-id url photos] :as listing} {:keys [run-tag max-photos now]}]
  (let [now (or now (u/now))
        existing-id (find-property-id mongo listing)
        existing (when existing-id (db/find-by-id mongo :properties existing-id))
        pid (or existing-id (u/short-id "property" source source-id))
        r (db/update-one! mongo :properties {:_id pid}
                          {:$set (assoc (fields-to-set existing listing) :last_seen now :updated_at now)
                           :$setOnInsert (u/remove-nils {:first_seen now :comparable_categories [] :run_tag run-tag})
                           :$addToSet {:sources {:source source :source_id source-id :url url}}}
                          {:upsert? true})
        _ (db/update-one! mongo :source_listings {:source source :source_id source-id}
                          {:$set {:property_id pid :url url :last_seen now
                                  :raw (dissoc listing :photos :description)}
                           :$setOnInsert (u/remove-nils {:_id (u/short-id "sl" source source-id)
                                                         :first_seen now :run_tag run-tag})}
                          {:upsert? true})
        ;; photos from other sources count toward the cap (they are mostly the same MLS photos)
        other-photos (if existing-id
                       (db/count-docs mongo :photos {:property_id pid :source {:$ne source}})
                       0)
        cap (when max-photos (max 0 (- max-photos other-photos)))
        new-photo-ids
        (->> (cond (and (pos? other-photos) (nil? max-photos)) []
                   (= 0 cap) []
                   :else (select-photos photos cap))
             (keep (fn [{:keys [url position title source-labels]}]
                     (let [id (u/short-id "photo" url)
                           res (db/update-one! mongo :photos {:source_url url}
                                               {:$set {:position position :source_labels source-labels
                                                       :title title :property_id pid}
                                                :$setOnInsert (u/remove-nils {:_id id :source source
                                                                              :status "pending_download"
                                                                              :created_at now :run_tag run-tag})}
                                               {:upsert? true})]
                       (when (:upserted-id res) id))))
             vec)]
    {:property-id pid
     :created? (boolean (:upserted-id r))
     :new-photo-ids new-photo-ids}))
