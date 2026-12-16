(ns photochem.discover-sim-test
  "Simulated users with a hidden preference: the ranking should recover their favorite."
  (:require [clojure.test :refer [deftest is testing]]
            [photochem.discover.pairing :as pairing]
            [photochem.discover.ranking :as ranking])
  (:import (java.util Random)))

(def keys-pool ["kitchen" "bathroom:primary" "bedroom:primary" "living_room" "dining_room" "basement" "bedroom:secondary"])

(defn seeded-shuffle [^Random rng coll]
  (let [al (java.util.ArrayList. ^java.util.Collection coll)]
    (java.util.Collections/shuffle al rng)
    (vec al)))

(defn simulate [seed n-houses noise target]
  (let [rng (Random. seed)
        pids (mapv #(str "h" %) (range n-houses))
        quality (zipmap pids (repeatedly #(.nextGaussian rng)))
        categories (into {} (for [p pids]
                              [p (set (take (+ 3 (.nextInt rng 4)) (seeded-shuffle rng keys-pool)))]))]
    (loop [state {:ratings {} :categories categories :recent [] :target target}
           results []
           invariant-ok true]
      (if (pairing/done? state (count results) 400)
        (let [bt (ranking/bradley-terry pids results)
              ranked (sort-by (comp - bt) pids)
              best (apply max-key quality pids)]
          {:top1 (= best (first ranked))
           :top3 (some #{best} (take 3 ranked))
           :n (count results)
           :invariant-ok invariant-ok})
        (let [{:keys [a b key] :as pair} (pairing/choose-pair rng state)
              ok (and pair (not= a b) (contains? (categories a) key) (contains? (categories b) key))
              a-wins? (if (< (.nextDouble rng) noise)
                        (.nextBoolean rng)
                        (> (quality a) (quality b)))
              [w l] (if a-wins? [a b] [b a])]
          (if-not pair
            {:top1 false :top3 false :n (count results) :invariant-ok false}
            (recur (-> state
                       (update :ratings ranking/update-pair w l)
                       (update :recent conj pair))
                   (conj results [w l])
                   (and invariant-ok ok))))))))

(deftest simulated-users-find-their-favorite
  (let [runs (mapv #(simulate % 30 0.15 5) (range 20))]
    (testing "pairs are always two different houses sharing the chosen room category"
      (is (every? :invariant-ok runs)))
    (testing "converges in a reasonable number of comparisons (~5 per house)"
      (is (every? #(<= (:n %) 200) runs) (pr-str (map :n runs))))
    (testing "favorite recovered"
      (is (>= (count (filter :top3 runs)) 15) (str "top3 hits " (count (filter :top3 runs))))
      (is (>= (count (filter :top1 runs)) 10) (str "top1 hits " (count (filter :top1 runs)))))))

(deftest bradley-terry-basics
  (let [s (ranking/bradley-terry ["a" "b" "c"] [["a" "b"] ["a" "c"] ["b" "c"] ["a" "b"]])]
    (is (> (s "a") (s "b") (s "c")))
    (is (= {"a" 100 "b" 50 "c" 0} (update-vals (ranking/scores-0-100 {"a" 1.0 "b" 0.0 "c" -1.0}) long)))))
