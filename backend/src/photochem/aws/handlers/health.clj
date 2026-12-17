(ns photochem.aws.handlers.health
  "Lambda: can this stage read its table?"
  (:require [photochem.health :as health]
            [photochem.system :as system]
            [photochem.util :as u])
  (:import (java.io OutputStream))
  (:gen-class
   :implements [com.amazonaws.services.lambda.runtime.RequestStreamHandler]
   :init init))

(def ^:private sys (delay (system/start #{:store})))

(defn -init
  "Lambda creates the handler before SnapStart takes its snapshot. Starting the system and reading
   once here means a cold start doesn't have to."
  []
  (health/check @sys)
  [[] nil])

(defn answer [sys ^OutputStream out]
  (.write out (.getBytes ^String (u/->json (health/check sys)) "UTF-8")))

(defn -handleRequest [_ _in out _context]
  (answer @sys out))
