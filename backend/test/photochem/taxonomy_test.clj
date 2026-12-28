(ns photochem.taxonomy-test
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [photochem.classify.taxonomy :as tax]))

(deftest tag-mapping
  (is (= {:category "kitchen" :decides? true :exterior? false} (tax/tag-category ["kitchen"])))
  (is (= "bedroom" (:category (tax/tag-category ["bedroom"]))))
  (is (false? (:decides? (tax/tag-category ["bedroom"]))))
  (is (:exterior? (tax/tag-category ["house_view" "yard" "front"])))
  (is (nil? (tax/tag-category ["complete" "incomplete"]))))

(deftest interior-tagged
  (is (tax/interior-tagged? ["kitchen"]))
  (is (not (tax/interior-tagged? ["living_room" "water_view"])) "exterior hint wins (safe side)")
  (is (not (tax/interior-tagged? ["floor_plan"]))))

(deftest comparable-category
  (is (= "kitchen" (tax/comparable-category ["kitchen"])))
  (is (= "laundry" (tax/comparable-category ["complete" "utility_room"])) "tags we don't know are skipped")
  (is (nil? (tax/comparable-category ["bedroom"])) "primary or secondary? the tag can't say")
  (is (nil? (tax/comparable-category ["living_room" "water_view"])) "exterior hint wins (safe side)")
  (is (nil? (tax/comparable-category ["front"])))
  (is (nil? (tax/comparable-category ["floor_plan"])))
  (is (nil? (tax/comparable-category [])))
  (is (nil? (tax/comparable-category nil))))

(deftest comparable-excludes-exteriors
  (is (empty? (set/intersection tax/comparable tax/never-compare))))
