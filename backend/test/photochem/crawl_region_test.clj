(ns photochem.crawl-region-test
  (:require [clojure.test :refer [deftest is]]
            [photochem.crawl.region :as region]))

(deftest regions-come-from-areas
  (let [r (region/region "denver-metro")]
    (is (= [-104.9903 39.7392] (:center r)))
    (is (= 45 (:radius-km r)))
    (is (= 4 (count (:bbox r)))))
  (is (some? (region/region "parker")))
  (is (nil? (region/region "atlantis"))))

(deftest boxes-by-path
  (let [root [0.0 0.0 4.0 4.0]]
    (is (= root (region/box-at root "")))
    (is (= [0.0 0.0 2.0 2.0] (region/box-at root "0")))
    (is (= [2.0 2.0 4.0 4.0] (region/box-at root "3")))
    (is (= [3.0 0.0 4.0 1.0] (region/box-at root "11")))
    (is (= ["2" "20" "21" "22" "23"] (cons "2" (region/children "2"))))))

(deftest circle-checks
  (let [r (region/region "parker")
        [w s e n] (:bbox r)]
    (is (region/inside? r (:center r)))
    (is (not (region/inside? r [w s])) "a corner of the bounding box is outside the circle")
    (is (not (region/inside? r nil)))
    (is (region/touches? r (:bbox r)))
    (is (region/touches? r [w s (/ (+ w e) 2) (/ (+ s n) 2)]))
    (is (not (region/touches? r [w s (+ w 0.01) (+ s 0.01)])) "a box in the corner")))
