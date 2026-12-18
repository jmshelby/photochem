(ns photochem.redfin-test
  (:require [clojure.test :refer [deftest is testing]]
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

(defn- page [homes]
  (with-redefs [rf/fetch-bbox (fn [_ _] homes)]
    (p/inventory-page (rf/->RedfinSource nil nil) [0 0 1 1] nil)))

(deftest a-page-is-the-whole-box
  (let [{:keys [total entries next]} (page [home (assoc home :propertyId 9 :streetLine {:value "Evander Plan"}) home
                                            (assoc home :propertyId 10 :uiPropertyType 5)])]
    (is (= 4 total))
    (is (nil? next))
    (is (= ["123"] (map :source-id entries)) "deduped; floor plans and land dropped")
    (is (every? p/valid-entry? entries))
    (testing "entries carry their listing, with its version"
      (let [[e] entries]
        (is (= (:version e) (get-in e [:listing :version])))
        (is (= [(:listing e)] (p/listings (rf/->RedfinSource nil nil) entries)))))))

(deftest a-capped-box-says-it-holds-more
  (is (= (inc rf/cap) (:total (page (repeat rf/cap home))))))

(deftest the-version-changes-with-the-listing
  (let [v #(:version (first (:entries (page [%]))))]
    (is (= (v home) (v home)))
    (is (not= (v home) (v (assoc home :price {:value 470000}))))
    (is (not= (v home) (v (assoc home :photos {:value "0-3:0"}))))))

(deftest no-changes-pages
  (is (nil? (p/changes-page (rf/->RedfinSource nil nil) [0 0 1 1] nil))))
