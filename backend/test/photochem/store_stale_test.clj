(ns ^:integration photochem.store-stale-test
  "Homes nobody has seen for a while leave the market."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.store :as store]
            [photochem.store.client :as client]
            [photochem.store.keys :as k]
            [photochem.test-util :as tu]))

(use-fixtures :once tu/with-store)
(use-fixtures :each tu/empty-table)

(def denver [-104.99 39.74])
(def cutoff "2026-01-10T00:00:00.000000Z")

(defn- plant! [id m]
  (let [p (merge {:id id :status "active" :price 500000 :rev 1 :last_seen "2026-01-01T00:00:00.000000Z"
                  :sources [{:source "realtor" :source_id id}]
                  :location {:type "Point" :coordinates denver}
                  :comparable_categories ["kitchen" "living_room" "office"]}
                 m)]
    (client/put! (tu/store) (merge p (k/property id) (k/property-index p)))))

(defn- stale [] (set (map :id (store/stale-properties (tu/store) denver 10000 cutoff))))

(deftest stale-homes-are-those-for-sale-and-unseen-since-the-cutoff
  (plant! "old" {})
  (plant! "old-pending" {:status "pending"})
  (plant! "old-contingent" {:status "contingent"})
  (plant! "seen" {:last_seen "2026-01-11T00:00:00.000000Z"})
  (plant! "gone" {:status "off_market"})
  (plant! "far" {:location {:type "Point" :coordinates [-104.5 39.74]}})
  (is (= #{"old" "old-pending" "old-contingent"} (stale))))

(deftest marking-a-home-off-the-market-takes-it-out-of-the-pool
  (plant! "a" {})
  (plant! "b" {})
  (is (= #{"a" "b"} (set (map :id (store/find-pool (tu/store) {:center denver :radius_km 10.0} 3)))))
  (is (true? (store/mark-off-market! (tu/store) "a" cutoff)))
  (is (= "off_market" (:status (store/property-by-id (tu/store) "a"))))
  (is (= #{"b"} (set (map :id (store/find-pool (tu/store) {:center denver :radius_km 10.0} 3)))))
  (is (= #{"b"} (stale))))

(deftest a-home-seen-meanwhile-stays
  (plant! "a" {})
  (store/touch-property! (tu/store) "a" (java.time.Instant/parse "2026-01-11T00:00:00Z"))
  (is (false? (store/mark-off-market! (tu/store) "a" cutoff)))
  (is (= "active" (:status (store/property-by-id (tu/store) "a")))))

(deftest the-caller-can-veto
  (plant! "a" {})
  (is (false? (store/mark-off-market! (tu/store) "a" cutoff {:when (fn [p] (= "redfin" (:source (first (:sources p)))))})))
  (testing "and is asked about the stored home"
    (is (true? (store/mark-off-market! (tu/store) "a" cutoff {:when (fn [p] (= "realtor" (:source (first (:sources p)))))})))))

(deftest unknown-and-already-gone-homes-are-left-alone
  (plant! "gone" {:status "off_market"})
  (is (false? (store/mark-off-market! (tu/store) "gone" cutoff)))
  (is (false? (store/mark-off-market! (tu/store) "nope" cutoff))))
