(ns photochem.classify.taxonomy
  "Our normalized room taxonomy and the mapping from source tags (Realtor.com).")

(def categories
  ["kitchen" "bathroom" "bedroom" "living_room" "dining_room" "basement" "office"
   "laundry" "garage" "closet" "hallway_entry" "stairs" "exterior_front"
   "exterior_back_yard" "pool" "aerial" "floorplan" "other"])

(def subtypes ["primary" "secondary" "finished" "unfinished" "none"])

(def category-labels
  {"kitchen" "Kitchen" "bathroom" "Bathroom" "bedroom" "Bedroom" "living_room" "Living room"
   "dining_room" "Dining room" "basement" "Basement" "office" "Office" "laundry" "Laundry"
   "garage" "Garage" "closet" "Closet" "hallway_entry" "Entry" "stairs" "Stairs"
   "exterior_front" "Front exterior" "exterior_back_yard" "Back yard" "pool" "Pool"
   "aerial" "Aerial" "floorplan" "Floor plan" "other" "Other"})

(def comparable
  "Categories shown in side-by-side comparisons. Exteriors etc. are never shown before results."
  #{"kitchen" "bathroom" "bedroom" "living_room" "dining_room" "basement" "office" "laundry" "closet"})

(def exterior-categories #{"exterior_front" "exterior_back_yard" "pool" "aerial"})

(def never-compare (into exterior-categories #{"floorplan" "other"}))

(def subtype-categories
  "Categories whose subtype matters for matching."
  {"bedroom" #{"primary" "secondary"}
   "bathroom" #{"primary" "secondary"}
   "basement" #{"finished" "unfinished"}})

;; Realtor tag -> {:category c :decides? bool}
;; decides? = the tag alone is enough (no subtype needed / clearly not comparable)
(def realtor-tags
  {"kitchen"         {:category "kitchen" :decides? true}
   "living_room"     {:category "living_room" :decides? true}
   "dining_room"     {:category "dining_room" :decides? true}
   "utility_room"    {:category "laundry" :decides? true}
   "closet"          {:category "closet" :decides? true}
   "home_office"     {:category "office" :decides? true}
   "garage_indoor"   {:category "garage" :decides? true}
   "corridor"        {:category "hallway_entry" :decides? true}
   "floor_plan"      {:category "floorplan" :decides? true}
   "other_plan"      {:category "floorplan" :decides? true}
   "aerial_view"     {:category "aerial" :decides? true}
   "house_view"      {:category "exterior_front" :decides? true}
   "front"           {:category "exterior_front" :decides? true}
   "garage"          {:category "exterior_front" :decides? true}
   "door"            {:category "exterior_front" :decides? true}
   "back_side"       {:category "exterior_back_yard" :decides? true}
   "yard"            {:category "exterior_back_yard" :decides? true}
   "patio"           {:category "exterior_back_yard" :decides? true}
   "porch"           {:category "exterior_back_yard" :decides? true}
   "balcony"         {:category "exterior_back_yard" :decides? true}
   "road"            {:category "exterior_front" :decides? true}
   "farm"            {:category "exterior_back_yard" :decides? true}
   "forest"          {:category "exterior_back_yard" :decides? true}
   "desert"          {:category "exterior_back_yard" :decides? true}
   "water_view"      {:category "exterior_back_yard" :decides? true}
   "no_house"        {:category "other" :decides? true}
   "far"             {:category "exterior_front" :decides? true}
   "shed"            {:category "exterior_back_yard" :decides? true}
   "playground"      {:category "other" :decides? true}
   "pavilion"        {:category "exterior_back_yard" :decides? true}
   "gazebo"          {:category "exterior_back_yard" :decides? true}
   "other_exterior"  {:category "exterior_back_yard" :decides? true}
   "swimming_pool"   {:category "pool" :decides? true}
   "condo"           {:category "exterior_front" :decides? true}
   ;; need the model: subtype or ambiguous
   "bedroom"         {:category "bedroom" :decides? false}
   "bathroom"        {:category "bathroom" :decides? false}
   "recreation_room" {:category "other" :decides? false}
   "gymnasium"       {:category "other" :decides? false}
   "other_interiors" {:category "other" :decides? false}
   "other_unknowns"  {:category "other" :decides? false}})

(def exterior-tags
  "If any of these appear on a photo, it is treated as showing the exterior (safe side)."
  #{"house_view" "aerial_view" "front" "back_side" "yard" "road" "far" "farm" "forest"
    "desert" "water_view" "no_house" "swimming_pool" "condo" "garage" "door"})

(defn tag-category
  "First source label we know how to map, plus an exterior flag from all labels."
  [source-labels]
  (when-let [m (some realtor-tags source-labels)]
    (assoc m :exterior? (boolean (some exterior-tags source-labels)))))

(defn comparable-category
  "The category a photo can be compared in going by its source's tags alone, or nil. Rooms whose
   tag doesn't decide (bedrooms, bathrooms) need the model first."
  [source-labels]
  (let [{:keys [category decides? exterior?]} (tag-category source-labels)]
    (when (and decides? (not exterior?) (contains? comparable category))
      category)))

(defn interior-tagged? [source-labels]
  (let [{:keys [category exterior?]} (tag-category source-labels)]
    (and category (not exterior?) (not (never-compare category)))))
