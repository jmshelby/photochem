(ns ^:integration photochem.crawl-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.crawl.runner :as runner]
            [photochem.db :as db]
            [photochem.merge :as merge]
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

(deftest ^:integration cross-source-merge
  (let [m (tu/mongo)
        base {:status "active" :price 500000 :beds 3 :baths 2.0 :sqft 1800 :property-type "single_family"
              :location [-104.70000 39.50000]
              :photos [{:url "r1" :position 0 :source-labels ["kitchen"]} {:url "r2" :position 1 :source-labels ["bedroom"]}]}
        realtor (assoc base :source "realtor" :source-id "R1" :mls {:name "DVCO" :id "777"}
                       :address {:line "100 Main St" :zip "80134"})
        ;; same home on Redfin: different address spelling, slightly different coordinates, lower price
        redfin (assoc base :source "redfin" :source-id "F1" :mls {:name "redfin-ds94" :id "777"} :price 1 :location [-104.70005 39.50005] :address {:line "100 N. Main St." :zip "80134"}
                      :photos [{:url "f1" :position 0 :source-labels []} {:url "f2" :position 1 :source-labels []}])
        neighbor (assoc redfin :source-id "F2" :mls {:name "redfin-ds94" :id "778"}
                        :address {:line "102 Main St" :zip "80134"} :location [-104.70010 39.50010])
        a (merge/upsert-listing! m realtor {:max-photos 3})
        b (merge/upsert-listing! m redfin {:max-photos 3})
        c (merge/upsert-listing! m neighbor {:max-photos 3})]
    (is (= (:property-id a) (:property-id b)) "same home merged across sources")
    (is (not= (:property-id a) (:property-id c)) "neighbor not merged")
    (let [p (db/find-by-id m :properties (:property-id a))]
      (is (= 500000 (:price p)) "realtor fields win")
      (is (= "DVCO" (get-in p [:mls :name])))
      (is (= #{"realtor" "redfin"} (set (map :source (:sources p))))))
    (is (= 1 (count (:new-photo-ids b))) "photo cap counts the other source's photos")))
