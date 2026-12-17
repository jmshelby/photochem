(ns photochem.test-util
  (:require [photochem.config :as config]
            [photochem.containers :as containers]
            [photochem.store.client :as client :refer [request]]
            [photochem.store.codec :as codec]
            [photochem.store.table :as table]
            [photochem.system :as system]
            [photochem.util :as u])
  (:import (software.amazon.awssdk.services.dynamodb DynamoDbClient)
           (software.amazon.awssdk.services.dynamodb.model ScanRequest)))

(def ^:dynamic *sys* nil)

(defn test-config
  "Always the tests' own emulator, whatever the environment says, with a table of its own."
  []
  (-> (config/load-config :stub)
      (assoc :stage "local" :emulator (containers/aws-emulator))
      (assoc-in [:store :table] (str "photochem-test-" (subs (u/uuid) 0 8)))))

(defn with-store
  "Fixture (:once): a throwaway table on the local AWS emulator, deleted afterwards.
   Creating one takes 2 s, so the tests of a namespace share it; add empty-table as :each."
  [f]
  (let [sys (system/start (test-config) #{:store})]
    (try
      (table/create! (:store sys))
      (binding [*sys* sys] (f))
      (finally
        (table/delete! (:store sys))
        (system/stop sys)))))

(defn store [] (:store *sys*))

(defn empty-table
  "Fixture (:each): starts every test with no items."
  [f]
  (let [{:keys [^DynamoDbClient ddb ^String table] :as store} (store)]
    (doseq [page (.scanPaginator ddb (request ScanRequest (.tableName table)))
            item (.items ^software.amazon.awssdk.services.dynamodb.model.ScanResponse page)]
      (client/delete! store (select-keys (codec/<-item item) [:PK :SK]))))
  (f))
