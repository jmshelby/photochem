(ns photochem.merge
  "Pure rules for merging NormalizedListings from any source into one property per house.
   photochem.store does the lookups and writes around them."
  (:require [clojure.string :as str]
            [photochem.classify.taxonomy :as tax]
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

(def match-distance-m 30)

(defn- house-number [line] (second (re-find #"^\s*(\d+[a-zA-Z]?)\b" (or line ""))))

(defn- unit-of [address]
  (let [line (first (str/split (or (normalize-address address) "") #"\|"))]
    (second (re-find #"(?:unit|#)\s*(\S+)$" line))))

(defn same-home?
  "Is a property a few meters away the same home as a listing? Only when it came from another
   source, has the same house number and unit, and the same MLS number when both have one."
  [{:keys [source address mls]} property]
  (let [num (house-number (:line address))
        theirs (get-in property [:mls :id])]
    (boolean (and num
                  (= num (house-number (get-in property [:address :line])))
                  (= (unit-of address) (unit-of (:address property)))
                  (not-any? #(= source (:source %)) (:sources property))
                  (or (nil? (:id mls)) (nil? theirs) (= (:id mls) theirs))))))
