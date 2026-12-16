(ns ^:integration photochem.db-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [photochem.db :as db]
            [photochem.test-util :as tu])
  (:import (java.time Instant)))

(use-fixtures :once (tu/with-test-system #{:mongo}))

(deftest roundtrip-and-geo
  (let [m (tu/mongo)
        now (Instant/parse "2026-01-01T00:00:00Z")]
    (db/insert-one! m :properties {:_id "a" :status "active" :price 500000 :beds 3 :sqft 2000
                                   :location {:type "Point" :coordinates [-104.99 39.74]}
                                   :tags [:x "y"] :first_seen now :nested {:k 1}})
    (db/insert-one! m :properties {:_id "b" :status "active" :price 900000 :beds 4 :sqft 3000
                                   :location {:type "Point" :coordinates [-104.76 39.51]}})
    (let [a (db/find-by-id m :properties "a")]
      (is (= ["x" "y"] (:tags a)))
      (is (= now (:first_seen a)))
      (is (= {:k 1} (:nested a))))
    ;; 10 km around downtown Denver finds only "a"
    (is (= ["a"] (mapv :_id (db/find-many m :properties
                                          {:location {:$geoWithin {:$centerSphere [[-104.99 39.74] (/ 10.0 6378.1)]}}}))))
    (is (= 1 (:modified (db/update-one! m :properties {:_id "b"} {:$set {:price 1}}))))
    (is (= "up" (:upserted-id (db/update-one! m :properties {:_id "up"} {:$set {:x 1}} {:upsert? true}))))
    (is (= 3 (db/count-docs m :properties {})))))
