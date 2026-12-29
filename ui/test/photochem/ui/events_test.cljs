(ns photochem.ui.events-test
  (:require [cljs.test :refer [deftest is]]
            [photochem.ui.events :as ev]
            [re-frame.core :as rf]
            [re-frame.db :as rdb]))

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

;; ---------------------------------------------------------------- comparing

(def effects
  "What the handlers asked for, newest last. Nothing is sent or timed for real."
  (atom []))

(doseq [k [:fetch :preload :dispatch-later]]
  (rf/reg-fx k (fn [v] (swap! effects conj [k v]))))

(defn- pair [id & [upcoming]]
  (cond-> {:comparison_id id :left {:img (str id "/left")} :right {:img (str id "/right")}}
    upcoming (assoc :upcoming (pair upcoming))))

(defn- start! [& loaded]
  (reset! rdb/app-db {:route {:page :compare :id "s"}})
  (reset! effects [])
  (rf/dispatch-sync [::ev/next-loaded "s" (apply pair loaded)]))

(defn- saved [] (for [[k {:keys [method url body]}] @effects :when (and (= :fetch k) (= :post method))] [url (:choice body)]))
(defn- shown [] (get-in @rdb/app-db [:compare :comparison_id]))
(defn- chosen [] (:chosen @rdb/app-db))
(defn- url [id] (str "/api/sessions/s/comparisons/" id))

(deftest the-next-pair-is-loaded-early-and-shown-at-once
  (start! "a" "b")
  (is (= ["a/left" "b/left"] (for [[k v] @effects :when (= :preload k)] (get-in v [:left :img]))))
  (rf/dispatch-sync [::ev/choose :left])
  (is (= [[(url "a") "left"]] (saved)))
  (is (= ["a" :left] [(shown) (chosen)]) "the choice is confirmed first")
  (rf/dispatch-sync [::ev/choose :right])
  (is (= 1 (count (saved))) "a double tap changes nothing")
  (rf/dispatch-sync [::ev/advance "a"])
  (is (= ["b" nil] [(shown) (chosen)]) "without waiting for the server")
  (rf/dispatch-sync [::ev/next-loaded "s" (pair "b" "c")])
  (is (= ["b" nil] [(shown) (chosen)]))
  (is (= "c" (get-in @rdb/app-db [:compare :upcoming :comparison_id]))))

(deftest choices-are-saved-one-after-the-other
  (start! "a" "b")
  (rf/dispatch-sync [::ev/choose :left])
  (rf/dispatch-sync [::ev/advance "a"])
  (rf/dispatch-sync [::ev/choose :skip])
  (is (= [[(url "a") "left"]] (saved)) "b waits until a is saved")
  (rf/dispatch-sync [::ev/next-loaded "s" (pair "b" "c")])
  (is (= [[(url "a") "left"] [(url "b") "skip"]] (saved)))
  (rf/dispatch-sync [::ev/advance "b"])
  (is (= ["c" nil] [(shown) (chosen)])))

(deftest without-an-upcoming-pair-the-server-is-waited-for
  (start! "a")
  (rf/dispatch-sync [::ev/choose :left])
  (rf/dispatch-sync [::ev/advance "a"])
  (is (= ["a" :left] [(shown) (chosen)]))
  (rf/dispatch-sync [::ev/next-loaded "s" {:done true}])
  (is (true? (get-in @rdb/app-db [:compare :done])))
  (is (nil? (chosen))))

(deftest finishing-waits-for-the-last-choice
  (start! "a" "b")
  (rf/dispatch-sync [::ev/choose :left])
  (rf/dispatch-sync [::ev/advance "a"])
  (rf/dispatch-sync [::ev/finish "s"])
  (is (= [(url "a")] (map first (saved))))
  (is (:finish-after-saving @rdb/app-db))
  (rf/dispatch-sync [::ev/choose :left])
  (is (nil? (chosen)) "nothing more can be chosen"))

(deftest a-late-answer-doesnt-disturb-another-page
  (start! "a" "b")
  (rf/dispatch-sync [::ev/choose :left])
  (swap! rdb/app-db assoc :route {:page :home})
  (rf/dispatch-sync [::ev/next-loaded "s" (pair "b" "c")])
  (is (nil? (:saving @rdb/app-db)))
  (is (= 1 (count (saved)))))
