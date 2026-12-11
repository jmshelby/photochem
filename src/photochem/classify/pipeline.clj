(ns photochem.classify.pipeline
  "Runs the configured classifier chain for a photo, keeps every classifier's result as
   history and derives the active classification used by discovery sessions."
  (:require [clojure.java.io :as io]
            [clojure.tools.logging :as log]
            [hato.client :as hc]
            [photochem.classify.protocol :as p]
            [photochem.classify.route :as route]
            [photochem.classify.taxonomy :as tax]
            [photochem.db :as db]
            [photochem.photos.store :as store]
            [photochem.util :as u]))

;; ------------------------------------------------------------------ pipeline config

(defn promoted [mongo]
  (:classifier (db/find-by-id mongo :settings "promoted-classifier")))

(defn effective-pipeline
  "Config pipeline, with a promoted classifier (if any) replacing the catch-all step."
  [classify-cfg mongo]
  (let [pro (promoted mongo)]
    (cond->> (:pipeline classify-cfg)
      pro (mapv (fn [step] (if (= :always (:when step)) (assoc step :classifier pro) step))))))

(defn effective-config [classify-cfg mongo]
  (let [pl (effective-pipeline classify-cfg mongo)]
    (assoc classify-cfg :pipeline pl
           :lanes (merge (:lanes classify-cfg)
                         (into {} (for [{:keys [classifier]} pl
                                        :when (not (get-in classify-cfg [:lanes classifier]))]
                                    [classifier "vlm"]))))))

;; ------------------------------------------------------------------ inputs

(defn image-bytes
  "Local shared volume first; otherwise fetch from the API (remote worker machines)."
  ^bytes [cfg photo]
  (let [f (some->> (:path photo) (store/file-for (get-in cfg [:photos :dir])))]
    (if (and f (.exists ^java.io.File f))
      (let [bs (byte-array (.length ^java.io.File f))]
        (with-open [in (io/input-stream f)] (.read in bs))
        bs)
      (let [resp (hc/get (str (:internal-api-url cfg) "/internal/photos/" (:_id photo) "/file")
                         {:as :byte-array :throw-exceptions? false :timeout 30000})]
        (if (= 200 (:status resp))
          (:body resp)
          (throw (ex-info "Photo bytes unavailable" {:photo (:_id photo) :status (:status resp)})))))))

(defn context [mongo photo]
  {:position (:position photo)
   :photo-count (db/count-docs mongo :photos {:property_id (:property_id photo)})})

;; ------------------------------------------------------------------ derived fields

(defn compare-key [{:keys [category subtype]}]
  (if (and (#{"bedroom" "bathroom"} category) (#{"primary" "secondary"} subtype))
    (str category ":" subtype)
    category))

(defn comparable? [min-confidence photo {:keys [category exterior has_text confidence]}]
  (and (contains? tax/comparable category)
       (not exterior)
       (not has_text)
       (>= confidence min-confidence)
       ;; safe side: any exterior hint in the source's own tags excludes the photo
       (not (:exterior? (tax/tag-category (:source_labels photo))))))

(defn select-active
  "Active result = first pipeline step that applies to the photo and has a stored result;
   otherwise the most recent result."
  [pipeline photo history]
  (let [by-id (into {} (map (juxt :classifier_id identity)) history)]
    (or (some (fn [step] (when (route/step-applies? step photo) (get by-id (:classifier step)))) pipeline)
        (last (sort-by :at history)))))

;; ------------------------------------------------------------------ persistence

(defn store-result! [mongo photo-id classifier-id result ms]
  (let [entry {:classifier_id classifier-id :result (dissoc result :raw) :raw (:raw result)
               :ms ms :at (u/now)}]
    (db/update-one! mongo :photos {:_id photo-id} {:$pull {:classifications {:classifier_id classifier-id}}})
    (db/update-one! mongo :photos {:_id photo-id} {:$push {:classifications entry}})
    entry))

(defn refresh-property! [mongo property-id]
  (let [keys (db/distinct-values mongo :photos :classification.compare_key
                                 {:property_id property-id :classification.comparable true})]
    (db/update-one! mongo :properties {:_id property-id}
                    {:$set {:comparable_categories (vec (sort (remove nil? keys)))}})))

(declare activate!)

(defn reactivate-all!
  "Re-selects the active result for every photo with a stored result from any of
   classifier-ids (after promote/unpromote). No model calls. Returns the count."
  [mongo classify-cfg classifier-ids]
  (let [ccfg (effective-config classify-cfg mongo)
        ids (map :_id (db/find-many mongo :photos
                                    {:classifications.classifier_id {:$in (vec classifier-ids)}
                                     :status "classified"}
                                    {:projection {:_id 1}}))]
    (doseq [id ids] (activate! mongo ccfg id))
    (count ids)))

(defn activate! [mongo classify-cfg photo-id]
  (let [photo (db/find-by-id mongo :photos photo-id)
        pipeline (:pipeline classify-cfg)
        active (select-active pipeline photo (:classifications photo))]
    (when active
      (let [r (:result active)
            cls (assoc r
                       :classifier_id (:classifier_id active)
                       :compare_key (compare-key r)
                       :comparable (comparable? (:min-confidence classify-cfg 0.55) photo r))]
        (db/update-one! mongo :photos {:_id photo-id} {:$set {:classification cls :status "classified"}})
        (refresh-property! mongo (:property_id photo))
        cls))))

;; ------------------------------------------------------------------ running

(defn run-classifier!
  "Runs one classifier on a photo and stores the result in history. Returns the entry."
  [{:keys [mongo config]} classifiers classifier-id photo]
  (let [c @(or (get classifiers classifier-id)
               (throw (ex-info (str "Classifier not configured: " classifier-id) {})))
        bs (when-not (#{"source-tags"} classifier-id) (image-bytes config photo))
        t0 (System/currentTimeMillis)
        result (p/classify c photo bs (context mongo photo))
        ms (- (System/currentTimeMillis) t0)]
    (when-not (p/valid? result)
      (throw (ex-info "Classifier returned invalid result" {:classifier classifier-id :problems (p/explain result)})))
    (store-result! mongo (:_id photo) classifier-id result ms)))

(defn classify-photo!
  "Main worker entry. opts: {:classifier id} forces a specific classifier (reclassify)."
  [{:keys [mongo config] :as sys} classifiers {:keys [photo_id classifier]}]
  (let [ccfg (effective-config (:classify config) mongo)
        photo (db/find-by-id mongo :photos photo_id)]
    (cond
      (nil? photo) :skipped
      (#{"pending_download" "failed" "duplicate"} (:status photo)) :skipped
      (and (nil? classifier) (= "classified" (:status photo))) :skipped
      :else
      (let [step-id (or classifier (:classifier (route/first-step (:pipeline ccfg) photo)))]
        (if-not step-id
          (do (log/warn "No pipeline step applies to photo" photo_id) :skipped)
          (do (run-classifier! sys classifiers step-id photo)
              (activate! mongo ccfg photo_id)
              :classified))))))
