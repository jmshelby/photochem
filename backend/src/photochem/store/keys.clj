(ns photochem.store.keys
  "Every key layout of the one DynamoDB table. Nothing else builds a key by hand.
   The table and its indexes are defined in resources/table.json, which CDK reads too.

     Property        PROP#<id>             META
     Photo           PROP#<property id>    PHOTO#<id>
     Source listing  SRC#<source>#<id>     META
     Guard           MLS#.. ADDR#.. URL#.. SHA#.. TOKEN#..   GUARD
     Crawl run       RUN#<id>              META
     Crawl state     CRAWL#<region>#<source>   META         (a region's passes, per source)
     Crawl unit      CRAWL#<region>#<source>   UNIT#<path>  (one box of the region's quadtree)
     Crawl lease     LEASE#<source>        META          (who is crawling a source right now)
     Visitor         VIS#<id>              META
     Session         VIS#<visitor id>      SESS#<id>
     Comparison      SESS#<session id>     CMP#<id>      (ids sort by time)
     Setting         SETTING#<name>        META

     GSI1  GEO#<geohash4>     <status>#<price>#<id>   discovery pools
           RUNS               <started_at>#<id>       latest crawl runs
     GSI2  RUN#<run tag>      PROP#<id>               purge by run tag
           PHOTO#<id>         META                    photo by id
     GSI3  PSTATUS#<status>   <updated_at>#<id>       photos that need work
     GSI4  NEAR#<geohash7>    PROP#<id>               the same home from another source"
  (:require [photochem.store.geo :as geo]
            [photochem.util :as u]))

(def pool-precision 4)
(def near-precision 7)

(def meta-sk "META")
(def photo-prefix "PHOTO#")
(def comparison-prefix "CMP#")
(def session-prefix "SESS#")
(def unit-prefix "UNIT#")

;; ------------------------------------------------------------------ primary keys

(defn property-pk [id] (str "PROP#" id))
(defn property [id] {:PK (property-pk id) :SK meta-sk})
(defn photo [property-id id] {:PK (property-pk property-id) :SK (str photo-prefix id)})
(defn source-listing [source source-id] {:PK (str "SRC#" source "#" source-id) :SK meta-sk})
(defn visitor-pk [id] (str "VIS#" id))
(defn session [visitor-id id] {:PK (visitor-pk visitor-id) :SK (str session-prefix id)})
(defn comparison-pk [session-id] (str "SESS#" session-id))
(defn comparison [session-id id] {:PK (comparison-pk session-id) :SK (str comparison-prefix id)})
(defn setting [setting-name] {:PK (str "SETTING#" setting-name) :SK meta-sk})
(defn crawl-pk [region source] (str "CRAWL#" region "#" source))
(defn crawl-state [region source] {:PK (crawl-pk region source) :SK meta-sk})
(defn crawl-unit [region source path] {:PK (crawl-pk region source) :SK (str unit-prefix path)})
(defn lease [source] {:PK (str "LEASE#" source) :SK meta-sk})
(defn run [id] {:PK (str "RUN#" id) :SK meta-sk})

(defn- guard [prefix v] {:PK (str prefix "#" v) :SK "GUARD"})
(defn mls-guard [mls-key] (guard "MLS" mls-key))
(defn address-guard [normalized] (guard "ADDR" normalized))
(defn url-guard [^String url] (guard "URL" (u/sha256-hex (.getBytes url "UTF-8"))))
(defn token-guard [token] (guard "TOKEN" token))

;; ------------------------------------------------------------------ index keys

(defn pool-pk [cell] (str "GEO#" cell))
(defn pool-sk [status price] (format "%s#%010d" status (long (or price 0))))
(defn run-tag-pk [tag] (str "RUN#" tag))
(defn photo-id-pk [id] (str "PHOTO#" id))
(defn photo-status-pk [status] (str "PSTATUS#" status))
(defn near-pk [cell] (str "NEAR#" cell))
(def runs-pk "RUNS")

(defn property-index [{:keys [id status price location run_tag]}]
  (let [point (:coordinates location)]
    (cond-> {}
      point (assoc :GSI1PK (pool-pk (geo/geohash point pool-precision))
                   :GSI1SK (str (pool-sk status price) "#" id)
                   :GSI4PK (near-pk (geo/geohash point near-precision))
                   :GSI4SK (property-pk id))
      run_tag (assoc :GSI2PK (run-tag-pk run_tag) :GSI2SK (property-pk id)))))

(def needs-work
  "Photo statuses that some worker still has to act on; only these are in GSI3."
  #{"pending_download" "downloaded" "needs_model"})

(defn photo-index
  "A photo the listing dropped (removed_at) leaves the work queue, whatever its status."
  [{:keys [id status updated_at removed_at]}]
  (cond-> {:GSI2PK (photo-id-pk id) :GSI2SK meta-sk}
    (and (needs-work status) (nil? removed_at))
    (assoc :GSI3PK (photo-status-pk status) :GSI3SK (str updated_at "#" id))))

(defn run-index [{:keys [id started_at]}]
  {:GSI1PK runs-pk :GSI1SK (str started_at "#" id)})
