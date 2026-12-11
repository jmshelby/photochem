(ns photochem.discover.pairing
  "Chooses the next comparison: which two houses, which room category, which photos.
   Pure functions over session state so they can be simulated and tested."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [photochem.discover.ranking :as ranking]))

(defn weighted-pick
  "rng: java.util.Random. items: seq of [item weight]."
  [^java.util.Random rng items]
  (let [items (filter (comp pos? second) items)
        total (reduce + (map second items))]
    (when (pos? total)
      (loop [[[x w] & more] items r (* total (.nextDouble rng))]
        (if (or (nil? more) (< r w)) x (recur more (- r w)))))))

(defn base-category [k] (first (str/split (str k) #":")))

(defn- pair-key [a b] (if (neg? (compare a b)) [a b] [b a]))

(def top-k 8)

(defn contenders
  "The top-k houses by an optimistic bound (mu + sigma) — where extra comparisons matter
   most. Using the bound keeps a favorite that lost a noisy early choice in contention."
  [ratings pids]
  (set (take top-k (sort-by #(let [{:keys [mu sigma]} (get ratings % ranking/initial)] (- (+ mu sigma))) pids))))

(defn choose-pair
  "state: {:ratings {pid rating} :categories {pid #{compare-key}} :recent [{:a :b :key}] (newest last)
           :target n}
   Returns {:a pid :b pid :key compare-key} or nil when no valid pair exists."
  [^java.util.Random rng {:keys [ratings categories recent target]}]
  (let [pids (vec (keys categories))
        r #(get ratings % ranking/initial)
        recent-pairs (set (map #(pair-key (:a %) (:b %)) (take-last 8 recent)))
        recent-keys (map :key (take-last 4 recent))
        recent-bases (frequencies (map base-category recent-keys))
        contenders (contenders ratings (keys categories))
        baseline-done? (every? #(>= (:n (r %)) target) pids)
        a-weight (fn [pid] (let [{:keys [sigma n]} (r pid)]
                             (+ 0.02 (* sigma (/ 1.0 (+ 1.0 n)))
                                (if (< n target) 1.0 0.0)
                                ;; refinement: focus on the likely favorites
                                (if (and baseline-done? (contenders pid) (< n (* 3 target))) 1.5 0.0))))
        options-for (fn [a]
                      (for [b pids
                            :when (not= a b)
                            :let [shared (set/intersection (categories a) (categories b))]
                            :when (seq shared)
                            :when (not (recent-pairs (pair-key a b)))]
                        [b shared]))]
    (loop [tries 0 excluded #{}]
      (when (< tries 12)
        (when-let [a (weighted-pick rng (for [p pids :when (not (excluded p))] [p (a-weight p)]))]
          (if-let [opts (seq (options-for a))]
            (let [mu-a (:mu (r a))
                  b (weighted-pick rng (for [[b _] opts]
                                         (let [{:keys [mu sigma n]} (r b)
                                               d (- mu mu-a)]
                                           [b (+ 0.05 (* (Math/exp (- (* d d))) (+ sigma 0.2))
                                                 (if (< n target) 0.5 0.0))])))
                  shared (get (into {} opts) b)
                  key (weighted-pick rng (for [k shared]
                                           [k (/ 1.0 (+ 1.0 (* 3 (get recent-bases (base-category k) 0))))]))]
              {:a a :b b :key key})
            (recur (inc tries) (conj excluded a))))))))

(defn done?
  "Every house reached the target number of comparisons, or the cap was hit."
  [{:keys [ratings categories target]} comparisons max-comparisons]
  (let [n-of #(:n (get ratings % ranking/initial))
        pids (keys categories)]
    (or (>= comparisons max-comparisons)
        (and (every? #(>= (n-of %) target) pids)
             (every? #(>= (n-of %) (* 2 target)) (contenders ratings pids))))))

(defn progress [{:keys [ratings categories target]}]
  (let [n (count categories)]
    (if (zero? n) 1.0
        (let [n-of #(:n (get ratings % ranking/initial))
              base (reduce + (for [p (keys categories)] (min target (n-of p))))
              tops (contenders ratings (keys categories))
              extra (reduce + (for [p tops] (min target (max 0 (- (n-of p) target)))))]
          (/ (+ base extra) (double (+ (* n target) (* (count tops) target))))))))
