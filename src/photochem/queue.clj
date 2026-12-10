(ns photochem.queue
  "RabbitMQ topology + publish/consume helpers (Langohr).

   Topology:
     exchange  photochem      (direct, durable)   routing key = queue name
     exchange  photochem.dlx  (direct, durable)   dead letters, routing key = queue name
     queue     <name>         durable, dead-letters to photochem.dlx
     queue     <name>.dlq     durable

   Failed messages are retried (republished with an incremented x-attempt header)
   until :max-attempts, then rejected into the DLQ."
  (:require [clojure.tools.logging :as log]
            [langohr.basic :as lb]
            [langohr.channel :as lch]
            [langohr.consumers :as lc]
            [langohr.core :as rmq]
            [langohr.exchange :as le]
            [langohr.queue :as lq]
            [photochem.util :as u]))

(def exchange "photochem")
(def dlx "photochem.dlx")

(def download-queue "photo.download")
(defn classify-queue [lane] (str "photo.classify." lane))

(defn connect [{:keys [uri]}]
  (let [conn (rmq/connect {:uri uri :automatically-recover true})]
    (log/info "Connected to RabbitMQ")
    {:conn conn :publish-ch (lch/open conn) :declared (atom #{})}))

(defn close [{:keys [conn]}]
  (when (and conn (rmq/open? conn)) (rmq/close conn)))

(defn declare-queue! [{:keys [publish-ch declared]} qname]
  (when-not (contains? @declared qname)
    (le/declare publish-ch exchange "direct" {:durable true})
    (le/declare publish-ch dlx "direct" {:durable true})
    (lq/declare publish-ch (str qname ".dlq") {:durable true :exclusive false :auto-delete false})
    (lq/bind publish-ch (str qname ".dlq") dlx {:routing-key qname})
    (lq/declare publish-ch qname {:durable true :exclusive false :auto-delete false
                                  :arguments {"x-dead-letter-exchange" dlx
                                              "x-dead-letter-routing-key" qname}})
    (lq/bind publish-ch qname exchange {:routing-key qname})
    (swap! declared conj qname))
  qname)

(defn publish!
  ([q qname payload] (publish! q qname payload 1))
  ([{:keys [publish-ch] :as q} qname payload attempt]
   (declare-queue! q qname)
   (locking publish-ch
     (lb/publish publish-ch exchange qname (u/->json payload)
                 {:content-type "application/json"
                  :persistent true
                  :headers {"x-attempt" (int attempt)}}))))

(defn status [{:keys [publish-ch] :as q} qname]
  (declare-queue! q qname)
  (let [s (lq/status publish-ch qname)
        d (lq/status publish-ch (str qname ".dlq"))]
    {:queue qname
     :ready (:message-count s)
     :consumers (:consumer-count s)
     :dead (:message-count d)}))

(defn purge! [{:keys [publish-ch] :as q} qname]
  (declare-queue! q qname)
  (lq/purge publish-ch qname)
  (lq/purge publish-ch (str qname ".dlq")))

(defn- attempt-of [^java.util.Map headers]
  (let [v (some-> headers (.get "x-attempt"))]
    (if (number? v) (long v) 1)))

(defn consume!
  "Starts `concurrency` consumers on qname. handler is (fn [payload]) and may throw.
   Returns {:stop (fn []) :done promise}. When max-messages is set, :done is delivered
   after that many messages have been processed (successfully or not) and consumers stop."
  [{:keys [conn] :as q} qname handler {:keys [concurrency max-messages max-attempts]
                                       :or {concurrency 1 max-attempts 3}}]
  (declare-queue! q qname)
  (let [processed (atom 0)
        done (promise)
        channels (atom [])
        stop (fn []
               (doseq [ch @channels]
                 (try (when (rmq/open? ch) (rmq/close ch)) (catch Exception _)))
               (deliver done @processed))
        on-msg (fn [ch {:keys [delivery-tag headers]} ^bytes body]
                 (let [attempt (attempt-of headers)
                       payload (try (u/<-json (String. body "UTF-8")) (catch Exception _ nil))]
                   (try
                     (when-not payload (throw (ex-info "unparseable message" {})))
                     (handler payload)
                     (lb/ack ch delivery-tag)
                     (catch Throwable t
                       (if (and payload (< attempt max-attempts))
                         (do (log/warn "Handler failed on" qname "attempt" attempt "-" (ex-message t))
                             (Thread/sleep (long (* 1000 attempt attempt)))
                             (publish! q qname payload (inc attempt))
                             (lb/ack ch delivery-tag))
                         (do (log/error t "Handler failed permanently on" qname "-> DLQ" payload)
                             (lb/reject ch delivery-tag false)))))
                   (when (and max-messages (>= (swap! processed inc) max-messages))
                     (future (Thread/sleep 200) (stop)))))]
    (dotimes [_ concurrency]
      (let [ch (lch/open conn)]
        (lb/qos ch 1)
        (swap! channels conj ch)
        (lc/subscribe ch qname on-msg {:auto-ack false})))
    (log/info "Consuming" qname "concurrency" concurrency (when max-messages (str "max " max-messages)))
    {:stop stop :done done :processed processed}))
