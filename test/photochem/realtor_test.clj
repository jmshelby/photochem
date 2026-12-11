(ns photochem.realtor-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [photochem.sources.protocol :as p]
            [photochem.sources.realtor :as r]))

(def fixture (.getPath (io/resource "fixtures/realtor-parker.json")))

(deftest normalizes-fixture-listings
  (let [src (r/create {:config {:crawl {:page-size 6 :max-results-per-search 100}} :fixture fixture})
        ls (vec (p/search src {:location "Parker, CO"} {}))]
    (is (pos? (count ls)))
    (testing "all listings satisfy the NormalizedListing schema"
      (is (every? p/valid-listing? ls) (pr-str (map p/explain-listing (remove p/valid-listing? ls)))))
    (testing "photos keep realtor tags and positions"
      (let [ph (mapcat :photos ls)]
        (is (every? #(re-find #"rdcpix\.com" (:url %)) ph))
        (is (some #(seq (:source-labels %)) ph))
        (is (every? (fn [l] (= (range (count (:photos l))) (map :position (:photos l)))) ls))))
    (testing "pagination crosses the page boundary"
      (is (> (count ls) 6)))
    (testing "limit"
      (is (= 3 (count (p/search src {:location "x"} {:limit 3})))))))

(deftest photo-url-sizes
  (let [src (r/create {:config {:crawl {}}})
        u "https://ap.rdcpix.com/abcl-m123s.jpg"]
    (is (= "https://ap.rdcpix.com/abcl-m123od-w480_h360.jpg" (p/photo-url src u :small)))
    (is (= "https://ap.rdcpix.com/abcl-m123rd-w1280_h960.jpg" (p/photo-url src u :large)))))

(deftest status-and-baths
  (let [l (r/normalize {:property_id 1 :list_price 10 :flags {:is_pending true}
                        :description {:baths_full 2 :baths_half 1}
                        :location {:address {:line "1 A St" :coordinate {:lon -1 :lat 2}}}
                        :photos [{:href "https://ap.rdcpix.com/xs.jpg" :tags [{:label "kitchen"}]}
                                 {:href "https://ap.rdcpix.com/xs.jpg"}]})]
    (is (= "pending" (:status l)))
    (is (= 2.5 (:baths l)))
    (is (= [-1.0 2.0] (:location l)))
    (is (= 1 (count (:photos l))) "duplicate photo urls are dropped")))
