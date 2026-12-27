(ns ^:integration photochem.crawl-handler-test
  "The crawl Lambda's handling of its input, on the local AWS emulator, never the network."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.aws.handlers.crawl :as handler]
            [photochem.store.crawls :as crawls]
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
    (is (= {:pass "inventory" :resume false} (:due (handler/crawl (sys) {:dry_run true :source "redfin"} t0 900000)))
        "each source has its own state")
    (is (empty? (crawls/latest-runs (tu/store) 10)) "a dry run records no run")))

(deftest rejects-input-it-doesnt-understand
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown source"
                        (handler/crawl (sys) {:source "zillow" :dry_run true} t0 900000)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown region"
                        (handler/crawl (sys) {:region "atlantis" :dry_run true} t0 900000)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"pass"
                        (handler/crawl (sys) {:pass "everything" :dry_run true} t0 900000))))

(deftest reads-its-input-and-writes-json
  (let [out (ByteArrayOutputStream.)]
    (handler/handle (sys) (ByteArrayInputStream. (.getBytes "{\"dry_run\": true}" "UTF-8")) out 900000)
    (is (= "inventory" (get-in (u/<-json (str out)) [:due :pass]))))
  (testing "an empty input is no options"
    (is (= {} (handler/read-input (ByteArrayInputStream. (byte-array 0)))))))
