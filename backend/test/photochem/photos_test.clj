(ns photochem.photos-test
  (:require [clojure.test :refer [deftest is testing]]
            [hato.client :as hc]
            [photochem.api.photos :as photos]))

(def hosts ["rdcpix.com"])

(deftest only-the-photo-hosts-are-fetched
  (doseq [url ["https://ap.rdcpix.com/a.jpg" "https://nh.rdcpix.com/a.jpg" "https://RDCPIX.com/a.jpg"]]
    (is (photos/allowed? hosts url) url))
  (doseq [url ["http://ap.rdcpix.com/a.jpg" "https://evilrdcpix.com/a.jpg" "https://rdcpix.com.evil.example/a.jpg"
               "https://169.254.169.254/latest" "https://ap.rdcpix.com@evil.example/a.jpg" "file:///etc/passwd" "a.jpg"]]
    (is (not (photos/allowed? hosts url)) url)))

(defn- fetch [url response]
  (let [asked (atom [])]
    (with-redefs [hc/get (fn [url _] (swap! asked conj url) (if (fn? response) (response) response))]
      [(photos/fetch {:config {:photos {:hosts hosts :size :large :timeout-ms 1000}}} {:source "realtor" :source_url url})
       @asked])))

(deftest fetching
  (let [bs (byte-array 3)
        ok {:status 200 :headers {"content-type" "image/jpeg"} :body bs}
        url "https://ap.rdcpix.com/xs.jpg"]
    (testing "in the size configured"
      (is (= [{:status 200 :type "image/jpeg" :bytes bs} ["https://ap.rdcpix.com/xrd-w1280_h960.jpg"]] (fetch url ok))))
    (testing "never from elsewhere"
      (is (= [{:status 404} []] (fetch "https://evil.example/xs.jpg" ok))))
    (is (= {:status 404} (first (fetch url {:status 404 :headers {}}))))
    (is (= {:status 502} (first (fetch url {:status 403 :headers {}}))) "refused isn't gone")
    (is (= {:status 502} (first (fetch url {:status 302 :headers {}}))))
    (is (= {:status 502} (first (fetch url (assoc ok :headers {"content-type" "text/html"})))) "a block page isn't a photo")
    (is (= {:status 502} (first (fetch url #(throw (java.io.IOException. "timed out"))))))))
