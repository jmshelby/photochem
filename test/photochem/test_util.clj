(ns photochem.test-util
  (:require [photochem.config :as config]
            [photochem.db :as db]
            [photochem.queue :as queue]
            [photochem.system :as system]
            [photochem.util :as u]))

(def ^:dynamic *sys* nil)

(defn test-config []
  (let [cfg (config/load-config :stub)]
    (-> cfg
        (assoc-in [:mongo :db] (str "photochem_test_" (subs (u/uuid) 0 8)))
        ;; isolated queues, so locally running workers don't consume test messages
        (assoc-in [:rabbit :queue-prefix] (str "test." (subs (u/uuid) 0 8) "."))
        (assoc-in [:photos :dir] (str (System/getProperty "java.io.tmpdir") "/photochem-test-" (u/uuid))))))

(defn with-test-system
  "Fixture: starts mongo (+queue when requested) against a throwaway database and drops it after."
  ([components] (with-test-system components {}))
  ([components overrides]
   (fn [f]
     (let [sys (system/start (merge-with merge (test-config) overrides) components)]
       (try
         (binding [*sys* sys] (f))
         (finally
           (.drop ^com.mongodb.client.MongoDatabase (:database (:mongo sys)))
           (some-> (:queue sys) queue/delete-declared!)
           (system/stop sys)))))))

(defn mongo [] (:mongo *sys*))
(defn queue [] (:queue *sys*))
(defn cfg [] (:config *sys*))

(defn clear! [& colls]
  (doseq [c colls] (db/delete-many! (mongo) c {})))
