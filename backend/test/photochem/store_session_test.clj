(ns ^:integration photochem.store-session-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.store :as store]
            [photochem.test-util :as tu]))

(use-fixtures :once tu/with-store)
(use-fixtures :each tu/empty-table)

(defn- new-session! [& [m]]
  (store/create-session! (tu/store)
                         (merge {:visitor_id "v1" :label "Denver" :pool ["a" "b"] :ratings {} :recent []
                                 :categories {"a" ["kitchen"] "b" ["kitchen"]} :status "in_progress"}
                                m)))

(def pair {:key "kitchen" :left {:property_id "a" :photo_id "pa"} :right {:property_id "b" :photo_id "pb"}})

(defn- session [s] (store/get-session (tu/store) "v1" (:id s)))
(defn- choose! [s c choice & [changes]]
  (store/record-choice! (tu/store) (session s) (:id c) choice (or changes {})))

(deftest session-round-trips-for-its-visitor-only
  (let [s (new-session!)]
    (is (= s (session s)))
    (is (= {:a ["kitchen"] :b ["kitchen"]} (:categories (session s))))
    (is (nil? (store/get-session (tu/store) "someone-else" (:id s))))))

(deftest comparison-is-pending-until-answered
  (let [s (new-session!)
        c (store/add-comparison! (tu/store) (session s) pair)]
    (is (= (:id c) (:pending_comparison_id (session s))))
    (is (= ["pa" "pb"] (:shown_photos (session s))))
    (is (= c (store/pending-comparison (tu/store) (session s))))
    (is (= :recorded (choose! s c "left" {:ratings {"a" 1.5 "b" -1.5}})))
    (let [s' (session s)]
      (is (nil? (:pending_comparison_id s')))
      (is (= 1 (:comparisons s')))
      (is (= 0 (:skips s')))
      (is (= {:a 1.5 :b -1.5} (:ratings s'))))
    (is (= ["left"] (map :choice (store/session-comparisons (tu/store) (:id s)))))))

(deftest skips-are-counted-apart
  (let [s (new-session!)
        c (store/add-comparison! (tu/store) (session s) pair)]
    (choose! s c "skip")
    (is (= {:comparisons 0 :skips 1} (select-keys (session s) [:comparisons :skips])))))

(deftest answering-twice-changes-nothing
  (let [s (new-session!)
        c (store/add-comparison! (tu/store) (session s) pair)]
    (is (= :recorded (choose! s c "left")))
    (let [before (session s)]
      (is (= :duplicate (choose! s c "right" {:ratings {"a" 9}})))
      (is (= before (session s)))
      (is (= ["left"] (map :choice (store/session-comparisons (tu/store) (:id s))))))
    (is (= :not-found (choose! s {:id "nope"} "left")))))

(deftest two-tabs-get-the-same-comparison
  (let [s (session (new-session!))
        cs (mapv deref (mapv (fn [_] (future (store/add-comparison! (tu/store) s pair))) (range 6)))]
    (is (= 1 (count (set (map :id cs)))))
    (is (= 1 (count (store/session-comparisons (tu/store) (:id s)))))
    (is (= 2 (count (:shown_photos (session s)))))))

(deftest comparisons-are-listed-in-the-order-shown
  (let [s (new-session!)
        ids (vec (for [_ (range 5)]
                   (let [c (store/add-comparison! (tu/store) (session s) pair)]
                     (Thread/sleep 2)
                     (choose! s c "left")
                     (:id c))))]
    (is (= ids (map :id (store/session-comparisons (tu/store) (:id s)))))))

(deftest token-leads-to-its-comparison
  (let [s (new-session!)
        c (store/add-comparison! (tu/store) (session s) pair)]
    (is (= c (store/comparison-by-token (tu/store) (:token c))))
    (is (nil? (store/comparison-by-token (tu/store) "nope")))))

(deftest sessions-are-listed-latest-first-without-deleted-ones
  (let [[a b c] (doall (repeatedly 3 #(new-session!)))]
    (new-session! {:visitor_id "v2"})
    (store/update-session! (tu/store) b {:deleted true})
    (store/update-session! (tu/store) a {:label "Renamed"})
    (is (= [(:id a) (:id c)] (map :id (store/list-sessions (tu/store) "v1"))))
    (is (nil? (session b)))
    (testing "updating a session that doesn't exist creates nothing"
      (is (thrown? clojure.lang.ExceptionInfo (store/update-session! (tu/store) (assoc a :id "nope") {:label "x"}))))))

(deftest settings
  (is (nil? (store/get-setting (tu/store) "promoted-classifier")))
  (store/put-setting! (tu/store) "promoted-classifier" {:classifier "stub"})
  (is (= "stub" (:classifier (store/get-setting (tu/store) "promoted-classifier"))))
  (store/delete-setting! (tu/store) "promoted-classifier")
  (is (nil? (store/get-setting (tu/store) "promoted-classifier"))))

(deftest the-queued-comparison-follows-the-pending-one
  (let [s (new-session!)
        a (store/add-comparison! (tu/store) (session s) pair)
        b (store/queue-comparison! (tu/store) (session s) pair)]
    (is (= a (store/pending-comparison (tu/store) (session s))))
    (is (= b (store/queued-comparison (tu/store) (session s))))
    (is (= :not-found (choose! s b "left")) "not before its turn")
    (is (= :recorded (choose! s a "left")))
    (is (= b (store/pending-comparison (tu/store) (session s))))
    (is (nil? (store/queued-comparison (tu/store) (session s))))
    (is (= :recorded (choose! s b "right")))
    (is (nil? (:pending_comparison_id (session s))))
    (is (= {:comparisons 2 :skips 0} (select-keys (session s) [:comparisons :skips])))))

(deftest queueing-races
  (let [s (new-session!)
        a (store/add-comparison! (tu/store) (session s) pair)
        before (session s)
        queued (mapv deref (mapv (fn [_] (future (store/queue-comparison! (tu/store) before pair))) (range 6)))]
    (is (= 1 (count (set (map :id queued)))) "two tabs get the same one")
    (testing "a choice made from a session read before the queueing keeps the queued one"
      (is (= :recorded (store/record-choice! (tu/store) before (:id a) "left" {})))
      (is (= (first queued) (store/pending-comparison (tu/store) (session s)))))
    (testing "nothing is queued behind a comparison that was answered meanwhile"
      (is (nil? (store/queue-comparison! (tu/store) before pair)))
      (is (nil? (:queued_comparison_id (session s)))))))
