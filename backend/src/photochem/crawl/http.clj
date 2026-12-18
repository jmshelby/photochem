(ns photochem.crawl.http
  "Polite HTTP for crawling: per-host token bucket, jitter, retries with backoff on
   429/5xx, a circuit breaker that stops a source after repeated 403s, and request counts per
   host for the crawl's run records."
  (:require [clojure.tools.logging :as log]
            [hato.client :as hc])
  (:import (java.net URI)))

(defn create [{:keys [user-agent rate]}]
  {:client (hc/build-http-client {:connect-timeout 15000 :redirect-policy :normal})
   :user-agent user-agent
   :rate rate
   :next-slot (atom {})
   :forbidden (atom {})
   :stats (atom {})})

(defn- record! [{:keys [stats]} host status]
  (let [now (System/currentTimeMillis)]
    (swap! stats update host
           (fn [{:keys [first-ms] :as s}]
             (-> s
                 (update :requests (fnil inc 0))
                 (update-in [:statuses (str status)] (fnil inc 0))
                 (assoc :first-ms (or first-ms now) :last-ms now))))))

(defn stats
  "Per host: {:requests n :statuses {\"200\" n ..} :per-minute r}, where the rate is over the
   time between the host's first and last request."
  [{:keys [stats]}]
  (into {}
        (map (fn [[host {:keys [requests statuses first-ms last-ms]}]]
               (let [minutes (/ (- last-ms first-ms) 60000.0)]
                 [host (cond-> {:requests requests :statuses statuses}
                         (pos? minutes) (assoc :per-minute (/ (Math/round (* 10 (/ (dec requests) minutes))) 10.0)))])))
        @stats))

(defn- host-of [url] (.getHost (URI. url)))

(defn- wait-turn!
  "Token bucket with one token: reserve the next slot for host, sleep until it."
  [{:keys [rate next-slot]} host]
  (let [rps (double (or (get rate host) (get rate :default) 2.0))
        interval (long (/ 1000.0 rps))
        jitter (long (rand (* 0.3 interval)))
        now (System/currentTimeMillis)
        slot (-> (swap! next-slot update host
                        (fn [nxt] (+ (max now (or nxt 0)) interval jitter)))
                 (get host)
                 (- interval jitter))
        delay (- slot now)]
    (when (pos? delay) (Thread/sleep (long delay)))))

(def max-forbidden 3)

(defn blocked?
  "Whether exception e says the host has refused us repeatedly, so its source should wait."
  [e]
  (boolean (:blocked? (ex-data e))))

(defn request
  "opts: hato request map (:method :url :headers :body ...). Returns the response with :body
   as string (or bytes when :as :byte-array). Throws on final failure."
  [{:keys [client user-agent forbidden] :as http} {:keys [url] :as opts}]
  (let [host (host-of url)]
    (when (>= (get @forbidden host 0) max-forbidden)
      (throw (ex-info (str "Circuit open for " host " after repeated 403s") {:host host :circuit :open :blocked? true})))
    (loop [attempt 0]
      (wait-turn! http host)
      (let [resp (try
                   (hc/request (merge {:method :get
                                       :http-client client
                                       :throw-exceptions? false
                                       :timeout 30000
                                       :as :string}
                                      opts
                                      {:headers (merge {"User-Agent" user-agent} (:headers opts))}))
                   (catch java.io.IOException e
                     {:status -1 :error e}))
            status (:status resp)]
        (record! http host status)
        (cond
          (<= 200 status 299)
          (do (swap! forbidden dissoc host) resp)

          (and (or (= status 429) (>= status 500) (= status -1)) (< attempt 4))
          (let [backoff (long (* 1000 (Math/pow 2 (inc attempt)) (+ 1 (rand))))]
            (log/warn "HTTP" status "from" host "- retrying in" backoff "ms")
            (Thread/sleep backoff)
            (recur (inc attempt)))

          (= status 403)
          (let [n (get (swap! forbidden update host (fnil inc 0)) host)]
            (throw (ex-info (str "403 from " host) {:status 403 :url url :blocked? (>= n max-forbidden)})))

          :else
          (throw (ex-info (str "HTTP " status " from " host) {:status status :url url
                                                              :body (some-> (:body resp) str (subs 0 (min 300 (count (str (:body resp))))))})))))))
