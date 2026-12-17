(ns photochem.store.geo
  "Geohash cells and distances. Points are [lng lat], as everywhere else in photochem.
   DynamoDB can't search by distance, so a circle is turned into the geohash cells that cover
   it; the caller queries each cell and checks the exact distance.")

(def earth-radius-m 6378100.0)

(def ^:private base32 "0123456789bcdefghjkmnpqrstuvwxyz")

(defn distance-m [[lng1 lat1] [lng2 lat2]]
  (let [[p1 p2] (map #(Math/toRadians %) [lat1 lat2])
        dp (- p2 p1)
        dl (Math/toRadians (- lng2 lng1))
        sq #(* % %)
        h (+ (sq (Math/sin (/ dp 2))) (* (Math/cos p1) (Math/cos p2) (sq (Math/sin (/ dl 2)))))]
    (* 2 earth-radius-m (Math/asin (Math/sqrt (min 1.0 h))))))

(defn- grid
  "Number of columns and rows the world is split into at a precision (5 bits per character,
   longitude first)."
  [precision]
  (let [bits (* 5 precision)
        lng-bits (quot (inc bits) 2)]
    [(bit-shift-left 1 lng-bits) (bit-shift-left 1 (- bits lng-bits))]))

(defn- cell-index [x lo span n]
  (-> (Math/floor (* n (/ (- x lo) span))) long (max 0) (min (dec n))))

(defn- cell-of [[lng lat] [cols rows]]
  [(cell-index lng -180.0 360.0 cols) (cell-index lat -90.0 180.0 rows)])

(defn- encode [[col row] precision]
  (let [bits (* 5 precision)
        lng-bits (quot (inc bits) 2)
        lat-bits (- bits lng-bits)
        bit-at (fn [i] (if (even? i)
                         (bit-test col (- lng-bits 1 (quot i 2)))
                         (bit-test row (- lat-bits 1 (quot i 2)))))]
    (apply str (for [c (range precision)]
                 (nth base32 (reduce (fn [n i] (+ (* 2 n) (if (bit-at (+ (* 5 c) i)) 1 0))) 0 (range 5)))))))

(defn geohash [point precision]
  (encode (cell-of point (grid precision)) precision))

(defn- nearest-in-cell
  "The point of a cell closest to [lng lat] (clamped per axis, which is close enough at city scale)."
  [[lng lat] [col row] [cols rows]]
  (let [w (/ 360.0 cols) h (/ 180.0 rows)
        west (+ -180.0 (* col w)) south (+ -90.0 (* row h))
        clamp (fn [x lo hi] (-> x (max lo) (min hi)))]
    [(clamp lng west (+ west w)) (clamp lat south (+ south h))]))

(defn cells-covering
  "Geohashes of every cell that a circle touches."
  [[lng lat :as center] radius-m precision]
  (let [size (grid precision)
        ;; a hair more than the radius, so rounding never drops a cell on the edge
        r (* 1.001 radius-m)
        dlat (Math/toDegrees (/ r earth-radius-m))
        widest-lat (min 89.0 (+ (Math/abs (double lat)) dlat))
        dlng (/ dlat (Math/cos (Math/toRadians widest-lat)))
        [c0 r0] (cell-of [(- lng dlng) (- lat dlat)] size)
        [c1 r1] (cell-of [(+ lng dlng) (+ lat dlat)] size)]
    (vec (for [col (range c0 (inc c1)) row (range r0 (inc r1))
               :when (<= (distance-m center (nearest-in-cell center [col row] size)) r)]
           (encode [col row] precision)))))
