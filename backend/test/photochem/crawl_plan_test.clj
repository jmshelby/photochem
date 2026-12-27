(ns photochem.crawl-plan-test
  (:require [clojure.test :refer [deftest is testing]]
            [photochem.config :as config]
            [photochem.crawl.plan :as plan]
            [photochem.crawl.runner :as runner]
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

(defn- scheduled-passes
  "The passes prod's schedule runs over `days`, as [day \"HH:mm\" pass], with the deployed settings.
   Wake-ups come every 15 minutes from 09:00 to 10:45 UTC (infra/lib/stage-stack.ts). A pass
   finishes within its wake-up, unless (unfinished? day) says that day's never do."
  [days unfinished?]
  (let [opts (runner/due-opts (:crawl (config/load-config)) "realtor")
        day-0 (Instant/parse "2026-12-18T09:00:00Z")]
    (loop [wakes (for [d (range days) q (range 8)] [d q]), state nil, passes []]
      (if-let [[d q] (first wakes)]
        (let [t (.plus day-0 (Duration/ofMinutes (+ (* d 24 60) (* q 15))))
              at (codec/instant-str t)
              {:keys [pass resume?] :as due} (plan/due state t opts)
              state (cond-> state
                      (and (= :inventory pass) (not resume?)) (assoc :inventory_started_at at)
                      (and due (not (unfinished? d))) (assoc :synced_at at)
                      (and (= :inventory pass) (not (unfinished? d)))
                      (assoc :inventory_finished_at (codec/instant-str (.plusSeconds t 300)) :backfilled_at at))]
          (recur (rest wakes) state (cond-> passes due (conj [d (subs (str t) 11 16) pass]))))
        passes))))

(deftest the-schedule-runs-an-inventory-every-other-day
  (is (= [[0 "09:00" :inventory] [2 "09:00" :inventory] [4 "09:00" :inventory] [6 "09:00" :inventory]]
         (scheduled-passes 8 (constantly false))))
  (testing "one that a day's wake-ups can't finish goes on the next day"
    (let [passes (scheduled-passes 4 #{0})]
      (is (= 8 (count (filter (comp #{0} first) passes))))
      (is (= [[1 "09:00" :inventory] [2 "09:00" :inventory]] (remove (comp #{0} first) passes))))))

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
