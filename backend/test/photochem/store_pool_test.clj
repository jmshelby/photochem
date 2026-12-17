(ns ^:integration photochem.store-pool-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.store :as store]
            [photochem.store.client :as client]
            [photochem.store.geo :as geo]
            [photochem.store.keys :as k]
            [photochem.test-util :as tu]))

(use-fixtures :once tu/with-store)
(use-fixtures :each tu/empty-table)

(def denver [-104.99 39.74])

(defn- plant! [id m]
  (let [p (merge {:id id :status "active" :price 500000 :beds 3 :baths 2 :sqft 2000 :property_type "single_family"
                  :location {:type "Point" :coordinates denver}
                  :comparable_categories ["kitchen" "living_room" "office"]}
                 m)]
    (client/put! (tu/store) (merge p (k/property id) (k/property-index p)))))

(defn- at [lng lat] {:location {:type "Point" :coordinates [lng lat]}})

(defn- pool [& {:as filters}]
  (set (map :id (store/find-pool (tu/store) (merge {:center denver :radius_km 10.0} filters) 3))))

(deftest only-homes-inside-the-circle
  ;; 10 km is 0.0898 degrees of latitude and 0.1168 of longitude here
  (plant! "center" {})
  (plant! "north-in" (at -104.99 39.829))
  (plant! "north-out" (at -104.99 39.831))
  (plant! "east-in" (at -104.874 39.74))
  (plant! "east-out" (at -104.872 39.74))
  (is (< 1 (count (geo/cells-covering denver 10000 k/pool-precision))) "the circle spans several cells")
  (is (= #{"center" "north-in" "east-in"} (pool))))

(deftest filters
  (plant! "base" {})
  (plant! "cheap" {:price 300000})
  (plant! "big" {:price 900000 :beds 5 :baths 4 :sqft 4000})
  (plant! "condo" {:property_type "condo"})
  (plant! "no-price" {:price nil})
  (plant! "off" {:status "off_market"})
  (plant! "few-rooms" {:comparable_categories ["kitchen" "office"]})
  (is (= #{"base" "cheap" "big" "condo" "no-price"} (pool)))
  (is (= #{"base" "condo"} (pool :price_min 400000.0 :price_max 500000.0)) "bounds are inclusive")
  (is (= #{"base" "cheap" "condo"} (pool :price_max 500000.0)) "a price filter needs a price")
  (is (= #{"big"} (pool :beds_min 4.0)))
  (is (= #{"big"} (pool :baths_min 2.5)))
  (is (= #{"big"} (pool :sqft_min 2001.0)))
  (is (= #{"base" "cheap" "condo" "no-price"} (pool :sqft_max 2000.0)))
  (is (= #{"condo"} (pool :property_types ["condo"]))))

(deftest reads-every-page-of-a-busy-cell
  ;; about 1.6 MB in one cell; a query page stops at 1 MB
  (let [filler (str/join (repeat 8000 "x"))
        ids (mapv #(str "p" %) (range 200))]
    (run! deref (mapv #(future (plant! % {:property_type filler})) ids))
    (is (= (set ids) (pool)))))

(deftest rollups-change-who-is-in-the-pool
  (plant! "a" {:comparable_categories []})
  (is (= #{} (pool)))
  (testing "the index follows the property"
    (plant! "a" {})
    (is (= #{"a"} (pool)))))
