(ns photochem.db
  "Thin wrapper over the official MongoDB Java sync driver.
   Documents go in and come out as Clojure maps with keyword keys.
   All _ids are strings (we generate them), so no ObjectId handling leaks out."
  (:require [clojure.tools.logging :as log])
  (:import (com.mongodb.client MongoClient MongoClients MongoCollection MongoDatabase)
           (com.mongodb.client.model FindOneAndUpdateOptions IndexOptions
                                     ReturnDocument UpdateOptions ReplaceOptions)
           (java.time Instant)
           (java.util ArrayList Date List Map)
           (org.bson Document)
           (org.bson.types ObjectId)))

(set! *warn-on-reflection* true)

(defn- kname ^String [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

(defn ->bson [x]
  (cond
    (map? x) (let [d (Document.)]
               (doseq [[k v] x] (.put d (kname k) (->bson v)))
               d)
    (or (vector? x) (seq? x) (set? x)) (ArrayList. ^java.util.Collection (mapv ->bson x))
    (keyword? x) (kname x)
    (instance? Instant x) (Date/from x)
    :else x))

(defn <-bson [x]
  (cond
    (instance? Map x) (persistent!
                       (reduce (fn [m [k v]] (assoc! m (keyword k) (<-bson v)))
                               (transient {}) x))
    (instance? List x) (mapv <-bson x)
    (instance? Date x) (.toInstant ^Date x)
    (instance? ObjectId x) (str x)
    :else x))

(defn- bson-value->clj [^org.bson.BsonValue v]
  (cond (.isString v) (.getValue (.asString v))
        (.isObjectId v) (str (.getValue (.asObjectId v)))
        :else (str v)))

(defrecord Mongo [^MongoClient client ^MongoDatabase database])

(defn connect [{:keys [uri db]}]
  (let [client (MongoClients/create ^String uri)]
    (log/info "Connected to MongoDB" db)
    (->Mongo client (.getDatabase client ^String db))))

(defn close [{:keys [^MongoClient client]}]
  (when client (.close client)))

(defn coll ^MongoCollection [{:keys [^MongoDatabase database]} cname]
  (.getCollection database (kname cname)))

(defn find-one [db cname filter & [{:keys [projection]}]]
  (let [it (.find (coll db cname) ^org.bson.conversions.Bson (->bson filter))
        it (cond-> it projection (.projection (->bson projection)))]
    (some-> (.first it) <-bson)))

(defn find-by-id [db cname id]
  (find-one db cname {:_id id}))

(defn find-many
  [db cname filter & [{:keys [sort limit skip projection]}]]
  (let [it (.find (coll db cname) ^org.bson.conversions.Bson (->bson (or filter {})))
        it (cond-> it
             sort (.sort (->bson sort))
             projection (.projection (->bson projection))
             skip (.skip (int skip))
             limit (.limit (int limit)))]
    (with-open [cur (.iterator it)]
      (loop [acc (transient [])]
        (if (.hasNext cur)
          (recur (conj! acc (<-bson (.next cur))))
          (persistent! acc))))))

(defn count-docs [db cname filter]
  (.countDocuments (coll db cname) ^org.bson.conversions.Bson (->bson (or filter {}))))

(defn insert-one! [db cname doc]
  (.insertOne (coll db cname) ^Document (->bson doc))
  doc)

(defn insert-many! [db cname docs]
  (when (seq docs)
    (.insertMany (coll db cname) ^List (ArrayList. ^java.util.Collection (mapv ->bson docs))))
  docs)

(defn update-one!
  "Returns {:matched n :modified n :upserted-id id}."
  [db cname filter update & [{:keys [upsert?]}]]
  (let [r (.updateOne (coll db cname)
                      ^org.bson.conversions.Bson (->bson filter)
                      ^org.bson.conversions.Bson (->bson update)
                      (doto (UpdateOptions.) (.upsert (boolean upsert?))))]
    {:matched (.getMatchedCount r)
     :modified (.getModifiedCount r)
     :upserted-id (some-> (.getUpsertedId r) bson-value->clj)}))

(defn update-many! [db cname filter update]
  (let [r (.updateMany (coll db cname)
                       ^org.bson.conversions.Bson (->bson filter)
                       ^org.bson.conversions.Bson (->bson update))]
    {:matched (.getMatchedCount r) :modified (.getModifiedCount r)}))

(defn replace-one! [db cname filter doc & [{:keys [upsert?]}]]
  (.replaceOne (coll db cname)
               ^org.bson.conversions.Bson (->bson filter)
               ^Document (->bson doc)
               (doto (ReplaceOptions.) (.upsert (boolean upsert?))))
  doc)

(defn find-one-and-update!
  [db cname filter update & [{:keys [upsert? return-new?] :or {return-new? true}}]]
  (some-> (.findOneAndUpdate (coll db cname)
                             ^org.bson.conversions.Bson (->bson filter)
                             ^org.bson.conversions.Bson (->bson update)
                             (doto (FindOneAndUpdateOptions.)
                               (.upsert (boolean upsert?))
                               (.returnDocument (if return-new? ReturnDocument/AFTER ReturnDocument/BEFORE))))
          <-bson))

(defn delete-many! [db cname filter]
  (.getDeletedCount (.deleteMany (coll db cname) ^org.bson.conversions.Bson (->bson filter))))

(defn aggregate [db cname pipeline]
  (let [it (.aggregate (coll db cname) ^List (ArrayList. ^java.util.Collection (mapv ->bson pipeline)))]
    (with-open [cur (.iterator it)]
      (loop [acc (transient [])]
        (if (.hasNext cur)
          (recur (conj! acc (<-bson (.next cur))))
          (persistent! acc))))))

(defn distinct-values [db cname field filter]
  (let [it (.distinct (coll db cname) ^String (kname field)
                      ^org.bson.conversions.Bson (->bson (or filter {}))
                      Object)]
    (with-open [cur (.iterator it)]
      (loop [acc (transient [])]
        (if (.hasNext cur) (recur (conj! acc (<-bson (.next cur)))) (persistent! acc))))))

(defn create-index! [db cname keys & [{:keys [unique? name sparse?]}]]
  (.createIndex (coll db cname)
                ^org.bson.conversions.Bson (->bson keys)
                (cond-> (IndexOptions.)
                  unique? (.unique true)
                  sparse? (.sparse true)
                  name (.name ^String name))))

(defn drop-collection! [db cname]
  (.drop (coll db cname)))

(defn ping [{:keys [^MongoDatabase database]}]
  (.runCommand database (Document. "ping" 1)))
