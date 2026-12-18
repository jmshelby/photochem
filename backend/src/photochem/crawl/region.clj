(ns photochem.crawl.region
  "The area a crawl covers and the boxes it searches. A region is any area or group in
   areas.edn: a circle, searched as its bounding box, split as a quadtree. A box is
   [west south east north]; its path names it, \"\" for the whole region and one digit 0-3 per
   split (0 south-west, 1 south-east, 2 north-west, 3 north-east)."
  (:require [photochem.areas :as areas]
            [photochem.store.geo :as geo]))

(defn bbox-around
  "[lng lat] + radius km -> [w s e n]"
  [[lng lat] km]
  (let [dlat (/ km 111.0)
        dlng (/ km (* 111.0 (Math/cos (Math/toRadians lat))))]
    [(- lng dlng) (- lat dlat) (+ lng dlng) (+ lat dlat)]))

(defn quadrants [[w s e n]]
  (let [mx (/ (+ w e) 2.0) my (/ (+ s n) 2.0)]
    [[w s mx my] [mx s e my] [w my mx n] [mx my e n]]))

(defn region
  "The region named id (an area or a group of areas.edn), or nil."
  [id]
  (when-let [{:keys [center radius-km]} (or (areas/group id) (areas/area id))]
    {:id id :center center :radius-km radius-km :bbox (bbox-around center radius-km)}))

(defn box-at
  "The box at path within root."
  [root path]
  (reduce (fn [box digit] (nth (quadrants box) (Character/digit (char digit) 10))) root path))

(defn children [path] (mapv #(str path %) (range 4)))

(defn inside?
  "Whether [lng lat] is within the region's circle."
  [{:keys [center radius-km]} point]
  (boolean (and point (<= (geo/distance-m center point) (* 1000 radius-km)))))

(defn touches?
  "Whether any of box is within the region's circle. Boxes entirely outside are never searched."
  [{:keys [center] :as region} [w s e n]]
  (let [[lng lat] center]
    (inside? region [(-> lng (max w) (min e)) (-> lat (max s) (min n))])))
