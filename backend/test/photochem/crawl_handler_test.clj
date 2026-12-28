(ns ^:integration photochem.crawl-handler-test
  "The crawl Lambda's handling of its input, on the local AWS emulator, never the network."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.aws.handlers.crawl :as handler]
            [photochem.store :as store]
            [photochem.store.client :as client]
            [photochem.store.crawls :as crawls]
            [photochem.store.keys :as k]
            [photochem.test-util :as tu]
            [photochem.util :as u])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.time Duration Instant)))

(use-fixtures :once tu/with-store)
(use-fixtures :each tu/empty-table)

(def t0 (Instant/parse "2026-12-18T12:00:00Z"))

(defn- sys [] (assoc-in tu/*sys* [:config :crawl :region] "parker"))

(deftest deadline-leaves-two-minutes-of-the-timeout
  (is (= (.plus t0 (Duration/ofMinutes 13)) (handler/deadline t0 (* 15 60 1000)))))

(deftest a-dry-run-says-whats-due-without-crawling
  (testing "nothing crawled yet: an inventory"
    (is (= {:ok true :stage "local" :region "parker" :source "realtor" :due {:pass "inventory" :resume false}}
           (handler/crawl (sys) {:dry_run true} t0 900000))))
  (testing "after a recent inventory, nothing"
    (crawls/update-state! (tu/store) "parker" "realtor"
                          {:inventory_started_at "2026-12-18T11:00:00Z" :inventory_finished_at "2026-12-18T11:10:00Z"
                           :inventory_complete_from "2026-12-18T11:00:00Z" :synced_at "2026-12-18T11:00:00Z"
                           :backfilled_at "2026-12-18T11:10:00Z"})
    (is (= {:ok true :stage "local" :region "parker" :source "realtor" :due nil}
           (handler/crawl (sys) {:dry_run true} t0 900000)))
    (is (empty? (crawls/latest-runs (tu/store) 10)) "a dry run records no run")))

(deftest rejects-input-it-doesnt-understand
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown source"
                        (handler/crawl (sys) {:source "zillow" :dry_run true} t0 900000)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown region"
                        (handler/crawl (sys) {:region "atlantis" :dry_run true} t0 900000)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"pass"
                        (handler/crawl (sys) {:pass "everything" :dry_run true} t0 900000))))

(deftest a-rollup-recomputes-stored-homes-without-crawling
  (let [plant (fn [id location]
                (:property-id
                 (store/upsert-listing! (tu/store) {:source "realtor" :source-id id :url (str "https://r/" id) :status "active"
                                                    :price 500000 :location location :address {:line id :zip "80134"}
                                                    :photos [{:url id :position 0 :source-labels ["kitchen"]}]})))
        rooms #(:comparable_categories (store/property-by-id (tu/store) %))
        [a b] (map plant ["A" "B"] [[-104.76 39.52] [-104.77 39.53]])
        far (plant "C" [-105.5 40.5])]
    (doseq [id [a b far]]
      (client/update! (tu/store) (k/property id) {:set {:comparable_categories []}}))
    (testing "without time left, nothing"
      (is (= {:ok true :stage "local" :region "parker" :homes 2 :updated 0 :left 2}
             (handler/crawl (sys) {:rollup true} (Instant/now) 0))))
    (is (= {:ok true :stage "local" :region "parker" :homes 2 :updated 2 :left 0}
           (handler/crawl (sys) {:rollup true} (Instant/now) 900000)))
    (is (= [["kitchen"] ["kitchen"] []] (map rooms [a b far])) "only the region's homes")
    (is (= 0 (:updated (handler/crawl (sys) {:rollup true} (Instant/now) 900000))) "again changes nothing")
    (is (empty? (crawls/latest-runs (tu/store) 10)) "it isn't a crawl run")))

(deftest reads-its-input-and-writes-json
  (let [out (ByteArrayOutputStream.)]
    (handler/handle (sys) (ByteArrayInputStream. (.getBytes "{\"dry_run\": true}" "UTF-8")) out 900000)
    (is (= "inventory" (get-in (u/<-json (str out)) [:due :pass]))))
  (testing "an empty input is no options"
    (is (= {} (handler/read-input (ByteArrayInputStream. (byte-array 0)))))))
