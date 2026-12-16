(ns photochem.discover.ranking
  "Turning pairwise preferences into a ranking.
   - Online: a small Glicko-style update (mu, sigma) after every choice; drives pair selection.
   - Final: a regularized Bradley-Terry fit (MM algorithm) over all choices for the ranking.")

(def initial {:mu 0.0 :sigma 1.0 :n 0 :w 0 :l 0})

(defn expected [mu-a mu-b] (/ 1.0 (+ 1.0 (Math/exp (- mu-b mu-a)))))

(defn update-pair
  "ratings: {pid rating}. Returns ratings after winner beat loser."
  [ratings winner loser]
  (let [a (get ratings winner initial)
        b (get ratings loser initial)
        p (expected (:mu a) (:mu b))
        k 0.8
        surprise (- 1.0 p)]
    (assoc ratings
           winner (-> a
                      (update :mu + (* k (:sigma a) (:sigma a) surprise))
                      (update :sigma #(max 0.25 (* % 0.9)))
                      (update :n inc) (update :w inc))
           loser (-> b
                     (update :mu - (* k (:sigma b) (:sigma b) surprise))
                     (update :sigma #(max 0.25 (* % 0.9)))
                     (update :n inc) (update :l inc)))))

(defn bradley-terry
  "results: seq of [winner loser]. ids: all items. Returns {id strength} (log scale, mean 0).
   A prior of `prior` virtual wins and losses against an average item keeps sparse data sane."
  [ids results & {:keys [iterations prior] :or {iterations 200 prior 0.5}}]
  (let [ids (vec ids)
        wins (frequencies (map first results))
        games (reduce (fn [m [w l]]
                        (-> m (update-in [w l] (fnil inc 0)) (update-in [l w] (fnil inc 0))))
                      {} results)
        step (fn [p]
               (into {}
                     (for [i ids]
                       (let [pi (p i)
                             denom (+ (/ (* 2 prior) (+ pi 1.0))
                                      (reduce-kv (fn [acc j nij] (+ acc (/ nij (+ pi (p j)))))
                                                 0.0 (get games i {})))
                             num (+ (get wins i 0) prior)]
                         [i (/ num denom)]))))
        p (nth (iterate step (zipmap ids (repeat 1.0))) iterations)
        logs (update-vals p #(Math/log %))
        mean (/ (reduce + (vals logs)) (max 1 (count logs)))]
    (update-vals logs #(- % mean))))

(defn scores-0-100
  "Maps log strengths onto 0..100 for display."
  [strengths]
  (if (empty? strengths)
    {}
    (let [lo (apply min (vals strengths)) hi (apply max (vals strengths))
          span (max 1e-9 (- hi lo))]
      (update-vals strengths #(Math/round (* 100.0 (/ (- % lo) span)))))))
