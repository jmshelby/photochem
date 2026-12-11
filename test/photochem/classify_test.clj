(ns ^:integration photochem.classify-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.classify.pipeline :as pipeline]
            [photochem.classify.registry :as registry]
            [photochem.db :as db]
            [photochem.photos.store :as store]
            [photochem.test-util :as tu])
  (:import (java.awt.image BufferedImage)
           (java.io ByteArrayOutputStream)
           (javax.imageio ImageIO)))

(use-fixtures :each (tu/with-test-system #{:mongo}))

(defn jpeg []
  (let [b (ByteArrayOutputStream.)]
    (ImageIO/write (BufferedImage. 32 24 BufferedImage/TYPE_INT_RGB) "jpg" b)
    (.toByteArray b)))

(defn add-photo! [id labels pos]
  (let [rel (store/save! (get-in (tu/cfg) [:photos :dir]) (str "aa" id) (jpeg))]
    (db/insert-one! (tu/mongo) :photos {:_id id :property_id "h1" :status "downloaded" :path rel
                                        :position pos :source_labels labels})))

(deftest pipeline-history-and-comparable-categories
  (db/insert-one! (tu/mongo) :properties {:_id "h1" :comparable_categories []})
  (add-photo! "k" ["kitchen"] 3)
  (add-photo! "b" ["bedroom"] 5)
  (add-photo! "x" ["house_view" "yard"] 0)
  (add-photo! "o" ["other_interiors"] 9)
  (let [classifiers (registry/create-all (:classify (tu/cfg)))]
    (doseq [id ["k" "b" "x" "o"]]
      (is (= :classified (pipeline/classify-photo! tu/*sys* classifiers {:photo_id id}))))
    (testing "tag decides kitchen; stub handles bedroom subtype"
      (is (= "source-tags" (get-in (db/find-by-id (tu/mongo) :photos "k") [:classification :classifier_id])))
      (let [b (:classification (db/find-by-id (tu/mongo) :photos "b"))]
        (is (= "stub" (:classifier_id b)))
        (is (= "bedroom:primary" (:compare_key b)))))
    (testing "exterior photos are never comparable"
      (is (false? (get-in (db/find-by-id (tu/mongo) :photos "x") [:classification :comparable]))))
    (testing "property comparable categories are maintained"
      (let [cats (set (:comparable_categories (db/find-by-id (tu/mongo) :properties "h1")))]
        (is (contains? cats "kitchen"))
        (is (contains? cats "bedroom:primary"))
        (is (not-any? #{"exterior_front" "exterior_back_yard"} cats))))
    (testing "idempotent; reclassify with another classifier keeps history"
      (is (= :skipped (pipeline/classify-photo! tu/*sys* classifiers {:photo_id "k"})))
      (pipeline/classify-photo! tu/*sys* classifiers {:photo_id "k" :classifier "stub"})
      (let [k (db/find-by-id (tu/mongo) :photos "k")]
        (is (= #{"source-tags" "stub"} (set (map :classifier_id (:classifications k)))))
        (is (= "source-tags" (get-in k [:classification :classifier_id])) "pipeline order picks active")))
    (testing "promote swaps the catch-all step"
      (db/insert-one! (tu/mongo) :settings {:_id "promoted-classifier" :classifier "ollama/qwen3.5@room-v1"})
      (is (= "ollama/qwen3.5@room-v1"
             (:classifier (last (pipeline/effective-pipeline (:classify (tu/cfg)) (tu/mongo))))))
      (is (= "vlm" (get-in (pipeline/effective-config (:classify (tu/cfg)) (tu/mongo))
                           [:lanes "ollama/qwen3.5@room-v1"]))))))

(deftest promote-reselects-stored-results-without-model-calls
  (db/insert-one! (tu/mongo) :properties {:_id "h1" :comparable_categories []})
  (add-photo! "b" ["bedroom"] 5)
  (let [classifiers (registry/create-all (:classify (tu/cfg)))
        ccfg (:classify (tu/cfg))
        active #(get-in (db/find-by-id (tu/mongo) :photos "b") [:classification :classifier_id])]
    (pipeline/classify-photo! tu/*sys* classifiers {:photo_id "b"})
    (pipeline/classify-photo! tu/*sys* classifiers {:photo_id "b" :classifier "source-tags"})
    (is (= "stub" (active)) "config pipeline: stub is the catch-all for bedrooms")
    (db/update-one! (tu/mongo) :settings {:_id "promoted-classifier"} {:$set {:classifier "source-tags"}} {:upsert? true})
    (is (= 1 (pipeline/reactivate-all! (tu/mongo) ccfg ["source-tags"])))
    (is (= "source-tags" (active)) "promoted classifier's stored result becomes active")
    (db/delete-many! (tu/mongo) :settings {})
    (pipeline/reactivate-all! (tu/mongo) ccfg ["source-tags"])
    (is (= "stub" (active)) "unpromote rolls back")))
