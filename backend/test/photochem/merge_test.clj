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
