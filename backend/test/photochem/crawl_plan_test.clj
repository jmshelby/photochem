(ns photochem.crawl-plan-test
  (:require [clojure.test :refer [deftest is testing]]
            [photochem.crawl.plan :as plan]
            [photochem.store.codec :as codec])
  (:import (java.time Duration Instant)))

(def now (Instant/parse "2026-12-18T12:00:00Z"))
(defn- ago [hours] (codec/instant-str (.minus now (Duration/ofMinutes (long (* 60 hours))))))

(def opts {:inventory-every-hours 24 :changes-every-hours 3 :blocked-wait-hours 6 :changes? true})

(defn- due [state & [o]] (plan/due state now (merge opts o)))

(deftest due-starts-with-an-inventory
  (is (= {:pass :inventory} (due nil)))
  (is (= {:pass :inventory} (due nil {:changes? false}))))

(deftest due-resumes-an-open-inventory
  (is (= {:pass :inventory :resume? true} (due {:inventory_started_at (ago 1)})))
  (is (= {:pass :inventory :resume? true}
         (due {:inventory_started_at (ago 1) :inventory_finished_at (ago 25)})))
  (testing "for a day; then it starts again"
    (is (= {:pass :inventory} (due {:inventory_started_at (ago 25)})))))

(deftest due-runs-changes-between-inventories
  (let [synced {:inventory_started_at (ago 5) :inventory_finished_at (ago 4.9) :backfilled_at (ago 4.9)}]
    (is (= {:pass :changes} (due (assoc synced :synced_at (ago 3.5)))))
    (is (nil? (due (assoc synced :synced_at (ago 2)))) "nothing to do")
    (is (nil? (due (assoc synced :synced_at (ago 3.5)) {:changes? false})) "the source can't list changes")
    (testing "once backfilled, changes go before an open inventory"
      (is (= {:pass :changes}
             (due (assoc synced :synced_at (ago 3.5) :inventory_started_at (ago 0.5))))))
    (testing "a daily inventory"
      (is (= {:pass :inventory}
             (due (assoc synced :synced_at (ago 1) :inventory_started_at (ago 24.5) :inventory_finished_at (ago 24))))))))

(deftest due-waits-after-a-block
  (is (nil? (due {:blocked_at (ago 5)})))
  (is (= {:pass :inventory} (due {:blocked_at (ago 7)}))))

(deftest newest-entry-per-home
  (is (= [{:source-id "2" :version "b"} {:source-id "1" :version "2026-12-02"}]
         (plan/newest-per-home [{:source-id "1" :version "2026-12-01"}
                                {:source-id "2" :version "b"}
                                {:source-id "1" :version "2026-12-02"}
                                {:source-id "2" :version "a"}]))))

(deftest diff-fetches-unknown-and-changed-listings
  (let [raw {:version "v1" :price 500000 :status "active"}
        stored {"same" {:property_id "p1" :raw raw}
                "price" {:property_id "p2" :raw raw}
                "status" {:property_id "p3" :raw raw}
                "version" {:property_id "p4" :raw raw}}
        entry (fn [id & kvs] (merge {:source-id id :version "v1" :price 500000.0 :status "active"} (apply hash-map kvs)))
        {:keys [fetch same]} (plan/diff [(entry "same") (entry "price" :price 490000) (entry "status" :status "pending")
                                         (entry "version" :version "v2") (entry "new")]
                                        stored)]
    (is (= ["price" "status" "version" "new"] (map :source-id fetch)))
    (is (= [["same" "p1"]] (map (fn [[e s]] [(:source-id e) (:property_id s)]) same))
        "a price stored as a whole number equals the same price as a decimal")))

(deftest quiet-boxes-are-searched-boxes-without-a-recent-success
  (is (= ["1" "3"]
         (map :path (plan/quiet-boxes [{:path "" :split true}
                                       {:path "0" :done_at (ago 10)}
                                       {:path "3" :error "boom"}
                                       {:path "1" :done_at (ago 50) :error "boom"}
                                       {:path "2" :done_at (ago 47)}]
                                      (ago 48))))))
