(ns photochem.ui.events-test
  (:require [cljs.test :refer [deftest is]]
            [photochem.ui.events :as ev]))

(deftest hash-routing
  (is (= {:page :home} (ev/parse-hash "")))
  (is (= {:page :new} (ev/parse-hash "#/new")))
  (is (= {:page :compare :id "abc"} (ev/parse-hash "#/s/abc")))
  (is (= {:page :results :id "abc"} (ev/parse-hash "#/s/abc/results"))))

(deftest preview-url-encodes-filters
  (let [u (ev/preview-url {:center [-104.9 39.7] :radius_km 10 :beds_min 3 :property_types ["condos" "townhomes"]})]
    (is (re-find #"lng=-104.9" u))
    (is (re-find #"beds_min=3" u))
    (is (re-find #"property_types=condos%2Ctownhomes" u))
    (is (not (re-find #"price_min" u)))))
