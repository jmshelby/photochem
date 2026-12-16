(ns photochem.classify.cli
  "Tooling to iterate on classifiers:
     classify eval --a ID --b realtor-tags|ID [--n 200] [--category c]
     classify reclassify --classifier ID [--category c] [--limit n]
     classify promote ID | classify unpromote
     classify list"
  (:require [clojure.string :as str]
            [clojure.tools.cli :as cli]
            [photochem.classify.pipeline :as pipeline]
            [photochem.classify.registry :as registry]
            [photochem.classify.taxonomy :as tax]
            [photochem.config :as config]
            [photochem.db :as db]
            [photochem.queue :as queue]
            [photochem.system :as system]
            [photochem.util :as u]))

(def options
  [[nil "--a ID" "Classifier under test"]
   [nil "--b ID" "Reference: realtor-tags or another classifier id" :default "realtor-tags"]
   [nil "--n N" "Sample size" :default 200 :parse-fn u/parse-long*]
   [nil "--category CAT" "Restrict to one category (reference category for eval)"]
   [nil "--classifier ID" "Classifier for reclassify"]
   [nil "--limit N" "Max photos for reclassify" :parse-fn u/parse-long*]
   ["-h" "--help"]])

(defn coarse [cat]
  (if (tax/exterior-categories cat) "exterior" cat))

(defn- result-for
  "Stored history result for classifier id, or runs it now (and stores it)."
  [sys classifiers id photo]
  (or (some #(when (= id (:classifier_id %)) %) (:classifications photo))
      (pipeline/run-classifier! sys classifiers id photo)))

(defn reference [sys classifiers b photo]
  (if (= "realtor-tags" b)
    (when-let [{:keys [category]} (tax/tag-category (:source_labels photo))]
      (when-not (= "other" category) {:category category}))
    (:result (result-for sys classifiers b photo))))

(defn eval! [{:keys [mongo] :as sys} classifiers {:keys [a b n category]}]
  (let [candidates (db/aggregate mongo :photos
                                 [{:$match (cond-> {:status {:$in ["downloaded" "classified"]}
                                                    :source_labels {:$exists true :$ne []}})}
                                  {:$sample {:size (* 4 n)}}])
        rows (->> candidates
                  (keep (fn [ph]
                          (let [ref (reference sys classifiers b ph)]
                            (when (and ref (or (nil? category) (= category (:category ref))))
                              [ph ref]))))
                  (take n)
                  (map (fn [[ph ref]]
                         (let [{:keys [result ms]} (result-for sys classifiers a ph)]
                           {:photo (:_id ph) :ref (:category ref) :ref-subtype (:subtype ref)
                            :got (:category result) :subtype (:subtype result) :ms ms
                            :agree (= (coarse (:category ref)) (coarse (:category result)))})))
                  vec)
        by-cat (group-by :ref rows)]
    (println (format "\nEval %s vs %s — %d photos" a b (count rows)))
    (println (format "%-20s %5s %7s  %s" "reference" "n" "agree" "most common disagreements"))
    (doseq [[cat rs] (sort-by (comp - count val) by-cat)]
      (let [agree (count (filter :agree rs))
            confusions (->> (remove :agree rs) (map :got) frequencies (sort-by (comp - val)) (take 3))]
        (println (format "%-20s %5d %6.1f%%  %s" cat (count rs) (* 100.0 (/ agree (count rs)))
                         (str/join ", " (map (fn [[k v]] (str k "×" v)) confusions))))))
    (let [agree (count (filter :agree rows))
          times (keep :ms rows)]
      (println (format "\nOverall agreement: %.1f%%   avg latency: %s ms"
                       (if (seq rows) (* 100.0 (/ agree (count rows))) 0.0)
                       (if (seq times) (long (/ (reduce + times) (count times))) "-")))
      (println "Subtypes from" a ":" (frequencies (keep #(when (not= "none" (:subtype %)) [(:got %) (:subtype %)]) rows)))
      {:n (count rows) :agreement (when (seq rows) (/ agree (double (count rows))))})))

(defn reclassify! [{:keys [mongo queue config]} {:keys [classifier category limit]}]
  (let [ccfg (pipeline/effective-config (:classify config) mongo)
        lane (get (:lanes ccfg) classifier "vlm")
        photos (db/find-many mongo :photos (cond-> {:status "classified"}
                                             category (assoc :classification.category category))
                             {:projection {:_id 1} :limit (or limit 100000)})]
    (doseq [{:keys [_id]} photos]
      (queue/publish! queue (queue/classify-queue lane) {:photo_id _id :classifier classifier}))
    (println "Enqueued" (count photos) "photos for" classifier "on lane" lane)))

(defn run [[cmd & args]]
  (let [{:keys [options arguments summary errors]} (cli/parse-opts args options)
        cfg (config/load-config)]
    (cond
      (or (nil? cmd) (:help options)) (do (println (:doc (meta (find-ns 'photochem.classify.cli))) "\n" summary) 0)
      errors (do (run! println errors) 2)
      :else
      (system/with-system [sys (system/start cfg #{:mongo :queue})]
        (let [classifiers (registry/create-all (:classify cfg))]
          (case cmd
            "eval" (do (when-not (:a options) (throw (ex-info "--a is required" {})))
                       (eval! sys classifiers options) 0)
            "reclassify" (do (when-not (:classifier options) (throw (ex-info "--classifier is required" {})))
                             (reclassify! sys options) 0)
            "promote" (let [id (first arguments)]
                        (when-not (get-in cfg [:classify :classifiers id])
                          (throw (ex-info (str "Unknown classifier " id) {})))
                        (let [prev (pipeline/promoted (:mongo sys))]
                          (db/update-one! (:mongo sys) :settings {:_id "promoted-classifier"}
                                          {:$set {:classifier id :at (u/now)}} {:upsert? true})
                          (println "Promoted" id "— re-selected active results for"
                                   (pipeline/reactivate-all! (:mongo sys) (:classify cfg) (remove nil? [id prev]))
                                   "photos. Photos without its results yet: run reclassify --classifier" id))
                        0)
            "unpromote" (let [prev (pipeline/promoted (:mongo sys))]
                          (db/delete-many! (:mongo sys) :settings {:_id "promoted-classifier"})
                          (println "Back to config pipeline — re-selected"
                                   (if prev (pipeline/reactivate-all! (:mongo sys) (:classify cfg) [prev]) 0)
                                   "photos")
                          0)
            "list" (do (println "Configured classifiers:" (keys (get-in cfg [:classify :classifiers])))
                       (println "Effective pipeline:" (pipeline/effective-pipeline (:classify cfg) (:mongo sys)))
                       0)
            (do (println "Unknown command" cmd) 2)))))))
