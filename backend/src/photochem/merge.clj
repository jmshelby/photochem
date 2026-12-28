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
  "Lower index wins when two sources disagree on a property field; sources not listed come last."
  ["realtor" "fixture"])

(defn- rank [source] (let [i (.indexOf ^java.util.List source-precedence source)] (if (neg? i) 99 i)))

(defn fields-to-set
  "Full field set from the best source; from a lower-precedence source only fields the
   property doesn't have yet. A home that went off the market comes back with any source's status."
  [existing {:keys [source] :as listing}]
  (let [fields (property-fields listing)
        best (some->> (:sources existing) (map (comp rank :source)) seq (apply min))]
    (cond-> (if (or (nil? existing) (nil? best) (<= (rank source) best))
              fields
              (into {} (remove (fn [[k _]] (some? (get existing k)))) fields))
      (= "off_market" (:status existing)) (assoc :status (:status fields)))))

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

(defn- photo-fields [{:keys [position source-labels title]}]
  {:position position :source_labels source-labels :title title})

(defn- own-photo? [{:keys [source source-id]} photo]
  (and (= source (:source photo)) (= source-id (:source_id photo))))

(defn photo-changes
  "What a crawl of a listing does to its home's photos. A photo belongs to the listing that stored it.
     existing  every stored photo of the home: any listing, dropped ones (removed_at) too
     guarded   urls a guard says another photo already owns
   The listing's photos that are stored stay, and new or returning ones fill only the room left
   under max-photos, counting other listings' photos. Stored photos the listing no longer has are
   removed. Returns {:update [[photo fields]] :restore [[photo fields]] :remove [photo] :add [photo]},
   :add holding the listing's own photo maps."
  [existing {:keys [photos] :as listing} {:keys [max-photos guarded]}]
  (let [photos (vec (u/distinct-by :url photos))
        listed (set (map :url photos))
        {own true others false} (group-by #(own-photo? listing %) existing)
        own-by-url (into {} (map (juxt :source_url identity)) own)
        kept (for [p photos
                   :let [known (own-by-url (:url p))]
                   :when (and known (nil? (:removed_at known)))]
               [known (photo-fields p)])
        candidates (filter (fn [{:keys [url]}]
                             (if-let [known (own-by-url url)]
                               (some? (:removed_at known))
                               (not (contains? guarded url))))
                           photos)
        room (- (or max-photos Long/MAX_VALUE) (count (remove :removed_at others)) (count kept))
        chosen (if (pos? room) (select-photos candidates room) [])
        same? (fn [known fields] (= (u/remove-nils fields) (u/remove-nils (select-keys known (keys fields)))))]
    {:update (vec (remove (fn [[known fields]] (same? known fields)) kept))
     :restore (vec (for [p chosen :let [known (own-by-url (:url p))] :when known] [known (photo-fields p)]))
     :remove (vec (for [p own :when (and (nil? (:removed_at p)) (not (listed (:source_url p))))] p))
     :add (vec (remove (comp own-by-url :url) chosen))}))

(defn photos-after
  "The home's photos once photo-changes are made: existing ones (dropped ones left out) with their
   changes, then the new ones as {:source_labels}."
  [existing {:keys [update restore remove add]}]
  (let [fields (into {} (map (fn [[known fields]] [(:id known) fields])) (concat update restore))
        restored (set (map (comp :id first) restore))
        dropped (set (map :id remove))]
    (concat (for [{:keys [id removed_at] :as p} existing
                  :when (and (not (dropped id)) (or (nil? removed_at) (restored id)))]
              (merge (dissoc p :removed_at) (fields id)))
            (map photo-fields add))))
