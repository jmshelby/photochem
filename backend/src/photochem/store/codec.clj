(ns photochem.store.codec
  "Clojure maps <-> DynamoDB items.
   Keywords and instants are stored as strings and come back as strings. Instants use a fixed
   width, so they sort as text. Nils and empty sets are left out: DynamoDB has no empty set, and
   an absent attribute keeps sparse indexes sparse."
  (:import (java.math BigDecimal)
           (java.time Instant ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.util HashMap List Map)
           (software.amazon.awssdk.services.dynamodb.model AttributeValue AttributeValue$Type)))

(set! *warn-on-reflection* true)

(def ^:private ^DateTimeFormatter instant-format
  (.withZone (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") ZoneOffset/UTC))

(defn instant-str ^String [^Instant i] (.format instant-format i))

(defn- kname ^String [k] (if (keyword? k) (subs (str k) 1) (str k)))

(defn- scalar-str [x]
  (cond (instance? Instant x) (instant-str x)
        (keyword? x) (kname x)
        :else x))

(defn- absent? [x] (or (nil? x) (and (set? x) (empty? x))))

(declare ->attr)

(defn ->item
  "Map with string or keyword keys -> java.util.Map of AttributeValues."
  ^Map [m]
  (let [out (HashMap.)]
    (doseq [[k v] m :when (not (absent? v))] (.put out (kname k) (->attr v)))
    out))

(defn ->attr ^AttributeValue [x]
  (let [x (scalar-str x)]
    (cond
      (nil? x) (AttributeValue/fromNul true)
      (string? x) (AttributeValue/fromS x)
      (boolean? x) (AttributeValue/fromBool x)
      (number? x) (AttributeValue/fromN (str (if (ratio? x) (double x) x)))
      (map? x) (AttributeValue/fromM (->item x))
      (set? x) (let [xs (map scalar-str x)]
                 (cond (every? string? xs) (AttributeValue/fromSs (vec xs))
                       (every? number? xs) (AttributeValue/fromNs (mapv str xs))
                       :else (throw (ex-info "Can't store a set of mixed types" {:value x}))))
      (sequential? x) (AttributeValue/fromL (mapv ->attr x))
      :else (throw (ex-info (str "Can't store a " (class x)) {:value x})))))

(defn- parse-number [^String s]
  (let [n (BigDecimal. s)]
    (if (<= (.scale (.stripTrailingZeros n)) 0)
      (try (.longValueExact n) (catch ArithmeticException _ (.doubleValue n)))
      (.doubleValue n))))

(declare <-item)

(defn <-attr [^AttributeValue a]
  (condp = (.type a)
    AttributeValue$Type/S (.s a)
    AttributeValue$Type/N (parse-number (.n a))
    AttributeValue$Type/BOOL (.bool a)
    AttributeValue$Type/M (<-item (.m a))
    AttributeValue$Type/L (mapv <-attr ^List (.l a))
    AttributeValue$Type/SS (set (.ss a))
    AttributeValue$Type/NS (into #{} (map parse-number) (.ns a))
    AttributeValue$Type/NUL nil
    (throw (ex-info "Unexpected attribute type" {:type (str (.type a))}))))

(defn <-item
  "java.util.Map of AttributeValues -> map with keyword keys."
  [^Map m]
  (persistent! (reduce (fn [acc [k v]] (assoc! acc (keyword k) (<-attr v))) (transient {}) m)))
