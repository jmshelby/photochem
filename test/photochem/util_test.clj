(ns photochem.util-test
  (:require [clojure.test :refer [deftest is]]
            [photochem.util :as u]))

(deftest json-roundtrip
  (is (= {:a 1 :b ["x"]} (u/<-json (u/->json {:a 1 :b ["x"]})))))

(deftest parse-helpers
  (is (= 12 (u/parse-long* " 12 ")))
  (is (nil? (u/parse-long* "x")))
  (is (= 1.5 (u/parse-double* "1.5"))))
