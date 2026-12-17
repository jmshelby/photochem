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

(defn answer [sys ^OutputStream out]
  (.write out (.getBytes ^String (u/->json (health/check sys)) "UTF-8")))

(defn -init
  "Lambda creates the handler before SnapStart takes its snapshot. Answering once here loads
   everything a request uses, so a cold start doesn't have to."
  []
  (answer @sys (OutputStream/nullOutputStream))
  [[] nil])

(defn -handleRequest [_ _in out _context]
  (answer @sys out))
