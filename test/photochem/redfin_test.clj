(ns photochem.redfin-test
  (:require [clojure.test :refer [deftest is]]
            [photochem.sources.protocol :as p]
            [photochem.sources.redfin :as rf]))

(def home
  {:propertyId 123 :mlsId {:value "8111576"} :dataSourceId 94 :photos {:value "0-2:0"}
   :mlsStatus "Active" :price {:value 475000} :beds 4 :baths 3.0 :sqFt {:value 2248}
   :uiPropertyType 1 :streetLine {:value "1 Test Way"} :city "Parker" :state "CO"
   :postalCode {:value "80138"} :latLong {:value {:latitude 39.5 :longitude -104.7}}
   :url "/CO/Parker/home/123"})

(deftest photo-ranges
  (is (= [0 1 2 3 4 5] (rf/parse-photo-ranges "0-5:0")))
  (is (= [0 1 7 8] (rf/parse-photo-ranges "0-1:0,7-8:0")))
  (is (= [] (rf/parse-photo-ranges nil))))

(deftest photo-urls-follow-cdn-pattern
  (is (= ["https://ssl.cdn-redfin.com/photo/94/bigphoto/576/8111576_0.jpg"
          "https://ssl.cdn-redfin.com/photo/94/bigphoto/576/8111576_1_0.jpg"
          "https://ssl.cdn-redfin.com/photo/94/bigphoto/576/8111576_2_0.jpg"]
         (vec (rf/photo-urls home)))))

(deftest normalize-produces-a-valid-listing
  (let [l (rf/normalize home)]
    (is (p/valid-listing? l) (pr-str (p/explain-listing l)))
    (is (= [-104.7 39.5] (:location l)))
    (is (= "single_family" (:property-type l)))
    (is (= 3 (count (:photos l))))))

(deftest search-splits-capped-boxes-and-skips-floor-plans
  (let [calls (atom 0)
        fetch (fn [_] (if (= 1 (swap! calls inc))
                        (repeat rf/cap home)
                        [home (assoc home :propertyId 9 :streetLine {:value "Evander Plan"})]))
        src (rf/->RedfinSource nil nil)]
    (with-redefs [rf/fetch-bbox (fn [_ b] (fetch b))]
      (let [res (vec (p/search src {:center [-104.7 39.5] :radius-km 5} {}))]
        (is (= 5 @calls) "1 capped call + 4 quadrants")
        (is (= 1 (count res)) "deduped by propertyId, floor plan dropped")))))
