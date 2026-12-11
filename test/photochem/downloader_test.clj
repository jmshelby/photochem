(ns ^:integration photochem.downloader-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [photochem.crawl.http :as http]
            [photochem.db :as db]
            [photochem.photos.downloader :as dl]
            [photochem.photos.store :as store]
            [photochem.queue :as q]
            [photochem.test-util :as tu])
  (:import (com.sun.net.httpserver HttpHandler HttpServer)
           (java.awt Color)
           (java.awt.image BufferedImage)
           (java.io ByteArrayOutputStream)
           (java.net InetSocketAddress)
           (javax.imageio ImageIO)))

(use-fixtures :each (tu/with-test-system #{:mongo :queue}))

(defn jpeg [^Color color vertical?]
  (let [img (BufferedImage. 64 48 BufferedImage/TYPE_INT_RGB)
        g (.createGraphics img)]
    (.setColor g color) (.fillRect g 0 0 64 48)
    (.setColor g Color/BLACK)
    (if vertical?
      (doseq [x (range 0 64 16)] (.fillRect g x 0 8 48))
      (doseq [y (range 0 48 12)] (.fillRect g 0 y 64 6)))
    (.dispose g)
    (let [b (ByteArrayOutputStream.)] (ImageIO/write img "jpg" b) (.toByteArray b))))

(defn serve [routes]
  (let [srv (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext srv "/" (reify HttpHandler
                              (handle [_ ex]
                                (if-let [^bytes bs (get routes (.getPath (.getRequestURI ex)))]
                                  (do (.sendResponseHeaders ex 200 (alength bs))
                                      (with-open [o (.getResponseBody ex)] (.write o bs)))
                                  (do (.sendResponseHeaders ex 404 -1) (.close ex))))))
    (.start srv)
    srv))

(deftest download-hash-dedupe-route
  (let [a (jpeg Color/WHITE true)
        srv (serve {"/a.jpg" a "/a2.jpg" a "/b.jpg" (jpeg Color/RED false)})
        base (str "http://127.0.0.1:" (.getPort (.getAddress srv)))
        m (tu/mongo)
        h (http/create {:rate {:default 100.0}})]
    (try
      (q/purge! (tu/queue) (q/classify-queue "fast"))
      (q/purge! (tu/queue) (q/classify-queue "vlm"))
      (db/insert-many! m :photos [{:_id "p1" :property_id "h" :source "test" :source_url (str base "/a.jpg")
                                   :status "pending_download" :source_labels ["kitchen"]}
                                  {:_id "p2" :property_id "h" :source "test" :source_url (str base "/a2.jpg")
                                   :status "pending_download" :source_labels ["kitchen"]}
                                  {:_id "p3" :property_id "h" :source "test" :source_url (str base "/b.jpg")
                                   :status "pending_download" :source_labels ["bedroom"]}
                                  {:_id "p4" :property_id "h" :source "test" :source_url (str base "/missing.jpg")
                                   :status "pending_download" :source_labels []}])
      (is (= :downloaded (dl/process! tu/*sys* {} h {:photo_id "p1"})))
      (is (= :duplicate (dl/process! tu/*sys* {} h {:photo_id "p2"})))
      (is (= :downloaded (dl/process! tu/*sys* {} h {:photo_id "p3"})))
      (is (= :gone (dl/process! tu/*sys* {} h {:photo_id "p4"})))
      (is (= :skipped (dl/process! tu/*sys* {} h {:photo_id "p1"})) "idempotent")
      (let [p1 (db/find-by-id m :photos "p1")]
        (is (= "downloaded" (:status p1)))
        (is (= 64 (:width p1)))
        (is (.exists (store/file-for (get-in (tu/cfg) [:photos :dir]) (:path p1))))
        (is (= "fast" (:lane p1)) "kitchen tag decides -> fast lane")
        (is (= "p1" (:duplicate_of (db/find-by-id m :photos "p2")))))
      (Thread/sleep 300)
      (is (= 2 (:ready (q/status (tu/queue) (q/classify-queue "fast"))))
          "bedroom needs the model; under the :stub test profile that step is in the fast lane too")
      (finally (.stop srv 0)))))
