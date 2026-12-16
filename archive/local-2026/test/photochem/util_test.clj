(ns photochem.util-test
  (:require [clojure.test :refer [deftest is]]
            [photochem.db :as db]
            [photochem.util :as u])
  (:import (java.time Instant)))

(deftest json-roundtrip
  (is (= {:a 1 :b ["x"]} (u/<-json (u/->json {:a 1 :b ["x"]})))))

(deftest parse-helpers
  (is (= 12 (u/parse-long* " 12 ")))
  (is (nil? (u/parse-long* "x")))
  (is (= 1.5 (u/parse-double* "1.5"))))

(deftest bson-conversion
  (let [t (Instant/parse "2026-01-01T00:00:00Z")
        m {:a {:b [1 :k]} :t t :$set {:x 1}}]
    (is (= {:a {:b [1 "k"]} :t t :$set {:x 1}} (db/<-bson (db/->bson m))))))
