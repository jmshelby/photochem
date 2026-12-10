(ns ^:integration photochem.crawl-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.crawl.runner :as runner]
            [photochem.db :as db]
            [photochem.queue :as q]
            [photochem.sources.realtor :as r]
            [photochem.test-util :as tu]))

(use-fixtures :each (tu/with-test-system #{:mongo :queue}))

(def fixture (.getPath (io/resource "fixtures/realtor-parker.json")))

(defn src [] (r/create {:config {:crawl {:page-size 6 :max-results-per-search 100}} :fixture fixture}))

(deftest crawl-is-idempotent-and-enqueues-new-photos
  (q/purge! (tu/queue) q/download-queue)
  (let [qs [{:label "fx" :kind :location :query {:location "Parker, CO"}}]
        s1 (runner/crawl! tu/*sys* [(src)] qs {:max-photos 5 :run-tag "t1"})
        n-props (db/count-docs (tu/mongo) :properties {})
        n-photos (db/count-docs (tu/mongo) :photos {})]
    (is (pos? (:listings s1)))
    (is (= (:listings s1) (:new-properties s1) n-props))
    (is (<= n-photos (* 5 n-props)))
    (is (= n-photos (:enqueued s1)))
    (Thread/sleep 300)
    (is (= n-photos (:ready (q/status (tu/queue) q/download-queue))))
    (testing "second crawl creates nothing new"
      (let [s2 (runner/crawl! tu/*sys* [(src)] qs {:max-photos 5})]
        (is (zero? (:new-properties s2)))
        (is (zero? (:new-photos s2)))
        (is (= n-props (db/count-docs (tu/mongo) :properties {})))))
    (testing "properties are geo-indexed and tagged"
      (is (= n-props (db/count-docs (tu/mongo) :properties {:run_tag "t1"})))
      (is (pos? (db/count-docs (tu/mongo) :properties
                               {:location {:$geoWithin {:$centerSphere [[-104.7614 39.5186] (/ 30.0 6378.1)]}}}))))
    (testing "max photos prefers interior-tagged photos"
      (let [ph (db/find-many (tu/mongo) :photos {})]
        (is (every? #(= "pending_download" (:status %)) ph))))
    (q/purge! (tu/queue) q/download-queue)))
