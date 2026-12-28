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
    (is (= {:status "active" :price 500000 :baths 2.5 :mls_key "DVCO:777" :run_tag "t1" :comparable_categories ["kitchen"]}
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

(def other
  (assoc home :source "other" :source-id "F1" :url "https://f/1" :price 1
         :photos [(photo "f1" 0) (photo "f2" 1)]))

(deftest same-mls-number-merges
  (let [a (upsert! home {:max-photos 3})
        ;; far away and with another address, so only the MLS number can match
        b (upsert! (assoc other :location [-105.5 40.0] :address {:line "1 Elsewhere Rd" :zip "80000"}) {:max-photos 3})
        p (property a)]
    (is (= (:property-id a) (:property-id b)))
    (is (= 500000 (:price p)) "realtor fields win")
    (is (= #{"realtor" "other"} (set (map :source (:sources p)))))
    (is (= 1 (count (:new-photo-ids b))) "the photo cap counts the other source's photos")))

(deftest same-address-merges
  (let [a (upsert! home)
        b (upsert! (assoc other :location [-105.5 40.0] :mls {:name "other-mls" :id "1"}
                          :address {:line "100 Main Street" :zip "80134"}))]
    (is (= (:property-id a) (:property-id b)))))

(deftest nearby-home-from-another-source-merges-within-30-m
  (let [a (upsert! home)
        at (fn [id meters]
             (upsert! (assoc other :source-id id :photos [] :mls nil
                             :location (north (:location home) meters)
                             :address {:line "100 N. Main St." :zip (str "8" id)})))]
    ;; far ones first: once a listing of the other source has merged, no other of its listings can.
    ;; Both directions, because one of them may fall in a cell the search doesn't read.
    (is (not= (:property-id a) (:property-id (at "0050" 50))) "50 m north")
    (is (not= (:property-id a) (:property-id (at "0051" -50))) "50 m south")
    (is (= (:property-id a) (:property-id (at "0020" 20))) "20 m away")))

(deftest the-house-next-door-does-not-merge
  (let [a (upsert! home)
        b (upsert! (assoc other :mls {:name "other-mls" :id "778"} :address {:line "102 Main St" :zip "80134"}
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
             (:property-id (upsert! (assoc other :location nil :address {:line "1 Elsewhere Rd" :zip "80000"}))))))))

(deftest photo-url-owned-by-another-home-is-left-alone
  (let [a (upsert! home)
        b (upsert! (assoc home :source-id "R2" :mls nil :address {:line "9 Oak Ave" :zip "80134"}
                          :location [-104.9 39.9] :photos [(photo "r1" 0) (photo "new" 1)]))]
    (is (= 2 (count (photos a))))
    (is (= ["new"] (map :source_url (photos b))))))

(deftest concurrent-upserts-of-one-home-make-one-property
  (let [listings (cons home (for [i (range 5)] (assoc other :source-id (str "F" i) :photos [(photo (str "f" i) 0)])))
        results (mapv deref (mapv #(future (upsert! %)) listings))]
    (is (= 1 (count (set (map :property-id results)))))
    (is (= 1 (count (filter :created? results))))
    (is (= 6 (count (:sources (property (first results))))))
    (is (= 7 (count (photos (first results)))))))

(deftest repeated-photo-in-one-listing-is-stored-once
  (let [r (upsert! (assoc home :photos [(photo "r1" 0) (photo "r1" 1) (photo "r2" 2)]))]
    (is (= ["r1" "r2"] (map :source_url (photos r))))))

(deftest comparable-categories-follow-the-photos
  (let [rooms (fn [r] (:comparable_categories (property r)))
        r (upsert! (assoc home :photos [(photo "r1" 0 "living_room") (photo "r2" 1 "kitchen") (photo "r3" 2 "kitchen")
                                        (photo "r4" 3 "bedroom") (photo "r5" 4 "front")]))]
    (is (= ["kitchen" "living_room"] (rooms r)) "each once, in order, and only what the tags decide")
    (upsert! (assoc home :photos [(photo "r1" 0 "living_room")]))
    (is (= ["living_room"] (rooms r)) "a dropped photo's room goes")
    (upsert! (assoc home :photos [(photo "r1" 0 "home_office") (photo "r2" 1 "kitchen")]))
    (is (= ["kitchen" "office"] (rooms r)) "a photo tagged anew counts as its new room, a returning one counts again")
    (upsert! (assoc other :photos [(photo "f1" 0 "dining_room")]))
    (is (= ["dining_room" "kitchen" "office"] (rooms r)) "another listing's photos count too")
    (is (= (rooms r) (:comparable_categories (first (store/find-pool (tu/store) {:center (:location home) :radius_km 1.0} 3))))
        "and the pool finds the home")))

(deftest refreshing-comparable-categories-only-writes-what-changed
  (let [r (upsert! home)
        id (:property-id r)]
    (is (= :same (store/refresh-comparable! (tu/store) id)))
    (client/update! (tu/store) (k/property id) {:set {:comparable_categories []}})
    (let [before (property r)]
      (is (= :updated (store/refresh-comparable! (tu/store) id)))
      (is (= (assoc before :comparable_categories ["kitchen"]) (property r)) "nothing else changes"))
    (is (= :gone (store/refresh-comparable! (tu/store) "nope")))
    (is (nil? (store/property-by-id (tu/store) "nope")) "no home is created")))

(deftest the-most-photos-allowed-fit-in-one-transaction
  (let [many (assoc home :photos (mapv #(photo (str "p" %) %) (range 60)))
        others (assoc home :photos (mapv #(photo (str "q" %) %) (range 60)))
        opts {:max-photos store/max-photos-per-listing}]
    (is (= store/max-photos-per-listing (count (:new-photo-ids (upsert! many opts)))))
    (testing "even when a listing swaps every photo for new ones"
      (let [r (upsert! others opts)]
        (is (= store/max-photos-per-listing (count (:new-photo-ids r)) (count (:removed-photo-ids r))))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"At most 30" (upsert! many {:max-photos 31})))))

(defn- queued
  "Photo ids waiting for a download, as the iteration 3 worker finds them."
  []
  (set (map :id (client/query (tu/store) (k/photo-status-pk "pending_download") {:index "GSI3"}))))

(deftest a-dropped-photo-is-removed-and-comes-back-intact
  (let [r (upsert! home)
        [r1 r2] (map :id (photos r))]
    (is (= #{r1 r2} (queued)))
    (let [again (upsert! (assoc home :photos [(photo "r1" 0 "kitchen")]))]
      (is (= [r2] (:removed-photo-ids again)))
      (is (= ["r1"] (map :source_url (photos r))) "hidden from the photos of the home")
      (is (= #{r1} (queued)) "and from the work queue")
      (is (some? (:removed_at (store/photo-by-id (tu/store) r2))) "but kept"))
    (let [back (upsert! home)]
      (is (= [] (:new-photo-ids back)) "a returning photo isn't new")
      (is (= ["r1" "r2"] (map :source_url (photos r))))
      (is (= #{r1 r2} (queued)))
      (is (nil? (:removed_at (store/photo-by-id (tu/store) r2)))))))

(deftest a-changed-listing-stays-under-the-photo-cap
  (let [r (upsert! home {:max-photos 2})]
    (upsert! (update home :photos conj (photo "r3" 2 "kitchen")) {:max-photos 2})
    (is (= ["r1" "r2"] (map :source_url (photos r))))
    (upsert! (assoc home :photos [(photo "r1" 0) (photo "r3" 1)]) {:max-photos 2})
    (is (= ["r1" "r3"] (map :source_url (photos r))) "a dropped photo's place goes to a new one")
    (is (= 3 (count (store/property-photos (tu/store) (:property-id r) {:with-removed? true}))))))

(deftest the-source-listing-keeps-what-the-crawler-compares
  (upsert! (assoc home :version "2026-12-17T18:10:37Z"))
  (is (= {:source-id "R1" :status "active" :price 500000 :version "2026-12-17T18:10:37Z"}
         (-> (store/source-listings (tu/store) "realtor" ["R1" "nope"])
             (get "R1") :raw (select-keys [:source-id :status :price :version])))))

(deftest source-listings-are-read-in-batches
  (let [ids (mapv #(str "R" %) (range 120))]
    (run! #(upsert! (assoc home :source-id % :mls nil :location nil :photos []
                           :address {:line (str % " Main St") :zip "80134"}))
          ids)
    (let [found (store/source-listings (tu/store) "realtor" (conj ids "missing"))]
      (is (= (set ids) (set (keys found))))
      (is (every? :property_id (vals found))))))

(deftest touching-a-property-only-moves-last-seen
  (let [r (upsert! home {:now (java.time.Instant/parse "2026-01-01T00:00:00Z")})
        before (property r)
        touched (store/touch-property! (tu/store) (:property-id r) (java.time.Instant/parse "2026-01-05T00:00:00Z"))]
    (is (= "2026-01-05T00:00:00.000000Z" (:last_seen touched) (:last_seen (property r))))
    (is (= (dissoc before :last_seen) (dissoc (property r) :last_seen)))
    (is (nil? (store/touch-property! (tu/store) "nope" (java.time.Instant/now))) "no home is created")
    (is (nil? (store/property-by-id (tu/store) "nope")))))

(deftest an-off-market-home-comes-back-through-another-source
  (let [r (upsert! home)]
    (client/update! (tu/store) (k/property (:property-id r)) {:set {:status "off_market"}})
    (upsert! other)
    (is (= "active" (:status (property r))))
    (is (= 500000 (:price (property r))) "realtor's fields still win")))

(deftest photo-by-id-finds-it-without-its-property
  (let [r (upsert! home)
        id (first (:new-photo-ids r))]
    (is (= (:property-id r) (:property_id (store/photo-by-id (tu/store) id))))
    (is (nil? (store/photo-by-id (tu/store) "nope")))))

(deftest real-realtor-listings-are-idempotent
  (let [src (realtor/create {:config {:crawl {:page-size 20}}
                             :fixture (.getPath (io/resource "fixtures/realtor-parker.json"))})
        listings (p/listings src (:entries (p/inventory-page src [0 0 1 1] nil)))
        first-run (mapv #(upsert! % {:max-photos 5}) listings)
        second-run (mapv #(upsert! % {:max-photos 5}) listings)]
    (is (pos? (count listings)))
    (is (every? :created? first-run))
    (is (every? #(<= 1 (count (:new-photo-ids %)) 5) first-run))
    (is (not-any? :created? second-run))
    (is (every? (comp empty? :new-photo-ids) second-run))))
