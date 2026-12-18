(ns photochem.merge-test
  (:require [clojure.test :refer [deftest is]]
            [photochem.merge :as merge]))

(defn ph [i labels] {:url (str "u" i) :position i :source-labels labels})

(deftest select-photos-keeps-a-front-exterior
  (let [photos (concat [(ph 0 ["house_view" "front"]) (ph 1 ["yard"])]
                       (for [i (range 2 20)] (ph i ["kitchen"])))
        picked (merge/select-photos photos 5)]
    (is (= 5 (count picked)))
    (is (= "u0" (:url (first picked))) "front exterior kept for the results reveal")
    (is (= ["kitchen"] (:source-labels (second picked))))
    (is (apply < (map :position picked)))))

(deftest select-photos-without-limit
  (is (= 3 (count (merge/select-photos [(ph 0 []) (ph 1 []) (ph 2 [])] nil)))))

(deftest address-normalization
  (is (= "123 n main st unit 4|80134"
         (merge/normalize-address {:line "123 North Main Street, Apt 4" :zip "80134"}))))

(deftest an-off-market-home-takes-the-status-of-any-source
  (let [existing {:status "off_market" :price 1 :sources [{:source "realtor"}]}
        redfin {:source "redfin" :status "active" :price 2 :address {:line "1 A St"}}]
    (is (= "active" (:status (merge/fields-to-set existing redfin))))
    (is (not (contains? (merge/fields-to-set existing redfin) :price)) "other fields still follow precedence")
    (is (not (contains? (merge/fields-to-set (assoc existing :status "active") redfin) :status)))))

;; ---------------------------------------------------------------- photos of a re-crawled listing

(defn stored [i & [m]]
  (merge {:id (str "id" i) :source "realtor" :source_id "R1" :source_url (str "u" i) :position i :source_labels []} m))

(defn changes [existing photos & [opts]]
  (let [r (merge/photo-changes existing {:source "realtor" :source-id "R1" :photos photos} (merge {:max-photos 3} opts))]
    {:update (mapv (comp :id first) (:update r))
     :restore (mapv (comp :id first) (:restore r))
     :remove (mapv :id (:remove r))
     :add (mapv :url (:add r))}))

(deftest unchanged-photos-need-no-writes
  (is (= {:update [] :restore [] :remove [] :add []}
         (changes [(stored 0) (stored 1)] [(ph 0 []) (ph 1 [])]))))

(deftest a-new-listing-gets-its-photos-up-to-the-cap
  (is (= {:update [] :restore [] :remove [] :add ["u0" "u1" "u2"]}
         (changes [] (for [i (range 5)] (ph i [])))))
  (is (= ["u0" "u3" "u4"] (:add (changes [] [(ph 0 ["house_view" "front"]) (ph 1 []) (ph 2 [])
                                             (ph 3 ["kitchen"]) (ph 4 ["kitchen"])])))
      "interiors preferred, as select-photos does"))

(deftest moved-and-relabelled-photos-are-updated
  (let [r (merge/photo-changes [(stored 0) (stored 1)] {:source "realtor" :source-id "R1" :photos [(assoc (ph 1 ["kitchen"]) :position 0) (assoc (ph 0 []) :position 1)]}
                               {:max-photos 3})]
    (is (= {"id0" {:position 1 :source_labels [] :title nil}
            "id1" {:position 0 :source_labels ["kitchen"] :title nil}}
           (into {} (map (fn [[p fields]] [(:id p) fields])) (:update r))))))

(deftest dropped-photos-are-removed-and-new-ones-fill-the-room-left
  (is (= {:update [] :restore [] :remove ["id1"] :add ["u7"]}
         (changes [(stored 0) (stored 1) (stored 2)] [(ph 0 []) (ph 2 []) (ph 7 []) (ph 8 [])]))))

(deftest new-photos-never-push-the-listing-over-the-cap
  (is (= {:update [] :restore [] :remove [] :add []}
         (changes [(stored 0) (stored 1) (stored 2)] [(ph 0 []) (ph 1 []) (ph 2 []) (ph 9 ["kitchen"])]))))

(deftest a-returning-photo-is-restored-rather-than-added-again
  (is (= {:update [] :restore ["id1"] :remove [] :add []}
         (changes [(stored 0) (stored 1 {:removed_at "t"})] [(ph 0 []) (ph 1 [])]))))

(deftest removed-photos-leave-room
  (is (= {:update [] :restore [] :remove [] :add ["u5" "u6"]}
         (changes [(stored 0) (stored 1 {:removed_at "t"}) (stored 2 {:removed_at "t"})]
                  [(ph 0 []) (ph 5 []) (ph 6 [])]))))

(deftest other-sources-photos-count-toward-the-cap
  (let [redfin (stored 8 {:source "redfin" :source_url "f8"})]
    (is (= ["u0" "u1"] (:add (changes [redfin] [(ph 0 []) (ph 1 []) (ph 2 [])]))))
    (is (= ["u0" "u1" "u2"] (:add (changes [(assoc redfin :removed_at "t")] [(ph 0 []) (ph 1 []) (ph 2 [])])))
        "unless they were removed")
    (is (= [] (:remove (changes [redfin] []))) "and they're never removed by this source")))

(deftest another-listing-of-the-same-source-keeps-its-photos
  (let [other (stored 8 {:source_id "R2" :source_url "u8"})]
    (is (= {:update [] :restore [] :remove [] :add ["u0" "u1"]}
           (changes [other] [(ph 0 []) (ph 1 []) (ph 2 [])])))))

(deftest photos-owned-by-another-home-are-skipped
  (is (= ["u1" "u2"] (:add (changes [] [(ph 0 []) (ph 1 []) (ph 2 [])] {:guarded #{"u0"}})))))

(deftest repeated-urls-count-once
  (is (= ["u0"] (:add (changes [] [(ph 0 []) (assoc (ph 1 []) :url "u0")])))))
