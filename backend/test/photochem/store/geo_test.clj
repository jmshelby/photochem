(ns photochem.store.geo-test
  (:require [clojure.test :refer [deftest is testing]]
            [photochem.store.geo :as geo])
  (:import (java.util Random)))

(def denver [-104.99 39.74])

(deftest geohash-matches-published-values
  (is (= "ezs42" (geo/geohash [-5.6 42.6] 5)))
  (is (= "u4pruydqqvj" (geo/geohash [10.40744 57.64911] 11))))

(deftest distance-between-known-points
  (is (zero? (geo/distance-m denver denver)))
  ;; one degree of latitude on a 6378.1 km sphere
  (is (< 111300 (geo/distance-m [0.0 0.0] [0.0 1.0]) 111330)))

(defn- random-point-within
  "A point at most radius-m from center, anywhere in the circle."
  [^Random rng [lng lat] radius-m]
  (let [r (* radius-m (Math/sqrt (.nextDouble rng)))
        a (* 2 Math/PI (.nextDouble rng))
        dlat (Math/toDegrees (/ (* r (Math/cos a)) geo/earth-radius-m))
        dlng (Math/toDegrees (/ (* r (Math/sin a)) (* geo/earth-radius-m (Math/cos (Math/toRadians lat)))))]
    [(+ lng dlng) (+ lat dlat)]))

(deftest every-point-in-the-circle-is-in-a-covering-cell
  (doseq [[radius-m precision] [[1000 4] [45000 4] [100000 4] [30 7]]]
    (testing (str radius-m " m at precision " precision)
      (let [rng (Random. 42)
            cells (set (geo/cells-covering denver radius-m precision))]
        (is (every? #(contains? cells (geo/geohash % precision))
                    (filter #(<= (geo/distance-m denver %) radius-m)
                            (repeatedly 2000 #(random-point-within rng denver radius-m)))))))))

(deftest cover-stays-small
  (is (<= (count (geo/cells-covering denver 30 7)) 4) "near-match")
  (is (<= (count (geo/cells-covering denver 45000 4)) 30) "the whole metro")
  (is (apply distinct? (geo/cells-covering denver 45000 4))))
