(ns photochem.realtor-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [photochem.crawl.http :as http]
            [photochem.sources.protocol :as p]
            [photochem.sources.realtor :as r]
            [photochem.util :as u]))

(def fixture (.getPath (io/resource "fixtures/realtor-parker.json")))

(defn- fixture-source [] (r/create {:config {:crawl {:page-size 5}} :fixture fixture}))

(deftest fixture-pages-and-listings
  (let [src (fixture-source)
        pages (take-while some? (iterate (fn [{:keys [next]}] (when next (p/inventory-page src [0 0 1 1] next)))
                                         (p/inventory-page src [0 0 1 1] nil)))
        entries (vec (mapcat :entries pages))
        ls (p/listings src entries)]
    (is (= 12 (:total (first pages))))
    (is (= 3 (count pages)) "5 + 5 + 2")
    (is (every? p/valid-entry? entries) (pr-str (remove p/valid-entry? entries)))
    (testing "all listings satisfy the NormalizedListing schema"
      (is (pos? (count ls)))
      (is (every? p/valid-listing? ls) (pr-str (map p/explain-listing (remove p/valid-listing? ls)))))
    (testing "photos keep realtor tags and positions"
      (let [ph (mapcat :photos ls)]
        (is (every? #(re-find #"rdcpix\.com" (:url %)) ph))
        (is (some #(seq (:source-labels %)) ph))
        (is (every? (fn [l] (= (range (count (:photos l))) (map :position (:photos l)))) ls))))
    (testing "an entry's version is the listing's"
      (let [by-id (into {} (map (juxt :source-id :version)) ls)]
        (is (every? (fn [e] (or (nil? (by-id (:source-id e))) (= (:version e) (by-id (:source-id e))))) entries))
        (is (every? :version ls))))))

(deftest entries-skip-homes-never-stored
  (let [r {:property_id 1 :list_price 10 :last_update_date "2026-12-01T00:00:00Z" :photo_count 3
           :description {:type "single_family"} :location {:address {:coordinate {:lon -1 :lat 2}}}}]
    (is (= {:source-id "1" :version "2026-12-01T00:00:00Z" :price 10 :status "active" :location [-1.0 2.0]} (r/entry r)))
    (is (nil? (r/entry (assoc-in r [:description :type] "land"))))
    (is (nil? (r/entry (assoc r :photo_count 0))))
    (is (nil? (r/entry (assoc r :photo_count nil))) "realtor sends null for homes without photos")))

(defn- live-source [responses]
  (let [requests (atom [])
        src (r/->RealtorSource :http 2 10000 nil)]
    [src requests
     (fn [_http {:keys [body]}]
       (swap! requests conj (:query (u/<-json body)))
       {:status 200 :body (u/->json (nth responses (dec (count @requests))))})]))

(deftest pages-a-box-by-offset
  (let [result (fn [id] {:property_id id :last_update_date "2026-12-01T00:00:00Z" :photo_count 1
                         :description {:type "single_family"} :location {:address {:coordinate {:lon -1 :lat 2}}}})
        [src requests fake] (live-source [{:data {:s {:total 3 :results [(result "1") (result "2")]}}}
                                          {:data {:s {:total 3 :results [(result "3")]}}}])]
    (with-redefs [http/request fake]
      (let [p1 (p/inventory-page src [-105 39 -104 40] nil)
            p2 (p/inventory-page src [-105 39 -104 40] (:next p1))]
        (is (= [3 2 ["1" "2"]] [(:total p1) (:next p1) (map :source-id (:entries p1))]))
        (is (= [nil ["3"]] [(:next p2) (map :source-id (:entries p2))]))
        (is (str/includes? (first @requests) "boundary: { type: \"Polygon\", coordinates: [[[-105.000000,39.000000],[-104.000000,39.000000],[-104.000000,40.000000],[-105.000000,40.000000],[-105.000000,39.000000]]] }"))
        (is (str/includes? (first @requests) "sort: [{ field: last_update_date, direction: desc }]"))
        (is (str/includes? (second @requests) "offset: 2"))))))

(deftest listings-come-100-at-a-time-newest-per-home
  (let [result (fn [id updated] {:property_id id :last_update_date updated :list_price 1
                                 :description {:type "single_family"}
                                 :location {:address {:coordinate {:lon -1 :lat 2}}}
                                 :photos [{:href (str "https://ap.rdcpix.com/" id updated "s.jpg")}]})
        entries (mapv #(hash-map :source-id (str %)) (range 150))
        [src requests fake] (live-source [{:data {:s {:results [(result "1" "2026-12-01") (result "1" "2026-12-02")
                                                                (result "2" "2026-12-01")
                                                                (assoc-in (result "2" "2026-12-03") [:description :type] "land")]}}}
                                          {:data {:s {:results []}}}])]
    (with-redefs [http/request fake]
      (let [ls (p/listings src entries)]
        (is (= 2 (count @requests)))
        (is (str/includes? (first @requests) "property_id: [\"0\",\"1\","))
        (is (= {"1" "2026-12-02" "2" "2026-12-01"} (into {} (map (juxt :source-id :version)) ls))
            "the newest listing worth storing: a newer one of land is skipped, as in the inventory")))))

(deftest graphql-errors-throw
  (let [[src _ fake] (live-source [{:errors [{:message "nope"}]}])]
    (with-redefs [http/request fake]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nope" (p/inventory-page src [0 0 1 1] nil))))))

(deftest photo-url-sizes
  (let [src (r/create {:config {:crawl {}}})
        u "https://ap.rdcpix.com/abcl-m123s.jpg"]
    (is (= "https://ap.rdcpix.com/abcl-m123od-w480_h360.jpg" (p/photo-url src u :small)))
    (is (= "https://ap.rdcpix.com/abcl-m123rd-w1280_h960.jpg" (p/photo-url src u :large)))))

(deftest status-and-baths
  (let [l (r/normalize {:property_id 1 :list_price 10 :flags {:is_pending true}
                        :description {:baths_full 2 :baths_half 1}
                        :location {:address {:line "1 A St" :coordinate {:lon -1 :lat 2}}}
                        :photos [{:href "https://ap.rdcpix.com/xs.jpg" :tags [{:label "kitchen"}]}
                                 {:href "https://ap.rdcpix.com/xs.jpg"}]})]
    (is (= "pending" (:status l)))
    (is (= 2.5 (:baths l)))
    (is (= [-1.0 2.0] (:location l)))
    (is (= 1 (count (:photos l))) "duplicate photo urls are dropped")))
