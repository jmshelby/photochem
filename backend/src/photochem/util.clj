(ns photochem.util
  (:require [clojure.string :as str]
            [jsonista.core :as j])
  (:import (java.security MessageDigest)
           (java.time Instant)
           (java.util UUID HexFormat)))

(def json-mapper (j/object-mapper {:decode-key-fn keyword}))

(defn ->json ^String [x] (j/write-value-as-string x))
(defn <-json [s] (j/read-value s json-mapper))

(defn now ^Instant [] (Instant/now))
(defn uuid [] (str (UUID/randomUUID)))

(defn time-id
  "Random id that sorts by when it was made (to the millisecond)."
  []
  (str (format "%012x" (System/currentTimeMillis)) "-" (subs (uuid) 24)))

(defn hex ^String [^bytes bs] (.formatHex (HexFormat/of) bs))

(defn sha256-hex ^String [^bytes bs]
  (hex (.digest (MessageDigest/getInstance "SHA-256") bs)))

(defn short-id
  "Deterministic short id from arbitrary strings."
  [& parts]
  (subs (sha256-hex (.getBytes ^String (str/join "|" parts) "UTF-8")) 0 24))

(defn parse-long* [x]
  (cond (number? x) (long x)
        (str/blank? (str x)) nil
        :else (try (Long/parseLong (str/trim (str x))) (catch Exception _ nil))))

(defn parse-double* [x]
  (cond (number? x) (double x)
        (str/blank? (str x)) nil
        :else (try (Double/parseDouble (str/trim (str x))) (catch Exception _ nil))))

(defn remove-nils [m] (into {} (remove (comp nil? val)) m))

(defn distinct-by [f coll]
  (let [seen (volatile! #{})]
    (filter (fn [x] (let [k (f x)] (when-not (contains? @seen k) (vswap! seen conj k) true))) coll)))
