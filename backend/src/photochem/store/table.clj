(ns photochem.store.table
  "Creates the table from resources/table.json, for local runs and tests. On AWS, CDK creates it
   from the same file."
  (:require [clojure.java.io :as io]
            [photochem.store.client :refer [request]]
            [photochem.util :as u])
  (:import (java.util Collection)
           (software.amazon.awssdk.services.dynamodb DynamoDbClient)
           (software.amazon.awssdk.services.dynamodb.model
            AttributeDefinition BillingMode CreateTableRequest DeleteTableRequest DescribeTableRequest
            GlobalSecondaryIndex KeySchemaElement KeyType Projection ResourceNotFoundException
            ScalarAttributeType TimeToLiveSpecification UpdateTimeToLiveRequest)))

(set! *warn-on-reflection* true)

(def definition (delay (u/<-json (slurp (io/resource "table.json")))))

(defn- key-element [^String k ^KeyType t]
  (request KeySchemaElement (.attributeName k) (.keyType t)))

(defn- key-schema ^Collection [{:keys [partitionKey sortKey]}]
  [(key-element partitionKey KeyType/HASH) (key-element sortKey KeyType/RANGE)])

(defn- index [{:keys [^String name ^String projection ^Collection attributes] :as idx}]
  (request GlobalSecondaryIndex
           (.indexName name)
           (.keySchema (key-schema idx))
           (.projection (request Projection (.projectionType projection) (.nonKeyAttributes attributes)))))

(defn- string-attribute [^String k]
  (request AttributeDefinition (.attributeName k) (.attributeType ScalarAttributeType/S)))

(defn- exists? [{:keys [^DynamoDbClient ddb ^String table]}]
  (try (.describeTable ddb (request DescribeTableRequest (.tableName table)))
       true
       (catch ResourceNotFoundException _ false)))

(defn create!
  "Creates the table unless it exists, and waits until it's usable. Returns whether it was created."
  [{:keys [^DynamoDbClient ddb ^String table] :as store}]
  (if (exists? store)
    false
    (let [{:keys [indexes ^String ttlAttribute] :as d} @definition
          ^Collection attributes (mapv string-attribute (mapcat (juxt :partitionKey :sortKey) (cons d indexes)))
          ^Collection indexes (mapv index indexes)]
      (.createTable ddb (request CreateTableRequest
                                 (.tableName table)
                                 (.billingMode BillingMode/PAY_PER_REQUEST)
                                 (.keySchema (key-schema d))
                                 (.attributeDefinitions attributes)
                                 (.globalSecondaryIndexes indexes)))
      (with-open [waiter (.waiter ddb)]
        (.waitUntilTableExists waiter (request DescribeTableRequest (.tableName table))))
      (.updateTimeToLive ddb (request UpdateTimeToLiveRequest
                                      (.tableName table)
                                      (.timeToLiveSpecification
                                       (request TimeToLiveSpecification (.enabled true) (.attributeName ttlAttribute)))))
      true)))

(defn delete! [{:keys [^DynamoDbClient ddb ^String table]}]
  (.deleteTable ddb (request DeleteTableRequest (.tableName table)))
  nil)
