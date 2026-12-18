(ns ^:integration photochem.store-crawls-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [photochem.store.crawls :as crawls]
            [photochem.test-util :as tu])
  (:import (java.time Instant)))

(use-fixtures :once tu/with-store)
(use-fixtures :each tu/empty-table)

(defn- t [s] (Instant/parse s))

(deftest state-is-per-region-and-source
  (is (nil? (crawls/state (tu/store) "denver-metro" "realtor")))
  (crawls/update-state! (tu/store) "denver-metro" "realtor" {:inventory_started_at "a" :watermark "w"})
  (crawls/update-state! (tu/store) "denver-metro" "realtor" {:inventory_finished_at "b" :watermark nil})
  (is (= {:inventory_started_at "a" :inventory_finished_at "b"}
         (crawls/state (tu/store) "denver-metro" "realtor"))
      "nil clears a field")
  (is (nil? (crawls/state (tu/store) "denver-metro" "redfin"))))

(deftest units-are-remembered-by-path
  (crawls/put-unit! (tu/store) "r" "realtor" {:path "0" :box [0 0 1 1] :split true})
  (crawls/put-unit! (tu/store) "r" "realtor" {:path "02" :box [0 0.5 0.5 1] :done_at "x" :listings 10})
  (crawls/put-unit! (tu/store) "r" "redfin" {:path "0" :box [0 0 1 1]})
  (is (= {"0" {:path "0" :box [0 0 1 1] :split true}
          "02" {:path "02" :box [0 0.5 0.5 1] :done_at "x" :listings 10}}
         (crawls/units (tu/store) "r" "realtor")))
  (crawls/delete-units! (tu/store) "r" "realtor")
  (is (= {} (crawls/units (tu/store) "r" "realtor")))
  (is (= 1 (count (crawls/units (tu/store) "r" "redfin")))))

(deftest one-run-per-source-at-a-time
  (let [take! (fn [owner now] (crawls/acquire-lease! (tu/store) "realtor" owner (t now) (t "2026-01-01T00:16:00Z")))]
    (is (take! "a" "2026-01-01T00:00:00Z"))
    (is (not (take! "b" "2026-01-01T00:05:00Z")) "a holds it")
    (is (crawls/acquire-lease! (tu/store) "redfin" "b" (t "2026-01-01T00:05:00Z") (t "2026-01-01T00:20:00Z"))
        "other sources are separate")
    (is (take! "a" "2026-01-01T00:06:00Z") "a can renew it")
    (is (crawls/acquire-lease! (tu/store) "realtor" "b" (t "2026-01-01T00:17:00Z") (t "2026-01-01T00:30:00Z"))
        "once it runs out, anyone can take it")
    (crawls/release-lease! (tu/store) "realtor" "a")
    (is (not (take! "a" "2026-01-01T00:18:00Z")) "releasing someone else's lease does nothing")
    (crawls/release-lease! (tu/store) "realtor" "b")
    (is (take! "a" "2026-01-01T00:18:00Z"))))

(deftest runs-are-listed-newest-first
  (doseq [i (range 3)]
    (crawls/start-run! (tu/store) {:id (str "run" i) :source "realtor" :started_at (str "2026-01-0" (inc i) "T00:00:00.000000Z")}))
  (crawls/finish-run! (tu/store) "run1" {:status "finished" :new 4})
  (is (= ["run2" "run1"] (map :id (crawls/latest-runs (tu/store) 2))))
  (is (= {:status "finished" :new 4 :source "realtor"}
         (select-keys (crawls/run-by-id (tu/store) "run1") [:status :new :source]))))
