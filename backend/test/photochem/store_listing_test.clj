(ns ^:integration photochem.store-listing-test
  "Listings from any source end up as one property per house."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.sources.protocol :as p]
            [photochem.sources.realtor :as realtor]
            [photochem.store :as store]
            [photochem.store.client :as client]
            [photochem.store.keys :as k]
            [photochem.test-util :as tu]))

(use-fixtures :once tu/with-store)
(use-fixtures :each tu/empty-table)

(defn- photo [url position & labels] {:url url :position position :source-labels (vec labels)})

(def home
  {:source "realtor" :source-id "R1" :url "https://r/1" :status "active" :price 500000 :beds 3 :baths 2.5 :sqft 1800
   :property-type "single_family" :description "Nice" :location [-104.70000 39.50000]
   :mls {:name "DVCO" :id "777"} :address {:line "100 Main St" :zip "80134"}
   :photos [(photo "r1" 0 "kitchen") (photo "r2" 1 "bedroom")]})

(defn- upsert! [listing & [opts]] (store/upsert-listing! (tu/store) listing opts))
(defn- property [r] (store/property-by-id (tu/store) (:property-id r)))
(defn- photos [r] (store/property-photos (tu/store) (:property-id r)))

(defn- north [[lng lat] meters] [lng (+ lat (/ meters 111319.0))])

(deftest new-listing-creates-a-property-with-photos
  (let [r (upsert! home {:run-tag "t1"})
        p (property r)]
    (is (:created? r))
    (is (= 2 (count (:new-photo-ids r))))
    (is (= {:status "active" :price 500000 :baths 2.5 :mls_key "DVCO:777" :run_tag "t1" :comparable_categories []}
           (select-keys p [:status :price :baths :mls_key :run_tag :comparable_categories])))
    (is (= [{:source "realtor" :source_id "R1" :url "https://r/1"}] (:sources p)))
    (is (= [["r1" "pending_download" ["kitchen"]] ["r2" "pending_download" ["bedroom"]]]
           (map (juxt :source_url :status :source_labels) (photos r))))))

(deftest same-listing-twice-changes-nothing-but-last-seen
  (let [a (upsert! home {:now (java.time.Instant/parse "2026-01-01T00:00:00Z")})
        before (property a)
        b (upsert! home {:now (java.time.Instant/parse "2026-01-02T00:00:00Z")})
        after (property b)]
    (is (= (:property-id a) (:property-id b)))
    (is (false? (:created? b)))
    (is (= [] (:new-photo-ids b)))
    (is (= 2 (count (photos b))))
    (is (= "2026-01-01T00:00:00.000000Z" (:first_seen before) (:first_seen after)))
    (is (= "2026-01-02T00:00:00.000000Z" (:last_seen after)))
    (is (= (dissoc before :last_seen :updated_at :rev) (dissoc after :last_seen :updated_at :rev)))))

(deftest reordered-photo-keeps-its-record
  (let [r (upsert! home)
        ids (set (map :id (photos r)))
        again (upsert! (assoc home :photos [(photo "r2" 0 "bedroom") (photo "r1" 1 "kitchen")]))]
    (is (= [] (:new-photo-ids again)))
    (is (= ids (set (map :id (photos r)))))
    (is (= ["r2" "r1"] (map :source_url (photos r))) "in the new order")))

(deftest price-change-updates-the-property
  (let [r (upsert! home)]
    (upsert! (assoc home :price 450000))
    (is (= 450000 (:price (property r))))))

(def redfin
  (assoc home :source "redfin" :source-id "F1" :url "https://f/1" :price 1
         :photos [(photo "f1" 0) (photo "f2" 1)]))

(deftest same-mls-number-merges
  (let [a (upsert! home {:max-photos 3})
        ;; far away and with another address, so only the MLS number can match
        b (upsert! (assoc redfin :location [-105.5 40.0] :address {:line "1 Elsewhere Rd" :zip "80000"}) {:max-photos 3})
        p (property a)]
    (is (= (:property-id a) (:property-id b)))
    (is (= 500000 (:price p)) "realtor fields win")
    (is (= #{"realtor" "redfin"} (set (map :source (:sources p)))))
    (is (= 1 (count (:new-photo-ids b))) "the photo cap counts the other source's photos")))

(deftest same-address-merges
  (let [a (upsert! home)
        b (upsert! (assoc redfin :location [-105.5 40.0] :mls {:name "redfin-ds94" :id "1"}
                          :address {:line "100 Main Street" :zip "80134"}))]
    (is (= (:property-id a) (:property-id b)))))

(deftest nearby-home-from-another-source-merges-within-30-m
  (let [a (upsert! home)
        at (fn [id meters]
             (upsert! (assoc redfin :source-id id :photos [] :mls nil
                             :location (north (:location home) meters)
                             :address {:line "100 N. Main St." :zip (str "8" id)})))]
    ;; far ones first: once a Redfin listing has merged, no other Redfin listing can.
    ;; Both directions, because one of them may fall in a cell the search doesn't read.
    (is (not= (:property-id a) (:property-id (at "0050" 50))) "50 m north")
    (is (not= (:property-id a) (:property-id (at "0051" -50))) "50 m south")
    (is (= (:property-id a) (:property-id (at "0020" 20))) "20 m away")))

(deftest the-house-next-door-does-not-merge
  (let [a (upsert! home)
        b (upsert! (assoc redfin :mls {:name "redfin-ds94" :id "778"} :address {:line "102 Main St" :zip "80134"}
                          :location (north (:location home) 10)))]
    (is (not= (:property-id a) (:property-id b)))))

(deftest mls-key-owned-by-another-home-is-left-alone
  (let [a (upsert! home)
        b (upsert! (assoc home :source-id "R2" :mls nil :address {:line "9 Oak Ave" :zip "80134"}
                          :location [-104.9 39.9] :photos []))
        ;; the second listing now claims the first one's MLS number
        b2 (upsert! (assoc home :source-id "R2" :address {:line "9 Oak Ave" :zip "80134"}
                           :location [-104.9 39.9] :photos []))]
    (is (= (:property-id b) (:property-id b2)) "a known listing stays with its property")
    (testing "new listings with that number still find the first home"
      (is (= (:property-id a)
             (:property-id (upsert! (assoc redfin :location nil :address {:line "1 Elsewhere Rd" :zip "80000"}))))))))

(deftest photo-url-owned-by-another-home-is-left-alone
  (let [a (upsert! home)
        b (upsert! (assoc home :source-id "R2" :mls nil :address {:line "9 Oak Ave" :zip "80134"}
                          :location [-104.9 39.9] :photos [(photo "r1" 0) (photo "new" 1)]))]
    (is (= 2 (count (photos a))))
    (is (= ["new"] (map :source_url (photos b))))))

(deftest concurrent-upserts-of-one-home-make-one-property
  (let [listings (cons home (for [i (range 5)] (assoc redfin :source-id (str "F" i) :photos [(photo (str "f" i) 0)])))
        results (mapv deref (mapv #(future (upsert! %)) listings))]
    (is (= 1 (count (set (map :property-id results)))))
    (is (= 1 (count (filter :created? results))))
    (is (= 6 (count (:sources (property (first results))))))
    (is (= 7 (count (photos (first results)))))))

(deftest repeated-photo-in-one-listing-is-stored-once
  (let [r (upsert! (assoc home :photos [(photo "r1" 0) (photo "r1" 1) (photo "r2" 2)]))]
    (is (= ["r1" "r2"] (map :source_url (photos r))))))

(deftest recrawl-keeps-the-classifiers-rollup
  (let [r (upsert! home)]
    (client/update! (tu/store) (k/property (:property-id r)) {:set {:comparable_categories ["kitchen"]}})
    (upsert! (assoc home :price 1))
    (is (= ["kitchen"] (:comparable_categories (property r))))))

(deftest the-most-photos-allowed-fit-in-one-transaction
  (let [many (assoc home :photos (mapv #(photo (str "p" %) %) (range 60)))]
    (is (= store/max-photos-per-listing
           (count (:new-photo-ids (upsert! many {:max-photos store/max-photos-per-listing})))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"At most 45" (upsert! many {:max-photos 46})))))

(deftest photo-by-id-finds-it-without-its-property
  (let [r (upsert! home)
        id (first (:new-photo-ids r))]
    (is (= (:property-id r) (:property_id (store/photo-by-id (tu/store) id))))
    (is (nil? (store/photo-by-id (tu/store) "nope")))))

(deftest real-realtor-listings-are-idempotent
  (let [src (realtor/create {:config {:crawl {:page-size 6 :max-results-per-search 100}}
                             :fixture (.getPath (io/resource "fixtures/realtor-parker.json"))})
        listings (vec (p/search src {:location "Parker, CO"} {}))
        first-run (mapv #(upsert! % {:max-photos 5}) listings)
        second-run (mapv #(upsert! % {:max-photos 5}) listings)]
    (is (pos? (count listings)))
    (is (every? :created? first-run))
    (is (every? #(<= 1 (count (:new-photo-ids %)) 5) first-run))
    (is (not-any? :created? second-run))
    (is (every? (comp empty? :new-photo-ids) second-run))))
