(ns photochem.crawl.http
  "Polite HTTP for crawling: per-host token bucket, jitter, retries with backoff on
   429/5xx, and a circuit breaker that stops a source after repeated 403s."
  (:require [clojure.tools.logging :as log]
            [hato.client :as hc])
  (:import (java.net URI)))

(defn create [{:keys [user-agent rate]}]
  {:client (hc/build-http-client {:connect-timeout 15000 :redirect-policy :normal})
   :user-agent user-agent
   :rate rate
   :next-slot (atom {})
   :forbidden (atom {})})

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
    (when (pos? delay) (Thread/sleep delay))))

(def max-forbidden 3)

(defn request
  "opts: hato request map (:method :url :headers :body ...). Returns the response with :body
   as string (or bytes when :as :byte-array). Throws on final failure."
  [{:keys [client user-agent forbidden] :as http} {:keys [url] :as opts}]
  (let [host (host-of url)]
    (when (>= (get @forbidden host 0) max-forbidden)
      (throw (ex-info (str "Circuit open for " host " after repeated 403s") {:host host :circuit :open})))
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
        (cond
          (<= 200 status 299)
          (do (swap! forbidden dissoc host) resp)

          (and (or (= status 429) (>= status 500) (= status -1)) (< attempt 4))
          (let [backoff (long (* 1000 (Math/pow 2 (inc attempt)) (+ 1 (rand))))]
            (log/warn "HTTP" status "from" host "- retrying in" backoff "ms")
            (Thread/sleep backoff)
            (recur (inc attempt)))

          (= status 403)
          (do (swap! forbidden update host (fnil inc 0))
              (throw (ex-info (str "403 from " host) {:status 403 :url url})))

          :else
          (throw (ex-info (str "HTTP " status " from " host) {:status status :url url
                                                              :body (some-> (:body resp) str (subs 0 (min 300 (count (str (:body resp))))))})))))))
