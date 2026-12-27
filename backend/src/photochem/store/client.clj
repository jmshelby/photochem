(ns photochem.store.client
  "The few DynamoDB operations the store needs, on plain Clojure data.

   A store is {:ddb client :table name}. Writes take :if, a condition:
     [:exists k] [:not-exists k] [:= k v] [:< k v] [:and c1 c2 ...] [:or c1 c2 ...]
   and throw ex-info {:type ::conflict} when it doesn't hold or another write got in between."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [photochem.store.codec :as codec])
  (:import (java.io File)
           (java.net URI)
           (java.security KeyStore)
           (java.security.cert CertificateFactory)
           (java.util Collection Map)
           (javax.net.ssl TrustManagerFactory)
           (software.amazon.awssdk.auth.credentials ProfileCredentialsProvider)
           (software.amazon.awssdk.awscore.retry AwsRetryStrategy)
           (software.amazon.awssdk.core.client.config ClientOverrideConfiguration)
           (software.amazon.awssdk.http TlsTrustManagersProvider)
           (software.amazon.awssdk.http.urlconnection UrlConnectionHttpClient)
           (software.amazon.awssdk.profiles ProfileFile ProfileFile$Type)
           (software.amazon.awssdk.regions Region)
           (software.amazon.awssdk.retries StandardRetryStrategy StandardRetryStrategy$Builder)
           (software.amazon.awssdk.services.dynamodb DynamoDbClient DynamoDbClientBuilder)
           (software.amazon.awssdk.services.dynamodb.model
            BatchGetItemRequest BatchGetItemResponse CancellationReason ConditionalCheckFailedException
            DeleteItemRequest GetItemRequest KeysAndAttributes Put PutItemRequest QueryRequest QueryResponse
            ReturnValue TransactWriteItem
            TransactWriteItemsRequest TransactionCanceledException TransactionConflictException Update
            UpdateItemRequest)))

(set! *warn-on-reflection* true)

(defmacro request
  "(request GetItemRequest (.tableName t) ...) builds an SDK object, typed so calls that take it
   don't need reflection."
  [cls & calls]
  (with-meta `(.build (doto (. ~cls ~'builder) ~@calls)) {:tag cls}))

;; ------------------------------------------------------------------ connecting

(defn- trust-only
  "TLS trust for the emulator's own certificate, without touching the JVM's trust store."
  ^TlsTrustManagersProvider [^File ca-file]
  (let [certificate (with-open [in (io/input-stream ca-file)]
                      (.generateCertificate (CertificateFactory/getInstance "X.509") in))
        key-store (doto (KeyStore/getInstance (KeyStore/getDefaultType))
                    (.load nil nil)
                    (.setCertificateEntry "aws-emulator" certificate))
        factory (doto (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm))
                  (.init key-store))]
    (reify TlsTrustManagersProvider
      (trustManagers [_] (.getTrustManagers factory)))))

(defn- use-emulator
  "Points the client at the local emulator, with only the emulator's credentials."
  [^DynamoDbClientBuilder builder {:keys [^String endpoint dir]}]
  (let [uri (URI. endpoint)
        ca-file (io/file dir "ca.pem")
        credentials (io/file dir "emulator_credentials")]
    (when-not (#{"127.0.0.1" "localhost"} (.getHost uri))
      (throw (ex-info "The emulator endpoint must be a loopback address" {:endpoint endpoint})))
    (when-not (and (.exists ca-file) (.exists credentials))
      (throw (ex-info "There's no AWS emulator here. Run the app with: docker compose up --build --wait"
                      {:missing (str ca-file)})))
    (doto builder
      (.endpointOverride uri)
      (.credentialsProvider (-> (ProfileCredentialsProvider/builder)
                                (.profileFile ^ProfileFile (-> (ProfileFile/builder)
                                                               (.content (.toPath credentials))
                                                               (.type ProfileFile$Type/CREDENTIALS)
                                                               (.build)))
                                (.profileName "default")
                                (.build)))
      (.httpClientBuilder (.tlsTrustManagersProvider (UrlConnectionHttpClient/builder) (trust-only ca-file))))))

(defn- retry-strategy
  "The SDK's standard retries with backoff, max-attempts tries in all. Without the standard
   retry budget, which gives up on retrying when many calls fail at once: a crawl's parallel
   writes to a fresh table are throttled together, and should all wait their turn."
  ^StandardRetryStrategy [max-attempts]
  (let [^StandardRetryStrategy$Builder b (.toBuilder (AwsRetryStrategy/standardRetryStrategy))]
    (.maxAttempts b (int (or max-attempts 3)))
    (.circuitBreakerEnabled b false)
    (.build b)))

(defn connect
  "Without :emulator, uses AWS with the environment's own credentials (the Lambda role)."
  [{:keys [table region emulator max-attempts]}]
  (let [builder (doto (DynamoDbClient/builder)
                  (.region (Region/of region))
                  (.httpClientBuilder (UrlConnectionHttpClient/builder))
                  (.overrideConfiguration (-> (ClientOverrideConfiguration/builder)
                                              (.retryStrategy (retry-strategy max-attempts))
                                              ^ClientOverrideConfiguration (.build))))]
    (when emulator (use-emulator builder emulator))
    {:ddb (.build builder) :table table}))

(defn close [{:keys [^DynamoDbClient ddb]}] (some-> ddb .close))

;; ------------------------------------------------------------------ expressions

(defn- expression-scope
  "Collects the #names and :values of one request."
  []
  (let [names (atom {}) values (atom {})]
    {:names names :values values
     :n (fn [k] (or (get @names k)
                    (let [p (str "#n" (count @names))] (swap! names assoc k p) p)))
     :v (fn [x] (let [p (str ":v" (count @values))] (swap! values assoc p x) p))}))

(defn- condition [{:keys [n v] :as scope} [op & args]]
  (case op
    :exists (str "attribute_exists(" (n (first args)) ")")
    :not-exists (str "attribute_not_exists(" (n (first args)) ")")
    := (str (n (first args)) " = " (v (second args)))
    :< (str (n (first args)) " < " (v (second args)))
    :and (str "(" (str/join " AND " (map #(condition scope %) args)) ")")
    :or (str "(" (str/join " OR " (map #(condition scope %) args)) ")")))

(defn- update-expression [{:keys [n v]} {:keys [set append add remove]}]
  (let [assignments (concat (for [[k x] set] (str (n k) " = " (v x)))
                            (for [[k xs] append]
                              (str (n k) " = list_append(if_not_exists(" (n k) ", " (v []) "), " (v (vec xs)) ")")))]
    (str/join " " (cond-> []
                    (seq assignments) (conj (str "SET " (str/join ", " assignments)))
                    (seq add) (conj (str "ADD " (str/join ", " (for [[k x] add] (str (n k) " " (v x))))))
                    (seq remove) (conj (str "REMOVE " (str/join ", " (map n remove))))))))

(defn- names-map ^Map [{:keys [names]}]
  (not-empty (into {} (map (fn [[k p]] [p (name k)])) @names)))

(defn- values-map ^Map [{:keys [values]}]
  (when-let [vs (not-empty @values)] (into {} (map (fn [[p x]] [p (codec/->attr x)])) vs)))

(defn- tidy-set
  "Nil values in :set can't be stored, so they're dropped (use :remove to clear an attribute)."
  [op]
  (update op :set #(into {} (filter (comp some? val)) %)))

;; ------------------------------------------------------------------ conflicts

(defn- conflict [cause] (ex-info "Write conflict" {:type ::conflict} cause))
(defn conflict? [e] (= ::conflict (:type (ex-data e))))

(defn- conflict-reasons? [^TransactionCanceledException e]
  (let [codes (remove #{"None"} (map #(.code ^CancellationReason %) (.cancellationReasons e)))]
    (and (seq codes) (every? #{"ConditionalCheckFailed" "TransactionConflict"} codes))))

(defmacro ^:private reporting-conflicts [& body]
  `(try ~@body
        (catch ConditionalCheckFailedException e# (throw (conflict e#)))
        (catch TransactionConflictException e# (throw (conflict e#)))
        (catch TransactionCanceledException e# (throw (if (conflict-reasons? e#) (conflict e#) e#)))))

;; ------------------------------------------------------------------ operations

(defn- strip-index-keys [item]
  (dissoc item :GSI1PK :GSI1SK :GSI2PK :GSI2SK :GSI3PK :GSI3SK :GSI4PK :GSI4SK))

(defn- strip-keys
  "Key and index attributes are the store's business, not its callers'."
  [item]
  (dissoc (strip-index-keys item) :PK :SK))

(defn get-item
  "Strongly consistent read; nil when there's no such item."
  [{:keys [^DynamoDbClient ddb ^String table]} key]
  (let [r (.getItem ddb (request GetItemRequest
                                 (.tableName table) (.key (codec/->item key)) (.consistentRead true)))]
    (when (.hasItem r) (strip-keys (codec/<-item (.item r))))))

(def ^:private batch-size 100)

(defn get-items
  "Strongly consistent reads of many keys, in batches. Returns the items that exist, in no particular
   order, with their PK and SK so callers can match them up."
  [{:keys [^DynamoDbClient ddb ^String table]} keys]
  (into []
        (mapcat
         (fn [chunk]
           (loop [^Map pending {table (request KeysAndAttributes
                                               (.keys ^Collection (mapv codec/->item chunk)) (.consistentRead true))}
                  found []
                  attempt 0]
             (let [^BatchGetItemResponse r (.batchGetItem ddb (request BatchGetItemRequest (.requestItems pending)))
                   found (into found (map (comp strip-index-keys codec/<-item)) (.get (.responses r) table))
                   unprocessed (.unprocessedKeys r)]
               (cond (or (nil? unprocessed) (.isEmpty unprocessed)) found
                     (< attempt 8) (do (Thread/sleep (long (* 50 (bit-shift-left 1 attempt))))
                                       (recur unprocessed found (inc attempt)))
                     :else (throw (ex-info "DynamoDB kept some reads unprocessed" {:table table})))))))
        ;; a batch may not name a key twice
        (partition-all batch-size (distinct (map #(select-keys % [:PK :SK]) keys)))))

(defn query
  "Every item with partition key pk, reading all pages. opts:
   :index        read this index (eventually consistent) instead of the table
   :prefix       sort key starts with
   :between      [lo hi] on the sort key
   :desc?        highest sort key first
   :limit        at most this many items
   :with-keys?   keep the PK/SK attributes"
  [{:keys [^DynamoDbClient ddb ^String table]} pk & [{:keys [^String index prefix between desc? limit with-keys?]}]]
  (let [{:keys [n v] :as scope} (expression-scope)
        [pk-name sk-name] (if index [(str index "PK") (str index "SK")] ["PK" "SK"])
        ^String expr (cond-> (str (n pk-name) " = " (v pk))
                       prefix (str " AND begins_with(" (n sk-name) ", " (v prefix) ")")
                       between (str " AND " (n sk-name) " BETWEEN " (v (first between)) " AND " (v (second between))))]
    (into []
          (comp (mapcat (fn [^QueryResponse page] (.items page)))
                (map codec/<-item)
                (map (if with-keys? strip-index-keys strip-keys))
                (if limit (take limit) identity))
          (.queryPaginator ddb (request QueryRequest
                                        (.tableName table) (.indexName index) (.keyConditionExpression expr)
                                        (.expressionAttributeNames (names-map scope))
                                        (.expressionAttributeValues (values-map scope))
                                        (.scanIndexForward (not desc?))
                                        (.limit (some-> limit int))
                                        (.consistentRead (nil? index)))))))

(defn put! [{:keys [^DynamoDbClient ddb ^String table]} item & [{c :if}]]
  (let [scope (expression-scope)
        ^String c (some->> c (condition scope))]
    (reporting-conflicts
     (.putItem ddb (request PutItemRequest
                            (.tableName table) (.item (codec/->item item)) (.conditionExpression c)
                            (.expressionAttributeNames (names-map scope))
                            (.expressionAttributeValues (values-map scope)))))
    nil))

(defn update!
  "changes: :set {k v} :append {k coll} :add {k n} :remove [k] :if condition. Returns the new item."
  [{:keys [^DynamoDbClient ddb ^String table]} key changes]
  (let [scope (expression-scope)
        ^String expr (update-expression scope (tidy-set changes))
        ^String c (some->> (:if changes) (condition scope))]
    (reporting-conflicts
     (-> (.updateItem ddb (request UpdateItemRequest
                                   (.tableName table) (.key (codec/->item key))
                                   (.updateExpression expr) (.conditionExpression c)
                                   (.expressionAttributeNames (names-map scope))
                                   (.expressionAttributeValues (values-map scope))
                                   (.returnValues ReturnValue/ALL_NEW)))
         .attributes codec/<-item strip-keys))))

(defn delete! [{:keys [^DynamoDbClient ddb ^String table]} key & [{c :if}]]
  (let [scope (expression-scope)
        ^String c (some->> c (condition scope))]
    (reporting-conflicts
     (.deleteItem ddb (request DeleteItemRequest
                               (.tableName table) (.key (codec/->item key)) (.conditionExpression c)
                               (.expressionAttributeNames (names-map scope))
                               (.expressionAttributeValues (values-map scope))))))
  nil)

(defn- transact-item ^TransactWriteItem [^String table {:keys [put] :as op}]
  (let [scope (expression-scope)
        ^String expr (when-not put (update-expression scope (tidy-set op)))
        ^String c (some->> (:if op) (condition scope))
        names (names-map scope)
        values (values-map scope)]
    (if put
      (request TransactWriteItem
               (.put (request Put
                              (.tableName table) (.item (codec/->item put)) (.conditionExpression c)
                              (.expressionAttributeNames names) (.expressionAttributeValues values))))
      (request TransactWriteItem
               (.update (request Update
                                 (.tableName table) (.key (codec/->item (:update op)))
                                 (.updateExpression expr) (.conditionExpression c)
                                 (.expressionAttributeNames names) (.expressionAttributeValues values)))))))

(defn transact!
  "All or nothing. ops: {:put item} | {:update key + the changes of update!}, each with an
   optional :if. At most 100."
  [{:keys [^DynamoDbClient ddb ^String table]} ops]
  (let [^Collection items (mapv #(transact-item table %) ops)]
    (reporting-conflicts
     (.transactWriteItems ddb (request TransactWriteItemsRequest (.transactItems items)))))
  nil)
