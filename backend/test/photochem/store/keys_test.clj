(ns photochem.store.keys-test
  (:require [clojure.test :refer [deftest is testing]]
            [photochem.store.keys :as k]))

(deftest pool-index-sorts-by-price-within-status
  (let [sk #(:GSI1SK (k/property-index {:id "p" :status "active" :price % :location {:coordinates [-104.99 39.74]}}))]
    (is (= "active#0000500000#p" (sk 500000)))
    (is (neg? (compare (sk 99999) (sk 1000000))))
    (is (= "active#0000500000#p" (sk 500000.0)) "sources send doubles too")
    (is (= "active#0000000000#p" (sk nil)) "a home without a price is still listed")))

(deftest property-index-places-the-home
  (let [idx (k/property-index {:id "p" :status "active" :price 1 :run_tag "t1"
                               :location {:coordinates [-104.99 39.74]}})]
    (is (= "GEO#9xj6" (:GSI1PK idx)))
    (is (= "RUN#t1" (:GSI2PK idx)))
    (is (re-matches #"NEAR#9xj6\w{3}" (:GSI4PK idx)))))

(deftest a-home-without-a-location-is-in-no-geo-index
  (is (= {} (k/property-index {:id "p" :status "active" :price 1}))))

(deftest photo-queue-index-is-sparse
  (let [p {:id "ph" :property_id "p" :updated_at "2026-01-01T00:00:00.000000Z"}]
    (is (= "PSTATUS#pending_download" (:GSI3PK (k/photo-index (assoc p :status "pending_download")))))
    (testing "photos in a final state need no more work"
      (doseq [s ["classified" "duplicate" "failed" "removed"]]
        (is (nil? (:GSI3PK (k/photo-index (assoc p :status s)))) s)))
    (testing "nor do photos the listing dropped, whatever their status"
      (is (nil? (:GSI3PK (k/photo-index (assoc p :status "pending_download" :removed_at "t"))))))))

(deftest crawler-keys
  (is (= {:PK "CRAWL#denver-metro#realtor" :SK "META"} (k/crawl-state "denver-metro" "realtor")))
  (is (= {:PK "CRAWL#denver-metro#realtor" :SK "UNIT#r03"} (k/crawl-unit "denver-metro" "realtor" "r03")))
  (is (= {:PK "LEASE#realtor" :SK "META"} (k/lease "realtor")))
  (is (= {:PK "RUN#x" :SK "META"} (k/run "x")))
  (is (= {:GSI1PK "RUNS" :GSI1SK "2026-01-01T00:00:00.000000Z#x"}
         (k/run-index {:id "x" :started_at "2026-01-01T00:00:00.000000Z"}))))

(deftest photo-key-does-not-depend-on-position
  (is (= {:PK "PROP#p" :SK "PHOTO#ph"} (k/photo "p" "ph"))))
